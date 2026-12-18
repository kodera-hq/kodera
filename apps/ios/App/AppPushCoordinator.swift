import Foundation
import KoderaAuth
import KoderaClient
import KoderaDomain
import KoderaNotificationSession
import UIKit
import UserNotifications

enum PushAuthorizationState: Equatable, Sendable {
    case notDetermined
    case denied
    case authorized
}

/// Injectable platform bridge around `UNUserNotificationCenter` and `UIApplication` remote registration.
protocol PushNotificationCenterBridge: Sendable {
    func authorizationStatus() async -> PushAuthorizationState
    func requestAuthorization() async -> Bool
    @MainActor func registerForRemoteNotifications()
    @MainActor func unregisterForRemoteNotifications()
    @MainActor func clearDeliveredNotificationsAndBadge()
}

struct SystemPushNotificationCenterBridge: PushNotificationCenterBridge {
    func authorizationStatus() async -> PushAuthorizationState {
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        switch settings.authorizationStatus {
        case .authorized, .provisional, .ephemeral:
            return .authorized
        case .denied:
            return .denied
        case .notDetermined:
            return .notDetermined
        @unknown default:
            return .denied
        }
    }

    func requestAuthorization() async -> Bool {
        (try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .badge, .sound])) ?? false
    }

    @MainActor func registerForRemoteNotifications() {
        UIApplication.shared.registerForRemoteNotifications()
    }

    @MainActor func unregisterForRemoteNotifications() {
        UIApplication.shared.unregisterForRemoteNotifications()
    }

    @MainActor func clearDeliveredNotificationsAndBadge() {
        UNUserNotificationCenter.current().removeAllDeliveredNotifications()
        if #available(iOS 17.0, *) {
            UNUserNotificationCenter.current().setBadgeCount(0) { _ in }
        } else {
            UIApplication.shared.applicationIconBadgeNumber = 0
        }
    }
}

/// Safe default for hosted tests so unit tests never trigger live system permission sheets or APNs calls.
struct NoOpPushNotificationCenterBridge: PushNotificationCenterBridge {
    func authorizationStatus() async -> PushAuthorizationState { .denied }
    func requestAuthorization() async -> Bool { false }
    @MainActor func registerForRemoteNotifications() {}
    @MainActor func unregisterForRemoteNotifications() {}
    @MainActor func clearDeliveredNotificationsAndBadge() {}
}

/// Validated opaque tap target parsed from a user-tapped notification's `userInfo`.
struct PushTapTarget: Equatable, Sendable {
    let canonicalIssuer: String?
    let organisationId: String?
    let roomId: String
    let eventId: String?
    let channelId: String?
    let isDirect: Bool?

    static func parse(userInfo: [AnyHashable: Any], loopback: LoopbackPolicy = AppConfiguration.loopback) -> PushTapTarget? {
        let routingRoom = userInfo[Dec3ApnsPayloadParser.routingRoomIdKey] as? String
        let fallbackRoom = userInfo["room_id"] as? String
        guard let rawRoom = routingRoom ?? fallbackRoom,
              Dec3ApnsPayloadParser.validRoomId(rawRoom) else {
            return nil
        }

        let rawEvent = (userInfo[Dec3ApnsPayloadParser.routingEventIdKey] as? String)
            ?? (userInfo["event_id"] as? String)
        let eventId: String? = rawEvent.flatMap { Dec3ApnsPayloadParser.validEventId($0) ? $0 : nil }

        let rawOrg = userInfo[Dec3ApnsPayloadParser.routingOrganisationIdKey] as? String
        let orgId: String? = rawOrg.flatMap {
            let lower = $0.lowercased()
            return TrustPolicy.canonicalNonNilUUID(lower) ? lower : nil
        }

        let rawChannel = userInfo[Dec3ApnsPayloadParser.routingChannelIdKey] as? String
        let channelId: String? = rawChannel.flatMap {
            let lower = $0.lowercased()
            return TrustPolicy.canonicalNonNilUUID(lower) ? lower : nil
        }

        let rawIssuer = userInfo[Dec3ApnsPayloadParser.routingCanonicalIssuerKey] as? String
        let canonicalIssuer: String? = rawIssuer.flatMap { candidate in
            let hint = NotificationRoomHint(
                canonicalIssuer: candidate,
                organisationId: orgId ?? "11111111-1111-4111-8111-111111111111",
                isConfidential: false,
                isDirect: false
            )
            return hint.isValid(loopback: loopback) ? candidate : nil
        }

        let isDirect: Bool?
        if let flag = userInfo[Dec3ApnsPayloadParser.routingIsDirectKey] as? String {
            isDirect = (flag == "1")
        } else {
            isDirect = nil
        }

        return PushTapTarget(
            canonicalIssuer: canonicalIssuer,
            organisationId: orgId,
            roomId: rawRoom,
            eventId: eventId,
            channelId: channelId,
            isDirect: isDirect
        )
    }
}

