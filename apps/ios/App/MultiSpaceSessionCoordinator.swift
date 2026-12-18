import Foundation
import KoderaAuth
import KoderaClient
import KoderaDomain
import KoderaNotificationSession

/// Lock-protected gate shared between `AppSessionModel` and `KoderaSignInService.switchIssuer(to:shouldCommit:)`
/// so global sign-out / account deletion or a newer space transition synchronously vetoes stale commits.
final class SwitchCommitGate: @unchecked Sendable {
    private let lock = NSLock()
    private var globalRetirementActive = false
    private var activeTransitionId: UInt64 = 0

    func beginGlobalRetirement() {
        lock.withLock {
            globalRetirementActive = true
            activeTransitionId &+= 1
        }
    }

    func endGlobalRetirement() {
        lock.withLock {
            globalRetirementActive = false
        }
    }

    @discardableResult
    func beginTransition() -> UInt64 {
        lock.withLock {
            activeTransitionId &+= 1
            return activeTransitionId
        }
    }

    func invalidateTransitions() {
        lock.withLock {
            activeTransitionId &+= 1
        }
    }

    func shouldCommit(transitionId: UInt64) -> Bool {
        lock.withLock {
            !globalRetirementActive && activeTransitionId == transitionId
        }
    }

    var isGlobalRetirementActive: Bool {
        lock.withLock { globalRetirementActive }
    }
}

/// Pending workspace transition intercepted by `LeaveCallGuard` while a voice/video call is active.
enum PendingSpaceSwitch: Equatable, Identifiable {
    case switchSpace(KnownSpace)
    case addSpace
    case incomingInvite(organisationId: String, label: String)

    var id: String {
        switch self {
        case let .switchSpace(space): "space:\(space.issuer)|\(space.organisationId)"
        case .addSpace: "add-space"
        case let .incomingInvite(organisationId, _): "invite:\(organisationId)"
        }
    }

    var targetDisplayName: String {
        switch self {
        case let .switchSpace(space): space.name
        case .addSpace: NSLocalizedString("space.join_action", comment: "")
        case let .incomingInvite(_, label): label
        }
    }
}

/// Durable marker persisted across crashes/relaunches during global sign-out or account deletion
/// so cold recovery retires every issuer, every KDV2/KDV1 vault slot, and refuses unmatched vaults fail-closed.
struct GlobalRetirementMarker: Codable, Equatable, Sendable {
    let issuers: [String]
    let orgIssuers: [String: [String]]
}

extension AppSessionModel {
    // MARK: - Canonical Keys & Tombstones

    func canonicalIssuerKey(_ rawIssuer: String?) -> String? {
        guard let rawIssuer else { return nil }
        return try? OidcIssuerKey.canonicalize(rawIssuer, loopback: AppConfiguration.loopback)
    }

    func makeSpaceKey(issuer: String?, organisationId: String) -> String? {
        guard let canonical = canonicalIssuerKey(issuer) else { return nil }
        return KnownSpace.makeSpaceKey(canonicalIssuer: canonical, organisationId: organisationId)
    }

    func isWorkspaceTombstoned(_ organisationId: String, issuer: String? = nil) -> Bool {
        guard let key = makeSpaceKey(issuer: issuer ?? core?.session.issuer ?? vaultIssuer, organisationId: organisationId) else {
            return false
        }
        return signedOutSpaceKeys.contains(key)
    }

    func clearWorkspaceTombstone(organisationId: String, issuer: String?) {
        guard let key = makeSpaceKey(issuer: issuer, organisationId: organisationId) else { return }
        if signedOutSpaceKeys.remove(key) != nil {
            persistCurrentKnownSpaceDirectory()
        }
    }

    // MARK: - Failed Issuer Cleanup Persistence

    func loadPendingFailedIssuerCleanups() {
        let oidc = Set(defaults.stringArray(forKey: Self.failedIssuerOidcCleanupsKey) ?? [])
        let vault = Set(defaults.stringArray(forKey: Self.failedIssuerVaultCleanupsKey) ?? [])
        let notif = Set(defaults.stringArray(forKey: Self.failedIssuerNotificationCleanupsKey) ?? [])
        let recordKeys = Set(defaults.stringArray(forKey: Self.failedRecordKeyNotificationCleanupsKey) ?? [])
        pendingFailedIssuerOidcCleanups = oidc
        pendingFailedIssuerVaultCleanups = vault
        pendingFailedIssuerNotificationCleanups = notif
        pendingFailedRecordKeyNotificationCleanups = recordKeys
    }

    func savePendingFailedIssuerCleanups() {
        if pendingFailedIssuerOidcCleanups.isEmpty {
            defaults.removeObject(forKey: Self.failedIssuerOidcCleanupsKey)
        } else {
            defaults.set(pendingFailedIssuerOidcCleanups.sorted(), forKey: Self.failedIssuerOidcCleanupsKey)
        }
        if pendingFailedIssuerVaultCleanups.isEmpty {
            defaults.removeObject(forKey: Self.failedIssuerVaultCleanupsKey)
        } else {
            defaults.set(pendingFailedIssuerVaultCleanups.sorted(), forKey: Self.failedIssuerVaultCleanupsKey)
        }
        if pendingFailedIssuerNotificationCleanups.isEmpty {
            defaults.removeObject(forKey: Self.failedIssuerNotificationCleanupsKey)
        } else {
            defaults.set(pendingFailedIssuerNotificationCleanups.sorted(), forKey: Self.failedIssuerNotificationCleanupsKey)
        }
        if pendingFailedRecordKeyNotificationCleanups.isEmpty {
            defaults.removeObject(forKey: Self.failedRecordKeyNotificationCleanupsKey)
        } else {
            defaults.set(pendingFailedRecordKeyNotificationCleanups.sorted(), forKey: Self.failedRecordKeyNotificationCleanupsKey)
        }
    }

