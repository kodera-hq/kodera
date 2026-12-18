package io.kodera.android.client

import io.kodera.android.domain.AdmittedIssuer
import io.kodera.android.domain.DomainFailure
import io.kodera.android.domain.IssuerAdmission
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.domain.NativeAuthCallback

/**
 * The protected sign-in configuration: the platform's public client, the issuer origins this build
 * admits, and whether a loopback development origin may be one of them.
 */
class SignInConfiguration(clientId: String, admittedIssuerOrigins: Set<String>, val loopback: LoopbackPolicy,
    /**
     * From the `kodera.offlineAccess` build setting, off unless set. On, the refresh token is an
     * offline token (idle 14 days, max 90, rotated with reuse detection), so a member stays signed in
     * across days without a browser round trip. Off, as the organisation realms are configured for
     * now (I-2), the session lasts as long as the realm's SSO session. Either way a refused refresh
     * returns to sign-in, and the token lives only in the sealed store.
     */
    val offlineAccess: Boolean = false) {
    val clientId: String
    val admittedIssuerOrigins: Set<String>

    /** What the authorization request asks for. */
    val scopes: List<String> get() = if (offlineAccess) BASE_SCOPES + OFFLINE_ACCESS_SCOPE else BASE_SCOPES

    init {
        if (clientId.length !in 1..128 || clientId.any { it.code !in 33..126 } || admittedIssuerOrigins.isEmpty()) {
            throw SignInException(SignInFailure.NOT_CONFIGURED)
        }
        for (origin in admittedIssuerOrigins) {
            try { IssuerAdmission.validateOrigin(origin, loopback) }
            catch (_: DomainFailure) { throw SignInException(SignInFailure.NOT_CONFIGURED) }
        }
        this.clientId = clientId
        this.admittedIssuerOrigins = admittedIssuerOrigins.toSet()
    }

    fun admit(issuer: String): AdmittedIssuer =
        try { IssuerAdmission.admit(issuer, admittedIssuerOrigins, loopback) }
        catch (_: DomainFailure) { throw SignInException(SignInFailure.UNTRUSTED_ISSUER) }

    companion object {
        /**
         * RFC 8252 private-use scheme for the Core authorization code, protected by PKCE S256.
         * It must never carry a release conversation SSO bearer grant. The domain callback and
         * Gradle manifest placeholder fix the scheme; it is not derived from the application ID.
         */
        const val REDIRECT_URI = NativeAuthCallback.REDIRECT_URI

        /** Keycloak adds the client's default scopes (basic, acr, profile, email, web-origins) itself. */
        val BASE_SCOPES: List<String> = listOf("openid")

        /** The native client's one optional scope, requested only when the build enables it. */
        const val OFFLINE_ACCESS_SCOPE = "offline_access"

        /** The build setting's value: exactly `true` turns offline access on; anything else leaves it off. */
        fun offlineAccessSetting(value: String): Boolean = value.trim().toBooleanStrictOrNull() == true
    }
}

/** A signed-in session as the interface sees it. It carries no token. */
data class Session(val issuer: String, val realm: String)

/** Outcome of hot-switching the active in-memory owner to another stored issuer. */
sealed class IssuerSwitchOutcome {
    data class Switched(val owner: AcceptedOwner) : IssuerSwitchOutcome()
    object ReauthRequired : IssuerSwitchOutcome()
    object TransientStorageFailure : IssuerSwitchOutcome()
}

/**
 * An accepted grant lifetime, issued atomically by its concrete sign-in service. Equal public
 * sessions are not equal owners. No token is exposed; retirement is permanent, including failed wipes.
 */
