import Foundation
import KoderaClient
import KoderaDomain

/// Lock-free retirement generation barrier shared across actor boundaries so global sign-out /
/// account deletion can fence racing sign-ins, refreshes, and issuer switches without blocking
/// the main thread on actor turns or storage I/O.
private final class GlobalRetirementGate: @unchecked Sendable {
    private let lock = NSLock()
    private var _generation: UInt64 = 0
    private var _retiringOwner: UInt64?

    var generation: UInt64 {
        lock.withLock { _generation }
    }

    var retiringOwner: UInt64? {
        lock.withLock { _retiringOwner }
    }

    @discardableResult
    func beginGlobalSignOut(retiringOwner: UInt64?, preserveExistingOwner: Bool = false) -> UInt64 {
        lock.withLock {
            if let retiringOwner {
                _retiringOwner = retiringOwner
            } else if !preserveExistingOwner {
                _retiringOwner = nil
            }
            _generation &+= 1
            return _generation
        }
    }

    func clearRetiringOwner() {
        lock.withLock { _retiringOwner = nil }
    }
}

/// Lock-protected mirror of the active owner generation so callers can synchronously capture
/// `retiringOwner` or bind a `CoreRequester` without awaiting an actor hop.
private final class OwnerGenerationMirror: @unchecked Sendable {
    private let lock = NSLock()
    private var _value: UInt64 = 0

    var value: UInt64 {
        lock.withLock { _value }
    }

    func set(_ newValue: UInt64) {
        lock.withLock { _value = newValue }
    }
}