    // MARK: - Known Space Directory Hydration & Ordered Persistence

    func hydrateKnownSpacesFromStore() async {
        guard let issuerStore else { return }
        switch issuerStore.loadKnownSpacesChecked() {
        case let .loaded(directory):
            knownSpaceDirectoryCache = directory
            signedOutSpaceKeys = directory.signedOutSpaceKeys
            let stored = await service?.storedIssuers() ?? issuerStore.storedIssuers()
            let updatedSpaces = directory.spaces.map { space -> KnownSpace in
                let canonical = space.canonicalIssuer(loopback: AppConfiguration.loopback)
                let needsReauth = canonical.map { !stored.contains($0) } ?? true
                return space.with(needsReauth: needsReauth)
            }
            knownSpaces = orderKnownSpaces(updatedSpaces, loopback: AppConfiguration.loopback)
            if let activeIssuer = directory.activeIssuer, let activeOrg = directory.activeOrganisationId {
                activeSpaceKey = KnownSpace.makeSpaceKey(canonicalIssuer: activeIssuer, organisationId: activeOrg)
            }
        case .absent:
            knownSpaceDirectoryCache = KnownSpaceDirectory()
            signedOutSpaceKeys = []
            knownSpaces = []
        case .transientFailure:
            // Preserve in-memory cache; never flatten tombstones on a transient storage outage.
            break
        }
    }

    func syncKnownSpacesFromLoadedProfile(
        session: Session,
        profile: MemberProfile,
        activeOrganisation: MemberOrganisation?
    ) {
        guard !signingOut, !requestingAccountDeletion, !switchCommitGate.isGlobalRetirementActive else { return }
        guard let canonical = canonicalIssuerKey(session.issuer) else { return }
        let expectedBarrier = knownSpaceDirectoryQueue?.currentBarrierGeneration()
        // Preserve spaces belonging to sibling issuers, refresh spaces on the active issuer.
        var merged = knownSpaces.filter { $0.canonicalIssuer(loopback: AppConfiguration.loopback) != canonical }
        var knownIssuers = knownSpaceDirectoryCache.knownIssuers
        knownIssuers.insert(canonical)

        let existingUnreadByKey = Dictionary(
            uniqueKeysWithValues: knownSpaces.compactMap { space -> (String, Int)? in
                guard let key = space.spaceKey(loopback: AppConfiguration.loopback) else { return nil }
                return (key, space.lastKnownUnreadCount)
            }
        )

        for org in profile.organisations where org.realm == session.realm {
            let key = KnownSpace.makeSpaceKey(canonicalIssuer: canonical, organisationId: org.id)
            if signedOutSpaceKeys.contains(key) { continue }
            let isActive = org.id == activeOrganisation?.id
            let unread = isActive ? 0 : (existingUnreadByKey[key] ?? 0)
            merged.append(KnownSpace(
                organisationId: org.id,
                slug: org.slug,
                name: org.name,
                issuer: canonical,
                realm: session.realm,
                isDefaultCommunity: org.slug.lowercased() == "community",
                lastKnownUnreadCount: unread,
                needsReauth: false
            ))
        }

        let ordered = orderKnownSpaces(merged, loopback: AppConfiguration.loopback)
        knownSpaces = ordered
        if let activeOrg = activeOrganisation {
            activeSpaceKey = KnownSpace.makeSpaceKey(canonicalIssuer: canonical, organisationId: activeOrg.id)
        } else {
            activeSpaceKey = nil
        }

        knownSpaceDirectoryCache = KnownSpaceDirectory(
            activeIssuer: canonical,
            activeOrganisationId: activeOrganisation?.id,
            spaces: ordered,
            signedOutSpaceKeys: signedOutSpaceKeys,
            knownIssuers: knownIssuers
        )
        persistCurrentKnownSpaceDirectory(expectedBarrier: expectedBarrier)
    }

    func persistCurrentKnownSpaceDirectory(
        expectedBarrier: UInt64? = nil,
        allowDuringScopedSignOut: Bool = false
    ) {
        guard let queue = knownSpaceDirectoryQueue else { return }
        guard !requestingAccountDeletion, !switchCommitGate.isGlobalRetirementActive else { return }
        if !allowDuringScopedSignOut, signingOut { return }
        let barrier = expectedBarrier ?? queue.currentBarrierGeneration()
        let snapshot = KnownSpaceDirectory(
            activeIssuer: knownSpaceDirectoryCache.activeIssuer,
            activeOrganisationId: knownSpaceDirectoryCache.activeOrganisationId,
            spaces: knownSpaces,
            signedOutSpaceKeys: signedOutSpaceKeys,
            knownIssuers: knownSpaceDirectoryCache.knownIssuers
        )
        knownSpaceDirectoryCache = snapshot
        queue.enqueue(snapshot, expectedBarrier: barrier)
    }

