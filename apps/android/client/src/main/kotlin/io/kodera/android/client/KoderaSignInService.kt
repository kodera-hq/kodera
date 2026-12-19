package io.kodera.android.client

import com.google.gson.JsonObject
import io.kodera.android.domain.AdmittedIssuer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Internal, outside-service-lock race gates. Production callers cannot install them. */
internal class RefreshAdmissionGates(val before: () -> Unit = {}, val after: () -> Unit = {})

/**
 * Revocation policy: only an explicit [signOut] calls the provider's revocation endpoint, or the
 * sign-in that overtakes one still waiting (see [wipeHeld]). Keycloak revokes a refresh or offline token
 * by detaching this client from every session the member has, on every device (and, for an offline
 * token, deleting the member's offline tokens for it); so any other revocation would sign the member out
 * elsewhere. Every other end (a replaced grant, a failed sign-in, a late rotation, Core's second 401, a
 * refused refresh) wipes locally and calls nothing.
 *
 * The one owner of the signed-in state: it admits the issuer, drives the backend, persists the grant
 * and wipes it when the provider refuses it. Thread-safe; every method but [isSignedIn] blocks. The
 * app holds one per process.
 *
 * Each session it ends is reported once, at the wipe, to the [addSessionEndedListener] listeners.
 */