/// Snapshot of an active Matrix pusher registered on a homeserver for rollback/displacement cleanup.
struct ActiveMatrixPusherState: Equatable, Sendable {
    let homeserverOrigin: String
    let pushkey: String
    let appId: String
    let accessToken: String
    let organisationId: String
    let canonicalIssuer: String
}

/// Snapshot of the currently active signed-in push owner.
struct PushOwnerContext: Sendable {
    let canonicalIssuer: String
    let organisationId: String
    let coreApiOrigin: String
    let requester: CoreRequester
    let matrixSession: PersistedMatrixSession?
    let roomHints: [String: NotificationRoomHint]
}

/// Coordinates iOS APNs permission policy, Core `0.77.0` APNs subscriptions, Matrix `/pushers/set`,
/// `PushCleanupStore` supersession & replay, and `IC-9` / `IC-10` shared Keychain synchronization.
///
/// All lifecycle mutations are generation-fenced and serialized FIFO so token rotations,
/// space switches, Matrix session establishments, and sign-out teardowns cannot race.
@MainActor
final class AppPushCoordinator {
    // Explicit release references so the `App/` dead-key resource gate admits both NSE/APNs copy keys.
    static let genericMessageCopyKey = "push.new_message"
    static let confidentialMessageCopyKey = "push.new_confidential_message"

    static let lastPermissionRefusalKey = "io.kodera.app.push.last_permission_refusal_s"
    static let refusalCooldownSeconds: TimeInterval = 7 * 24 * 60 * 60

    #if DEBUG
    static let compiledApnsEnvironment: ApnsEnvironment = .sandbox
    #else
    static let compiledApnsEnvironment: ApnsEnvironment = .production
    #endif

    let notificationSessionStore: any NotificationSessionStore
    let cleanupStore: PushCleanupStore
    private let bridge: any PushNotificationCenterBridge
    private let defaults: UserDefaults
    private let deviceIdDefaultsKey: String
    private let apnsEnvironment: ApnsEnvironment
    private let loopback: LoopbackPolicy
    private let matrixProtocolClass: URLProtocol.Type?
    private let clock: @Sendable () -> Date

    private(set) var apnsDeviceToken: String?
    private(set) var activeMatrixPusher: ActiveMatrixPusherState?
    private(set) var activeCoreRegistration: (issuer: String, deviceId: String, token: String)?
    private(set) var lifecycleGeneration: UInt64 = 0
    private var promptInFlight = false
    private var serialQueueTail: Task<Void, Never>?

    init(
        defaults: UserDefaults,
        deviceIdDefaultsKey: String,
        notificationSessionStore: any NotificationSessionStore = SharedNotificationKeychainStore(loopback: AppConfiguration.loopback),
        cleanupStore: PushCleanupStore = PushCleanupStore(loopback: AppConfiguration.loopback),
        bridge: any PushNotificationCenterBridge = SystemPushNotificationCenterBridge(),
        apnsEnvironment: ApnsEnvironment = AppPushCoordinator.compiledApnsEnvironment,
        loopback: LoopbackPolicy = AppConfiguration.loopback,
        matrixProtocolClass: URLProtocol.Type? = nil,
        clock: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.defaults = defaults
        self.deviceIdDefaultsKey = deviceIdDefaultsKey
        self.notificationSessionStore = notificationSessionStore
        self.cleanupStore = cleanupStore
        self.bridge = bridge
        self.apnsEnvironment = apnsEnvironment
        self.loopback = loopback
        self.matrixProtocolClass = matrixProtocolClass
        self.clock = clock
    }

    /// Stable canonical non-nil UUID device ID reserved and persisted BEFORE Core `PUT`.
    func reserveOrLoadDeviceId() -> String {
        if let existing = defaults.string(forKey: deviceIdDefaultsKey),
           TrustPolicy.canonicalNonNilUUID(existing) {
            return existing
        }
        let fresh = UUID().uuidString.lowercased()
        defaults.set(fresh, forKey: deviceIdDefaultsKey)
        return fresh
    }