    // MARK: - Shared Retirement-Aware Restoration Prerequisite (Codex P1-02)

    /// Shared prerequisite invoked by BOTH foreground `start()` and background `refreshStoredWorkspaces()`
    /// before any `service.restore()` / `service.resume()`. Refuses restoration whenever a global
    /// retirement marker is pending and seeds durably persisted per-issuer pending-retire fences.
    func prepareForRestoration(service: any SignInService) async -> Bool {
        loadPendingFailedIssuerCleanups()
        guard loadGlobalRetirementMarker() == nil,
              !signingOut,
              !requestingAccountDeletion,
              !switchCommitGate.isGlobalRetirementActive else {
            return false
        }
        if !pendingFailedIssuerOidcCleanups.isEmpty {
            await service.seedPendingRetireIssuers(pendingFailedIssuerOidcCleanups)
        }
        return true
    }

    // MARK: - Voice Call Teardown Barrier & LeaveCallGuard

    /// True whenever an active call, an in-flight teardown, or an unresolved teardown failure must
    /// gate any space switch, add-space flow, or invite-driven workspace switch (Codex P1-05).
    var requiresLeaveCallGuard: Bool {
        voiceCallSession.isActive
            || isVoiceTeardownInFlight
            || voiceCallTeardownUnresolved
            || voiceCallSession.hasUnresolvedTeardownFailure
    }

    func registerVoiceTeardownBarrier(_ verifiedTask: Task<Bool, Never>) {
        let previous = pendingVoiceTeardownTask
        isVoiceTeardownInFlight = true
        let chained = Task<Bool, Never> { @MainActor [weak self] in
            let priorOk = await previous?.value ?? true
            let currentOk = await verifiedTask.value
            let allOk = priorOk && currentOk
            if let self {
                if !allOk || self.voiceCallSession.hasUnresolvedTeardownFailure {
                    self.voiceCallTeardownUnresolved = true
                } else if currentOk && !self.voiceCallSession.hasUnresolvedTeardownFailure {
                    self.voiceCallTeardownUnresolved = false
                }
            }
            return allOk
        }
        pendingVoiceTeardownTask = chained
        Task { @MainActor [weak self] in
            _ = await chained.value
            guard let self else { return }
            if self.pendingVoiceTeardownTask == chained {
                self.pendingVoiceTeardownTask = nil
                self.isVoiceTeardownInFlight = false
            }
        }
    }

    /// Awaits verified mic + camera + LiveKit + CallKit teardown. Latches `voiceCallTeardownUnresolved`
    /// fail-closed if any teardown step failed or remains unverified, and clears the latch ONLY upon
    /// a subsequent verified clean stop.
    func awaitVerifiedVoiceCallTeardown() async -> Bool {
        voiceCallTask?.cancel()
        voiceCallTask = nil
        isPresentingVoiceCallSheet = false

        var verified = true
        if voiceCallSession.isActive || voiceCallSession.target != nil || voiceCallTeardownUnresolved || voiceCallSession.hasUnresolvedTeardownFailure {
            let boundaryOk = await voiceCallSession.disconnectForAccountBoundaryVerified()
            verified = verified && boundaryOk
        }
        if let pending = pendingVoiceTeardownTask {
            let barrierOk = await pending.value
            verified = verified && barrierOk
        }
        if !verified || voiceCallSession.hasUnresolvedTeardownFailure {
            voiceCallTeardownUnresolved = true
            return false
        }
        voiceCallTeardownUnresolved = false
        return true
    }

    // MARK: - Space Switching & LeaveCallGuard Entry Points

    /// Switches to `space`. Intercepted by `LeaveCallGuard` if a voice/video call is active,
    /// tearing down, or has an unresolved teardown failure.
    func switchToSpace(_ space: KnownSpace) {
        guard !signingOut, !requestingAccountDeletion, !switchCommitGate.isGlobalRetirementActive else { return }
        let targetKey = space.spaceKey(loopback: AppConfiguration.loopback)
        if targetKey != nil, targetKey == activeSpaceKey, !space.needsReauth, activeSpaceSwitchTask == nil {
            return
        }
        if requiresLeaveCallGuard {
            pendingLeaveCallSwitch = .switchSpace(space)
            return
        }
        // Codex P1-03 + Opus P2 #1: Serialize space transitions latest-wins. If a switch is in flight,
        // veto any pre-commit switch via `invalidateTransitions()` and queue `space` to run cleanly
        // after any already-committed service transition reconciles on MainActor (preventing split-brain!).
        if activeSpaceSwitchTask != nil {
            queuedSpaceSwitch = space
            switchCommitGate.invalidateTransitions()
            return
        }
        startSerializedSpaceSwitch(space)
    }