/// The one owner of the signed-in state: it admits the issuer, drives the backend, persists the grant
/// and wipes it when the provider refuses it.
///
/// Only an explicit sign-out revokes (`signOut()`, `signOutIssuer(_:)`, `signOutAllStrict()`, or the
/// sign-in that overtakes one still waiting). Keycloak's revocation endpoint answers a refresh or
/// offline token by detaching this client from every session the member has, on every device; when
/// the revoked token is itself an offline token, it also deletes the member's offline tokens for this
/// client. Every other path that ends a session (a replaced grant, a copy a failed wipe left, a grant
/// for another issuer, an unwritable Keychain, a refused refresh, Core's second 401) drops its tokens
/// on this device only and never calls the revocation endpoint.
public actor KoderaSignInService: SignInService {
    private struct Waiter {
        let id: UInt64
        let continuation: CheckedContinuation<Bool, Never>
    }

    private let configuration: SignInConfiguration
    private let store: (any TokenStore)?
    private let issuerStore: (any MultiIssuerTokenStore)?
    private let backend: any AuthorizationBackend
    /// How long `signOut()` waits for a refresh in flight before it wipes anyway.
    private let signOutWait: Duration
    /// How long a sign-in waits for a sign-out's revocation still in flight before the browser opens anyway.
    private let revocationWait: Duration
    /// How long a sign-in waits for a sign-out's revocation still in flight. Longer than the revocation
    /// request's whole-exchange limit, so the browser never opens while that request is still live.
    public static let revocationWaitLimit: Duration = .seconds(15)
    private struct RetiringGrant {
        var grant: StoredGrant
        let admitted: AdmittedIssuer
    }

    private let retirementGate = GlobalRetirementGate()
    private let generationMirror = OwnerGenerationMirror()
    private var retiringGrants: [UInt64: RetiringGrant] = [:]
    private var grant: StoredGrant?
    private var admitted: AdmittedIssuer?
    private var cachedSubject: String?
    /// Bumped on every sign-in, issuer switch, and sign-out, so a refresh that finishes afterwards cannot resurrect state.
    private var generation: UInt64 = 0 {
        didSet { generationMirror.set(generation) }
    }
    private var signingIn = false
    /// A wipe failed in this process: the stored copy belongs to an ended session and is never restored.
    private var unwiped = false
    /// Independent set of canonical issuers whose local wipe failed in multi-issuer mode. Each stays
    /// strictly ineligible for restore and switch until its wipe succeeds — never cleared by a sibling activating.
    private var pendingRetireIssuers: Set<String> = []
    /// Pending active-pointer rollback `(previousActiveIssuer, previousActiveOrgId)` recorded when
    /// `setActiveIssuer(target)` fails and immediate rollback also fails transiently. Kept strictly
    /// separate from `pendingRetireIssuers` so healthy target grants are never wiped on recovery.
    private var pendingPointerReconcile: (issuer: String?, organisationId: String?)?
    // Refreshes run one at a time: Keycloak rotates refresh tokens, so two concurrent refreshes from the
    // same grant would see the second refused and sign the member out.
    private var refreshing = false
    private var waiters: [Waiter] = []
    private var nextWaiter: UInt64 = 0
    private struct PendingSignOut {
        var waiters = 0
        var wipeFailed = false
    }

    /// Keep a generation's wipe result until every sign-out waiting on it can report it.
    private var pendingSignOuts: [UInt64: PendingSignOut] = [:]
    /// The last revocation sent. A sign-in waits for it before the browser opens: Keycloak detaches this
    /// client from every session the member has, so a revocation landing after the new sign-in would end it.
    private var revocation: Task<Void, Never>?
    /// Told once for each session this service ends; see `addSessionEndedListener(_:)`.
    private var sessionEndedListeners: [@Sendable (SessionEnded) -> Void] = []

    /// A sign-in attempt as this service tracks it, for `cancelSignIn(_:)`.
    private struct AttemptState {
        let attempt: SignInAttempt
        /// A cancel accepted for it: it stores nothing and its browser never opens.
        var cancelled = false
        /// Its grant is in the store. Recorded in the same actor turn as the write.
        var stored = false
    }
    /// The attempt this service is running, from the moment it holds the sign-in slot.
    private var running: AttemptState?
    /// The last attempt that ended, and whether it stored its grant (one slot).
    private var lastEnded: AttemptState?
    /// An attempt cancelled before it reached this service (one slot): refused when it starts.
    private var preCancelled: SignInAttempt?
    /// Opened by a cancel, so a cancelled attempt stops waiting for a revocation at once.
    private var revocationWaitLatch: Latch?

    public nonisolated var supportsMultiIssuer: Bool { issuerStore != nil }
    public nonisolated var multiIssuerStore: (any MultiIssuerTokenStore)? { issuerStore }

    public init(configuration: SignInConfiguration, store: any TokenStore, backend: any AuthorizationBackend,
                signOutWait: Duration = .seconds(5), revocationWait: Duration = KoderaSignInService.revocationWaitLimit) {
        self.configuration = configuration
        self.store = store
        self.issuerStore = nil
        self.backend = backend
        self.signOutWait = signOutWait
        self.revocationWait = revocationWait
    }

    public init(configuration: SignInConfiguration, issuerStore: any MultiIssuerTokenStore, backend: any AuthorizationBackend,
                signOutWait: Duration = .seconds(5), revocationWait: Duration = KoderaSignInService.revocationWaitLimit) {
        self.configuration = configuration
        self.store = nil
        self.issuerStore = issuerStore
        self.backend = backend
        self.signOutWait = signOutWait
        self.revocationWait = revocationWait
    }

    public nonisolated func currentGlobalRetirementGeneration() -> UInt64 {
        retirementGate.generation
    }

    /// Lock-free global retirement barrier: bumps `globalRetirementGeneration` immediately without
    /// waiting behind an actor turn or storage I/O. Passing `retiringOwner` exempts that generation
    /// so its outgoing sign-out worker can finish revocations cleanly.
    public nonisolated func beginGlobalSignOut(retiringOwner: UInt64?) {
        _ = retirementGate.beginGlobalSignOut(retiringOwner: retiringOwner)
    }

    public nonisolated func currentOwnerGenerationSnapshot() -> UInt64? {
        generationMirror.value
    }

    public func currentGeneration() -> UInt64 { generation }

    public func seedPendingRetireIssuers(_ issuers: Set<String>) async {
        guard let multi = issuerStore else { return }
        hydratePendingRetireIssuers(from: multi)
        var changed = false
        for raw in issuers {
            if let canonical = canonicalIssuerOrNull(raw),
               !(canonicalIssuerOrNull(admitted?.issuer) == canonical && grant != nil) {
                if pendingRetireIssuers.insert(canonical).inserted {
                    changed = true
                }
            }
        }
        if changed {
            persistPendingRetireIssuersBestEffort(in: multi)
        }
    }

    public func pendingRetireIssuersSnapshot() async -> Set<String> {
        if let multi = issuerStore {
            hydratePendingRetireIssuers(from: multi)
        }
        return pendingRetireIssuers
    }

    /// `listener` is told once for each session this service ends, with the session's identity
    /// (`SessionEnded.session`, the `session` its access tokens carried) and the cause:
    /// - `.explicitSignOut`: `signOut()`, or a sign-in that took over a sign-out still waiting for a refresh;
    /// - `.refreshRefused`: the provider refused a refresh;
    /// - `.endedByServer`: Core's second 401 (`endSessionLocally(servedBy:)`);
    /// - `.replaced`: a sign-in replaced a held session (in memory, or a readable stored copy);
    /// - `.unusableStoredCopy`: `restore()` found a stored copy it cannot use;
    /// - `.other`: a rotated grant the Keychain could not keep.
    public func addSessionEndedListener(_ listener: @escaping @Sendable (SessionEnded) -> Void) {
        sessionEndedListeners.append(listener)
    }

    public func authenticatedSubject() async -> String? {
        if let cachedSubject { return cachedSubject }
        guard let grant else { return nil }
        let startedGen = generation
        let resolved = await resolveSubjectOffActor(grant)
        if generation == startedGen, self.grant == grant {
            cachedSubject = resolved
        }
        return resolved
    }

    public func signIn(issuer: String) async throws(SignInFailure) -> Session {
        try await signIn(issuer: issuer, prompt: nil)
    }

    public func signIn(issuer: String, prompt: AuthPrompt?) async throws(SignInFailure) -> Session {
        try await signIn(issuer: issuer, prompt: prompt, attempt: SignInAttempt())
    }

    public func signIn(issuer: String, prompt: AuthPrompt?, attempt: SignInAttempt) async throws(SignInFailure)
        -> Session {
        try await signIn(
            issuer: issuer,
            prompt: prompt,
            attempt: attempt,
            expectedGlobalRetirementGeneration: nil
        )
    }

    /// A cancel that came first refuses the attempt here, before anything else: before the issuer and
    /// `inProgress` checks, before a held session is wiped, before a revocation is awaited and before the
    /// backend is called. It writes nothing.
    public func signIn(
        issuer: String,
        prompt: AuthPrompt?,
        attempt: SignInAttempt,
        expectedGlobalRetirementGeneration: UInt64?
    ) async throws(SignInFailure) -> Session {
        let startedGlobalRetirement = expectedGlobalRetirementGeneration ?? retirementGate.generation
        if preCancelled === attempt {
            preCancelled = nil
            lastEnded = AttemptState(attempt: attempt, cancelled: true)
            throw .cancelled
        }
        guard retirementGate.generation == startedGlobalRetirement else {
            lastEnded = AttemptState(attempt: attempt, cancelled: true)
            throw .cancelled
        }
        let admitted: AdmittedIssuer
        do { admitted = try configuration.admit(issuer) } catch {
            lastEnded = AttemptState(attempt: attempt)
            throw error
        }
        guard !signingIn else {
            lastEnded = AttemptState(attempt: attempt)
            throw .inProgress
        }
        signingIn = true
        running = AttemptState(attempt: attempt)
        defer {
            signingIn = false
            lastEnded = running
            running = nil
        }

        if let multi = issuerStore {
            if unwiped {
                do {
                    try multi.wipeAll()
                    unwiped = false
                    pendingRetireIssuers.removeAll()
                    pendingPointerReconcile = nil
                } catch {
                    throw .sessionNotWiped
                }
            }
            hydratePendingRetireIssuers(from: multi)
            let admittedCanonical = canonicalIssuerOrNull(admitted.issuer)
            for owner in retiringGrants.keys.sorted() {
                if let retiring = retiringGrants[owner],
                   canonicalIssuerOrNull(retiring.admitted.issuer) == admittedCanonical {
                    await revokeDetached(owner)
                }
            }
            if let (held, heldIssuer) = overtakeSameIssuerSignOutIfNeeded(admitted.issuer) {
                revoke(held, heldIssuer)
            }
            retryPendingRetireIssuers(multi)
            guard retirementGate.generation == startedGlobalRetirement else { throw .cancelled }
            if let admittedCanonical, pendingRetireIssuers.contains(admittedCanonical) {
                throw .storage
            }
        } else {
            for owner in retiringGrants.keys.sorted() { await revokeDetached(owner) }
            if let (held, heldIssuer) = dropHeld() { revoke(held, heldIssuer) }
        }

        if let revocation {
            awaitingRevocation += 1
            let latch = Latch()
            revocationWaitLatch = latch
            await Self.awaitRevocation(revocation, within: revocationWait, latch: latch)
            revocationWaitLatch = nil
            awaitingRevocation -= 1
        }
        do throws(SignInFailure) {
            return try await authorizeAndKeep(
                admitted,
                prompt: prompt,
                attempt: attempt,
                startedGlobalRetirement: startedGlobalRetirement
            )
        } catch {
            // Single-store path: a replaced copy that could not be deleted forces next launch to wipe.
            if issuerStore == nil, unwiped, !wipeLocal(.replaced) { throw .sessionNotWiped }
            throw error
        }
    }

    /// Stops `attempt`, atomically with the store write: see `SignInService.cancelSignIn(_:)`.
    public func cancelSignIn(_ attempt: SignInAttempt) async -> Bool {
        if let running, running.attempt === attempt {
            if running.stored { return false }
            self.running?.cancelled = true
            // Nothing the attempt does after this mark can store: the fence reads it before the write.
            revocationWaitLatch?.open()
            _ = await backend.cancelAuthorization(attempt)
            return true
        }
        if let lastEnded, lastEnded.attempt === attempt { return !lastEnded.stored }
        // Not here yet: refused when it starts, and the backend refuses it too.
        preCancelled = attempt
        _ = await backend.cancelAuthorization(attempt)
        return true
    }

    public func cancelRunningAuthorization() async {
        guard let running, !running.stored else { return }
        self.running?.cancelled = true
        revocationWaitLatch?.open()
        _ = await backend.cancelAuthorization(running.attempt)
    }

    private func authorizeAndKeep(
        _ admitted: AdmittedIssuer,
        prompt: AuthPrompt?,
        attempt: SignInAttempt,
        startedGlobalRetirement: UInt64
    ) async throws(SignInFailure) -> Session {
        // Sticky until the browser step: a cancel accepted while a held session was wiped or a revocation
        // was awaited stops the attempt before the backend is called.
        guard running?.cancelled != true, retirementGate.generation == startedGlobalRetirement else {
            throw .cancelled
        }
        let grant: StoredGrant
        do {
            grant = try await backend.authorize(issuer: admitted, configuration: configuration, prompt: prompt,
                                                attempt: attempt)
        } catch {
            switch error {
            case .cancelled: throw .cancelled
            case .unavailable: throw .identityUnavailable
            case .refused, .protocolViolation: throw .refused
            }
        }
        // A grant for another issuer is never kept, and never revoked: it is dropped with the refusal.
        guard grant.issuer == admitted.issuer else { throw .refused }
        // Resolve subject off-actor BEFORE acquiring refresh slot / committing persistence so a slow
        // subject lookup can never bypass global retirement fencing.
        let resolvedSubject = await resolveSubjectOffActor(grant)

        if let multi = issuerStore {
            // Serialize commit with any in-flight refresh on the previous issuer so a rotated refresh
            // token is persisted to the previous issuer before switching.
            _ = await acquire(within: nil, cancellable: false)
            defer { release() }
            guard running?.cancelled != true, retirementGate.generation == startedGlobalRetirement else {
                throw .cancelled
            }
            retryPendingRetireIssuers(multi)
            guard running?.cancelled != true, retirementGate.generation == startedGlobalRetirement else {
                throw .cancelled
            }
            let admittedCanonical = canonicalIssuerOrNull(admitted.issuer)
            if let admittedCanonical, pendingRetireIssuers.contains(admittedCanonical) {
                throw .storage
            }
            do throws(MultiIssuerStoreFailure) {
                try persistAndActivate(grant, in: multi)
            } catch {
                if error.isRollbackUnconfirmed, let admittedCanonical {
                    pendingRetireIssuers.insert(admittedCanonical)
                    persistPendingRetireIssuersBestEffort(in: multi)
                }
                // Do not disturb any already-held sibling issuer on storage error.
                throw .storage
            }
            // Post-write barrier: if global sign-out raced across blocking storage writes, immediately
            // roll back or fence the written grant BEFORE publishing the replacement owner!
            if running?.cancelled == true || retirementGate.generation != startedGlobalRetirement {
                rollbackRacedMultiWrite(issuer: admitted.issuer, canonical: admittedCanonical, in: multi)
                throw .cancelled
            }
            let replacedActiveSameIssuer = (self.grant != nil || self.admitted != nil)
                && canonicalIssuerOrNull(self.admitted?.issuer) == admittedCanonical
            let replacedSessionGen = generation
            generation &+= 1
            running?.stored = true
            self.grant = grant
            self.admitted = admitted
            self.cachedSubject = resolvedSubject
            self.pendingPointerReconcile = nil
            if let admittedCanonical, pendingRetireIssuers.remove(admittedCanonical) != nil {
                persistPendingRetireIssuersBestEffort(in: multi)
            }
            if replacedActiveSameIssuer {
                sessionEnded(SessionEnded(session: replacedSessionGen, cause: .replaced))
            }
            // Do NOT clear unrelated `pendingRetireIssuers` when activating a sibling!
            return Session(issuer: admitted.issuer, realm: admitted.realm)
        }

        // Single-store path: preserve original exact behavior + global retirement fencing.
        guard running?.cancelled != true, retirementGate.generation == startedGlobalRetirement else {
            throw .cancelled
        }
        generation &+= 1
        do { try persistSingle(grant) }
        catch {
            wipeLocal(.other)
            throw .storage
        }
        if running?.cancelled == true || retirementGate.generation != startedGlobalRetirement {
            wipeLocal(.explicitSignOut)
            throw .cancelled
        }
        running?.stored = true
        self.grant = grant
        self.admitted = admitted
        self.cachedSubject = resolvedSubject
        unwiped = false // the stored copy is now this session's
        return Session(issuer: admitted.issuer, realm: admitted.realm)
    }

    private func rollbackRacedMultiWrite(issuer: String, canonical: String?, in multi: any MultiIssuerTokenStore) {
        do {
            try multi.wipe(issuer: issuer)
            if let canonical, pendingRetireIssuers.remove(canonical) != nil {
                persistPendingRetireIssuersBestEffort(in: multi)
            }
        } catch {
            if let canonical {
                pendingRetireIssuers.insert(canonical)
                persistPendingRetireIssuersBestEffort(in: multi)
            }
        }
    }

    private func hydratePendingRetireIssuers(from multi: any MultiIssuerTokenStore) {
        let liveCanonical = (grant != nil) ? canonicalIssuerOrNull(admitted?.issuer) : nil
        for pending in multi.loadPendingRetireIssuers() where pending != liveCanonical {
            pendingRetireIssuers.insert(pending)
        }
    }

    private func persistPendingRetireIssuersBestEffort(in multi: any MultiIssuerTokenStore) {
        try? multi.setPendingRetireIssuers(pendingRetireIssuers)
    }

    /// Multi-issuer overtake: only finishes an in-flight sign-out waiting for a refresh on the SAME issuer.
    private func overtakeSameIssuerSignOutIfNeeded(_ targetIssuer: String) -> (StoredGrant, AdmittedIssuer)? {
        guard let targetCanonical = canonicalIssuerOrNull(targetIssuer),
              let currentAdmitted = admitted,
              canonicalIssuerOrNull(currentAdmitted.issuer) == targetCanonical,
              pendingSignOuts[generation] != nil,
              let heldGrant = grant else { return nil }
        wipeLocal(.explicitSignOut, endingStoredCopy: true)
        return (heldGrant, currentAdmitted)
    }

    /// A grant still held when a sign-in starts (in memory, or a readable stored copy a failed wipe left)
    /// is replaced by it, so it is wiped before the browser opens (single-store mode).
    private func dropHeld() -> (StoredGrant, AdmittedIssuer)? {
        guard let held = currentSingleGrant() else { return nil }
        let signedOut = pendingSignOuts[generation] != nil
        wipeLocal(signedOut ? .explicitSignOut : .replaced, endingStoredCopy: !unwiped)
        return signedOut ? held : nil
    }

    /// The grant in memory, else a readable stored copy for an issuer this build admits (single-store mode).
    private func currentSingleGrant() -> (StoredGrant, AdmittedIssuer)? {
        if let grant, let admitted { return (grant, admitted) }
        guard let store, let data = try? store.load(),
              let envelope = try? OidcEnvelopeCodec.decode(data),
              let admitted = try? configuration.admit(envelope.issuer) else { return nil }
        return (StoredGrant(issuer: envelope.issuer, archive: envelope.state), admitted)
    }

    private func canonicalIssuerOrNull(_ raw: String?) -> String? {
        guard let raw else { return nil }
        return try? OidcIssuerKey.canonicalize(raw, loopback: configuration.loopback)
    }

    private func retryPendingRetireIssuers(_ multi: any MultiIssuerTokenStore) {
        hydratePendingRetireIssuers(from: multi)
        guard !pendingRetireIssuers.isEmpty else { return }
        var changed = false
        for pendingIssuer in pendingRetireIssuers.sorted() {
            if canonicalIssuerOrNull(admitted?.issuer) == pendingIssuer, grant != nil {
                pendingRetireIssuers.remove(pendingIssuer)
                changed = true
                continue
            }
            do {
                try multi.wipe(issuer: pendingIssuer)
                pendingRetireIssuers.remove(pendingIssuer)
                changed = true
            } catch {
                // Keep in pendingRetireIssuers until wipe succeeds.
            }
        }
        if changed {
            persistPendingRetireIssuersBestEffort(in: multi)
        }
    }

    @discardableResult
    private func retryPendingPointerReconcile(_ multi: any MultiIssuerTokenStore) -> Bool {
        guard let pending = pendingPointerReconcile else { return true }
        do {
            try multi.restoreActivePointer(activeIssuer: pending.issuer, activeOrganisationId: pending.organisationId)
            pendingPointerReconcile = nil
            return true
        } catch {
            return false
        }
    }

    public func restore() async -> Session? {
        if let multi = issuerStore {
            return await restoreMultiIssuer(multi)
        }
        if let admitted { return Session(issuer: admitted.issuer, realm: admitted.realm) }
        if unwiped {
            wipeLocal(.unusableStoredCopy)
            return nil
        }
        guard let store else { return nil }
        let data: Data?
        do { data = try store.load() } catch { return nil }
        guard let data else { return nil }
        guard let envelope = try? OidcEnvelopeCodec.decode(data),
              let admitted = try? configuration.admit(envelope.issuer) else {
            wipeLocal(.unusableStoredCopy, endingStoredCopy: true)
            return nil
        }
        let restoredGrant = StoredGrant(issuer: envelope.issuer, archive: envelope.state)
        let startedGeneration = generation
        let startedGlobalRetirement = retirementGate.generation
        let resolvedSubject = await resolveSubjectOffActor(restoredGrant)
        guard !unwiped, self.grant == nil, self.admitted == nil,
              generation == startedGeneration,
              retirementGate.generation == startedGlobalRetirement else {
            return self.admitted.map { Session(issuer: $0.issuer, realm: $0.realm) }
        }
        grant = restoredGrant
        self.admitted = admitted
        self.cachedSubject = resolvedSubject
        return Session(issuer: admitted.issuer, realm: admitted.realm)
    }

    private func restoreMultiIssuer(_ multi: any MultiIssuerTokenStore) async -> Session? {
        // Check already-admitted in-memory session BEFORE `unwiped` so an active session is never
        // wiped by a stale `restore()` call.
        if let admitted, grant != nil { return Session(issuer: admitted.issuer, realm: admitted.realm) }
        if unwiped {
            do {
                try multi.wipeAll()
                unwiped = false
                pendingRetireIssuers.removeAll()
                pendingPointerReconcile = nil
            } catch {
                // Still unwiped; remain closed.
            }
            return nil
        }
        hydratePendingRetireIssuers(from: multi)
        let hadPendingBeforeRetry = !pendingRetireIssuers.isEmpty
        retryPendingRetireIssuers(multi)
        _ = retryPendingPointerReconcile(multi)
        if let admitted, grant != nil { return Session(issuer: admitted.issuer, realm: admitted.realm) }

        do throws(MultiIssuerStoreFailure) {
            try multi.migrateLegacyIfNeeded()
        } catch {
            // NEVER wipe legacy or sibling grants on recoverable/transient migration failure!
            if error.isTransient { return nil }
            if multi.storedIssuers().isEmpty && !multi.hasAnyStoredGrant() {
                return nil
            }
        }

        if case .transientFailure = multi.loadKnownSpacesChecked(), multi.hasAnyStoredGrant() {
            return nil
        }

        let activeCandidate: String? = multi.activeIssuer().flatMap { active in
            guard let canonical = canonicalIssuerOrNull(active),
                  !pendingRetireIssuers.contains(canonical),
                  multi.hasStoredGrant(issuer: canonical) else { return nil }
            return canonical
        }

        if activeCandidate == nil && hadPendingBeforeRetry {
            return nil
        }

        let candidateIssuer: String?
        if let activeCandidate {
            candidateIssuer = activeCandidate
        } else {
            candidateIssuer = multi.storedIssuers().sorted().first { issuer in
                guard let canonical = canonicalIssuerOrNull(issuer) else { return false }
                return !pendingRetireIssuers.contains(canonical)
            }
        }
        guard let candidateIssuer else { return nil }

        let data: Data?
        do throws(MultiIssuerStoreFailure) {
            data = try multi.load(issuer: candidateIssuer)
        } catch {
            if error.isTransient { return nil }
            try? multi.wipe(issuer: candidateIssuer)
            return nil
        }
        guard let data else { return nil }
        guard let envelope = try? OidcEnvelopeCodec.decode(data),
              let canonicalCandidate = canonicalIssuerOrNull(candidateIssuer),
              let canonicalEnvelope = canonicalIssuerOrNull(envelope.issuer),
              canonicalCandidate == canonicalEnvelope,
              let restoredAdmitted = try? configuration.admit(envelope.issuer) else {
            try? multi.wipe(issuer: candidateIssuer)
            return nil
        }

        let restoredGrant = StoredGrant(issuer: envelope.issuer, archive: envelope.state)
        let startedGeneration = generation
        let startedGlobalRetirement = retirementGate.generation
        let resolvedSubject = await resolveSubjectOffActor(restoredGrant)
        guard !unwiped, self.grant == nil, self.admitted == nil,
              generation == startedGeneration,
              !pendingRetireIssuers.contains(canonicalCandidate),
              retirementGate.generation == startedGlobalRetirement else {
            return self.admitted.map { Session(issuer: $0.issuer, realm: $0.realm) }
        }
        self.grant = restoredGrant
        self.admitted = restoredAdmitted
        self.cachedSubject = resolvedSubject
        return Session(issuer: restoredAdmitted.issuer, realm: restoredAdmitted.realm)
    }

    public func resume() async throws(SessionNotWiped) -> Session? {
        guard let session = await restore() else { return nil }
        do {
            _ = try await accessToken(forceRefresh: true)
            return session
        } catch {
            switch error {
            case .signedOut: return nil
            case .signedOutNotWiped: throw SessionNotWiped()
            case .unavailable: return session
            }
        }
    }

    // MARK: Multi-Issuer Switching & Scoped/Global Sign-Out

    public func switchIssuer(
        to issuer: String,
        shouldCommit: @escaping @Sendable () -> Bool = { true }
    ) async -> IssuerSwitchOutcome {
        guard let multi = issuerStore else { return .reauthRequired }
        guard let targetAdmitted = try? configuration.admit(issuer),
              let targetCanonical = canonicalIssuerOrNull(targetAdmitted.issuer) else {
            return .reauthRequired
        }
        let startedGlobalRetirement = retirementGate.generation

        // Phase 1 (strictly read-only): Validate state, load candidate grant, and capture
        // (originalGeneration, originalCanonical) BEFORE leaving the actor for subject resolution.
        if signingIn || retirementGate.generation != startedGlobalRetirement || !shouldCommit() {
            return .superseded
        }
        hydratePendingRetireIssuers(from: multi)
        if pendingRetireIssuers.contains(targetCanonical) {
            // Check directory snapshot health before mutating anything.
            if case .transientFailure = multi.loadKnownSpacesChecked() {
                return .transientStorageFailure
            }
            retryPendingRetireIssuers(multi)
            return .reauthRequired
        }
        let currentCanonical = canonicalIssuerOrNull(admitted?.issuer)
        if let admitted, grant != nil, currentCanonical == targetCanonical {
            return .switched(Session(issuer: admitted.issuer, realm: admitted.realm), subject: cachedSubject)
        }
        let phase1Data: Data?
        do throws(MultiIssuerStoreFailure) {
            phase1Data = try multi.load(issuer: targetCanonical)
        } catch {
            if error.isTransient { return .transientStorageFailure }
            try? multi.wipe(issuer: targetCanonical)
            return .reauthRequired
        }
        guard let phase1Data,
              let phase1Envelope = try? OidcEnvelopeCodec.decode(phase1Data),
              canonicalIssuerOrNull(phase1Envelope.issuer) == targetCanonical,
              (try? configuration.admit(phase1Envelope.issuer)) != nil else {
            if phase1Data != nil { try? multi.wipe(issuer: targetCanonical) }
            return .reauthRequired
        }
        let candidateGrant = StoredGrant(issuer: phase1Envelope.issuer, archive: phase1Envelope.state)
        let originalGeneration = generation
        let originalCanonical = currentCanonical

        // Phase 2 (off-actor, no refresh slot held): Resolve authenticated subject.
        let resolvedSubject = await resolveSubjectOffActor(candidateGrant)

        // Phase 3: Serialize commit with any in-flight refresh on the previous issuer and revalidate
        // (originalGeneration, originalCanonical), candidate grant, retirement generation,
        // `shouldCommit()`, and directory snapshot BEFORE any mutating store op!
        guard await acquire(within: nil) else { return .superseded }
        defer { release() }

        if signingIn || retirementGate.generation != startedGlobalRetirement || !shouldCommit() {
            return .superseded
        }
        if generation != originalGeneration || canonicalIssuerOrNull(admitted?.issuer) != originalCanonical {
            return .superseded
        }
        hydratePendingRetireIssuers(from: multi)
        if pendingRetireIssuers.contains(targetCanonical) {
            return .reauthRequired
        }
        if let admitted, grant != nil, canonicalIssuerOrNull(admitted.issuer) == targetCanonical {
            return .switched(Session(issuer: admitted.issuer, realm: admitted.realm), subject: cachedSubject)
        }
        let phase3Data: Data?
        do throws(MultiIssuerStoreFailure) {
            phase3Data = try multi.load(issuer: targetCanonical)
        } catch {
            if error.isTransient { return .transientStorageFailure }
            try? multi.wipe(issuer: targetCanonical)
            return .reauthRequired
        }
        guard let phase3Data,
              let phase3Envelope = try? OidcEnvelopeCodec.decode(phase3Data),
              canonicalIssuerOrNull(phase3Envelope.issuer) == targetCanonical,
              let restoredAdmitted = try? configuration.admit(phase3Envelope.issuer) else {
            if phase3Data != nil { try? multi.wipe(issuer: targetCanonical) }
            return .reauthRequired
        }
        let restoredGrant = StoredGrant(issuer: phase3Envelope.issuer, archive: phase3Envelope.state)
        guard restoredGrant == candidateGrant else { return .superseded }
        guard retirementGate.generation == startedGlobalRetirement && shouldCommit() else {
            return .superseded
        }

        // Snapshot complete previous active pointer (activeIssuer + activeOrganisationId) BEFORE ANY
        // mutating store op (including retryPendingRetireIssuers!). Abort on transient failure with ZERO mutations!
        let previousDir: KnownSpaceDirectory?
        switch multi.loadKnownSpacesChecked() {
        case .transientFailure:
            return .transientStorageFailure
        case let .loaded(dir):
            previousDir = dir
        case .absent:
            previousDir = nil
        }

        retryPendingRetireIssuers(multi)
        if pendingRetireIssuers.contains(targetCanonical) {
            return .reauthRequired
        }
        if retirementGate.generation != startedGlobalRetirement || !shouldCommit() {
            return .superseded
        }

        let rollbackTarget: (issuer: String?, organisationId: String?) = pendingPointerReconcile
            ?? (previousDir?.activeIssuer, previousDir?.activeOrganisationId)
        guard retryPendingPointerReconcile(multi) else {
            return .transientStorageFailure
        }

        func restorePreviousActivePointer() {
            do {
                try multi.restoreActivePointer(
                    activeIssuer: rollbackTarget.issuer,
                    activeOrganisationId: rollbackTarget.organisationId
                )
                pendingPointerReconcile = nil
            } catch {
                // Never add a healthy target issuer to `pendingRetireIssuers` on pointer rollback failure;
                // retain pointer reconciliation separately so the target grant stays intact.
                pendingPointerReconcile = rollbackTarget
            }
        }

        do throws(MultiIssuerStoreFailure) {
            try multi.setActiveIssuer(targetCanonical)
            pendingPointerReconcile = nil
        } catch {
            restorePreviousActivePointer()
            return error.isTransient ? .transientStorageFailure : .reauthRequired
        }

        // Post-write revalidation: if global sign-out raced or caller rejected commit, restore previous pointer!
        if retirementGate.generation != startedGlobalRetirement || !shouldCommit() {
            restorePreviousActivePointer()
            // Preserve exempted `retiringOwner` unretired so its sign-out worker can finish revocations!
            if let exempted = retirementGate.retiringOwner, exempted == originalGeneration {
                return .superseded
            }
            if retirementGate.generation != startedGlobalRetirement {
                grant = nil
                admitted = nil
                cachedSubject = nil
            }
            return .superseded
        }

        generation &+= 1
        self.grant = restoredGrant
        self.admitted = restoredAdmitted
        self.cachedSubject = resolvedSubject
        return .switched(Session(issuer: restoredAdmitted.issuer, realm: restoredAdmitted.realm), subject: resolvedSubject)
    }

    public func hasStoredGrant(issuer: String) async -> Bool {
        if let multi = issuerStore {
            hydratePendingRetireIssuers(from: multi)
            guard let canonical = canonicalIssuerOrNull(issuer) else { return false }
            if pendingRetireIssuers.contains(canonical) { return false }
            return multi.hasStoredGrant(issuer: canonical)
        }
        guard let current = canonicalIssuerOrNull(admitted?.issuer) else { return false }
        return current == canonicalIssuerOrNull(issuer)
    }

    public func storedIssuers() async -> Set<String> {
        if let multi = issuerStore {
            hydratePendingRetireIssuers(from: multi)
            return multi.storedIssuers().subtracting(pendingRetireIssuers)
        }
        return admitted.map { [$0.issuer] } ?? []
    }

    public func storedSubject(forIssuer issuer: String) async -> String? {
        guard let targetCanonical = canonicalIssuerOrNull(issuer) else { return nil }
        let targetGrant: StoredGrant?
        if canonicalIssuerOrNull(admitted?.issuer) == targetCanonical, let grant {
            if let cachedSubject { return cachedSubject }
            targetGrant = grant
        } else if let multi = issuerStore {
            hydratePendingRetireIssuers(from: multi)
            if !pendingRetireIssuers.contains(targetCanonical),
               let data = try? multi.load(issuer: targetCanonical),
               let envelope = try? OidcEnvelopeCodec.decode(data),
               canonicalIssuerOrNull(envelope.issuer) == targetCanonical {
                targetGrant = StoredGrant(issuer: envelope.issuer, archive: envelope.state)
            } else {
                targetGrant = nil
            }
        } else {
            targetGrant = nil
        }
        guard let targetGrant else { return nil }
        return await resolveSubjectOffActor(targetGrant)
    }

    /// Signs out and revokes ONLY `issuer` without disturbing sibling stored issuers.
    public func signOutIssuer(_ issuer: String) async -> Bool {
        guard let multi = issuerStore,
              let targetCanonical = canonicalIssuerOrNull(issuer) else { return false }
        let isActive = canonicalIssuerOrNull(admitted?.issuer) == targetCanonical
        let held = isActive ? await acquire(within: signOutWait, cancellable: false) : false
        var revoking: Task<Void, Never>?
        var wiped = true

        if canonicalIssuerOrNull(admitted?.issuer) == targetCanonical {
            let ended = SessionEnded(session: generation, cause: .explicitSignOut)
            let previous = grant.flatMap { g in admitted.map { (g, $0) } }
            let hadSession = grant != nil || admitted != nil
            generation &+= 1
            grant = nil
            admitted = nil
            cachedSubject = nil
            do {
                try multi.wipe(issuer: targetCanonical)
                pendingRetireIssuers.remove(targetCanonical)
                persistPendingRetireIssuersBestEffort(in: multi)
            } catch {
                wiped = false
                pendingRetireIssuers.insert(targetCanonical)
                persistPendingRetireIssuersBestEffort(in: multi)
            }
            if hadSession { sessionEnded(ended) }
            if let (g, iss) = previous { revoking = revoke(g, iss) }
        } else {
            let loaded = try? multi.load(issuer: targetCanonical)
            let envelope = loaded.flatMap { try? OidcEnvelopeCodec.decode($0) }
            let envAdmitted = envelope.flatMap { try? configuration.admit($0.issuer) }
            let previous = envelope.flatMap { env in
                envAdmitted.map { (StoredGrant(issuer: env.issuer, archive: env.state), $0) }
            }
            do {
                try multi.wipe(issuer: targetCanonical)
                pendingRetireIssuers.remove(targetCanonical)
                persistPendingRetireIssuersBestEffort(in: multi)
            } catch {
                wiped = false
                pendingRetireIssuers.insert(targetCanonical)
                persistPendingRetireIssuersBestEffort(in: multi)
            }
            if let (g, iss) = previous { revoking = revoke(g, iss) }
        }

        if held { release() }
        await revoking?.value
        return wiped
    }

    /// Retries wiping `issuer` ONLY if it is still queued in `pendingRetireIssuers` (in-memory or durable).
    /// Never deletes a freshly reauthenticated live session!
    public func retryPendingRetireIssuer(_ issuer: String) async -> Bool {
        guard let multi = issuerStore,
              let targetCanonical = canonicalIssuerOrNull(issuer) else { return true }
        _ = await acquire(within: nil, cancellable: false)
        defer { release() }
        hydratePendingRetireIssuers(from: multi)
        guard pendingRetireIssuers.contains(targetCanonical) else {
            return true
        }
        if canonicalIssuerOrNull(admitted?.issuer) == targetCanonical, grant != nil {
            pendingRetireIssuers.remove(targetCanonical)
            persistPendingRetireIssuersBestEffort(in: multi)
            return true
        }
        do {
            try multi.wipe(issuer: targetCanonical)
            pendingRetireIssuers.remove(targetCanonical)
            persistPendingRetireIssuersBestEffort(in: multi)
            return true
        } catch {
            return false
        }
    }

    /// Signs out and wipes ALL stored issuers, revoking every readable grant.
    public func signOutAllStrict() async -> Bool {
        guard let multi = issuerStore else {
            do throws(SessionNotWiped) {
                try await signOut()
                return !unwiped
            } catch {
                return false
            }
        }
        // Preserve any existing `retiringOwner` exemption set by the caller before bumping generation.
        _ = retirementGate.beginGlobalSignOut(retiringOwner: nil, preserveExistingOwner: true)
        await cancelRunningAuthorization()

        let target = generation
        pendingSignOuts[target, default: PendingSignOut()].waiters += 1
        let held = await acquire(within: signOutWait, cancellable: false)

        var toRevoke: [(StoredGrant, AdmittedIssuer)] = []
        let activeCanonical = canonicalIssuerOrNull(admitted?.issuer)
        if let grant, let admitted {
            toRevoke.append((grant, admitted))
        }
        let allStored = multi.storedIssuers()
        for stored in allStored.sorted() where stored != activeCanonical {
            guard let data = try? multi.load(issuer: stored),
                  let envelope = try? OidcEnvelopeCodec.decode(data),
                  let envAdmitted = try? configuration.admit(envelope.issuer) else { continue }
            toRevoke.append((StoredGrant(issuer: envelope.issuer, archive: envelope.state), envAdmitted))
        }

        let wipeAllOk: Bool
        do {
            try multi.wipeAll()
            wipeAllOk = true
        } catch {
            wipeAllOk = false
        }

        let ending = grant != nil || admitted != nil
        let ended = SessionEnded(session: generation, cause: .explicitSignOut)
        generation &+= 1
        grant = nil
        admitted = nil
        cachedSubject = nil
        retirementGate.clearRetiringOwner()

        if wipeAllOk {
            unwiped = false
            pendingRetireIssuers.removeAll()
            pendingPointerReconcile = nil
        } else {
            unwiped = true
            if let activeCanonical { pendingRetireIssuers.insert(activeCanonical) }
            pendingRetireIssuers.formUnion(allStored)
            persistPendingRetireIssuersBestEffort(in: multi)
            pendingSignOuts[target]?.wipeFailed = true
        }

        if ending { sessionEnded(ended) }

        pendingSignOuts[target]?.waiters -= 1
        if pendingSignOuts[target]?.waiters == 0 { pendingSignOuts.removeValue(forKey: target) }

        var tasks: [Task<Void, Never>] = []
        for (g, iss) in toRevoke {
            tasks.append(revoke(g, iss))
        }
        if held { release() }
        for task in tasks { await task.value }
        return wipeAllOk
    }

    // MARK: Token Refresh

    public func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        let (fresh, session) = try await refreshed(forceRefresh: forceRefresh)
        return AccessToken(value: fresh.accessToken, session: session)
    }

    public func accessToken(forceRefresh: Bool, owner: UInt64) async throws(AccessTokenFailure) -> AccessToken {
        let (fresh, session) = try await refreshed(forceRefresh: forceRefresh, owner: owner)
        return AccessToken(value: fresh.accessToken, session: session)
    }

    /// The ID token of a forced refresh, for one Matrix session exchange. Each call refreshes again, and the
    /// token is taken once (IO1): it is never handed to a second call. `.unavailable` when the provider
    /// returned no new ID token.
    public func exchangeIDToken() async throws(AccessTokenFailure) -> String {
        let (fresh, _) = try await refreshed(forceRefresh: true)
        guard let idToken = fresh.takeIDToken() else { throw .unavailable }
        return idToken
    }

    /// One forced refresh of the live grant, checked both before and after the network round trip.
    public func signOutIDToken(issuer: String, subject: String) async throws(AccessTokenFailure) -> String {
        guard admitted?.issuer == issuer, let grant,
              backend.authenticatedSubject(for: grant) == subject else { throw .signedOut }
        let owner = generation
        let (fresh, refreshedOwner) = try await refreshed(forceRefresh: true, owner: owner)
        guard generation == owner, refreshedOwner == owner,
              backend.authenticatedSubject(for: fresh.grant) == subject else { throw .signedOut }
        guard let token = fresh.takeIDToken() else { throw .unavailable }
        return token
    }

    /// Register the old owner before publishing signed-out. A cold read failure is distinct from an empty
    /// store: leave the persisted grant for another attempt. The caller has already fenced Matrix writes.
    public func detachForSignOut(issuer: String) throws -> DetachedRealmGrant? {
        let held: (StoredGrant, AdmittedIssuer)?
        if let grant, let admitted {
            if let multi = issuerStore {
                let targetCanonical = canonicalIssuerOrNull(issuer)
                if canonicalIssuerOrNull(admitted.issuer) == targetCanonical {
                    held = (grant, admitted)
                } else if let targetCanonical,
                          let data = try multi.load(issuer: targetCanonical),
                          let envelope = try? OidcEnvelopeCodec.decode(data),
                          canonicalIssuerOrNull(envelope.issuer) == targetCanonical,
                          let envAdmitted = try? configuration.admit(envelope.issuer) {
                    held = (StoredGrant(issuer: envelope.issuer, archive: envelope.state), envAdmitted)
                } else {
                    return nil
                }
            } else {
                guard admitted.issuer == issuer else { return nil }
                held = (grant, admitted)
            }
        } else if let multi = issuerStore {
            guard let targetCanonical = canonicalIssuerOrNull(issuer),
                  let data = try multi.load(issuer: targetCanonical),
                  let envelope = try? OidcEnvelopeCodec.decode(data),
                  canonicalIssuerOrNull(envelope.issuer) == targetCanonical else {
                return nil
            }
            if let admitted = try? configuration.admit(envelope.issuer) {
                held = (StoredGrant(issuer: envelope.issuer, archive: envelope.state), admitted)
            } else {
                held = nil
            }
        } else if let store, let data = try store.load(),
                  let envelope = try? OidcEnvelopeCodec.decode(data) {
            guard envelope.issuer == issuer else { return nil }
            if let admitted = try? configuration.admit(envelope.issuer) {
                held = (StoredGrant(issuer: issuer, archive: envelope.state), admitted)
            } else { held = nil }
        } else { held = nil }

        let owner = generation
        if let (grant, admitted) = held {
            retiringGrants[owner] = RetiringGrant(grant: grant, admitted: admitted)
        }
        let wiped: Bool
        if let multi = issuerStore {
            let targetCanonical = canonicalIssuerOrNull(issuer)
            let isActive = canonicalIssuerOrNull(admitted?.issuer) == targetCanonical
            if isActive {
                wiped = wipeLocal(.explicitSignOut, endingStoredCopy: held != nil)
            } else {
                do {
                    try multi.wipe(issuer: issuer)
                    if let targetCanonical, pendingRetireIssuers.remove(targetCanonical) != nil {
                        persistPendingRetireIssuersBestEffort(in: multi)
                    }
                    wiped = true
                } catch {
                    if let targetCanonical {
                        pendingRetireIssuers.insert(targetCanonical)
                        persistPendingRetireIssuersBestEffort(in: multi)
                    }
                    wiped = false
                }
            }
        } else {
            wiped = wipeLocal(.explicitSignOut, endingStoredCopy: held != nil)
        }
        if held != nil {
            return DetachedRealmGrant(service: self, owner: owner, issuer: issuer, wiped: wiped)
        }
        guard wiped else { throw SessionNotWiped() }
        return nil
    }

    public func wipeDetachedCopy(issuer: String) throws {
        if let multi = issuerStore {
            let targetCanonical = canonicalIssuerOrNull(issuer)
            if let admitted, canonicalIssuerOrNull(admitted.issuer) == targetCanonical, grant != nil {
                throw SessionNotWiped()
            }
            try multi.wipe(issuer: issuer)
            if let targetCanonical, pendingRetireIssuers.remove(targetCanonical) != nil {
                persistPendingRetireIssuersBestEffort(in: multi)
            }
            if pendingRetireIssuers.isEmpty { unwiped = false }
            return
        }
        if let admitted, admitted.issuer != issuer { return }
        guard grant == nil else { throw SessionNotWiped() }
        guard let store else { return }
        try store.wipe()
        unwiped = false
    }

    fileprivate func detachedHasSubject(_ owner: UInt64, subject: String) -> Bool {
        guard let retired = retiringGrants[owner] else { return false }
        return backend.authenticatedSubject(for: retired.grant) == subject
    }

    fileprivate func refreshDetached(_ owner: UInt64, subject: String?, force: Bool)
        async throws(AccessTokenFailure) -> FreshToken {
        guard await acquire(within: nil) else { throw .unavailable }
        defer { release() }
        guard let retired = retiringGrants[owner],
              subject == nil || backend.authenticatedSubject(for: retired.grant) == subject else { throw .signedOut }
        let fresh: FreshToken
        do { fresh = try await backend.freshAccessToken(grant: retired.grant, forceRefresh: force) }
        catch {
            switch error {
            case .unavailable, .cancelled: throw .unavailable
            case .refused, .protocolViolation: throw .signedOut
            }
        }
        retiringGrants[owner]?.grant = fresh.grant
        guard subject == nil || backend.authenticatedSubject(for: fresh.grant) == subject else { throw .signedOut }
        return fresh
    }

    fileprivate func revokeDetached(_ owner: UInt64) async {
        // Wait for the refresh slot before taking the grant. In-flight live or detached refreshes can
        // finish rotating it, and revocation always receives that successor.
        _ = await acquire(within: nil, cancellable: false)
        let retired = retiringGrants.removeValue(forKey: owner)
        let task = retired.map { revoke($0.grant, $0.admitted) }
        release()
        await task?.value
    }

    private func refreshed(forceRefresh: Bool, owner: UInt64? = nil) async throws(AccessTokenFailure) -> (FreshToken, UInt64) {
        guard await acquire(within: nil) else { throw .unavailable }
        defer { release() }
        let startedGlobalRetirement = retirementGate.generation
        guard let grant, owner == nil || owner == generation else { throw .signedOut }
        let started = generation
        let fresh: FreshToken
        do { fresh = try await backend.freshAccessToken(grant: grant, forceRefresh: forceRefresh) }
        catch {
            switch error {
            case .unavailable, .cancelled: throw .unavailable
            case .refused, .protocolViolation:
                if generation == started, !wipeLocal(.refreshRefused) { throw .signedOutNotWiped }
                throw .signedOut
            }
        }
        // Resolve subject off-actor BEFORE persisting rotated grant so slow resolution can never slip
        // past global retirement fencing.
        let refreshedSubject: String? = (fresh.grant != grant) ? await resolveSubjectOffActor(fresh.grant) : nil

        let globalRaced = retirementGate.generation != startedGlobalRetirement
            && retirementGate.retiringOwner != started
        guard generation == started, !globalRaced else {
            retiringGrants[started]?.grant = fresh.grant
            _ = fresh.takeIDToken()
            throw .signedOut
        }
        if fresh.grant != grant {
            do {
                if let multi = issuerStore {
                    try persistMulti(fresh.grant, in: multi)
                } else {
                    try persistSingle(fresh.grant)
                }
            } catch {
                // The old grant is spent (rotation) and the new one could not be kept.
                _ = fresh.takeIDToken()
                throw wipeLocal(.other) ? AccessTokenFailure.signedOut : AccessTokenFailure.signedOutNotWiped
            }
            // Post-write revalidation: if global sign-out raced across blocking storage writes,
            // roll back or fence the rotated write before updating in-memory state!
            let postGlobalRaced = retirementGate.generation != startedGlobalRetirement
                && retirementGate.retiringOwner != started
            if generation != started || postGlobalRaced {
                _ = fresh.takeIDToken()
                if let multi = issuerStore {
                    rollbackRacedMultiWrite(
                        issuer: fresh.grant.issuer,
                        canonical: canonicalIssuerOrNull(fresh.grant.issuer),
                        in: multi
                    )
                } else {
                    do { try store?.wipe() } catch { unwiped = true }
                }
                if self.generation == started {
                    self.grant = nil
                    self.admitted = nil
                    self.cachedSubject = nil
                }
                throw .signedOut
            }
            self.grant = fresh.grant
            if let refreshedSubject { self.cachedSubject = refreshedSubject }
        }
        // A rotation does not bump the generation: the token is this session's, whatever grant it came from.
        return (fresh, started)
    }

    /// Core refused a freshly refreshed token: the session that served it ends on this device only.
    public func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {
        guard session == generation else { return }
        guard wipeLocal(.endedByServer) else { throw SessionNotWiped() }
    }

    /// The explicit sign-out, and the only path that revokes: Keycloak then ends the member's sessions
    /// for this client on every device.
    public func signOut() async throws(SessionNotWiped) {
        if issuerStore != nil {
            let ok = await signOutAllStrict()
            guard ok else { throw SessionNotWiped() }
            return
        }
        let target = generation
        pendingSignOuts[target, default: PendingSignOut()].waiters += 1
        let held = await acquire(within: signOutWait)
        var revoking: Task<Void, Never>?
        if generation == target {
            let previous = grant.flatMap { grant in admitted.map { (grant, $0) } }
            wipeLocal(.explicitSignOut)
            if let (grant, issuer) = previous { revoking = revoke(grant, issuer) }
        }
        let wipeFailed = pendingSignOuts[target]?.wipeFailed == true
        pendingSignOuts[target]?.waiters -= 1
        if pendingSignOuts[target]?.waiters == 0 { pendingSignOuts.removeValue(forKey: target) }
        if held { release() }
        await revoking?.value
        guard !wipeFailed else { throw SessionNotWiped() }
    }

    private nonisolated func resolveSubjectOffActor(_ grant: StoredGrant) async -> String? {
        await Task.detached { [backend] in
            backend.authenticatedSubject(for: grant)
        }.value
    }

    private static func awaitRevocation(_ revocation: Task<Void, Never>, within limit: Duration,
                                        latch: Latch) async {
        Task { await revocation.value; latch.open() }
        let deadline = Task { try? await Task.sleep(for: limit); latch.open() }
        await withCheckedContinuation { latch.set($0) }
        deadline.cancel()
    }

    /// Sends the revocation and keeps it, so the next sign-in waits for it before the browser opens.
    @discardableResult
    private func revoke(_ grant: StoredGrant, _ issuer: AdmittedIssuer) -> Task<Void, Never> {
        let task = Task { [backend, configuration] in
            await backend.revoke(grant: grant, issuer: issuer, configuration: configuration)
        }
        revocation = task
        return task
    }

    private func encodeEnvelope(_ grant: StoredGrant) throws -> Data {
        try JSONEncoder().encode(OidcEnvelope(version: 1, issuer: grant.issuer, state: grant.archive))
    }

    private func persistSingle(_ grant: StoredGrant) throws {
        guard let store else { throw TokenStoreFailure.keychain(errSecParam) }
        try store.save(try encodeEnvelope(grant))
    }

    private func persistMulti(_ grant: StoredGrant, in multi: any MultiIssuerTokenStore) throws(MultiIssuerStoreFailure) {
        let data: Data
        do { data = try encodeEnvelope(grant) } catch { throw .invalidEnvelope }
        try multi.save(issuer: grant.issuer, data: data)
    }

    private func persistAndActivate(_ grant: StoredGrant, in multi: any MultiIssuerTokenStore) throws(MultiIssuerStoreFailure) {
        let data: Data
        do { data = try encodeEnvelope(grant) } catch { throw .invalidEnvelope }
        try multi.saveAndActivate(issuer: grant.issuer, data: data)
    }

    @discardableResult
    private func wipeLocal(_ cause: SessionEndCause, endingStoredCopy: Bool = false) -> Bool {
        let ending = endingStoredCopy || grant != nil || admitted != nil
        let ended = SessionEnded(session: generation, cause: cause)
        let endingCanonical = canonicalIssuerOrNull(admitted?.issuer ?? grant?.issuer)
        generation &+= 1
        grant = nil
        admitted = nil
        cachedSubject = nil
        let wiped: Bool
        if let multi = issuerStore {
            if let endingCanonical {
                do {
                    try multi.wipe(issuer: endingCanonical)
                    pendingRetireIssuers.remove(endingCanonical)
                    persistPendingRetireIssuersBestEffort(in: multi)
                    wiped = true
                } catch {
                    pendingRetireIssuers.insert(endingCanonical)
                    persistPendingRetireIssuersBestEffort(in: multi)
                    pendingSignOuts[ended.session]?.wipeFailed = true
                    wiped = false
                }
            } else {
                wiped = true
            }
        } else if let store {
            do {
                try store.wipe()
                wiped = true
            } catch {
                wiped = false
                pendingSignOuts[ended.session]?.wipeFailed = true
            }
            unwiped = !wiped
        } else {
            wiped = true
        }
        if ending { sessionEnded(ended) }
        return wiped
    }

    private func sessionEnded(_ event: SessionEnded) {
        for listener in sessionEndedListeners { listener(event) }
    }

    // MARK: the refresh slot

    /// For tests: callers waiting for the refresh slot.
    var queuedForRefresh: Int { waiters.count }
    /// For tests: sign-ins waiting for a revocation before they open the browser.
    private(set) var awaitingRevocation = 0

    /// True once the caller holds the slot. With a limit, false when it elapsed first; the caller then
    /// does not hold the slot and must not release it. Detached revocation must still run after cancellation.
    private func acquire(within limit: Duration?, cancellable: Bool = true) async -> Bool {
        guard !cancellable || !Task.isCancelled else { return false }
        guard refreshing else {
            refreshing = true
            return true
        }
        nextWaiter &+= 1
        let id = nextWaiter
        if let limit {
            Task { [weak self] in
                try? await Task.sleep(for: limit)
                await self?.expire(id)
            }
        }
        let held = await withTaskCancellationHandler {
            await withCheckedContinuation { waiters.append(Waiter(id: id, continuation: $0)) }
        } onCancel: {
            if cancellable { Task { await self.expire(id) } }
        }
        // The previous holder may have handed off the slot before the cancellation reached this actor.
        if held, cancellable, Task.isCancelled {
            release()
            return false
        }
        return held
    }

    private func expire(_ id: UInt64) {
        guard let index = waiters.firstIndex(where: { $0.id == id }) else { return }
        waiters.remove(at: index).continuation.resume(returning: false)
    }

    private func release() {
        if waiters.isEmpty { refreshing = false } else { waiters.removeFirst().continuation.resume(returning: true) }
    }
}