class KoderaSignInService private constructor(
    private val configuration: SignInConfiguration,
    private val store: TokenStore?,
    private val multiIssuerStore: OidcSessionStore?,
    private val backend: AuthorizationBackend,
    /** How long [signOut] waits for a refresh in flight before it wipes anyway. */
    private val signOutWaitMillis: Long,
    private val admissions: RefreshAdmissionGates,
) : SignInService {
    constructor(configuration: SignInConfiguration, store: TokenStore, backend: AuthorizationBackend,
        signOutWaitMillis: Long = SIGN_OUT_WAIT_MILLIS) :
        this(configuration, store, null, backend, signOutWaitMillis, RefreshAdmissionGates())

    constructor(configuration: SignInConfiguration, multiIssuerStore: OidcSessionStore, backend: AuthorizationBackend,
        signOutWaitMillis: Long = SIGN_OUT_WAIT_MILLIS) :
        this(configuration, null, multiIssuerStore, backend, signOutWaitMillis, RefreshAdmissionGates())

    internal constructor(configuration: SignInConfiguration, store: TokenStore, backend: AuthorizationBackend,
        admissions: RefreshAdmissionGates) : this(configuration, store, null, backend, SIGN_OUT_WAIT_MILLIS, admissions)

    override val supportsMultiIssuer: Boolean get() = multiIssuerStore != null
    override val oidcStore: OidcSessionStore? get() = multiIssuerStore

    @Volatile private var acceptedOwner: AcceptedOwner? = null
    private var signOutDetachedOwner: AcceptedOwner? = null
    private val lock = Any()
    @Volatile private var grant: StoredGrant? = null
    private var admitted: AdmittedIssuer? = null
    /** Bumped on every sign-in and sign-out, so a refresh that finishes afterwards cannot resurrect state. */
    private var generation = 0L
    private var signingIn = false
    private var runningAttempt: SignInAttempt? = null
    private var preCancelled: SignInAttempt? = null
    private var runningCancelled = false
    private var lastAttempt: SignInAttempt? = null
    private var lastAttemptStored = false
    private var attemptStored = false
    /**
     * A wipe failed in this process: the stored copy left behind belongs to a session whose end was
     * reported already, so wiping it again ends nothing new.
     */
    private var leftover = false
    /**
     * Independent set of canonical issuers whose local wipe failed in multi-issuer mode. Each stays
     * strictly ineligible for restore and switch until its wipe succeeds — never cleared by a
     * sibling issuer activating. Guarded by [lock].
     */
    private val pendingRetireIssuers = LinkedHashSet<String>()
    /** Subset of [pendingRetireIssuers] whose local wipe failed in THIS process (as opposed to cold-seeded markers). Guarded by [lock]. */
    private val inProcessPendingRetireIssuers = LinkedHashSet<String>()
    /**
     * Pending active-pointer rollback `(previousActiveIssuer, previousActiveOrgId)` recorded when
     * `setActiveIssuer(target)` fails and immediate rollback also fails transiently. Kept strictly
     * separate from [pendingRetireIssuers] so healthy target grants are never wiped on recovery.
     * Guarded by [lock].
     */
    private var pendingPointerReconcile: Pair<String?, String?>? = null
    /**
     * Lock-free monotonic generation bumped whenever global sign-out / account deletion starts so
     * pending authorizations and refreshes fail closed without blocking the main thread on [lock].
     */
    private val globalRetirementGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    /** Owner explicitly exempted by [beginGlobalSignOut] so it can finish its own sign-out revocations. */
    @Volatile private var retiringGlobalOwner: AcceptedOwner? = null
    private val ended = CopyOnWriteArrayList<(SessionEnded) -> Unit>()
    // Refreshes run one at a time: Keycloak rotates refresh tokens, so two concurrent refreshes from
    // the same grant would see the second refused and sign the member out.
    private val refreshing = ReentrantLock(true)
    /**
     * The generation the last sign-out set out to end. While it is still the current generation, that
     * sign-out is waiting for a refresh in flight: whichever way a sign-out ends, the generation moves on.
     */
    private var signOutTarget: Long? = null
    private var recoveryRevokedOwner: AcceptedOwner? = null
    /**
     * Open while the last revocation sent is in flight. A sign-in waits on it before the browser opens:
     * Keycloak detaches this client from every session the member has, so a revocation that landed after
     * the new sign-in would end that one too.
     */
    private var revocation: CountDownLatch? = null

    /** A revocation decided under [lock], sent once no lock is held. */
    private inner class Revoking(private val grant: StoredGrant, private val issuer: AdmittedIssuer) {
        private val done = CountDownLatch(1).also { revocation = it }

        fun send() {
            try { backend.revoke(grant, issuer, configuration) } catch (_: RuntimeException) { } finally { done.countDown() }
        }
    }

    override val isSignedIn: Boolean get() = grant != null

    /**
     * [listener] is told once for each session this service ends, with the session's identity
     * ([SessionEnded.session], the `session` its access tokens carried) and the cause:
     * - [SessionEndCause.EXPLICIT_SIGN_OUT]: [signOut], or a sign-in that took over a sign-out still
     *   waiting for a refresh;
     * - [SessionEndCause.REFRESH_REFUSED]: the provider refused a refresh;
     * - [SessionEndCause.ENDED_BY_SERVER]: Core's second 401 ([endSession]);
     * - [SessionEndCause.REPLACED]: a sign-in replaced a held session (in memory, or a stored copy);
     * - [SessionEndCause.UNUSABLE_STORED_COPY]: [restore] found a stored copy it cannot use;
     * - [SessionEndCause.OTHER]: a rotated grant the store could not keep.
     *
     * A call the generation fence turns away (a late refusal, a stale 401, a sign-out a new sign-in
     * overtook) ends nothing and tells no one. So does a wipe with nothing held: a sign-out with nothing
     * signed in, a sign-in whose own grant the store refused, and wiping again a copy whose earlier wipe
     * failed in this process (by [restore] or by a sign-in).
     *
     * It runs at the wipe, on the thread that wiped, while that thread holds the service's lock: once the
     * session's tokens are gone from memory and the store's wipe has been tried, and before anything else
     * can run on the service. A replaced session is therefore reported before the sign-in that replaced
     * it opens the browser. It must not block and must not call the service; work it starts runs
     * elsewhere (the app posts to the main thread). An exception it throws is dropped. Listeners are
     * never removed; the service lives as long as the process.
     */
    override fun addSessionEndedListener(listener: (SessionEnded) -> Unit) { ended += listener }

    override fun signIn(issuer: String): Session = signInAccepted(issuer).session

    override fun captureAcceptedOwner(): AcceptedOwner? = acceptedOwner

    override fun signInAccepted(issuer: String): AcceptedOwner = signInAccepted(issuer, null)

    override fun signInAccepted(issuer: String, prompt: AuthPrompt?): AcceptedOwner =
        signInAccepted(issuer, prompt, SignInAttempt())

    override fun cancelSignIn(attempt: SignInAttempt): Boolean = synchronized(lock) {
        if (runningAttempt === attempt) {
            if (attemptStored) return@synchronized false
            runningCancelled = true
        } else {
            if (lastAttempt === attempt) return@synchronized !lastAttemptStored
            preCancelled = attempt
        }
        backend.cancelAuthorization(attempt)
        true
    }

    private fun ensureNotCancelled(attempt: SignInAttempt) {
        if ((runningAttempt === attempt && runningCancelled) || preCancelled === attempt) {
            throw SignInException(SignInFailure.CANCELLED)
        }
    }

    override fun currentGlobalRetirementGeneration(): Long = globalRetirementGeneration.get()

    override fun beginGlobalSignOut(retiringOwner: AcceptedOwner?) {
        // Strictly lock-free Dekker barrier: record exempted retiringOwner, bump retirement
        // generation, then retire any published owner other than [retiringOwner] so concurrent
        // publishers either observe the bumped generation before/after volatile publish or see
        // candidateOwner.isRetired and immediately roll back without retiring [retiringOwner]!
        retiringGlobalOwner = retiringOwner
        globalRetirementGeneration.incrementAndGet()
        val current = acceptedOwner
        if (current != null && current !== retiringOwner) {
            current.retire()
        }
    }

    override fun cancelRunningAuthorization() {
        val toCancel: SignInAttempt? = synchronized(lock) {
            runningAttempt?.takeIf { !attemptStored }?.also { runningCancelled = true }
        }
        toCancel?.let { runCatching { backend.cancelAuthorization(it) } }
    }

    override fun signInAccepted(issuer: String, prompt: AuthPrompt?, attempt: SignInAttempt): AcceptedOwner =
        signInAccepted(issuer, prompt, attempt, expectedGlobalRetirementGeneration = null)

    override fun signInAccepted(
        issuer: String,
        prompt: AuthPrompt?,
        attempt: SignInAttempt,
        expectedGlobalRetirementGeneration: Long?,
    ): AcceptedOwner {
        val startedGlobalRetirement = expectedGlobalRetirementGeneration ?: globalRetirementGeneration.get()
        if (globalRetirementGeneration.get() != startedGlobalRetirement) {
            throw SignInException(SignInFailure.CANCELLED)
        }
        synchronized(lock) {
            if (globalRetirementGeneration.get() != startedGlobalRetirement) {
                throw SignInException(SignInFailure.CANCELLED)
            }
            if (preCancelled === attempt) {
                preCancelled = null
                lastAttempt = attempt
                lastAttemptStored = false
                throw SignInException(SignInFailure.CANCELLED)
            }
            if (signingIn) throw SignInException(SignInFailure.IN_PROGRESS)
            signingIn = true
            runningAttempt = attempt
            runningCancelled = false
            attemptStored = false
        }
        return try {
            val admitted = configuration.admit(issuer)
            val admittedCanonical = canonicalIssuerOrNull(admitted.issuer)
            val multi = multiIssuerStore
            if (multi == null) {
                wipeHeld()?.send()
            } else {
                // Multi-issuer F7: signing into a dedicated-realm issuer MUST NOT wipe sibling
                // stored issuers' OIDC grants or emit a cross-issuer REPLACED wipe. Only an
                // overtaken sign-out waiting for a refresh on the same issuer is finished first.
                overtakeSameIssuerSignOutIfNeeded(admitted.issuer)?.send()
                synchronized(lock) {
                    try {
                        syncPendingRetireIssuersFromStoreLocked(multi, sweepKeyRetires = true)
                    } catch (_: TokenStoreException) {
                        throw SignInException(SignInFailure.STORAGE)
                    }
                    retryPendingRetireIssuersLocked(multi)
                    if (globalRetirementGeneration.get() != startedGlobalRetirement) {
                        throw SignInException(SignInFailure.CANCELLED)
                    }
                    if (admittedCanonical != null && admittedCanonical in pendingRetireIssuers) {
                        throw SignInException(SignInFailure.STORAGE)
                    }
                }
            }
            awaitRevocation()
            synchronized(lock) {
                ensureNotCancelled(attempt)
                if (globalRetirementGeneration.get() != startedGlobalRetirement) {
                    throw SignInException(SignInFailure.CANCELLED)
                }
            }
            val grant = try { backend.authorize(admitted, configuration, prompt, attempt) } catch (error: BackendException) {
                throw SignInException(when (error.failure) {
                    BackendFailure.CANCELLED -> SignInFailure.CANCELLED
                    BackendFailure.UNAVAILABLE -> SignInFailure.IDENTITY_UNAVAILABLE
                    BackendFailure.REFUSED, BackendFailure.PROTOCOL_VIOLATION -> SignInFailure.REFUSED
                })
            }
            // Dropped, never revoked: see the revocation policy above.
            if (grant.issuer != admitted.issuer) throw SignInException(SignInFailure.REFUSED)
            // Resolve subject BEFORE entering the commit lock / persistence section so a slow or
            // racing authenticatedSubject() call can NEVER bypass global retirement fencing.
            val resolvedSub = runCatching { backend.authenticatedSubject(grant) }.getOrNull()
            val accepted = if (multi != null) {
                // Serialize commit with any in-flight refresh on the previous issuer (strict lock
                // order: refreshing -> lock) so a rotated Keycloak refresh token is persisted to
                // the previous issuer before its owner retires.
                refreshing.withLock {
                    synchronized(lock) {
                        ensureNotCancelled(attempt)
                        if (globalRetirementGeneration.get() != startedGlobalRetirement) {
                            throw SignInException(SignInFailure.CANCELLED)
                        }
                        try {
                            syncPendingRetireIssuersFromStoreLocked(multi, sweepKeyRetires = true)
                        } catch (_: TokenStoreException) {
                            return@synchronized null
                        }
                        retryPendingRetireIssuersLocked(multi)
                        if (globalRetirementGeneration.get() != startedGlobalRetirement) {
                            throw SignInException(SignInFailure.CANCELLED)
                        }
                        if (admittedCanonical != null && admittedCanonical in pendingRetireIssuers) {
                            return@synchronized null
                        }
                        fun rollbackRacedMultiWriteLocked() {
                            try {
                                multi.wipe(admitted.issuer)
                                if (admittedCanonical != null) clearPendingRetireIssuerLocked(multi, admittedCanonical)
                            } catch (_: TokenStoreException) {
                                if (admittedCanonical != null) markPendingRetireIssuerLocked(multi, admittedCanonical)
                            }
                        }
                        try {
                            persistAndActivate(grant)
                            if (globalRetirementGeneration.get() != startedGlobalRetirement) {
                                rollbackRacedMultiWriteLocked()
                                throw SignInException(SignInFailure.CANCELLED)
                            }
                            val nextGen = generation + 1
                            val candidateOwner = AcceptedOwner(Session(admitted.issuer, admitted.realm), this, nextGen, resolvedSub)
                            // Retire prior in-memory owner without wiping its stored per-issuer grant
                            // and WITHOUT clearing unrelated pendingRetireIssuers.
                            val priorOwner = acceptedOwner
                            acceptedOwner = candidateOwner
                            // Post-publish Dekker check: if global sign-out raced right across publish,
                            // immediately retire/unpublish candidateOwner and roll back the written grant!
                            if (candidateOwner.isRetired || globalRetirementGeneration.get() != startedGlobalRetirement) {
                                candidateOwner.retire()
                                if (acceptedOwner === candidateOwner) acceptedOwner = null
                                priorOwner?.retire()
                                this.grant = null
                                this.admitted = null
                                rollbackRacedMultiWriteLocked()
                                throw SignInException(SignInFailure.CANCELLED)
                            }
                            priorOwner?.retire()
                            attemptStored = true
                            signOutDetachedOwner = null
                            recoveryRevokedOwner = null
                            pendingPointerReconcile = null
                            generation = nextGen
                            this.grant = grant
                            this.admitted = admitted
                            candidateOwner
                        } catch (error: TokenStoreException) {
                            if (error.rollbackUnconfirmed && admittedCanonical != null) {
                                markPendingRetireIssuerLocked(multi, admittedCanonical)
                            }
                            // Do not disturb any already-held sibling issuer on storage error.
                            null
                        }
                    }
                }
            } else {
                synchronized(lock) {
                    ensureNotCancelled(attempt)
                    if (globalRetirementGeneration.get() != startedGlobalRetirement) {
                        throw SignInException(SignInFailure.CANCELLED)
                    }
                    generation++
                    try {
                        persist(grant)
                        if (globalRetirementGeneration.get() != startedGlobalRetirement) {
                            wipeLocal(SessionEndCause.EXPLICIT_SIGN_OUT)
                            throw SignInException(SignInFailure.CANCELLED)
                        }
                        val candidateOwner = AcceptedOwner(Session(admitted.issuer, admitted.realm), this, generation, resolvedSub)
                        acceptedOwner = candidateOwner
                        if (candidateOwner.isRetired || globalRetirementGeneration.get() != startedGlobalRetirement) {
                            candidateOwner.retire()
                            if (acceptedOwner === candidateOwner) acceptedOwner = null
                            wipeLocal(SessionEndCause.EXPLICIT_SIGN_OUT)
                            throw SignInException(SignInFailure.CANCELLED)
                        }
                        attemptStored = true
                        this.grant = grant
                        this.admitted = admitted
                        leftover = false // the stored copy is now this session's
                        candidateOwner
                    } catch (_: TokenStoreException) {
                        // Nothing was held, so no session ends here.
                        wipeLocal(SessionEndCause.OTHER)
                        null
                    }
                }
            }
            accepted ?: throw SignInException(SignInFailure.STORAGE)
        } finally {
            synchronized(lock) {
                lastAttempt = attempt
                lastAttemptStored = attemptStored
                runningAttempt = null
                runningCancelled = false
                if (preCancelled === attempt) preCancelled = null
                signingIn = false
            }
        }
    }

    /**
     * A session still held when a sign-in starts (in memory, or a stored copy) is wiped before the
     * browser opens, so features holding data derived from it hear that it ended. It is not revoked (see
     * the revocation policy above), with one exception, which this returns: the grant a sign-out still
     * waiting for a refresh was to end. The sign-in revokes that one before the browser opens, when no new
     * grant exists yet, so the member's sign-out is not lost to the sign-in that overtook it; the
     * generation moves on, so the sign-out then finds nothing of its own to end. That grant ends as the
     * member's sign-out; any other ends as replaced.
     */
    private fun wipeHeld(): Revoking? {
        synchronized(lock) {
            if (signOutDetachedOwner == null) return wipeHeldLocked()
        }
        return refreshing.withLock { synchronized(lock) { wipeHeldLocked() } }
    }

    private fun canonicalIssuerOrNull(raw: String?): String? =
        raw?.let { runCatching { OidcIssuerKey.canonicalize(it, configuration.loopback) }.getOrNull() }

    private fun overtakeSameIssuerSignOutIfNeeded(targetIssuer: String): Revoking? {
        val targetCanonical = canonicalIssuerOrNull(targetIssuer) ?: return null
        val needsLock = synchronized(lock) {
            signOutDetachedOwner != null && canonicalIssuerOrNull(admitted?.issuer) == targetCanonical
        }
        fun overtakeLocked(): Revoking? {
            val currentAdmitted = admitted ?: return null
            val currentCanonical = canonicalIssuerOrNull(currentAdmitted.issuer)
            if (currentCanonical != targetCanonical) return null
            val isSigningOut = signOutTarget == generation ||
                (signOutDetachedOwner === acceptedOwner && signOutDetachedOwner != null)
            if (!isSigningOut) return null
            val overtaken = grant?.let { Revoking(it, currentAdmitted) }
            wipeLocal(SessionEndCause.EXPLICIT_SIGN_OUT, endingStoredCopy = true)
            return overtaken
        }
        return if (needsLock) refreshing.withLock { synchronized(lock) { overtakeLocked() } }
        else synchronized(lock) { overtakeLocked() }
    }

    private fun wipeHeldLocked(): Revoking? {
        val single = store ?: return null
        val stored = try { single.load() != null } catch (_: TokenStoreException) { true }
        if (grant == null && !stored) return null
        val overtaken = if (signOutTarget == generation || signOutDetachedOwner === acceptedOwner && signOutDetachedOwner != null) grant?.let { g -> admitted?.let { Revoking(g, it) } } else null
        wipeLocal(if (overtaken != null) SessionEndCause.EXPLICIT_SIGN_OUT else SessionEndCause.REPLACED,
            endingStoredCopy = true)
        return overtaken
    }

    /** Waits, at most [REVOCATION_WAIT_MILLIS], for the last revocation sent: see [revocation]. */
    private fun awaitRevocation() {
        val pending = synchronized(lock) { revocation } ?: return
        try { pending.await(REVOCATION_WAIT_MILLIS, TimeUnit.MILLISECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    override fun restore(): Session? = restoreAccepted()?.session

    override fun restoreAccepted(): AcceptedOwner? = synchronized(lock) { restoreLocked() }

    override fun restoreAcceptedForSignOut(): AcceptedOwner? = synchronized(lock) { restoreLocked(strictRead = true) }

    /** Callers hold [lock]. Seeds durable per-issuer retirement markers and optionally sweeps pending key-retire markers. */
    private fun syncPendingRetireIssuersFromStoreLocked(multi: OidcSessionStore, sweepKeyRetires: Boolean = true) {
        val activeCanonical = canonicalIssuerOrNull(admitted?.issuer)
        val isActiveLive = acceptedOwner?.isRetired == false
        val persisted = multi.pendingRetireIssuers()
        for (issuer in persisted) {
            val canon = canonicalIssuerOrNull(issuer) ?: continue
            if (isActiveLive && canon == activeCanonical) continue
            pendingRetireIssuers += canon
        }
        if (sweepKeyRetires) {
            runCatching { multi.sweepPendingKeyRetires() }
        }
    }

    /** Callers hold [lock]. Records [canonical] as pending scoped retirement in memory and durably in [multi]. */
    private fun markPendingRetireIssuerLocked(multi: OidcSessionStore, canonical: String) {
        pendingRetireIssuers += canonical
        inProcessPendingRetireIssuers += canonical
        runCatching { multi.markPendingRetireIssuer(canonical) }
    }

    /** Callers hold [lock]. Clears [canonical] from pending scoped retirement in memory and durably in [multi]. */
    private fun clearPendingRetireIssuerLocked(multi: OidcSessionStore, canonical: String) {
        pendingRetireIssuers.remove(canonical)
        inProcessPendingRetireIssuers.remove(canonical)
        runCatching { multi.clearPendingRetireIssuer(canonical) }
    }

    /** Callers hold [lock]. Retries wiping every issuer whose earlier local wipe failed. */
    private fun retryPendingRetireIssuersLocked(multi: OidcSessionStore) {
        if (pendingRetireIssuers.isEmpty()) return
        for (pendingIssuer in pendingRetireIssuers.toList()) {
            try {
                multi.wipe(pendingIssuer)
                clearPendingRetireIssuerLocked(multi, pendingIssuer)
            } catch (_: TokenStoreException) {
                // Retain in pendingRetireIssuers so it remains ineligible until wipe succeeds.
                runCatching { multi.markPendingRetireIssuer(pendingIssuer) }
            }
        }
    }

    /** Callers hold [lock]. Retries restoring any active pointer whose earlier rollback failed transiently. */
    private fun retryPendingPointerReconcileLocked(multi: OidcSessionStore): Boolean {
        val pending = pendingPointerReconcile ?: return true
        return try {
            multi.restoreActivePointer(pending.first, pending.second)
            pendingPointerReconcile = null
            true
        } catch (_: TokenStoreException) {
            false
        }
    }

    /** Callers hold [lock]. A plain function: its early returns stay out of the inlined lock and fence. */
    private fun restoreLocked(strictRead: Boolean = false): AcceptedOwner? {
        val multi = multiIssuerStore
        if (multi != null) {
            if (leftover) {
                val wipedAll = try { multi.wipeAll(); true } catch (_: TokenStoreException) { false }
                if (wipedAll) {
                    leftover = false
                    pendingRetireIssuers.clear()
                    inProcessPendingRetireIssuers.clear()
                    pendingPointerReconcile = null
                }
                return null
            }
            val hadInProcessPendingBeforeRetry = inProcessPendingRetireIssuers.isNotEmpty()
            syncPendingRetireIssuersFromStoreLocked(multi, sweepKeyRetires = true)
            retryPendingRetireIssuersLocked(multi)
            retryPendingPointerReconcileLocked(multi)
            acceptedOwner?.let { return it }
            try {
                multi.migrateLegacyIfNeeded()
            } catch (error: TokenStoreException) {
                // Never call wipeAll() on recoverable/transient storage errors, and never wipe
                // sibling issuers when only a legacy copy failed migration.
                if (strictRead || error.isTransient) throw error
                if (multi.storedIssuers().isEmpty() && !multi.hasAnyStoredGrantFile()) {
                    return null
                }
            }
            val dirLoad = multi.loadKnownSpacesChecked()
            if (dirLoad is KnownSpaceDirectoryLoad.TransientFailure && multi.hasAnyStoredGrantFile()) {
                throw dirLoad.error
            }
            val activeCandidate = multi.activeIssuer()?.takeIf {
                val canon = canonicalIssuerOrNull(it)
                canon != null && canon !in pendingRetireIssuers && multi.hasStoredGrant(it)
            }
            // If an in-process failed wipe just retried cleanly on the previously active issuer,
            // return null on that cleanup pass when no explicit active issuer remains, preserving
            // leftover-retry semantics. Cold-seeded disk retirements fall through to healthy siblings.
            if (activeCandidate == null && hadInProcessPendingBeforeRetry && !strictRead) {
                return null
            }
            val candidateIssuer = activeCandidate
                ?: multi.storedIssuers().firstOrNull {
                    val canon = canonicalIssuerOrNull(it)
                    canon != null && canon !in pendingRetireIssuers
                }
                ?: return null
            val data = try {
                multi.load(candidateIssuer)
            } catch (error: TokenStoreException) {
                if (strictRead || error.isTransient) throw error
                runCatching { multi.wipe(candidateIssuer) }
                return null
            } ?: return null
            val envelope = decodeEnvelope(data)
            val canonicalCandidate = canonicalIssuerOrNull(candidateIssuer)
            val canonicalEnvelope = canonicalIssuerOrNull(envelope?.first)
            val restored = if (envelope != null && canonicalCandidate != null && canonicalCandidate == canonicalEnvelope) {
                try { configuration.admit(envelope.first) } catch (_: SignInException) { null }
            } else null
            if (envelope == null || restored == null) {
                runCatching { multi.wipe(candidateIssuer) }
                return null
            }
            val restoredGrant = StoredGrant(envelope.first, envelope.second)
            grant = restoredGrant
            admitted = restored
            val resolvedSub = runCatching { backend.authenticatedSubject(restoredGrant) }.getOrNull()
            return AcceptedOwner(Session(restored.issuer, restored.realm), this, generation, resolvedSub).also { acceptedOwner = it }
        }
        if (leftover) {
            wipeLocal(SessionEndCause.UNUSABLE_STORED_COPY, endingStoredCopy = true)
            return null
        }
        acceptedOwner?.let { return it }
        val single = checkNotNull(store)
        val data = try { single.load() } catch (error: TokenStoreException) {
            if (strictRead) throw error
            // Sealed with a key that is gone, or tampered with: it can never be used, so it goes.
            wipeLocal(SessionEndCause.UNUSABLE_STORED_COPY, endingStoredCopy = true); return null
        } ?: return null
        val envelope = decodeEnvelope(data)
        val restored = envelope?.let { (issuer, _) ->
            try { configuration.admit(issuer) } catch (_: SignInException) { null }
        }
        if (envelope == null || restored == null) {
            // Unreadable, or for an issuer this build no longer admits: never used, so wiped.
            wipeLocal(SessionEndCause.UNUSABLE_STORED_COPY, endingStoredCopy = true); return null
        }
        val restoredGrant = StoredGrant(envelope.first, envelope.second)
        grant = restoredGrant
        admitted = restored
        val resolvedSub = runCatching { backend.authenticatedSubject(restoredGrant) }.getOrNull()
        return AcceptedOwner(Session(restored.issuer, restored.realm), this, generation, resolvedSub).also { acceptedOwner = it }
    }

    override fun switchIssuerAccepted(issuer: String): AcceptedOwner? =
        switchIssuerAccepted(issuer) { true }

    override fun switchIssuerAccepted(issuer: String, shouldCommit: () -> Boolean): AcceptedOwner? =
        (switchIssuerResult(issuer, shouldCommit) as? IssuerSwitchOutcome.Switched)?.owner

    override fun switchIssuerResult(issuer: String, shouldCommit: () -> Boolean): IssuerSwitchOutcome {
        val multi = multiIssuerStore ?: return IssuerSwitchOutcome.ReauthRequired
        val targetAdmitted = try { configuration.admit(issuer) } catch (_: SignInException) {
            return IssuerSwitchOutcome.ReauthRequired
        }
        val targetCanonical = canonicalIssuerOrNull(targetAdmitted.issuer)
            ?: return IssuerSwitchOutcome.ReauthRequired
        val startedGlobalRetirement = globalRetirementGeneration.get()

        // Phase 1 (strictly read-only): Load candidate grant and capture (originalOwner,
        // originalGeneration) under [lock], then release ALL monitors BEFORE calling
        // backend.authenticatedSubject() so concurrent readers like hasStoredGrant() never block!
        val phase1: Triple<StoredGrant, AcceptedOwner?, Long> = synchronized(lock) {
            if (signingIn || globalRetirementGeneration.get() != startedGlobalRetirement || !shouldCommit()) {
                return IssuerSwitchOutcome.ReauthRequired
            }
            try {
                syncPendingRetireIssuersFromStoreLocked(multi, sweepKeyRetires = false)
            } catch (error: TokenStoreException) {
                return if (error.isTransient) IssuerSwitchOutcome.TransientStorageFailure
                else IssuerSwitchOutcome.ReauthRequired
            }
            if (targetCanonical in pendingRetireIssuers) {
                // Only retry pending retirements if directory snapshot is healthy (ZERO mutations on transient outage).
                val check = try {
                    multi.loadKnownSpacesChecked()
                } catch (error: TokenStoreException) {
                    return if (error.isTransient) IssuerSwitchOutcome.TransientStorageFailure
                    else IssuerSwitchOutcome.ReauthRequired
                }
                if (check is KnownSpaceDirectoryLoad.TransientFailure) {
                    return IssuerSwitchOutcome.TransientStorageFailure
                }
                retryPendingRetireIssuersLocked(multi)
                return IssuerSwitchOutcome.ReauthRequired
            }
            val currentOwner = acceptedOwner
            val currentCanonical = canonicalIssuerOrNull(admitted?.issuer)
            if (currentOwner != null && !currentOwner.isRetired && currentCanonical == targetCanonical) {
                return IssuerSwitchOutcome.Switched(currentOwner)
            }
            val data = try {
                multi.load(targetCanonical)
            } catch (error: TokenStoreException) {
                if (error.isTransient) return IssuerSwitchOutcome.TransientStorageFailure
                runCatching { multi.wipe(targetCanonical) }
                return IssuerSwitchOutcome.ReauthRequired
            } ?: return IssuerSwitchOutcome.ReauthRequired
            val envelope = decodeEnvelope(data)
            val envelopeCanonical = canonicalIssuerOrNull(envelope?.first)
            val restored = if (envelope != null && envelopeCanonical == targetCanonical) {
                try { configuration.admit(envelope.first) } catch (_: SignInException) { null }
            } else null
            if (envelope == null || restored == null) {
                runCatching { multi.wipe(targetCanonical) }
                return IssuerSwitchOutcome.ReauthRequired
            }
            Triple(StoredGrant(envelope.first, envelope.second), currentOwner, generation)
        }
        val (candidateGrant, originalOwner, originalGeneration) = phase1

        // Phase 2 (no locks held): Resolve authenticated subject off-monitor.
        val resolvedSub = runCatching { backend.authenticatedSubject(candidateGrant) }.getOrNull()

        // Phase 3: Serialize commit with in-flight refresh (strict lock order: refreshing -> lock)
        // and revalidate (originalOwner, originalGeneration), candidate grant, retirement
        // generation, shouldCommit(), and directory snapshot BEFORE any mutating store op!
        return refreshing.withLock {
            synchronized(lock) {
                if (signingIn || globalRetirementGeneration.get() != startedGlobalRetirement || !shouldCommit()) {
                    return@synchronized IssuerSwitchOutcome.ReauthRequired
                }
                if (acceptedOwner !== originalOwner || generation != originalGeneration) {
                    return@synchronized IssuerSwitchOutcome.ReauthRequired
                }
                try {
                    syncPendingRetireIssuersFromStoreLocked(multi, sweepKeyRetires = false)
                } catch (error: TokenStoreException) {
                    return@synchronized if (error.isTransient) IssuerSwitchOutcome.TransientStorageFailure
                    else IssuerSwitchOutcome.ReauthRequired
                }
                if (targetCanonical in pendingRetireIssuers) {
                    return@synchronized IssuerSwitchOutcome.ReauthRequired
                }
                val currentOwner = acceptedOwner
                val currentCanonical = canonicalIssuerOrNull(admitted?.issuer)
                if (currentOwner != null && !currentOwner.isRetired && currentCanonical == targetCanonical) {
                    return@synchronized IssuerSwitchOutcome.Switched(currentOwner)
                }
                val data = try {
                    multi.load(targetCanonical)
                } catch (error: TokenStoreException) {
                    if (error.isTransient) return@synchronized IssuerSwitchOutcome.TransientStorageFailure
                    runCatching { multi.wipe(targetCanonical) }
                    return@synchronized IssuerSwitchOutcome.ReauthRequired
                } ?: return@synchronized IssuerSwitchOutcome.ReauthRequired
                val envelope = decodeEnvelope(data)
                val envelopeCanonical = canonicalIssuerOrNull(envelope?.first)
                val restored = if (envelope != null && envelopeCanonical == targetCanonical) {
                    try { configuration.admit(envelope.first) } catch (_: SignInException) { null }
                } else null
                if (envelope == null || restored == null) {
                    runCatching { multi.wipe(targetCanonical) }
                    return@synchronized IssuerSwitchOutcome.ReauthRequired
                }
                val restoredGrant = StoredGrant(envelope.first, envelope.second)
                if (restoredGrant != candidateGrant) {
                    return@synchronized IssuerSwitchOutcome.ReauthRequired
                }
                if (globalRetirementGeneration.get() != startedGlobalRetirement || !shouldCommit()) {
                    return@synchronized IssuerSwitchOutcome.ReauthRequired
                }
                // Snapshot complete previous active pointer (issuer + organisationId) BEFORE ANY
                // mutating store op (including retryPendingRetireIssuersLocked!). Abort immediately
                // on transient failure with ZERO mutations!
                val previousDir: KnownSpaceDirectory? = when (val previousLoad = try {
                    multi.loadKnownSpacesChecked()
                } catch (error: TokenStoreException) {
                    return@synchronized if (error.isTransient) IssuerSwitchOutcome.TransientStorageFailure
                    else IssuerSwitchOutcome.ReauthRequired
                }) {
                    is KnownSpaceDirectoryLoad.TransientFailure -> return@synchronized IssuerSwitchOutcome.TransientStorageFailure
                    is KnownSpaceDirectoryLoad.Loaded -> previousLoad.directory
                    KnownSpaceDirectoryLoad.Absent -> null
                }
                retryPendingRetireIssuersLocked(multi)
                if (targetCanonical in pendingRetireIssuers || globalRetirementGeneration.get() != startedGlobalRetirement || !shouldCommit()) {
                    return@synchronized IssuerSwitchOutcome.ReauthRequired
                }
                val rollbackTarget: Pair<String?, String?> = pendingPointerReconcile
                    ?: (previousDir?.activeIssuer to previousDir?.activeOrganisationId)
                if (!retryPendingPointerReconcileLocked(multi)) {
                    return@synchronized IssuerSwitchOutcome.TransientStorageFailure
                }
                fun restorePreviousActivePointerLocked() {
                    try {
                        multi.restoreActivePointer(rollbackTarget.first, rollbackTarget.second)
                        pendingPointerReconcile = null
                    } catch (_: TokenStoreException) {
                        // Never add a healthy target issuer to pendingRetireIssuers on pointer
                        // rollback failure; retain pointer reconciliation separately so the target
                        // grant stays intact and the pointer recovers once storage is healthy.
                        pendingPointerReconcile = rollbackTarget
                    }
                }
                try {
                    multi.setActiveIssuer(targetCanonical)
                    pendingPointerReconcile = null
                } catch (error: TokenStoreException) {
                    // Roll back in case setActiveIssuer failed AFTER atomic rename (e.g. post-rename syncDir).
                    restorePreviousActivePointerLocked()
                    return@synchronized if (error.isTransient) IssuerSwitchOutcome.TransientStorageFailure
                    else IssuerSwitchOutcome.ReauthRequired
                }
                if (globalRetirementGeneration.get() != startedGlobalRetirement || !shouldCommit()) {
                    restorePreviousActivePointerLocked()
                    return@synchronized IssuerSwitchOutcome.ReauthRequired
                }
                val nextGen = generation + 1
                val candidateOwner = AcceptedOwner(Session(restored.issuer, restored.realm), this, nextGen, resolvedSub)
                acceptedOwner = candidateOwner
                // Post-publish Dekker check: never expose an active owner if global sign-out raced publish!
                if (candidateOwner.isRetired || globalRetirementGeneration.get() != startedGlobalRetirement) {
                    candidateOwner.retire()
                    restorePreviousActivePointerLocked()
                    if (currentOwner != null && currentOwner === retiringGlobalOwner) {
                        // Preserve exempted retiringGlobalOwner unretired so its sign-out worker can finish!
                        if (acceptedOwner === candidateOwner) acceptedOwner = currentOwner
                    } else {
                        if (acceptedOwner === candidateOwner) acceptedOwner = null
                        currentOwner?.retire()
                        grant = null
                        admitted = null
                    }
                    return@synchronized IssuerSwitchOutcome.ReauthRequired
                }
                currentOwner?.retire()
                signOutDetachedOwner = null
                recoveryRevokedOwner = null
                generation = nextGen
                grant = restoredGrant
                admitted = restored
                // Do NOT clear pendingRetireIssuers when activating a sibling issuer!
                IssuerSwitchOutcome.Switched(candidateOwner)
            }
        }
    }

    override fun storedSubjectForIssuer(issuer: String): String? {
        val targetCanonical = canonicalIssuerOrNull(issuer) ?: return null
        val loadedGrant: StoredGrant? = synchronized(lock) {
            if (canonicalIssuerOrNull(admitted?.issuer) == targetCanonical && grant != null) {
                grant
            } else {
                val multi = multiIssuerStore ?: return@synchronized null
                val bytes = try { multi.load(targetCanonical) } catch (_: TokenStoreException) { null } ?: return@synchronized null
                val env = decodeEnvelope(bytes) ?: return@synchronized null
                if (canonicalIssuerOrNull(env.first) != targetCanonical) return@synchronized null
                StoredGrant(env.first, env.second)
            }
        }
        return loadedGrant?.let { backend.authenticatedSubject(it) }
    }

    override fun hasStoredGrant(issuer: String): Boolean {
        val multi = multiIssuerStore
        if (multi != null) {
            val canonical = canonicalIssuerOrNull(issuer) ?: return false
            synchronized(lock) {
                try {
                    syncPendingRetireIssuersFromStoreLocked(multi, sweepKeyRetires = false)
                } catch (_: TokenStoreException) {
                    return false
                }
                if (canonical in pendingRetireIssuers) return false
            }
            return multi.hasStoredGrant(canonical)
        }
        return synchronized(lock) {
            val current = canonicalIssuerOrNull(admitted?.issuer) ?: return@synchronized false
            current == canonicalIssuerOrNull(issuer)
        }
    }

    override fun storedIssuers(): Set<String> {
        val multi = multiIssuerStore
        if (multi != null) {
            val pending = synchronized(lock) {
                try {
                    syncPendingRetireIssuersFromStoreLocked(multi, sweepKeyRetires = false)
                } catch (_: TokenStoreException) {
                    return emptySet()
                }
                pendingRetireIssuers.toSet()
            }
            return multi.storedIssuers().filterNotTo(LinkedHashSet()) { it in pending }
        }
        return synchronized(lock) {
            admitted?.issuer?.let { setOf(it) }.orEmpty()
        }
    }

    override fun signOutIssuer(issuer: String): Boolean {
        val multi = multiIssuerStore ?: return false
        val targetCanonical = canonicalIssuerOrNull(issuer) ?: return false
        val isActiveIssuer = synchronized(lock) {
            canonicalIssuerOrNull(admitted?.issuer) == targetCanonical
        }
        val waited = if (isActiveIssuer) {
            try { refreshing.tryLock(signOutWaitMillis, TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
        } else false
        var wiped = true
        val revoking = try {
            synchronized(lock) {
                val activeCanonical = canonicalIssuerOrNull(admitted?.issuer)
                if (activeCanonical == targetCanonical) {
                    val prev = grant?.let { g -> admitted?.let { Revoking(g, it) } }
                    acceptedOwner?.retire()
                    acceptedOwner = null
                    signOutDetachedOwner = null
                    recoveryRevokedOwner = null
                    generation++
                    grant = null
                    admitted = null
                    try {
                        multi.wipe(targetCanonical)
                        clearPendingRetireIssuerLocked(multi, targetCanonical)
                    } catch (_: TokenStoreException) {
                        wiped = false
                        markPendingRetireIssuerLocked(multi, targetCanonical)
                    }
                    prev
                } else {
                    val loaded = try { multi.load(targetCanonical) } catch (_: TokenStoreException) { null }
                    val env = loaded?.let(::decodeEnvelope)
                    val envAdmitted = env?.first?.let { runCatching { configuration.admit(it) }.getOrNull() }
                    val prev = if (env != null && envAdmitted != null) {
                        Revoking(StoredGrant(env.first, env.second), envAdmitted)
                    } else null
                    try {
                        multi.wipe(targetCanonical)
                        clearPendingRetireIssuerLocked(multi, targetCanonical)
                    } catch (_: TokenStoreException) {
                        wiped = false
                        markPendingRetireIssuerLocked(multi, targetCanonical)
                    }
                    prev
                }
            }
        } finally { if (waited) refreshing.unlock() }
        revoking?.send()
        return wiped
    }

    override fun retryPendingRetireIssuer(issuer: String): Boolean {
        val multi = multiIssuerStore ?: return true
        val targetCanonical = canonicalIssuerOrNull(issuer) ?: return true
        return refreshing.withLock {
            synchronized(lock) {
                try {
                    syncPendingRetireIssuersFromStoreLocked(multi, sweepKeyRetires = true)
                } catch (_: TokenStoreException) {
                    return@synchronized false
                }
                if (targetCanonical !in pendingRetireIssuers) {
                    // Already cleaned up or replaced by a fresh reauthenticated grant: NEVER wipe live grant!
                    return@synchronized true
                }
                if (canonicalIssuerOrNull(admitted?.issuer) == targetCanonical && acceptedOwner?.isRetired == false) {
                    clearPendingRetireIssuerLocked(multi, targetCanonical)
                    return@synchronized true
                }
                try {
                    multi.wipe(targetCanonical)
                    clearPendingRetireIssuerLocked(multi, targetCanonical)
                    true
                } catch (_: TokenStoreException) {
                    markPendingRetireIssuerLocked(multi, targetCanonical)
                    false
                }
            }
        }
    }

    override fun signOutAll() {
        signOutAllStrict()
    }

    override fun signOutAllStrict(): Boolean {
        val multi = multiIssuerStore
        if (multi == null) {
            signOut()
            return !synchronized(lock) { leftover }
        }
        retiringGlobalOwner = null
        globalRetirementGeneration.incrementAndGet()
        val toCancel: SignInAttempt? = synchronized(lock) {
            signOutTarget = generation
            runningAttempt?.takeIf { !attemptStored }?.also { runningCancelled = true }
        }
        toCancel?.let { runCatching { backend.cancelAuthorization(it) } }
        val waited = try { refreshing.tryLock(signOutWaitMillis, TimeUnit.MILLISECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
        val revokings = ArrayList<Revoking>()
        var wipeAllOk = false
        try {
            synchronized(lock) {
                val activeCanonical = canonicalIssuerOrNull(admitted?.issuer)
                // Always revoke and retire whatever owner is currently active during global sign-out.
                grant?.let { g -> admitted?.let { revokings += Revoking(g, it) } }
                val storedIssuers = try { multi.storedIssuers() } catch (_: TokenStoreException) { emptySet() }
                for (stored in storedIssuers) {
                    if (stored == activeCanonical) continue
                    val data = try { multi.load(stored) } catch (_: TokenStoreException) { null } ?: continue
                    val env = decodeEnvelope(data) ?: continue
                    val envAdmitted = try { configuration.admit(env.first) } catch (_: SignInException) { null } ?: continue
                    revokings += Revoking(StoredGrant(env.first, env.second), envAdmitted)
                }
                wipeAllOk = try { multi.wipeAll(); true } catch (_: TokenStoreException) { false }
                wipeLocal(SessionEndCause.EXPLICIT_SIGN_OUT, storedCopyWiped = wipeAllOk)
                if (wipeAllOk) {
                    leftover = false
                    pendingRetireIssuers.clear()
                    inProcessPendingRetireIssuers.clear()
                    pendingPointerReconcile = null
                } else {
                    leftover = true
                    activeCanonical?.let { markPendingRetireIssuerLocked(multi, it) }
                    for (stored in storedIssuers) markPendingRetireIssuerLocked(multi, stored)
                }
            }
        } finally { if (waited) refreshing.unlock() }
        for (revoking in revokings) revoking.send()
        return wipeAllOk
    }

    override fun resume(): Session? {
        val owner = restoreAccepted() ?: return null
        return try {
            accessTokenFor(owner, true)
            if (owner.isRetired) null else owner.session
        } catch (error: AccessTokenException) {
            if (error.failure == AccessTokenFailure.SIGNED_OUT || owner.isRetired) null else owner.session
        }
    }

    override fun accessToken(forceRefresh: Boolean): AccessToken {
        val owner = captureAcceptedOwner() ?: throw AccessTokenException(AccessTokenFailure.SIGNED_OUT)
        return accessTokenFor(owner, forceRefresh)
    }

    internal fun accessTokenFor(owner: AcceptedOwner, forceRefresh: Boolean): AccessToken =
        refreshing.withLock { refreshLocked(owner, forceRefresh).accessToken }

    /** [owner]'s forced refresh, with the ID token it brought: see [OwnerRefresh]. */
    internal fun refreshWithIdTokenFor(owner: AcceptedOwner): OwnerRefresh =
        refreshing.withLock { refreshLocked(owner, true) }

    /**
     * Callers hold refreshing. R is the owner/grant capture under lock, after refresh serialization.
     * The ID token a refresh brought is passed on only once the grant recording it is persisted; when
     * nothing was persisted, or the save failed, it is dropped here and never handed out.
     */
    /** The ending grant stays in memory for revocation, but a crash must never restore it as signed in. */
    internal fun forgetLocalGrantForSignOut(owner: AcceptedOwner) = synchronized(lock) {
        if (owns(owner)) {
            val multi = multiIssuerStore
            if (multi != null) multi.wipe(owner.session.issuer) else checkNotNull(store).wipe()
            signOutDetachedOwner = owner
        }
    }

    private fun refreshLocked(owner: AcceptedOwner, forceRefresh: Boolean): OwnerRefresh {
        admissions.before()
        val startedGlobalRetirement = globalRetirementGeneration.get()
        val (current, started) = synchronized(lock) {
            if (!owns(owner) || globalRetirementGeneration.get() != startedGlobalRetirement) {
                throw AccessTokenException(AccessTokenFailure.SIGNED_OUT)
            }
            checkNotNull(grant) to generation
        }
        admissions.after()
        val fresh = try { backend.freshAccessToken(current, forceRefresh) } catch (error: BackendException) {
            when (error.failure) {
                BackendFailure.UNAVAILABLE, BackendFailure.CANCELLED -> throw AccessTokenException(AccessTokenFailure.UNAVAILABLE)
                BackendFailure.REFUSED, BackendFailure.PROTOCOL_VIOLATION -> {
                    synchronized(lock) { if (owns(owner)) wipeLocal(SessionEndCause.REFRESH_REFUSED) }
                    throw AccessTokenException(AccessTokenFailure.SIGNED_OUT)
                }
            }
        }
        // Resolve subject BEFORE acquiring commit lock / persisting rotated grant so a slow or
        // racing authenticatedSubject() call can NEVER slip past global retirement fencing.
        val refreshedSub = if (fresh.grant != current) {
            runCatching { backend.authenticatedSubject(fresh.grant) }.getOrNull()
        } else null
        synchronized(lock) {
            if (!owns(owner) || owner.isRetired || generation != started || globalRetirementGeneration.get() != startedGlobalRetirement) {
                fresh.takeIdToken()
                throw AccessTokenException(AccessTokenFailure.SIGNED_OUT)
            }
            if (fresh.grant == current) {
                fresh.takeIdToken()
                return OwnerRefresh(AccessToken(fresh.accessToken, started), null, owner)
            }
            fun rollbackRacedRefreshWriteLocked() {
                val multi = multiIssuerStore
                val currentCanon = canonicalIssuerOrNull(fresh.grant.issuer)
                if (multi != null) {
                    try {
                        multi.wipe(fresh.grant.issuer)
                        if (currentCanon != null) clearPendingRetireIssuerLocked(multi, currentCanon)
                    } catch (_: TokenStoreException) {
                        if (currentCanon != null) markPendingRetireIssuerLocked(multi, currentCanon)
                    }
                } else {
                    try { checkNotNull(store).wipe() } catch (_: TokenStoreException) { leftover = true }
                }
            }
            try { if (signOutDetachedOwner !== owner) persist(fresh.grant) } catch (_: TokenStoreException) {
                fresh.takeIdToken()
                wipeLocal(SessionEndCause.OTHER)
                throw AccessTokenException(AccessTokenFailure.SIGNED_OUT)
            }
            if (owner.isRetired || globalRetirementGeneration.get() != startedGlobalRetirement) {
                fresh.takeIdToken()
                rollbackRacedRefreshWriteLocked()
                throw AccessTokenException(AccessTokenFailure.SIGNED_OUT)
            }
            grant = fresh.grant
            if (refreshedSub != null) owner.cachedSubject = refreshedSub
            // Post-publish Dekker re-check: if global sign-out raced across state update, roll back!
            if (owner.isRetired || globalRetirementGeneration.get() != startedGlobalRetirement) {
                fresh.takeIdToken()
                owner.retire()
                if (acceptedOwner === owner) acceptedOwner = null
                grant = null
                admitted = null
                rollbackRacedRefreshWriteLocked()
                throw AccessTokenException(AccessTokenFailure.SIGNED_OUT)
            }
            return OwnerRefresh(AccessToken(fresh.accessToken, started), fresh, owner)
        }
    }

    /**
     * Delivers [fresh]'s ID token only while [owner] still holds the session. The token is consumed
     * either way, so one taken after a sign-out or a replacement is destroyed, never handed out later.
     */
    internal fun takeIdTokenFor(owner: AcceptedOwner, fresh: FreshToken): String? = synchronized(lock) {
        val idToken = fresh.takeIdToken()
        if (owns(owner)) idToken else null
    }

    /** Callers hold lock. Receipt identity also rejects another service with the same counter. */
    private fun owns(owner: AcceptedOwner): Boolean =
        acceptedOwner === owner && owner.service === this && !owner.isRetired && grant != null && generation == owner.generation

    /** S: the single attempt is admitted here. Network/observers never run while holding lock. */
    internal fun admitSend(owner: AcceptedOwner, token: AccessToken): Boolean = synchronized(lock) {
        owns(owner) && token.session == owner.generation
    }

    internal fun authenticatedSubjectFor(owner: AcceptedOwner): String? {
        val current = synchronized(lock) {
            if (!owns(owner)) return null
            checkNotNull(grant)
        }
        return backend.authenticatedSubject(current)
    }

    /** Finish a cold sign-out while its readable grant is still available for revocation. */
    internal fun finishRecoveredSignOutFor(owner: AcceptedOwner): Boolean = refreshing.withLock {
        val revoking = synchronized(lock) {
            if (!owns(owner)) return false
            if (recoveryRevokedOwner === owner) null else Revoking(checkNotNull(grant), checkNotNull(admitted))
        }
        revoking?.send()
        synchronized(lock) {
            if (!owns(owner)) return false
            recoveryRevokedOwner = owner
            val multi = multiIssuerStore
            if (multi != null) multi.wipe(owner.session.issuer) else checkNotNull(store).wipe()
            wipeLocal(SessionEndCause.EXPLICIT_SIGN_OUT, storedCopyWiped = true)
        }
        true
    }

    internal fun signOutFor(owner: AcceptedOwner) {
        val target = synchronized(lock) {
            if (!owns(owner)) return
            generation.also { signOutTarget = it }
        }
        end(target, revoke = true)
    }

    internal fun endSessionFor(owner: AcceptedOwner, token: AccessToken) {
        synchronized(lock) { if (!owns(owner) || token.session != owner.generation) return }
        end(token.session, revoke = false)
    }

    override fun forgetStoredGrantForSignOut() = synchronized(lock) {
        val multi = multiIssuerStore
        if (multi != null) multi.wipeAll() else checkNotNull(store).wipe()
        leftover = false
        pendingRetireIssuers.clear()
        inProcessPendingRetireIssuers.clear()
        pendingPointerReconcile = null
    }

    override fun signOut() {
        if (multiIssuerStore != null) {
            signOutAll()
            return
        }
        end(synchronized(lock) { generation.also { signOutTarget = it } }, revoke = true)
    }

    /** Core's second 401: wiped, never revoked (see the revocation policy above). */
    override fun endSession(token: AccessToken) {
        end(token.session, revoke = false)
    }

    /**
     * Ends the session of [target] generation. A sign-out ([revoke]) first waits up to
     * [signOutWaitMillis] for a refresh in flight, so the grant it revokes is the one that refresh
     * rotated to; past that it wipes anyway, and the refresh's own generation check drops whatever it
     * brings back. Without [revoke] nothing waits and nothing reaches the provider.
     */
    private fun end(target: Long, revoke: Boolean) {
        val wait = if (revoke) signOutWaitMillis else 0L
        val waited = try { refreshing.tryLock(wait, TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
        val revoking = try {
            synchronized(lock) {
                // Fenced: a session that already ended, or a newer sign-in, is not this call's to end; a
                // sign-in that overtook this sign-out has revoked its grant already.
                if (generation != target) return@synchronized null
                val previous = if (revoke) grant?.let { g -> admitted?.let { Revoking(g, it) } } else null
                wipeLocal(if (revoke) SessionEndCause.EXPLICIT_SIGN_OUT else SessionEndCause.ENDED_BY_SERVER)
                previous
            }
        } finally { if (waited) refreshing.unlock() }
        // Wiped first: the session is gone locally even if the provider never answers.
        revoking?.send()
    }

    private fun persist(grant: StoredGrant) {
        val bytes = encodeEnvelope(grant)
        val multi = multiIssuerStore
        if (multi != null) multi.save(grant.issuer, bytes) else checkNotNull(store).save(bytes)
    }

    private fun persistAndActivate(grant: StoredGrant) {
        val bytes = encodeEnvelope(grant)
        val multi = checkNotNull(multiIssuerStore)
        multi.saveAndActivate(grant.issuer, bytes)
    }

    private fun encodeEnvelope(grant: StoredGrant): ByteArray {
        val envelope = JsonObject().apply {
            addProperty("version", 1)
            addProperty("issuer", grant.issuer)
            addProperty("state", grant.state)
        }
        return envelope.toString().toByteArray(Charsets.UTF_8)
    }

    private fun decodeEnvelope(data: ByteArray): Pair<String, String>? = try {
        val root = StrictJson.parse(data).objectValue()
        if (root.keys != setOf("version", "issuer", "state") || root.getValue("version").integerValue() != 1L) null
        else root.getValue("issuer").stringValue() to root.getValue("state").stringValue()
    } catch (_: DiscoveryDecodingException) { null }

    /**
     * Callers hold [lock]. A failed [TokenStore.wipe] ends memory and sets [leftover]: restore retries
     * cleanup and returns null for that call. The sealed store attempts key destruction before file
     * deletion; retained ciphertext is unreadable only if key destruction succeeded. If both fail,
     * this instance refuses restoration, but a new instance may still read the retained grant.
     *
     * The session-ended listeners hear of it, with [cause] and the generation being ended, when a session
     * is held in memory, or when the caller ends a stored copy ([endingStoredCopy]) that is not the
     * leftover of a wipe that failed in this process. A wipe with nothing held ends no session, whatever
     * its [cause].
     */
    private fun wipeLocal(cause: SessionEndCause, endingStoredCopy: Boolean = false, storedCopyWiped: Boolean = false) {
        val ending = grant != null || (endingStoredCopy && !leftover)
        // The generation the ended session's tokens carry; bumped next, so no later session shares it.
        val owner = acceptedOwner
        val endingIssuer = admitted?.issuer ?: grant?.issuer
        val endingCanonical = canonicalIssuerOrNull(endingIssuer)
        val event = SessionEnded(generation, cause, owner)
        owner?.retire()
        acceptedOwner = null
        signOutDetachedOwner = null
        recoveryRevokedOwner = null
        generation++
        grant = null
        admitted = null
        val multi = multiIssuerStore
        if (multi != null) {
            if (!storedCopyWiped && endingCanonical != null) {
                try {
                    multi.wipe(endingCanonical)
                    clearPendingRetireIssuerLocked(multi, endingCanonical)
                } catch (_: TokenStoreException) {
                    markPendingRetireIssuerLocked(multi, endingCanonical)
                }
            } else if (storedCopyWiped && endingCanonical != null) {
                clearPendingRetireIssuerLocked(multi, endingCanonical)
            }
        } else {
            leftover = !storedCopyWiped && try {
                checkNotNull(store).wipe()
                false
            } catch (_: TokenStoreException) { true }
        }
        if (ending) for (listener in ended) { try { listener(event) } catch (_: RuntimeException) { } }
    }

    companion object {
        const val SIGN_OUT_WAIT_MILLIS = 5000L
        /** Longer than the revocation request's own 10-second call timeout. */
        const val REVOCATION_WAIT_MILLIS = 15000L
    }
}