    func existingDeviceId() -> String? {
        guard let existing = defaults.string(forKey: deviceIdDefaultsKey),
              TrustPolicy.canonicalNonNilUUID(existing) else { return nil }
        return existing
    }

    /// Prompts for notification permission ONLY after opening the first channel, with a
    /// 7-day clock-rollback-safe refusal cooldown. Reconciles registration immediately if authorized.
    func requestAuthorizationAfterFirstChannelIfNeeded(ownerProvider: @escaping @MainActor () -> PushOwnerContext?) {
        guard !promptInFlight else { return }
        promptInFlight = true
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.promptInFlight = false }
            let status = await self.bridge.authorizationStatus()
            switch status {
            case .authorized:
                self.bridge.registerForRemoteNotifications()
                self.scheduleReconcile(ownerProvider: ownerProvider)
            case .denied:
                return
            case .notDetermined:
                let now = self.clock().timeIntervalSince1970
                let lastRefusal = self.defaults.double(forKey: Self.lastPermissionRefusalKey)
                if lastRefusal > 0 {
                    if now < lastRefusal {
                        // Clock rolled backward: clamp refusal timestamp to `now` so cooldown stays bounded to 7 days.
                        self.defaults.set(now, forKey: Self.lastPermissionRefusalKey)
                        return
                    }
                    if (now - lastRefusal) < Self.refusalCooldownSeconds {
                        return
                    }
                }
                let granted = await self.bridge.requestAuthorization()
                if granted {
                    self.defaults.removeObject(forKey: Self.lastPermissionRefusalKey)
                    self.bridge.registerForRemoteNotifications()
                    self.scheduleReconcile(ownerProvider: ownerProvider)
                } else {
                    self.defaults.set(self.clock().timeIntervalSince1970, forKey: Self.lastPermissionRefusalKey)
                }
            }
        }
    }

    /// Idempotent registration reconciliation on `SignedIn`, space switch, or foreground return
    /// whenever notification authorization is already granted.
    func reconcileIfAuthorized(ownerProvider: @escaping @MainActor () -> PushOwnerContext?) {
        Task { @MainActor [weak self] in
            guard let self else { return }
            let status = await self.bridge.authorizationStatus()
            guard status == .authorized else { return }
            self.bridge.registerForRemoteNotifications()
            self.scheduleReconcile(ownerProvider: ownerProvider)
        }
    }

    /// Handles a fresh APNs device token hex string delivered by `UIApplicationDelegate`.
    func didReceiveApnsToken(_ hexToken: String, ownerProvider: @escaping @MainActor () -> PushOwnerContext?) {
        guard ApnsPushSubscriptionPayload.isValidApnsToken(hexToken) else { return }
        if apnsDeviceToken != hexToken {
            apnsDeviceToken = hexToken
            lifecycleGeneration &+= 1
        }
        scheduleReconcile(ownerProvider: ownerProvider)
    }

    /// Synchronizes the active workspace's Matrix notification session (`role == .notifications`)
    /// and bounded opaque room hints into the shared Keychain (`IC-9`).
    func syncNotificationSession(owner: PushOwnerContext?) {
        guard let owner, let session = owner.matrixSession else { return }
        guard let record = try? NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: session.homeserverOrigin,
            accessToken: session.accessToken,
            refreshToken: nil,
            deviceId: session.deviceId,
            canonicalIssuer: owner.canonicalIssuer,
            organisationId: owner.organisationId,
            claimedForSignOut: false,
            claimNonce: nil,
            roomHints: owner.roomHints
        ) else { return }
        try? notificationSessionStore.save(record)
    }

    /// Serialized reconciliation when an active (non-maintenance) Matrix session is established.
    func onActiveMatrixSessionEstablished(ownerProvider: @escaping @MainActor () -> PushOwnerContext?) {
        if let owner = ownerProvider() {
            syncNotificationSession(owner: owner)
        }
        scheduleReconcile(ownerProvider: ownerProvider)
    }

    /// Enqueues serialized Core APNs PUT + Matrix `/pushers/set` reconciliation.
    func scheduleReconcile(ownerProvider: @escaping @MainActor () -> PushOwnerContext?) {
        let expectedGen = lifecycleGeneration
        enqueueSerialized { [weak self] in
            guard let self, self.lifecycleGeneration == expectedGen else { return }
            guard let owner = ownerProvider() else { return }
            self.syncNotificationSession(owner: owner)

            guard let token = self.apnsDeviceToken,
                  let payload = try? ApnsPushSubscriptionPayload(
                    token: token,
                    appId: ApnsPushSubscriptionPayload.defaultAppId,
                    apnsEnvironment: self.apnsEnvironment
                  ) else { return }

            let deviceId = self.reserveOrLoadDeviceId()
            let needsCorePut = self.activeCoreRegistration?.issuer != owner.canonicalIssuer
                || self.activeCoreRegistration?.deviceId != deviceId
                || self.activeCoreRegistration?.token != token

            if needsCorePut {
                let coordinator = PushWakeupCoordinator(requester: owner.requester)
                do {
                    try await coordinator.registerApnsSubscription(deviceId: deviceId, payload: payload)
                    guard self.lifecycleGeneration == expectedGen else { return }
                    self.activeCoreRegistration = (owner.canonicalIssuer, deviceId, token)
                    // Supersede any deferred Core DELETE obligation for this now-active (issuer, deviceId).
                    self.cleanupStore.supersedeCoreCleanup(issuer: owner.canonicalIssuer, coreDeviceId: deviceId)
                } catch {
                    return
                }
            }

            guard self.lifecycleGeneration == expectedGen else { return }
            guard let matrixSession = owner.matrixSession,
                  let gatewayURL = ApnsPushSubscriptionPayload.matrixGatewayURL(
                    fromCoreApiOrigin: owner.coreApiOrigin,
                    loopback: self.loopback
                  ) else { return }

            let language = Locale.preferredLanguages.first?.prefix(2).lowercased() ?? "en"
            let registration = MatrixPusherRegistration(
                pushKey: token,
                gateway: gatewayURL,
                appId: ApnsPushSubscriptionPayload.defaultAppId,
                appName: "Kodera",
                deviceName: "iOS",
                language: language,
                organisationId: owner.organisationId
            )

            let samePusher = self.activeMatrixPusher?.homeserverOrigin == matrixSession.homeserverOrigin
                && self.activeMatrixPusher?.pushkey == token
                && self.activeMatrixPusher?.appId == registration.appId
                && self.activeMatrixPusher?.organisationId == owner.organisationId

            if !samePusher {
                let ok = await MatrixRoomClient.setPusherStandalone(
                    registration,
                    homeserverOrigin: matrixSession.homeserverOrigin,
                    matrixAccessToken: matrixSession.accessToken,
                    loopback: self.loopback,
                    protocolClass: self.matrixProtocolClass
                )
                guard ok, self.lifecycleGeneration == expectedGen else { return }

                let displaced = self.activeMatrixPusher
                self.activeMatrixPusher = ActiveMatrixPusherState(
                    homeserverOrigin: matrixSession.homeserverOrigin,
                    pushkey: token,
                    appId: registration.appId,
                    accessToken: matrixSession.accessToken,
                    organisationId: owner.organisationId,
                    canonicalIssuer: owner.canonicalIssuer
                )

                // #528 r7 invariant: supersede any stale pending cleanup for the newly confirmed pusher B
                // BEFORE enqueuing/replaying cleanup for any displaced prior pusher A!
                self.cleanupStore.supersedeMatrixCleanup(
                    homeserverOrigin: matrixSession.homeserverOrigin,
                    pushkey: token,
                    appId: registration.appId
                )

                if let displaced,
                   (displaced.homeserverOrigin != matrixSession.homeserverOrigin || displaced.pushkey != token) {
                    let displacedCleanup = PendingPushCleanup(
                        appId: displaced.appId,
                        pushkey: displaced.pushkey,
                        coreDeviceId: nil,
                        issuer: displaced.canonicalIssuer,
                        organisationId: displaced.organisationId,
                        matrixHomeserverOrigin: displaced.homeserverOrigin,
                        matrixAccessToken: displaced.accessToken,
                        corePending: false,
                        matrixPending: true
                    )
                    try? self.cleanupStore.enqueue(displacedCleanup)
                    _ = await self.replayPendingCleanupsNow(requester: nil, activeIssuer: owner.canonicalIssuer)
                }
            }
        }
    }

    /// Synchronous `IC-10` claim-before-sign-out fence!
    /// Call synchronously BEFORE retiring OIDC grants or Matrix devices on sign-out, workspace sign-out,
    /// cross-issuer switch, or account deletion.
    func claimSharedNotificationSessionsForSignOut(issuer: String?) {
        lifecycleGeneration &+= 1
        _ = try? notificationSessionStore.claimForSignOut(issuer: issuer, nonce: UUID().uuidString.lowercased())
    }

    /// Pre-retirement teardown: runs `IC-10` claim, persists durable cleanup obligations, replays Core
    /// `DELETE` + Matrix `kind: null` BEFORE the caller retires OIDC tokens, and clears shared Keychain.
    func retirePushForBoundary(
        issuer: String?,
        requester: CoreRequester?,
        isGlobalBoundary: Bool
    ) async {
        // 1. Fence in-flight registrations and atomically claim IC-10 shared session(s).
        claimSharedNotificationSessionsForSignOut(issuer: isGlobalBoundary ? nil : issuer)

        // 2. Capture active obligations & persist to durable cleanup store BEFORE network teardown.
        let deviceId = activeCoreRegistration?.deviceId ?? existingDeviceId()
        let matrix = activeMatrixPusher
        let shouldRetireCore = deviceId != nil && (isGlobalBoundary || issuer == nil || activeCoreRegistration?.issuer == issuer)
        let shouldRetireMatrix = matrix != nil && (isGlobalBoundary || issuer == nil || matrix?.canonicalIssuer == issuer)

        if shouldRetireCore || shouldRetireMatrix {
            let pushkey = matrix?.pushkey ?? apnsDeviceToken ?? deviceId ?? "unknown"
            let cleanup = PendingPushCleanup(
                appId: matrix?.appId ?? ApnsPushSubscriptionPayload.defaultAppId,
                pushkey: pushkey,
                coreDeviceId: shouldRetireCore ? deviceId : nil,
                issuer: issuer ?? activeCoreRegistration?.issuer ?? matrix?.canonicalIssuer,
                organisationId: matrix?.organisationId,
                matrixHomeserverOrigin: shouldRetireMatrix ? matrix?.homeserverOrigin : nil,
                matrixAccessToken: shouldRetireMatrix ? matrix?.accessToken : nil,
                corePending: shouldRetireCore,
                matrixPending: shouldRetireMatrix
            )
            try? cleanupStore.enqueue(cleanup)
        }

        if shouldRetireCore { activeCoreRegistration = nil }
        if shouldRetireMatrix { activeMatrixPusher = nil }

        // 3. Serialize behind any in-flight registration task, then replay cleanups while tokens still live.
        await awaitPendingQueue()
        _ = await replayPendingCleanupsNow(requester: requester, activeIssuer: issuer)

        // 4. Clear shared NSE Keychain store and local badge/notifications on global boundary.
        if isGlobalBoundary || issuer == nil {
            try? notificationSessionStore.clearAll()
            defaults.removeObject(forKey: deviceIdDefaultsKey)
            bridge.clearDeliveredNotificationsAndBadge()
        } else if let issuer {
            try? notificationSessionStore.clear(issuer: issuer)
        }
    }

    /// Replays all pending Core + Matrix push cleanups using the supplied requester (if matching issuer).
    @discardableResult
    func replayPendingCleanupsNow(requester: CoreRequester?, activeIssuer: String?) async -> Bool {
        guard cleanupStore.hasPending() else { return true }
        let loopback = self.loopback
        let protocolClass = self.matrixProtocolClass
        return await cleanupStore.replay(
            deleteCore: { entry in
                guard let deviceId = entry.coreDeviceId else { return true }
                guard let requester, !requester.isInvalidated else { return false }
                if let entryIssuer = entry.issuer, let activeIssuer, entryIssuer != activeIssuer {
                    return false
                }
                do {
                    try await PushWakeupCoordinator(requester: requester).revokeOnSignOut(deviceId: deviceId)
                    return true
                } catch PushWakeupFailure.forbidden, PushWakeupFailure.signedOut, PushWakeupFailure.signedOutNotWiped {
                    return true
                } catch {
                    return false
                }
            },
            deleteMatrix: { entry in
                guard let origin = entry.matrixHomeserverOrigin,
                      let token = entry.matrixAccessToken else { return true }
                return await MatrixRoomClient.deletePusherStandalone(
                    homeserverOrigin: origin,
                    matrixAccessToken: token,
                    pushKey: entry.pushkey,
                    appId: entry.appId,
                    loopback: loopback,
                    protocolClass: protocolClass
                )
            }
        )
    }

    /// Reinstall / first-launch wipe: clears shared NSE Keychain, cleanup store, and local refusal state.
    func wipeAllForNewInstall() {
        lifecycleGeneration &+= 1
        activeCoreRegistration = nil
        activeMatrixPusher = nil
        try? notificationSessionStore.clearAll()
        try? cleanupStore.wipeAll()
        defaults.removeObject(forKey: deviceIdDefaultsKey)
        defaults.removeObject(forKey: Self.lastPermissionRefusalKey)
    }

    func hasPendingCleanups() -> Bool {
        cleanupStore.hasPending()
    }

    private func enqueueSerialized(_ work: @escaping @MainActor () async -> Void) {
        let previous = serialQueueTail
        let next = Task { @MainActor in
            await previous?.value
            await work()
        }
        serialQueueTail = next
    }

    func awaitPendingQueue() async {
        await serialQueueTail?.value
    }
}