    private func startSerializedSpaceSwitch(_ initial: KnownSpace) {
        activeSpaceSwitchTask = Task { @MainActor [weak self] in
            guard let self else { return }
            var next: KnownSpace? = initial
            while let target = next {
                next = nil
                guard !self.signingOut, !self.requestingAccountDeletion, !self.switchCommitGate.isGlobalRetirementActive else {
                    self.queuedSpaceSwitch = nil
                    break
                }
                if self.requiresLeaveCallGuard {
                    self.queuedSpaceSwitch = nil
                    self.pendingLeaveCallSwitch = .switchSpace(target)
                    break
                }
                await self.performSpaceSwitch(target)
                if let queued = self.queuedSpaceSwitch {
                    self.queuedSpaceSwitch = nil
                    next = queued
                }
            }
            self.activeSpaceSwitchTask = nil
        }
    }

    /// Opens the "Join / Add workspace" sheet while preserving the active workspace.
    /// Intercepted by `LeaveCallGuard` if a voice/video call is active, tearing down, or unresolved.
    func requestAddSpace() {
        guard case .signedIn = phase, !signingOut, !requestingAccountDeletion, !switchCommitGate.isGlobalRetirementActive else { return }
        if requiresLeaveCallGuard {
            pendingLeaveCallSwitch = .addSpace
            return
        }
        addSpaceNoticeKey = nil
        isPresentingAddSpaceSheet = true
    }