class AcceptedOwner internal constructor(
    val session: Session,
    internal val service: KoderaSignInService,
    internal val generation: Long,
    initialSubject: String? = null,
) {
    @Volatile var isRetired: Boolean = false
        private set
    @Volatile internal var cachedSubject: String? = initialSubject
    internal fun retire() {
        isRetired = true
        cachedSubject = null
    }
    /** Lock-free cached OIDC `sub` identity for main-thread callers (never acquires service locks). */
    fun cachedAuthenticatedSubject(): String? = if (isRetired) null else cachedSubject
    /** Launch's forced refresh, scoped to this exact owner. Call off the main thread. */
    fun refresh() { service.accessTokenFor(this, true) }
    /**
     * A forced refresh scoped to this exact owner that also carries the ID token the provider issued
     * with it, once, after recording its use. A grant detached for sign-out stays in memory only. Blocks; call off
     * the main thread.
     * @throws AccessTokenException as [AccessTokenProvider.accessToken]; a grant that cannot be saved
     * ends the session with [AccessTokenFailure.SIGNED_OUT] and its ID token is never handed out.
     */
    fun refreshWithIdToken(): OwnerRefresh = service.refreshWithIdTokenFor(this)
    /** Wipes only this owner's stored grant; its in-memory credential can still finish device revocation. */
    fun forgetLocalGrantForSignOut() { service.forgetLocalGrantForSignOut(this) }
    /** Revokes a recovered grant before deleting its stored copy. Blocks. */
    fun finishRecoveredSignOut(): Boolean = service.finishRecoveredSignOutFor(this)
    /** Explicit sign-out of this owner only; a replacement is left untouched. Blocks. */
    fun signOut() { service.signOutFor(this) }
    /** Returns the authenticated OIDC `sub` identity bound to this exact owner, or null if retired/absent. */
    fun authenticatedSubject(): String? = service.authenticatedSubjectFor(this)
    override fun toString(): String = "AcceptedOwner(<redacted>)"
}

/**
 * One owner's forced refresh: its [accessToken], and the ID token the provider issued with it. The
 * grant recording that ID token is persisted unless it was detached for sign-out. [takeIdToken] returns it once, from any thread,
 * and only while [owner] is still the service's live owner; every later call returns null, as does a
 * refresh that brought none or whose owner has since signed out or been replaced. Secret.
 */
class OwnerRefresh internal constructor(
    val accessToken: AccessToken,
    private val fresh: FreshToken?,
    private val owner: AcceptedOwner,
) {
    /** The ID token, once, while [owner] still holds the session; a late take destroys it and returns null. */
    fun takeIdToken(): String? = fresh?.let { owner.service.takeIdTokenFor(owner, it) }
    override fun toString(): String = "OwnerRefresh(<redacted>)"
}

enum class SignInFailure {
    NOT_CONFIGURED,
    /** The issuer is not on an origin this build admits; nothing was opened. */
    UNTRUSTED_ISSUER,
    CANCELLED,
    IN_PROGRESS,
    /** The identity provider could not be reached, or no browser could present the page. */
    IDENTITY_UNAVAILABLE,
    /** The provider refused the request, or answered outside the protocol. */
    REFUSED,
    /** The session could not be written to this device; nothing is kept. */
    STORAGE,
}

class SignInException(val failure: SignInFailure) : Exception(failure.name)

/** Identity-only ticket shared by the controller, service and browser. */
class SignInAttempt

/**
 * What the app asks of sign-in. The AppAuth implementation sits behind [AuthorizationBackend], so the
 * interface and the tests never touch AppAuth. Every method blocks: call it off the main thread.
 */