extension AppSessionModel {
    func handleApnsDeviceToken(_ hexToken: String) {
        pushCoordinator.didReceiveApnsToken(hexToken) { [weak self] in
            self?.currentPushOwnerContext()
        }
    }

    func handleSilentPushBackgroundWakeup() async -> Bool {
        guard case .signedIn = phase, let core else { return false }
        let page = try? await core.pushWakeup.fetchNotificationInbox(limit: 20)
        return page != nil
    }

    func currentPushOwnerContext() -> PushOwnerContext? {
        guard case let .signedIn(session) = phase,
              !signingOut,
              !requestingAccountDeletion,
              !switchCommitGate.isGlobalRetirementActive,
              let core,
              !core.requester.isInvalidated,
              let coreOrigin = configuration.coreApiOrigin,
              let canonical = canonicalIssuerKey(session.issuer),
              let orgId = loadedOrganisationIdForMultiSpace ?? activeVaultOrganisationId else {
            return nil
        }
        let hints = buildCurrentNotificationRoomHints(canonicalIssuer: canonical, organisationId: orgId)
        return PushOwnerContext(
            canonicalIssuer: canonical,
            organisationId: orgId,
            coreApiOrigin: coreOrigin,
            requester: core.requester,
            matrixSession: activeMatrixSession,
            roomHints: hints
        )
    }