/// Resumes the one continuation it holds at the first `open()`, whether that comes before or after `set`.
private final class Latch: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<Void, Never>?
    private var opened = false

    func set(_ continuation: CheckedContinuation<Void, Never>) {
        let now = lock.withLock { () -> Bool in
            if opened { return true }
            self.continuation = continuation
            return false
        }
        if now { continuation.resume() }
    }

    func open() {
        let waiting = lock.withLock { () -> CheckedContinuation<Void, Never>? in
            guard !opened else { return nil }
            opened = true
            let waiting = continuation
            continuation = nil
            return waiting
        }
        waiting?.resume()
    }
}

/// The detached owner only authorizes retirement I/O. It cannot restore or replace the live account.
public struct DetachedRealmGrant: AccessTokenProvider {
    fileprivate let service: KoderaSignInService
    fileprivate let owner: UInt64
    public let issuer: String
    public let wiped: Bool

    public func hasSubject(_ subject: String) async -> Bool {
        await service.detachedHasSubject(owner, subject: subject)
    }

    public func idToken(subject: String) async throws(AccessTokenFailure) -> String {
        let fresh = try await service.refreshDetached(owner, subject: subject, force: true)
        guard let token = fresh.takeIDToken() else { throw .unavailable }
        return token
    }

    public func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        let fresh = try await service.refreshDetached(owner, subject: nil, force: forceRefresh)
        return AccessToken(value: fresh.accessToken, session: owner)
    }

    public func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {}
    public func signOut() async throws(SessionNotWiped) { await revoke() }
    public func revoke() async { await service.revokeDetached(owner) }
}