interface SignInService : AccessTokenProvider {
    /** Atomically returns the owner accepted by this operation, never a later current owner. */
    fun signInAccepted(issuer: String): AcceptedOwner
    fun signInAccepted(issuer: String, prompt: AuthPrompt?): AcceptedOwner = signInAccepted(issuer)
    fun signInAccepted(issuer: String, prompt: AuthPrompt?, attempt: SignInAttempt): AcceptedOwner =
        signInAccepted(issuer, prompt)
    /**
     * Authorizes [issuer] only while the service's global retirement generation still equals
     * [expectedGlobalRetirementGeneration] (when non-null), preventing a late additional sign-in
     * from resurrecting a session across an intervening global sign-out / account deletion.
     */
    fun signInAccepted(
        issuer: String,
        prompt: AuthPrompt?,
        attempt: SignInAttempt,
        expectedGlobalRetirementGeneration: Long?,
    ): AcceptedOwner = signInAccepted(issuer, prompt, attempt)
    /** True only when this attempt has stored nothing and cannot store anything later. */
    fun cancelSignIn(attempt: SignInAttempt): Boolean = false
    /** No network. A repeated restore of the same held grant returns the same receipt. */
    fun restoreAccepted(): AcceptedOwner?
    /** Recovers a retiring owner without interpreting an unavailable store as a missing grant. */
    fun restoreAcceptedForSignOut(): AcceptedOwner? = restoreAccepted()
    /** Capture once when constructing a legacy requester; absent owners must fail closed. No store I/O. */
    fun captureAcceptedOwner(): AcceptedOwner?

    /**
     * A session still held when it starts (in memory, or a stored copy) is wiped first, before the
     * browser opens, and not revoked, unless a [signOut] is still waiting to end it: the sign-in then
     * sends that revocation itself. It also waits, bounded, for a revocation still in flight.
     * @throws SignInException
     */
    fun signIn(issuer: String): Session
    /** The session left on this device by a previous launch, if it is still admissible. No network. */
    fun restore(): Session?
    /**
     * Launch: [restore], then one silent forced refresh. A refused refresh has purged the state and
     * yields null (back to sign-in); an unreachable provider keeps the session.
     */
    fun resume(): Session?
    /**
     * Sign-out from the interface: waits briefly for a refresh in flight, so the token revoked is the
     * one the provider last rotated to, then wipes and revokes. The only call that revokes: Keycloak's
     * revocation ends this client's sessions for the member on every device. Fenced: if the session it
     * was called for has already ended or been replaced by the time it runs, it does nothing (a sign-in
     * that replaced it while it waited has revoked it already).
     */
    fun signOut()
    /** Strict disk cleanup for interrupted sign-out recovery; failures must retain the refusal marker. */
    fun forgetStoredGrantForSignOut() { signOut() }
    /** True when backed by a per-issuer [OidcSessionStore] (`F7`). */
    val supportsMultiIssuer: Boolean get() = false
    /** Underlying per-issuer store when multi-issuer storage is enabled. */
    val oidcStore: OidcSessionStore? get() = null
    /**
     * Hot-switches the active in-memory owner to [issuer]'s stored OIDC grant without wiping any
     * other stored issuer. Returns null if no usable grant exists for [issuer] (re-auth needed).
     */
    fun switchIssuerAccepted(issuer: String): AcceptedOwner? = null
    /**
     * Hot-switches only if [shouldCommit] still holds under the service lock immediately BEFORE
     * mutating the active issuer pointer or retiring the outgoing owner.
     */
    fun switchIssuerAccepted(issuer: String, shouldCommit: () -> Boolean): AcceptedOwner? =
        if (shouldCommit()) switchIssuerAccepted(issuer) else null
    /**
     * Hot-switches only if [shouldCommit] still holds under the service lock, distinguishing a
     * transient storage outage ([IssuerSwitchOutcome.TransientStorageFailure] — zero mutations,
     * caller must NOT mark the issuer `needsReauth`) from an absent/corrupt/unusable grant
     * ([IssuerSwitchOutcome.ReauthRequired]).
     */
    fun switchIssuerResult(issuer: String, shouldCommit: () -> Boolean = { true }): IssuerSwitchOutcome =
        switchIssuerAccepted(issuer, shouldCommit)?.let(IssuerSwitchOutcome::Switched)
            ?: IssuerSwitchOutcome.ReauthRequired
    /**
     * Lock-free global sign-out fence counter readable from the main thread before dispatching
     * additional sign-in onto a worker.
     */
    fun currentGlobalRetirementGeneration(): Long = 0L
    /**
     * Lock-free bump of the global sign-out fence (safe on the main thread) so any in-flight or
     * queued authorization, switch, or refresh cannot persist or install a session after global
     * sign-out starts. When [retiringOwner] is provided (the live owner finishing its own push and
     * logout revocations), that owner remains usable for its cleanup worker while any concurrently
     * published racing owner is retired immediately.
     */
    fun beginGlobalSignOut(retiringOwner: AcceptedOwner? = null) {}
    /** Cancels any unstored in-flight browser authorization attempt. Call off the main thread. */
    fun cancelRunningAuthorization() {}
    /** Resolves the authenticated OIDC `sub` bound to [issuer]'s stored grant, or null if absent. */
    fun storedSubjectForIssuer(issuer: String): String? = null
    /** True if a stored grant currently exists for [issuer]. */
    fun hasStoredGrant(issuer: String): Boolean = false
    /** Retires and wipes only [issuer]'s OIDC grant without touching sibling stored issuers. */
    fun signOutIssuer(issuer: String): Boolean = false
    /**
     * Retries wiping [issuer] ONLY when it is still queued in `pendingRetireIssuers` from an
     * earlier failed sign-out. Never touches a freshly reauthenticated live owner or grant.
     */
    fun retryPendingRetireIssuer(issuer: String): Boolean = true
    /** Wipes every stored issuer grant, key, and local space directory, revoking stored grants. */
    fun signOutAll() { signOut() }
    /**
     * Strict full sign-out returning `true` ONLY when every stored grant, key, legacy copy, and
     * local space directory was durably wiped. Never swallows storage/unlink failures.
     */
    fun signOutAllStrict(): Boolean = try { signOutAll(); true } catch (_: TokenStoreException) { false }
    /** Canonical issuers currently holding stored grants on this device. */
    fun storedIssuers(): Set<String> = emptySet()
    /** Whether a session is held in memory right now. Never blocks, never touches the store. */
    val isSignedIn: Boolean
    /**
     * [listener] is told once for each session the service ends, with which session and why, and never
     * for a call that ended nothing: features purge everything derived from that session. It runs at the
     * wipe, under the service's lock, so it must not block and must not call the service. The paths it
     * covers, and the wipes it does not report, are listed on
     * [KoderaSignInService.addSessionEndedListener].
     */
    fun addSessionEndedListener(listener: (SessionEnded) -> Unit)
}