    func buildCurrentNotificationRoomHints(
        canonicalIssuer: String,
        organisationId: String
    ) -> [String: NotificationRoomHint] {
        var hints: [String: NotificationRoomHint] = [:]

        // 1. Observed channel room IDs from active syncs (opaque IDs + confidentiality boolean only).
        for (roomId, info) in observedChannelRoomIds {
            guard hints.count < NotificationSessionRecord.maxRoomHints else { break }
            let boundaryProtected = confidentialBoundaryTracker
                .isProtected(organisationId: organisationId, channelId: info.channelId)
            let isConfidential = info.isConfidential || boundaryProtected
            hints[roomId] = NotificationRoomHint(
                canonicalIssuer: canonicalIssuer,
                organisationId: organisationId,
                channelId: info.channelId,
                isConfidential: isConfidential,
                isDirect: false
            )
        }

        // 2. Direct message summaries (opaque room IDs + confidentiality boolean only — zero titles/names!).
        for summary in directMessagesController.summaries {
            guard hints.count < NotificationSessionRecord.maxRoomHints else { break }
            if hints[summary.roomId] != nil { continue }
            let protected = summary.isConfidential || isDirectRoomProtected(organisationId: organisationId, roomId: summary.roomId)
            hints[summary.roomId] = NotificationRoomHint(
                canonicalIssuer: canonicalIssuer,
                organisationId: organisationId,
                channelId: nil,
                isConfidential: protected,
                isDirect: true
            )
        }

        return hints
    }