    /// Called when the user confirms leaving their active call in `LeaveCallGuard`.
    /// Awaits verified mic+camera+LiveKit+CallKit teardown BEFORE committing any workspace switch.
    func confirmLeaveCallAndContinue() {
        guard let pending = pendingLeaveCallSwitch else { return }
        pendingLeaveCallSwitch = nil
        queuedSpaceSwitch = nil
        activeSpaceSwitchTask?.cancel()
        activeSpaceSwitchTask = Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.activeSpaceSwitchTask = nil }
            self.pendingSpaceTransitions += 1
            defer { self.pendingSpaceTransitions -= 1 }
            let verified = await self.awaitVerifiedVoiceCallTeardown()
            guard verified else {
                // Fail-closed: do NOT commit the space switch when call teardown failed verification.
                self.workspaceSignOutNotice = "voice.error_unavailable"
                return
            }
            guard !self.signingOut, !self.requestingAccountDeletion, !self.switchCommitGate.isGlobalRetirementActive else { return }
            switch pending {
            case let .switchSpace(space):
                await self.performSpaceSwitch(space)
            case .addSpace:
                self.addSpaceNoticeKey = nil
                self.isPresentingAddSpaceSheet = true
            case let .incomingInvite(organisationId, _):
                self.selectOrganisation(id: organisationId)
            }
        }
    }

    func cancelLeaveCallSwitch() {
        pendingLeaveCallSwitch = nil
        pendingPushTap = nil
    }

    private func canCommitSpaceTransition(
        initiatingSession: Session,
        initiatingFence: SessionFence,
        transitionId: UInt64,
        expectedGlobalGen: UInt64
    ) -> Bool {
        guard !Task.isCancelled,
              !signingOut,
              !requestingAccountDeletion,
              !initiatingFence.isInvalidated,
              case let .signedIn(current) = phase,
              current == initiatingSession,
              switchCommitGate.shouldCommit(transitionId: transitionId),
              (service?.currentGlobalRetirementGeneration() ?? 0) == expectedGlobalGen else {
            return false
        }
        return true
    }

    func performSpaceSwitch(_ space: KnownSpace) async {
        guard case let .signedIn(initiatingSession) = phase,
              !signingOut, !requestingAccountDeletion, !switchCommitGate.isGlobalRetirementActive,
              let targetCanonical = space.canonicalIssuer(loopback: AppConfiguration.loopback),
              let currentCanonical = canonicalIssuerKey(initiatingSession.issuer) else { return }

        // Capture owner fence, monotonic transition ID, directory barrier, and global retirement
        // generation BEFORE the first suspension so superseded or retiring transitions never commit.
        let initiatingFence = currentSignInFence
        let transitionId = switchCommitGate.beginTransition()
        let expectedGlobalGen = service?.currentGlobalRetirementGeneration() ?? 0
        let expectedBarrier = knownSpaceDirectoryQueue?.currentBarrierGeneration()

        pendingSpaceTransitions += 1
        defer { pendingSpaceTransitions -= 1 }

        if let subject = await service?.storedSubject(forIssuer: targetCanonical) {
            guard canCommitSpaceTransition(
                initiatingSession: initiatingSession,
                initiatingFence: initiatingFence,
                transitionId: transitionId,
                expectedGlobalGen: expectedGlobalGen
            ) else { return }
            try? sessionVault.reopenWorkspace(
                issuer: targetCanonical,
                subject: subject,
                organisationId: space.organisationId
            )
        }

        guard canCommitSpaceTransition(
            initiatingSession: initiatingSession,
            initiatingFence: initiatingFence,
            transitionId: transitionId,
            expectedGlobalGen: expectedGlobalGen
        ) else { return }

        // Explicit user switch clears any prior local sign-out tombstone for this workspace.
        clearWorkspaceTombstone(organisationId: space.organisationId, issuer: targetCanonical)

        // Same-issuer workspace switch: retire outgoing Matrix pusher without rotating Core device UUID,
        // clear all workspace-bound state synchronously, then switch org.
        if targetCanonical == currentCanonical {
            let outgoingOrg = loadedOrganisationIdForMultiSpace
            let outgoingOrigin = activeMatrixSession?.homeserverOrigin
            let outgoingSubject = vaultSubject
            if outgoingOrg != space.organisationId {
                await pushCoordinator.retireMatrixOwnershipForWorkspace(
                    issuer: currentCanonical,
                    organisationId: outgoingOrg,
                    homeserverOrigin: outgoingOrigin,
                    subject: outgoingSubject
                )
            }
            guard canCommitSpaceTransition(
                initiatingSession: initiatingSession,
                initiatingFence: initiatingFence,
                transitionId: transitionId,
                expectedGlobalGen: expectedGlobalGen
            ) else {
                pendingPushTap = nil
                return
            }
            clearIssuerBoundStateBeforeOwnerPublish(rotatingSignInFence: false, preservingPendingDeepLink: false)
            activeSpaceKey = KnownSpace.makeSpaceKey(canonicalIssuer: targetCanonical, organisationId: space.organisationId)
            knownSpaceDirectoryCache = knownSpaceDirectoryCache.updating(
                activeIssuer: .some(targetCanonical),
                activeOrganisationId: .some(space.organisationId)
            )
            persistCurrentKnownSpaceDirectory(expectedBarrier: expectedBarrier)
            applyOrganisationSelection(id: space.organisationId, slug: space.slug)
            return
        }

        // Cross-issuer space switch via MultiIssuerTokenStore + KoderaSignInService.
        guard let service, service.supportsMultiIssuer else {
            pendingPushTap = nil
            pendingReauthSpace = space
            return
        }

        // Pre-retirement Core DELETE + Matrix `kind: null` + IC-10 claim for outgoing issuer
        // BEFORE switching OIDC owner; rollback reconciles & supersedes if the switch does not commit!
        retiringIssuers.insert(currentCanonical)
        _ = await pushCoordinator.retirePushForBoundary(
            issuer: currentCanonical,
            requester: core?.requester,
            isGlobalBoundary: false,
            hasGrantForIssuer: Self.makeHasGrantCheck(service: service)
        )

        guard canCommitSpaceTransition(
            initiatingSession: initiatingSession,
            initiatingFence: initiatingFence,
            transitionId: transitionId,
            expectedGlobalGen: expectedGlobalGen
        ) else {
            retiringIssuers.remove(currentCanonical)
            pendingPushTap = nil
            pushCoordinator.reconcileIfAuthorized { [weak self] in self?.currentPushOwnerContext() }
            return
        }

        let targetSpaceKey = KnownSpace.makeSpaceKey(canonicalIssuer: targetCanonical, organisationId: space.organisationId)
        let commitGate = switchCommitGate
        let outcome = await service.switchIssuer(to: targetCanonical) {
            commitGate.shouldCommit(transitionId: transitionId)
        }
        retiringIssuers.remove(currentCanonical)

        switch outcome {
        case let .switched(newSession, resolvedSubject):
            // Codex P1-03 + Opus P2 #1: The service has ALREADY committed `newSession`. As long as
            // global retirement / sign-out / account deletion did NOT race, ALWAYS reconcile MainActor
            // ownership to `newSession` (even if a newer rail tap arrived right after commit) so UI,
            // CoreRequester, and KoderaSignInService can NEVER become split-brained!
            guard !signingOut, !requestingAccountDeletion, !switchCommitGate.isGlobalRetirementActive,
                  service.currentGlobalRetirementGeneration() == expectedGlobalGen else { return }
            // Synchronously invalidate all child fences & clear ALL issuer-bound in-memory state
            // BEFORE publishing the replacement owner!
            clearIssuerBoundStateBeforeOwnerPublish(rotatingSignInFence: true, preservingPendingDeepLink: false)
            let updatedSpaces = knownSpaces.map { item -> KnownSpace in
                guard item.canonicalIssuer(loopback: AppConfiguration.loopback) == targetCanonical else { return item }
                return item.with(needsReauth: false)
            }
            knownSpaces = orderKnownSpaces(updatedSpaces, loopback: AppConfiguration.loopback)
            activeSpaceKey = targetSpaceKey
            knownSpaceDirectoryCache = knownSpaceDirectoryCache.updating(
                activeIssuer: .some(targetCanonical),
                activeOrganisationId: .some(space.organisationId),
                spaces: knownSpaces,
                knownIssuers: knownSpaceDirectoryCache.knownIssuers.union([targetCanonical])
            )
            persistCurrentKnownSpaceDirectory(expectedBarrier: expectedBarrier)
            setPendingOrganisationSelection(id: space.organisationId, slug: space.slug)
            enterSession(newSession, subject: resolvedSubject)
        case .reauthRequired:
            pendingPushTap = nil
            guard canCommitSpaceTransition(
                initiatingSession: initiatingSession,
                initiatingFence: initiatingFence,
                transitionId: transitionId,
                expectedGlobalGen: expectedGlobalGen
            ) else { return }
            let updatedSpaces = knownSpaces.map { item -> KnownSpace in
                guard item.canonicalIssuer(loopback: AppConfiguration.loopback) == targetCanonical else { return item }
                return item.with(needsReauth: true)
            }
            knownSpaces = orderKnownSpaces(updatedSpaces, loopback: AppConfiguration.loopback)
            persistCurrentKnownSpaceDirectory(expectedBarrier: expectedBarrier)
            pendingReauthSpace = space.with(needsReauth: true)
            pushCoordinator.reconcileIfAuthorized { [weak self] in self?.currentPushOwnerContext() }
        case .transientStorageFailure:
            pendingPushTap = nil
            guard canCommitSpaceTransition(
                initiatingSession: initiatingSession,
                initiatingFence: initiatingFence,
                transitionId: transitionId,
                expectedGlobalGen: expectedGlobalGen
            ) else { return }
            workspaceSignOutNotice = "signin.storage"
            pushCoordinator.reconcileIfAuthorized { [weak self] in self?.currentPushOwnerContext() }
        case .superseded:
            pendingPushTap = nil
            // Race-superseded switch: do NOT mark valid spaces `needsReauth` or show re-auth sheet.
            break
        }
    }

    // MARK: - Additional Space Sign-In (While Already Signed In)

    /// Signs into an additional workspace (or re-authenticates an expired space) without clearing
    /// the active owner/workspace unless and until the new sign-in commits. Cancelling cancels ONLY
    /// this additional sign-in attempt.
    func signInAdditionalSpace(
        issuer: String,
        organisationId: String? = nil,
        organisationSlug: String? = nil,
        prompt: AuthPrompt? = nil
    ) {
        guard case .signedIn = phase,
              !signingOut, !requestingAccountDeletion, !switchCommitGate.isGlobalRetirementActive, !isAddingSpace,
              let service else { return }

        addSpaceNoticeKey = nil
        let attempt = SignInAttempt()
        additionalSignInAttempt = attempt
        isCancellingAdditionalSignIn = false
        isAddingSpace = true
        activeSpaceSwitchTask?.cancel()
        let transitionId = switchCommitGate.beginTransition()
        let expectedGlobalGen = service.currentGlobalRetirementGeneration()
        let expectedBarrier = knownSpaceDirectoryQueue?.currentBarrierGeneration()

        additionalSignInTask = Task { @MainActor [weak self] in
            guard let self else { return }
            self.pendingSpaceTransitions += 1
            defer {
                self.pendingSpaceTransitions -= 1
                self.isAddingSpace = false
                self.isCancellingAdditionalSignIn = false
            }

            // Opus P1-1: Run LeaveCallGuard verified teardown BEFORE calling `service.signIn(...)`!
            if self.voiceCallSession.isActive || self.voiceCallSession.target != nil || self.voiceCallTeardownUnresolved {
                let verified = await self.awaitVerifiedVoiceCallTeardown()
                guard verified else {
                    if self.additionalSignInAttempt === attempt {
                        self.additionalSignInAttempt = nil
                    }
                    self.addSpaceNoticeKey = "voice.error_unavailable"
                    self.workspaceSignOutNotice = "voice.error_unavailable"
                    return
                }
            }

            guard !self.signingOut, !self.requestingAccountDeletion,
                  self.switchCommitGate.shouldCommit(transitionId: transitionId),
                  service.currentGlobalRetirementGeneration() == expectedGlobalGen else {
                if self.additionalSignInAttempt === attempt {
                    self.additionalSignInAttempt = nil
                }
                return
            }

            // Pre-retirement push teardown if switching to a different issuer; restored on cancel/failure!
            let previousCanonical = self.canonicalIssuerKey(self.core?.session.issuer)
            let targetCanonical = self.canonicalIssuerKey(issuer)
            let didRetireOutgoingPush = (previousCanonical != nil && previousCanonical != targetCanonical)
            if didRetireOutgoingPush, let previousCanonical {
                self.retiringIssuers.insert(previousCanonical)
                _ = await self.pushCoordinator.retirePushForBoundary(
                    issuer: previousCanonical,
                    requester: self.core?.requester,
                    isGlobalBoundary: false,
                    hasGrantForIssuer: Self.makeHasGrantCheck(service: service)
                )
            }
            defer {
                if let previousCanonical {
                    self.retiringIssuers.remove(previousCanonical)
                }
            }

            let result: Result<Session, SignInFailure>
            do throws(SignInFailure) {
                let session = try await service.signIn(
                    issuer: issuer,
                    prompt: prompt,
                    attempt: attempt,
                    expectedGlobalRetirementGeneration: expectedGlobalGen
                )
                result = .success(session)
            } catch {
                result = .failure(error)
            }

            if self.additionalSignInAttempt === attempt,
               self.isCancellingAdditionalSignIn,
               let pendingCancel = self.additionalSignInCancelTask {
                await pendingCancel.value
            }

            let current = self.additionalSignInAttempt === attempt
            if current {
                self.additionalSignInAttempt = nil
            }
            guard current else { return }

            switch result {
            case let .success(newSession):
                guard !self.signingOut, !self.requestingAccountDeletion,
                      !self.switchCommitGate.isGlobalRetirementActive,
                      service.currentGlobalRetirementGeneration() == expectedGlobalGen else { return }
                // Synchronously clear all previous issuer-bound state & invalidate old CoreRequester
                // BEFORE any further `await` (e.g. `authenticatedSubject()`).
                self.clearIssuerBoundStateBeforeOwnerPublish(rotatingSignInFence: true, preservingPendingDeepLink: false)
                self.core = nil

                let subject = await service.authenticatedSubject()
                guard !self.signingOut, !self.requestingAccountDeletion,
                      !self.switchCommitGate.isGlobalRetirementActive,
                      service.currentGlobalRetirementGeneration() == expectedGlobalGen else { return }

                if let orgId = organisationId {
                    self.clearWorkspaceTombstone(organisationId: orgId, issuer: newSession.issuer)
                    if let subject {
                        try? self.sessionVault.reopenWorkspace(
                            issuer: newSession.issuer,
                            subject: subject,
                            organisationId: orgId
                        )
                    }
                }
                if let canonical = self.canonicalIssuerKey(newSession.issuer) {
                    self.pendingFailedIssuerOidcCleanups.remove(canonical)
                    self.pendingFailedIssuerVaultCleanups.remove(canonical)
                    self.pendingFailedIssuerNotificationCleanups.remove(canonical)
                    self.savePendingFailedIssuerCleanups()
                    self.knownSpaceDirectoryCache = self.knownSpaceDirectoryCache.updating(
                        activeIssuer: .some(canonical),
                        activeOrganisationId: .some(organisationId),
                        knownIssuers: self.knownSpaceDirectoryCache.knownIssuers.union([canonical])
                    )
                    let updatedSpaces = self.knownSpaces.map { item -> KnownSpace in
                        guard item.canonicalIssuer(loopback: AppConfiguration.loopback) == canonical else { return item }
                        return item.with(needsReauth: false)
                    }
                    self.knownSpaces = orderKnownSpaces(updatedSpaces, loopback: AppConfiguration.loopback)
                    self.persistCurrentKnownSpaceDirectory(expectedBarrier: expectedBarrier)
                }
                self.isPresentingAddSpaceSheet = false
                self.pendingReauthSpace = nil
                self.addSpaceNoticeKey = nil
                self.setPendingOrganisationSelection(id: organisationId, slug: organisationSlug)
                self.enterSession(newSession, subject: subject)
            case let .failure(failure):
                // Preserve active signed-in owner/workspace completely untouched on cancel or failure
                // and restore push registration if pre-retired before the sign-in sheet!
                if let previousCanonical {
                    self.retiringIssuers.remove(previousCanonical)
                }
                if didRetireOutgoingPush {
                    self.pushCoordinator.reconcileIfAuthorized { [weak self] in self?.currentPushOwnerContext() }
                }
                switch failure {
                case .cancelled:
                    self.addSpaceNoticeKey = "signin.cancelled"
                case .untrustedIssuer:
                    self.addSpaceNoticeKey = "signin.untrusted"
                case .identityUnavailable:
                    self.addSpaceNoticeKey = "signin.unavailable"
                case .refused:
                    self.addSpaceNoticeKey = "signin.refused"
                case .storage, .sessionNotWiped:
                    self.addSpaceNoticeKey = "signin.storage"
                case .notConfigured:
                    self.addSpaceNoticeKey = "login.unavailable"
                case .inProgress:
                    break
                }
            }
        }
    }

    /// Cancels ONLY the in-flight additional-space sign-in attempt, preserving the active owner/workspace.
    func cancelAdditionalSignIn() {
        guard isAddingSpace, !isCancellingAdditionalSignIn,
              let service, let attempt = additionalSignInAttempt else { return }
        isCancellingAdditionalSignIn = true
        additionalSignInCancelTask = Task { @MainActor [weak self] in
            let cancelled = await service.cancelSignIn(attempt)
            guard let self, self.additionalSignInAttempt === attempt else { return }
            self.isCancellingAdditionalSignIn = false
            guard cancelled else { return }
            self.additionalSignInAttempt = nil
            self.isAddingSpace = false
            self.addSpaceNoticeKey = "signin.cancelled"
        }
    }

    // MARK: - Durable Global Retirement Marker & Fail-Closed Cold Recovery

    func persistGlobalRetirementMarker(activeIssuer: String?) {
        var issuers = Set<String>()
        var orgIssuers: [String: Set<String>] = [:]

        if let active = canonicalIssuerKey(activeIssuer) {
            issuers.insert(active)
            if let activeOrg = loadedOrganisationIdForMultiSpace {
                orgIssuers[activeOrg, default: []].insert(active)
            }
        }
        for known in knownSpaceDirectoryCache.knownIssuers {
            if let canonical = canonicalIssuerKey(known) { issuers.insert(canonical) }
        }
        for space in knownSpaces {
            if let canonical = space.canonicalIssuer(loopback: AppConfiguration.loopback) {
                issuers.insert(canonical)
                orgIssuers[space.organisationId, default: []].insert(canonical)
            }
        }
        if let issuerStore {
            for stored in issuerStore.storedIssuers() {
                if let canonical = canonicalIssuerKey(stored) { issuers.insert(canonical) }
            }
        }
        issuers.formUnion(pendingFailedIssuerOidcCleanups)
        issuers.formUnion(pendingFailedIssuerVaultCleanups)

        let marker = GlobalRetirementMarker(
            issuers: issuers.sorted(),
            orgIssuers: orgIssuers.mapValues { $0.sorted() }
        )
        if let data = try? JSONEncoder().encode(marker) {
            defaults.set(data, forKey: Self.globalRetirementMarkerKey)
        }
    }

    func loadGlobalRetirementMarker() -> GlobalRetirementMarker? {
        guard let data = defaults.data(forKey: Self.globalRetirementMarkerKey) else { return nil }
        return try? JSONDecoder().decode(GlobalRetirementMarker.self, from: data)
    }

    func clearGlobalRetirementMarker() {
        defaults.removeObject(forKey: Self.globalRetirementMarkerKey)
    }

    /// Cold-launch fail-closed recovery for an interrupted global sign-out or account deletion.
    /// Returns `true` ONLY when every issuer grant, every vault slot (KDV2 + KDV1), and the
    /// confidential trust store are confirmed wiped.
    func recoverGlobalRetirement(marker: GlobalRetirementMarker, service: any SignInService) async -> Bool {
        switchCommitGate.beginGlobalRetirement()
        let initialClaim = pushCoordinator.claimSharedNotificationSessionsForSignOut(issuer: nil)
        let sharedCleared = await pushCoordinator.retirePushForBoundary(
            issuer: nil,
            requester: nil,
            isGlobalBoundary: true,
            initialClaimedSessions: initialClaim.claimed,
            hasGrantForIssuer: Self.makeHasGrantCheck(service: service)
        )
        service.beginGlobalSignOut(retiringOwner: nil)
        knownSpaceDirectoryQueue?.raiseSignOutDeletionBarrier()
        await knownSpaceDirectoryQueue?.drainBarrier()

        let oidcWiped = await service.signOutAllStrict()
        var vaultOk = true
        do {
            try sessionVault.retireSessions(issuer: nil) {}
            try confidentialTrustStoreWipe()
            defaults.removeObject(forKey: Self.trustStoreUnwipedDefaultsKey)
        } catch {
            vaultOk = false
        }

        // Fail-closed check: refuse to clear global retirement marker if ANY vault, grant, or shared
        // notification session record remains!
        let remainingVaults = (try? sessionVault.hasAnyStoredSessions()) ?? true
        let remainingGrants = issuerStore?.hasAnyStoredGrant() ?? false
        let remainingSharedNotifications = pushCoordinator.hasSurvivingSharedNotificationRecords()
        if oidcWiped && vaultOk && initialClaim.ok && sharedCleared
            && !remainingVaults && !remainingGrants && !remainingSharedNotifications {
            finalizeGlobalRetirementSuccess()
            return true
        }
        return false
    }

    /// Retries any independently tracked failed per-issuer OIDC and vault cleanups from scoped sign-outs.
    func retryPendingFailedIssuerCleanups() async {
        let liveCanonical = canonicalIssuerKey(core?.session.issuer)
        let liveRecordKey: String? = {
            guard let liveCanonical, let liveSubject = vaultSubject,
                  let liveOrigin = activeMatrixSession?.homeserverOrigin else { return nil }
            return NotificationSessionRecord.makeRecordKey(
                canonicalIssuer: liveCanonical,
                subject: liveSubject,
                homeserverOrigin: liveOrigin
            )
        }()

        for recordKey in pendingFailedRecordKeyNotificationCleanups.sorted() {
            if recordKey == liveRecordKey {
                pendingFailedRecordKeyNotificationCleanups.remove(recordKey)
                continue
            }
            let cleared = await pushCoordinator.retireNotificationRecordKey(recordKey)
            if cleared {
                pendingFailedRecordKeyNotificationCleanups.remove(recordKey)
            }
        }

        guard let service else {
            savePendingFailedIssuerCleanups()
            return
        }

        for issuer in pendingFailedIssuerOidcCleanups.sorted() {
            // `retryPendingRetireIssuer` ONLY wipes issuers still queued in `pendingRetireIssuers`
            // and NEVER deletes a freshly reauthenticated grant!
            if await service.retryPendingRetireIssuer(issuer) {
                pendingFailedIssuerOidcCleanups.remove(issuer)
            }
        }

        for issuer in pendingFailedIssuerVaultCleanups.sorted() {
            if issuer == liveCanonical {
                // Reauthenticated and currently live: do not wipe the active replacement session's vault!
                pendingFailedIssuerVaultCleanups.remove(issuer)
                continue
            }
            if await service.hasStoredGrant(issuer: issuer) {
                // Freshly reauthenticated sibling grant exists: do not wipe its vault.
                pendingFailedIssuerVaultCleanups.remove(issuer)
                continue
            }
            do {
                try sessionVault.retireSessions(issuer: issuer) {}
                pendingFailedIssuerVaultCleanups.remove(issuer)
            } catch {
                // Keep tracked until vault cleanup succeeds.
            }
        }

        for issuer in pendingFailedIssuerNotificationCleanups.sorted() {
            if issuer == liveCanonical {
                pendingFailedIssuerNotificationCleanups.remove(issuer)
                continue
            }
            let cleared = await pushCoordinator.retirePushForBoundary(
                issuer: issuer,
                requester: nil,
                isGlobalBoundary: false,
                hasGrantForIssuer: Self.makeHasGrantCheck(service: service)
            )
            if cleared {
                pendingFailedIssuerNotificationCleanups.remove(issuer)
            }
        }

        savePendingFailedIssuerCleanups()
    }
}