/** Why the sign-in service ended a session. The names match iOS's `SessionEndCause`. */
enum class SessionEndCause {
    /**
     * The member's sign-out ([SignInService.signOut]), or the sign-in that took over one still waiting for
     * a refresh. The only cause that revoked the grant at the provider.
     */
    EXPLICIT_SIGN_OUT,
    /** The provider refused a refresh. */
    REFRESH_REFUSED,
    /** Core refused a freshly refreshed token: its second 401 ([AccessTokenProvider.endSession]). */
    ENDED_BY_SERVER,
    /** A sign-in replaced a session held in memory or a stored copy, before its browser opened. */
    REPLACED,
    /** [SignInService.restore] found a stored copy it cannot use: unreadable, or for an issuer no longer admitted. */
    UNUSABLE_STORED_COPY,
    /** Any other end: a rotated grant the store could not keep. */
    OTHER,
}

/**
 * One ended session, as the session-ended listeners hear of it. [session] is the ended session's
 * identity: the `session` its access tokens carried ([AccessToken.session]), the generation the service
 * fences on. Each ended session in one process has its own.
 */
data class SessionEnded(val session: Long, val cause: SessionEndCause,
    /** Captured before retirement; null only for a stored copy that was never accepted in memory. */
    val owner: AcceptedOwner? = null)