    func recordObservedChannelRoom(
        roomId: String,
        channelId: String,
        organisationId: String,
        isConfidential: Bool
    ) {
        guard Dec3ApnsPayloadParser.validRoomId(roomId),
              TrustPolicy.canonicalNonNilUUID(channelId),
              loadedOrganisationIdForMultiSpace == organisationId else { return }
        let existing = observedChannelRoomIds[roomId]
        let mergedConfidential = (existing?.isConfidential ?? false) || isConfidential
        if existing?.channelId != channelId || existing?.isConfidential != mergedConfidential {
            observedChannelRoomIds[roomId] = (channelId: channelId, isConfidential: mergedConfidential)
            pushCoordinator.syncNotificationSession(owner: currentPushOwnerContext())
        }
    }

    /// Foreground suppression: suppresses banner/sound ONLY when actively viewing the matching
    /// `(canonicalIssuer, organisationId, channelId/roomId)` in the foreground.
    func shouldSuppressForegroundNotification(for target: PushTapTarget) -> Bool {
        guard isSceneVisible, isForegroundActive,
              case let .signedIn(session) = phase,
              let activeIssuer = canonicalIssuerKey(session.issuer),
              let scope = activeChannelScope else {
            return false
        }
        if let targetIssuer = target.canonicalIssuer, targetIssuer != activeIssuer {
            return false
        }
        if let targetOrg = target.organisationId, targetOrg != scope.organisationId.lowercased() {
            return false
        }
        if scope.isDirectMessage {
            return scope.directRoomId == target.roomId
        }
        if let targetChannel = target.channelId, targetChannel == scope.channelId.lowercased() {
            return true
        }
        if let observed = observedChannelRoomIds[target.roomId],
           observed.channelId.lowercased() == scope.channelId.lowercased() {
            return true
        }
        return false
    }

    func handleNotificationTap(userInfo: [AnyHashable: Any]) {
        guard let target = PushTapTarget.parse(userInfo: userInfo) else { return }
        handleValidatedPushTap(target)
    }

    func handleValidatedPushTap(_ target: PushTapTarget) {
        pendingPushTap = target
        consumePendingPushTap()
    }

    /// Routes a tapped notification through `AppSessionModel` + `AppRouter`, preserving multi-space
    /// switching and `LeaveCallGuard`.
    func consumePendingPushTap() {
        guard let target = pendingPushTap,
              case let .signedIn(session) = phase,
              !signingOut,
              !requestingAccountDeletion,
              !switchCommitGate.isGlobalRetirementActive else { return }

        let activeIssuer = canonicalIssuerKey(session.issuer)
        let loadedOrgId = loadedOrganisationIdForMultiSpace?.lowercased()

        // Cross-space tap routing: switch through `switchToSpace` so `LeaveCallGuard` is enforced!
        if let targetOrg = target.organisationId {
            let issuerDiffers = target.canonicalIssuer != nil && target.canonicalIssuer != activeIssuer
            let orgDiffers = loadedOrgId != nil && loadedOrgId != targetOrg
            if issuerDiffers || orgDiffers {
                guard let matchingSpace = knownSpaces.first(where: { space in
                    guard space.organisationId.lowercased() == targetOrg else { return false }
                    if let wantedIssuer = target.canonicalIssuer {
                        return space.canonicalIssuer(loopback: AppConfiguration.loopback) == wantedIssuer
                    }
                    return true
                }) else {
                    pendingPushTap = nil
                    return
                }
                switchToSpace(matchingSpace)
                return
            }
        }

        guard case .loaded = member,
              case let .loaded(snapshot) = workspace,
              snapshot.setup.state == .ready else { return }
        if let targetOrg = target.organisationId, snapshot.organisationId.lowercased() != targetOrg {
            return
        }

        pendingPushTap = nil

        // 1. Try matching an active text channel via explicit `channelId` or observed `roomId`.
        let allChannels = snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels)
        let candidateChannelId = target.channelId ?? observedChannelRoomIds[target.roomId]?.channelId
        if let candidateChannelId,
           let channel = allChannels.first(where: {
               $0.id.lowercased() == candidateChannelId.lowercased()
                   && $0.kind == .text
                   && $0.lifecycle == .active
           }) {
            router.openChannel(channel, organisationId: snapshot.organisationId, highlightEventId: target.eventId)
            return
        }

        // 2. Otherwise route as direct message if known or marked direct.
        if let dm = directMessagesController.summaries.first(where: { $0.roomId == target.roomId }) {
            router.openDirectMessage(
                roomId: dm.roomId,
                title: dm.name,
                organisationId: snapshot.organisationId,
                highlightEventId: target.eventId
            )
            return
        }
        if target.isDirect == true || !coreChannelRoomRegistry.contains(origin: activeMatrixSession?.homeserverOrigin ?? "", roomId: target.roomId) {
            router.openDirectMessage(
                roomId: target.roomId,
                title: target.roomId,
                organisationId: snapshot.organisationId,
                highlightEventId: target.eventId
            )
        }
    }
}
