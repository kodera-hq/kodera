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
typealias ActiveMatrixPusherState = PersistedPushOwnership.MatrixPusher

/// Snapshot of the currently active signed-in push owner.
struct PushOwnerContext: Sendable {
    let canonicalIssuer: String
    let subject: String
    let organisationId: String
    let coreApiOrigin: String
    let requester: CoreRequester
    let matrixSession: PersistedMatrixSession?
    let roomHints: [String: NotificationRoomHint]
    let exchangeNotificationSession: (@Sendable (_ serverName: String, _ expectedUserId: String) async -> PersistedMatrixSession?)?
}

/// Coordinates iOS APNs permission policy, Core `0.77.0` APNs subscriptions, Matrix `/pushers/set`,
/// `PushCleanupStore` supersession & replay, dedicated `role: "notifications"` exchange (`ADR-0027`),
/// and `IC-9` / `IC-10` shared Keychain synchronization.
///
/// ALL lifecycle mutations (registration, rotation, reconciliation, cleanup replay, and retirement)
/// are generation-fenced and serialized FIFO on a single lifecycle queue and mutually excluded from
/// remote DELETEs via `cleanupStore.runExclusive`.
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
    let ownershipStore: PushOwnershipStore
    private let bridge: any PushNotificationCenterBridge
    private let defaults: UserDefaults
    private let deviceIdDefaultsKey: String
    private let apnsEnvironment: ApnsEnvironment
    private let loopback: LoopbackPolicy
    private let matrixProtocolClass: URLProtocol.Type?
    private let clock: @Sendable () -> Date

    private(set) var apnsDeviceToken: String?
    private(set) var activeMatrixPusher: ActiveMatrixPusherState?
    private(set) var activeCoreRegistration: PersistedPushOwnership.CoreRegistration?
    private(set) var pendingNotificationLogouts: [PersistedPushOwnership.PendingNotificationLogout] = []
    private(set) var lifecycleGeneration: UInt64 = 0
    private var promptInFlight = false
    private var serialQueueTail: Task<Void, Never>?

    init(
        defaults: UserDefaults,
        deviceIdDefaultsKey: String,
        notificationSessionStore: any NotificationSessionStore = SharedNotificationKeychainStore(loopback: AppConfiguration.loopback),
        cleanupStore: PushCleanupStore = PushCleanupStore(loopback: AppConfiguration.loopback),
        ownershipStore: PushOwnershipStore = PushOwnershipStore(),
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
        self.ownershipStore = ownershipStore
        self.bridge = bridge
        self.apnsEnvironment = apnsEnvironment
        self.loopback = loopback
        self.matrixProtocolClass = matrixProtocolClass
        self.clock = clock

        // Hydrate durable ownership from app-private Keychain so cold recovery never loses obligations.
        let persisted = ownershipStore.load()
        self.apnsDeviceToken = persisted.apnsDeviceToken
        self.activeCoreRegistration = persisted.coreRegistration
        self.activeMatrixPusher = persisted.matrixPusher
        self.pendingNotificationLogouts = persisted.pendingNotificationLogouts
    }

    private func persistOwnership() {
        let snapshot = PersistedPushOwnership(
            apnsDeviceToken: apnsDeviceToken,
            coreRegistration: activeCoreRegistration,
            matrixPusher: activeMatrixPusher,
            pendingNotificationLogouts: pendingNotificationLogouts
        )
        try? ownershipStore.save(snapshot)
    }

    private func recordPendingNotificationLogout(_ item: PersistedPushOwnership.PendingNotificationLogout) {
        let key = "\(item.homeserverOrigin)|\(item.accessToken)"
        if !pendingNotificationLogouts.contains(where: { "\($0.homeserverOrigin)|\($0.accessToken)" == key }) {
            pendingNotificationLogouts.append(item)
        }
        persistOwnership()
    }

    private func drainPendingNotificationLogoutsLocked() async -> Bool {
        for item in ownershipStore.load().pendingNotificationLogouts {
            let key = "\(item.homeserverOrigin)|\(item.accessToken)"
            if !pendingNotificationLogouts.contains(where: { "\($0.homeserverOrigin)|\($0.accessToken)" == key }) {
                pendingNotificationLogouts.append(item)
            }
        }
        guard !pendingNotificationLogouts.isEmpty else { return true }
        var remaining: [PersistedPushOwnership.PendingNotificationLogout] = []
        for item in pendingNotificationLogouts {
            let logoutCleanup = PendingPushCleanup(
                appId: ApnsPushSubscriptionPayload.defaultAppId,
                pushkey: item.deviceId,
                coreDeviceId: nil,
                issuer: item.canonicalIssuer,
                organisationId: item.organisationId,
                matrixHomeserverOrigin: item.homeserverOrigin,
                matrixAccessToken: item.accessToken,
                corePending: false,
                matrixPending: false,
                matrixLogoutPending: true
            )
            do {
                try cleanupStore.enqueue(logoutCleanup)
            } catch {
                let confirmed = await MatrixRoomClient.logoutConfirmed(
                    homeserverOrigin: item.homeserverOrigin,
                    matrixAccessToken: item.accessToken,
                    loopback: loopback,
                    protocolClass: matrixProtocolClass
                )
                if !confirmed {
                    remaining.append(item)
                }
            }
        }
        pendingNotificationLogouts = remaining
        persistOwnership()
        return remaining.isEmpty
    }

    /// Stable canonical non-nil UUID device ID reserved and persisted BEFORE Core `PUT`.
    func reserveOrLoadDeviceId() -> String {
        if let existing = defaults.string(forKey: deviceIdDefaultsKey),
           TrustPolicy.canonicalNonNilUUID(existing) {
            return existing
        }
        if let persisted = activeCoreRegistration?.deviceId,
           TrustPolicy.canonicalNonNilUUID(persisted) {
            defaults.set(persisted, forKey: deviceIdDefaultsKey)
            return persisted
        }
        let fresh = UUID().uuidString.lowercased()
        defaults.set(fresh, forKey: deviceIdDefaultsKey)
        return fresh
    }

    func existingDeviceId() -> String? {
        if let existing = defaults.string(forKey: deviceIdDefaultsKey),
           TrustPolicy.canonicalNonNilUUID(existing) {
            return existing
        }
        if let persisted = activeCoreRegistration?.deviceId,
           TrustPolicy.canonicalNonNilUUID(persisted) {
            return persisted
        }
        let cold = ownershipStore.load().coreRegistration?.deviceId
        if let cold, TrustPolicy.canonicalNonNilUUID(cold) {
            return cold
        }
        return nil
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
            persistOwnership()
            lifecycleGeneration &+= 1
        }
        scheduleReconcile(ownerProvider: ownerProvider)
    }

    /// Synchronizes opaque room hints into the shared Keychain WITHOUT ever copying `.app` tokens!
    /// If a live `.notifications` session record already exists, preserves its dedicated tokens and
    /// updates only `roomHints`. Otherwise writes a tokenless hints-only record so NSE fails closed
    /// until a dedicated `role: "notifications"` session is exchanged.
    func syncNotificationSessionHints(owner: PushOwnerContext?) {
        guard let owner, let session = owner.matrixSession else { return }
        let recordKey = NotificationSessionRecord.makeRecordKey(
            canonicalIssuer: owner.canonicalIssuer,
            subject: owner.subject,
            homeserverOrigin: session.homeserverOrigin
        )
        do {
            if let existing = try notificationSessionStore.load(recordKey: recordKey) {
                guard !existing.claimedForSignOut else { return }
                let updated = try existing.withUpdatedRoomHints(owner.roomHints, organisationId: owner.organisationId)
                try notificationSessionStore.save(updated, allowReplacingClaimed: false)
            } else {
                // Tokenless hints-only record: NEVER copies `.app` `accessToken` or `deviceId`!
                let hintsOnly = try NotificationSessionRecord(
                    role: .notifications,
                    homeserverOrigin: session.homeserverOrigin,
                    subject: owner.subject,
                    accessToken: nil,
                    refreshToken: nil,
                    deviceId: nil,
                    canonicalIssuer: owner.canonicalIssuer,
                    organisationId: owner.organisationId,
                    recordGeneration: 1,
                    claimedForSignOut: false,
                    claimNonce: nil,
                    needsReexchange: false,
                    roomHints: owner.roomHints
                )
                try notificationSessionStore.save(hintsOnly, allowReplacingClaimed: false)
            }
        } catch {
            // Refused (e.g. `.claimedForSignOut` during retirement) or transient Keychain lock: fail closed.
        }
    }

    /// Serialized reconciliation when an active (non-maintenance) Matrix session is established.
    func onActiveMatrixSessionEstablished(ownerProvider: @escaping @MainActor () -> PushOwnerContext?) {
        if let owner = ownerProvider() {
            syncNotificationSessionHints(owner: owner)
        }
        scheduleReconcile(ownerProvider: ownerProvider)
    }

    /// Enqueues serialized `.notifications` exchange + Core APNs PUT + Matrix `/pushers/set` reconciliation.
    func scheduleReconcile(ownerProvider: @escaping @MainActor () -> PushOwnerContext?) {
        let expectedGen = lifecycleGeneration
        enqueueSerialized { [weak self] in
            guard let self, self.lifecycleGeneration == expectedGen else { return }
            guard let owner = ownerProvider() else { return }
            self.syncNotificationSessionHints(owner: owner)

            // 1. Only provision a dedicated `role: "notifications"` session and register Core/Matrix push
            //    once an APNs device token is present (user authorized push); never burn OIDC ID tokens or
            //    Synapse `.notifications` devices while push is inactive.
            guard let token = self.apnsDeviceToken,
                  let payload = try? ApnsPushSubscriptionPayload(
                    token: token,
                    appId: ApnsPushSubscriptionPayload.defaultAppId,
                    apnsEnvironment: self.apnsEnvironment
                  ) else { return }

            await self.provisionDedicatedNotificationSessionIfNeeded(
                owner: owner,
                expectedGen: expectedGen,
                ownerProvider: ownerProvider
            )
            guard self.lifecycleGeneration == expectedGen else { return }

            let deviceId = self.reserveOrLoadDeviceId()
            let previousCore = self.activeCoreRegistration
            let needsCorePut = previousCore?.confirmed != true
                || previousCore?.issuer != owner.canonicalIssuer
                || previousCore?.deviceId != deviceId
                || previousCore?.token != token

            if needsCorePut {
                // Persist provisional (`confirmed: false`) Core obligation BEFORE the remote PUT so
                // interrupted/failed calls are always retried on reconcile AND captured by retirement!
                self.activeCoreRegistration = .init(
                    issuer: owner.canonicalIssuer,
                    deviceId: deviceId,
                    token: token,
                    confirmed: false
                )
                self.persistOwnership()

                let coreSucceeded: Bool = await self.cleanupStore.runExclusive {
                    do {
                        try await PushWakeupCoordinator(requester: owner.requester)
                            .registerApnsSubscription(deviceId: deviceId, payload: payload)
                        return true
                    } catch {
                        return false
                    }
                }
                if coreSucceeded {
                    guard self.lifecycleGeneration == expectedGen else {
                        // Superseded while PUT was in flight: enqueue cleanup and keep unconfirmed so the
                        // next reconcile re-registers Core PUT and supersedes the queued cleanup!
                        try? self.cleanupStore.enqueue(PendingPushCleanup(
                            appId: payload.appId,
                            pushkey: token,
                            coreDeviceId: deviceId,
                            issuer: owner.canonicalIssuer,
                            organisationId: owner.organisationId,
                            corePending: true,
                            matrixPending: false
                        ))
                        if self.activeCoreRegistration?.deviceId == deviceId
                            && self.activeCoreRegistration?.token == token
                            && self.activeCoreRegistration?.issuer == owner.canonicalIssuer {
                            self.activeCoreRegistration = .init(
                                issuer: owner.canonicalIssuer,
                                deviceId: deviceId,
                                token: token,
                                confirmed: false
                            )
                            self.persistOwnership()
                        }
                        return
                    }
                    self.activeCoreRegistration = .init(
                        issuer: owner.canonicalIssuer,
                        deviceId: deviceId,
                        token: token,
                        confirmed: true
                    )
                    self.persistOwnership()
                    self.cleanupStore.supersedeCoreCleanup(issuer: owner.canonicalIssuer, coreDeviceId: deviceId)
                } else {
                    // Keep `confirmed: false` (retaining provisional deviceId for cleanup) so the next
                    // reconcile ALWAYS retries Core PUT!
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

            // Include Matrix `deviceId` AND `accessToken` so re-exchange on the same homeserver always
            // reasserts `/pushers/set` and refreshes the stored cleanup credential.
            let samePusher = self.activeMatrixPusher?.homeserverOrigin == matrixSession.homeserverOrigin
                && self.activeMatrixPusher?.pushkey == token
                && self.activeMatrixPusher?.appId == registration.appId
                && self.activeMatrixPusher?.organisationId == owner.organisationId
                && self.activeMatrixPusher?.deviceId == matrixSession.deviceId
                && self.activeMatrixPusher?.accessToken == matrixSession.accessToken

            if !samePusher {
                let displaced = self.activeMatrixPusher
                let nextPusher = ActiveMatrixPusherState(
                    homeserverOrigin: matrixSession.homeserverOrigin,
                    pushkey: token,
                    appId: registration.appId,
                    accessToken: matrixSession.accessToken,
                    deviceId: matrixSession.deviceId,
                    organisationId: owner.organisationId,
                    canonicalIssuer: owner.canonicalIssuer
                )
                // Persist provisional Matrix pusher ownership BEFORE the remote `/pushers/set`.
                self.activeMatrixPusher = nextPusher
                self.persistOwnership()

                let loopback = self.loopback
                let protocolClass = self.matrixProtocolClass
                let ok: Bool = await self.cleanupStore.runExclusive {
                    await MatrixRoomClient.setPusherStandalone(
                        registration,
                        homeserverOrigin: matrixSession.homeserverOrigin,
                        matrixAccessToken: matrixSession.accessToken,
                        loopback: loopback,
                        protocolClass: protocolClass
                    )
                }

                if !ok {
                    // Restore prior confirmed pusher reference if the new attempt did not succeed.
                    if self.lifecycleGeneration == expectedGen {
                        self.activeMatrixPusher = displaced
                        self.persistOwnership()
                    }
                    return
                }

                guard self.lifecycleGeneration == expectedGen else {
                    // Superseded after remote `/pushers/set` succeeded: enqueue cleanup for the orphaned pusher!
                    try? self.cleanupStore.enqueue(PendingPushCleanup(
                        appId: nextPusher.appId,
                        pushkey: nextPusher.pushkey,
                        coreDeviceId: nil,
                        issuer: nextPusher.canonicalIssuer,
                        organisationId: nextPusher.organisationId,
                        matrixHomeserverOrigin: nextPusher.homeserverOrigin,
                        matrixAccessToken: nextPusher.accessToken,
                        corePending: false,
                        matrixPending: true
                    ))
                    return
                }

                self.activeMatrixPusher = nextPusher
                self.persistOwnership()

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
                    _ = await self.replayPendingCleanupsLocked(
                        requester: nil,
                        activeIssuer: owner.canonicalIssuer,
                        hasGrantForIssuer: nil
                    )
                }
            }
        }
    }

    private func provisionDedicatedNotificationSessionIfNeeded(
        owner: PushOwnerContext,
        expectedGen: UInt64,
        ownerProvider: @escaping @MainActor () -> PushOwnerContext?
    ) async {
        guard let matrixSession = owner.matrixSession,
              let exchange = owner.exchangeNotificationSession else {
            return
        }
        let recordKey = NotificationSessionRecord.makeRecordKey(
            canonicalIssuer: owner.canonicalIssuer,
            subject: owner.subject,
            homeserverOrigin: matrixSession.homeserverOrigin
        )
        let existing = try? notificationSessionStore.load(recordKey: recordKey)
        if let existing, existing.canPerformNetworkWakeup {
            return
        }
        guard let exchanged = await exchange(matrixSession.serverName, matrixSession.userId) else {
            return
        }
        // Defensive invariant: NEVER accept or persist the `.app` session's device or token as `.notifications`!
        guard exchanged.deviceId != matrixSession.deviceId,
              exchanged.accessToken != matrixSession.accessToken else {
            return
        }
        guard lifecycleGeneration == expectedGen,
              let currentOwner = ownerProvider(),
              currentOwner.canonicalIssuer == owner.canonicalIssuer,
              currentOwner.subject == owner.subject,
              currentOwner.matrixSession?.homeserverOrigin == exchanged.homeserverOrigin else {
            // Abandoned while exchange was in flight: immediately log out the dedicated `.notifications` device!
            let origin = exchanged.homeserverOrigin
            let token = exchanged.accessToken
            let loopback = self.loopback
            let protocolClass = self.matrixProtocolClass
            await MatrixRoomClient.logoutStandalone(
                homeserverOrigin: origin,
                matrixAccessToken: token,
                loopback: loopback,
                protocolClass: protocolClass
            )
            return
        }
        let nextGeneration = (existing?.recordGeneration ?? 0) &+ 1
        guard let record = try? NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: exchanged.homeserverOrigin,
            subject: currentOwner.subject,
            accessToken: exchanged.accessToken,
            refreshToken: exchanged.refreshToken,
            deviceId: exchanged.deviceId,
            canonicalIssuer: currentOwner.canonicalIssuer,
            organisationId: currentOwner.organisationId,
            recordGeneration: max(1, nextGeneration),
            claimedForSignOut: false,
            claimNonce: nil,
            needsReexchange: false,
            roomHints: currentOwner.roomHints
        ) else { return }
        // Fresh post-sign-out/re-exchange session for a verified active non-retiring owner.
        try? notificationSessionStore.save(record, allowReplacingClaimed: true)
    }

    /// Synchronous `IC-10` claim-before-sign-out fence!
    /// Returns `(ok: Bool, claimed: [ClaimedNotificationSession])`. If `claimForSignOut` fails with a
    /// Keychain error, attempts immediate `clear` / `clearAll` fallback; returns `ok == false` if both fail.
    @discardableResult
    func claimSharedNotificationSessionsForSignOut(issuer: String?) -> (ok: Bool, claimed: [ClaimedNotificationSession]) {
        lifecycleGeneration &+= 1
        let nonce = UUID().uuidString.lowercased()
        do {
            let claimed = try notificationSessionStore.claimForSignOut(issuer: issuer, nonce: nonce)
            return (true, claimed)
        } catch {
            // Fallback to destructive clear if atomic claim write failed; propagate failure if clear also fails!
            do {
                if let issuer {
                    try notificationSessionStore.clear(issuer: issuer)
                } else {
                    try notificationSessionStore.clearAll()
                }
                return (true, [])
            } catch {
                return (false, [])
            }
        }
    }

    /// Pre-retirement teardown serialized through the single lifecycle queue:
    /// 1. Synchronously fences in-flight registrations & atomically claims `IC-10` shared records.
    /// 2. Awaits any in-flight queue task BEFORE capturing final retirement obligations (from both
    ///    in-memory state and durable `ownershipStore`).
    /// 3. Persists obligations to `cleanupStore`, replays Core `DELETE` + Matrix `kind: null` +
    ///    dedicated `.notifications` device logout BEFORE the caller retires OIDC tokens.
    /// 4. Clears shared Keychain and returns `true` ONLY if shared notification store cleanup succeeded.
    @discardableResult
    func retirePushForBoundary(
        issuer: String?,
        requester: CoreRequester?,
        isGlobalBoundary: Bool,
        initialClaimedSessions: [ClaimedNotificationSession] = [],
        hasGrantForIssuer: (@Sendable (String) async -> Bool)? = nil
    ) async -> Bool {
        let preQueueClaim = claimSharedNotificationSessionsForSignOut(issuer: isGlobalBoundary ? nil : issuer)
        var detachedNotifSessions = initialClaimedSessions + preQueueClaim.claimed

        return await awaitSerialized { [weak self] () async -> Bool in
            guard let self else { return false }

            // Re-claim after awaiting any in-flight serial task so no record written just before fence escapes!
            let postQueueClaim = self.claimSharedNotificationSessionsForSignOut(issuer: isGlobalBoundary ? nil : issuer)
            detachedNotifSessions.append(contentsOf: postQueueClaim.claimed)

            // Hydrate from durable ownershipStore too so cold recovery never misses prior obligations.
            let persisted = self.ownershipStore.load()
            let coreReg = self.activeCoreRegistration ?? persisted.coreRegistration
            let matrix = self.activeMatrixPusher ?? persisted.matrixPusher
            let deviceId = coreReg?.deviceId ?? self.existingDeviceId()
            let token = self.apnsDeviceToken ?? persisted.apnsDeviceToken

            let shouldRetireCore = deviceId != nil
                && (isGlobalBoundary || issuer == nil || coreReg == nil || coreReg?.issuer == issuer)
            let shouldRetireMatrix = matrix != nil
                && (isGlobalBoundary || issuer == nil || matrix?.canonicalIssuer == issuer)

            var coreCapturedOrConfirmed = !shouldRetireCore
            var matrixCapturedOrConfirmed = !shouldRetireMatrix

            if shouldRetireCore || shouldRetireMatrix {
                let pushkey = matrix?.pushkey ?? token ?? deviceId ?? "unknown"
                let cleanup = PendingPushCleanup(
                    appId: matrix?.appId ?? ApnsPushSubscriptionPayload.defaultAppId,
                    pushkey: pushkey,
                    coreDeviceId: shouldRetireCore ? deviceId : nil,
                    issuer: issuer ?? coreReg?.issuer ?? matrix?.canonicalIssuer,
                    organisationId: matrix?.organisationId,
                    matrixHomeserverOrigin: shouldRetireMatrix ? matrix?.homeserverOrigin : nil,
                    matrixAccessToken: shouldRetireMatrix ? matrix?.accessToken : nil,
                    corePending: shouldRetireCore,
                    matrixPending: shouldRetireMatrix
                )
                do {
                    try self.cleanupStore.enqueue(cleanup)
                    coreCapturedOrConfirmed = true
                    matrixCapturedOrConfirmed = true
                } catch {
                    // Durable enqueue failed: attempt immediate direct remote delete before deciding whether
                    // local ownership / recovery markers may be cleared!
                    if shouldRetireCore, let deviceId {
                        coreCapturedOrConfirmed = await self.performDirectCoreDelete(
                            deviceId: deviceId,
                            entryIssuer: cleanup.issuer,
                            requester: requester,
                            activeIssuer: issuer,
                            hasGrantForIssuer: hasGrantForIssuer
                        )
                    }
                    if shouldRetireMatrix, let matrix {
                        matrixCapturedOrConfirmed = await MatrixRoomClient.deletePusherStandalone(
                            homeserverOrigin: matrix.homeserverOrigin,
                            matrixAccessToken: matrix.accessToken,
                            pushKey: matrix.pushkey,
                            appId: matrix.appId,
                            loopback: self.loopback,
                            protocolClass: self.matrixProtocolClass
                        )
                    }
                }
            }

            // Persist durable `.notifications` Matrix logout obligations for every claimed session (P1-02/P1-04)
            // so dedicated `.notifications` devices are logged out even if installation sign-out is unavailable.
            var notifLogoutsCapturedOrConfirmed = await self.drainPendingNotificationLogoutsLocked()
            var seenNotifTokens: Set<String> = []
            for session in detachedNotifSessions {
                guard let notifToken = session.previousAccessToken,
                      seenNotifTokens.insert("\(session.record.homeserverOrigin)|\(notifToken)").inserted else {
                    continue
                }
                let deviceId = session.previousDeviceId ?? session.record.deviceId ?? "notifications"
                let logoutCleanup = PendingPushCleanup(
                    appId: ApnsPushSubscriptionPayload.defaultAppId,
                    pushkey: deviceId,
                    coreDeviceId: nil,
                    issuer: session.record.canonicalIssuer,
                    organisationId: session.record.organisationId,
                    matrixHomeserverOrigin: session.record.homeserverOrigin,
                    matrixAccessToken: notifToken,
                    corePending: false,
                    matrixPending: false,
                    matrixLogoutPending: true
                )
                do {
                    try self.cleanupStore.enqueue(logoutCleanup)
                } catch {
                    let confirmed = await MatrixRoomClient.logoutConfirmed(
                        homeserverOrigin: session.record.homeserverOrigin,
                        matrixAccessToken: notifToken,
                        loopback: self.loopback,
                        protocolClass: self.matrixProtocolClass
                    )
                    if !confirmed {
                        self.recordPendingNotificationLogout(.init(
                            homeserverOrigin: session.record.homeserverOrigin,
                            accessToken: notifToken,
                            deviceId: deviceId,
                            canonicalIssuer: session.record.canonicalIssuer,
                            organisationId: session.record.organisationId
                        ))
                        notifLogoutsCapturedOrConfirmed = false
                    }
                }
            }

            if shouldRetireCore && coreCapturedOrConfirmed { self.activeCoreRegistration = nil }
            if shouldRetireMatrix && matrixCapturedOrConfirmed { self.activeMatrixPusher = nil }

            let allObligationsCaptured = coreCapturedOrConfirmed
                && matrixCapturedOrConfirmed
                && notifLogoutsCapturedOrConfirmed

            if isGlobalBoundary {
                if allObligationsCaptured {
                    self.apnsDeviceToken = nil
                    try? self.ownershipStore.wipeAll()
                } else {
                    self.persistOwnership()
                }
            } else {
                self.persistOwnership()
            }

            _ = await self.replayPendingCleanupsLocked(
                requester: requester,
                activeIssuer: issuer,
                hasGrantForIssuer: hasGrantForIssuer
            )

            var sharedCleared = preQueueClaim.ok && postQueueClaim.ok
            if notifLogoutsCapturedOrConfirmed {
                do {
                    if isGlobalBoundary || issuer == nil {
                        try self.notificationSessionStore.clearAll()
                        if coreCapturedOrConfirmed {
                            self.defaults.removeObject(forKey: self.deviceIdDefaultsKey)
                        }
                        self.bridge.clearDeliveredNotificationsAndBadge()
                        let remaining = (try? self.notificationSessionStore.hasAnyRecords()) ?? true
                        sharedCleared = !remaining
                    } else if let issuer {
                        try self.notificationSessionStore.clear(issuer: issuer)
                        sharedCleared = true
                    }
                } catch {
                    sharedCleared = false
                }
            } else {
                sharedCleared = false
            }
            return allObligationsCaptured && sharedCleared
        }
    }

    /// Retires ONLY Matrix push ownership and shared notification session for a specific workspace
    /// (same-issuer workspace switch, same-issuer scoped sign-out, or Matrix access loss) WITHOUT
    /// rotating the issuer's Core APNs `device_id`. Returns `false` if durable enqueue or shared
    /// Keychain claim/clear fails so callers persist a scoped retry obligation.
    @discardableResult
    func retireMatrixOwnershipForWorkspace(
        issuer: String?,
        organisationId: String?,
        homeserverOrigin: String?,
        subject: String?
    ) async -> Bool {
        lifecycleGeneration &+= 1
        return await awaitSerialized { [weak self] () async -> Bool in
            guard let self else { return false }
            var ok = true
            let matrix = self.activeMatrixPusher ?? self.ownershipStore.load().matrixPusher
            let matchesMatrix: Bool = {
                guard let matrix else { return false }
                if let homeserverOrigin, matrix.homeserverOrigin == homeserverOrigin { return true }
                if let organisationId, matrix.organisationId.lowercased() == organisationId.lowercased() { return true }
                if let issuer, matrix.canonicalIssuer == issuer, organisationId == nil, homeserverOrigin == nil { return true }
                return false
            }()

            if matchesMatrix, let matrix {
                let cleanup = PendingPushCleanup(
                    appId: matrix.appId,
                    pushkey: matrix.pushkey,
                    coreDeviceId: nil,
                    issuer: matrix.canonicalIssuer,
                    organisationId: matrix.organisationId,
                    matrixHomeserverOrigin: matrix.homeserverOrigin,
                    matrixAccessToken: matrix.accessToken,
                    corePending: false,
                    matrixPending: true
                )
                var matrixCapturedOrConfirmed = false
                do {
                    try self.cleanupStore.enqueue(cleanup)
                    matrixCapturedOrConfirmed = true
                } catch {
                    matrixCapturedOrConfirmed = await MatrixRoomClient.deletePusherStandalone(
                        homeserverOrigin: matrix.homeserverOrigin,
                        matrixAccessToken: matrix.accessToken,
                        pushKey: matrix.pushkey,
                        appId: matrix.appId,
                        loopback: self.loopback,
                        protocolClass: self.matrixProtocolClass
                    )
                }
                if matrixCapturedOrConfirmed {
                    self.activeMatrixPusher = nil
                    self.persistOwnership()
                } else {
                    ok = false
                }
            }

            if let issuer, let subject, let homeserverOrigin {
                let key = NotificationSessionRecord.makeRecordKey(
                    canonicalIssuer: issuer,
                    subject: subject,
                    homeserverOrigin: homeserverOrigin
                )
                _ = await self.drainPendingNotificationLogoutsLocked()
                var logoutCapturedOrConfirmed = !self.pendingNotificationLogouts.contains(where: {
                    $0.homeserverOrigin == homeserverOrigin && $0.canonicalIssuer == issuer
                })
                if !logoutCapturedOrConfirmed { ok = false }
                let nonce = UUID().uuidString.lowercased()
                do {
                    let claimed = try self.notificationSessionStore.claimForSignOut(recordKey: key, nonce: nonce)
                    if let notifToken = claimed?.previousAccessToken {
                        let deviceId = claimed?.previousDeviceId ?? claimed?.record.deviceId ?? "notifications"
                        let logoutCleanup = PendingPushCleanup(
                            appId: ApnsPushSubscriptionPayload.defaultAppId,
                            pushkey: deviceId,
                            coreDeviceId: nil,
                            issuer: issuer,
                            organisationId: organisationId,
                            matrixHomeserverOrigin: homeserverOrigin,
                            matrixAccessToken: notifToken,
                            corePending: false,
                            matrixPending: false,
                            matrixLogoutPending: true
                        )
                        do {
                            try self.cleanupStore.enqueue(logoutCleanup)
                        } catch {
                            let confirmed = await MatrixRoomClient.logoutConfirmed(
                                homeserverOrigin: homeserverOrigin,
                                matrixAccessToken: notifToken,
                                loopback: self.loopback,
                                protocolClass: self.matrixProtocolClass
                            )
                            if !confirmed {
                                self.recordPendingNotificationLogout(.init(
                                    homeserverOrigin: homeserverOrigin,
                                    accessToken: notifToken,
                                    deviceId: deviceId,
                                    canonicalIssuer: issuer,
                                    organisationId: organisationId
                                ))
                                logoutCapturedOrConfirmed = false
                                ok = false
                            }
                        }
                    }
                    if logoutCapturedOrConfirmed {
                        try self.notificationSessionStore.clear(recordKey: key)
                    }
                } catch {
                    if logoutCapturedOrConfirmed {
                        // Fallback to direct clear if claim failed; propagate failure if clear also fails!
                        do {
                            try self.notificationSessionStore.clear(recordKey: key)
                        } catch {
                            ok = false
                        }
                    } else {
                        ok = false
                    }
                }
            }

            _ = await self.replayPendingCleanupsLocked(requester: nil, activeIssuer: issuer, hasGrantForIssuer: nil)
            return ok
        }
    }

    @discardableResult
    func retireNotificationRecordKey(_ recordKey: String) async -> Bool {
        let parts = recordKey.split(separator: "\u{0000}", omittingEmptySubsequences: false)
        guard parts.count == 3 else { return true }
        return await retireMatrixOwnershipForWorkspace(
            issuer: String(parts[0]),
            organisationId: nil,
            homeserverOrigin: String(parts[2]),
            subject: String(parts[1])
        )
    }

    private func performDirectCoreDelete(
        deviceId: String,
        entryIssuer: String?,
        requester: CoreRequester?,
        activeIssuer: String?,
        hasGrantForIssuer: (@Sendable (String) async -> Bool)?
    ) async -> Bool {
        if let entryIssuer {
            if let activeIssuer, entryIssuer != activeIssuer {
                if let hasGrantForIssuer, await !hasGrantForIssuer(entryIssuer) {
                    return true
                }
                return false
            }
            if requester == nil, let hasGrantForIssuer, await !hasGrantForIssuer(entryIssuer) {
                return true
            }
        }
        guard let requester, !requester.isInvalidated else { return false }
        do {
            try await PushWakeupCoordinator(requester: requester).revokeOnSignOut(deviceId: deviceId)
            return true
        } catch PushWakeupFailure.forbidden, PushWakeupFailure.signedOut, PushWakeupFailure.signedOutNotWiped {
            return true
        } catch {
            return false
        }
    }

    /// Replays all pending Core + Matrix push cleanups serialized through the single lifecycle queue.
    @discardableResult
    func replayPendingCleanupsNow(
        requester: CoreRequester?,
        activeIssuer: String?,
        hasGrantForIssuer: (@Sendable (String) async -> Bool)? = nil
    ) async -> Bool {
        await awaitSerialized { [weak self] in
            guard let self else { return true }
            return await self.replayPendingCleanupsLocked(
                requester: requester,
                activeIssuer: activeIssuer,
                hasGrantForIssuer: hasGrantForIssuer
            )
        }
    }

    private func replayPendingCleanupsLocked(
        requester: CoreRequester?,
        activeIssuer: String?,
        hasGrantForIssuer: (@Sendable (String) async -> Bool)?
    ) async -> Bool {
        let logoutsDrained = await drainPendingNotificationLogoutsLocked()
        guard cleanupStore.hasPending() else { return logoutsDrained }
        let loopback = self.loopback
        let protocolClass = self.matrixProtocolClass
        let storeDrained = await cleanupStore.replay(
            deleteCore: { entry in
                guard let deviceId = entry.coreDeviceId else { return true }
                if let entryIssuer = entry.issuer {
                    if let activeIssuer, entryIssuer != activeIssuer {
                        if let hasGrantForIssuer, await !hasGrantForIssuer(entryIssuer) {
                            return true
                        }
                        return false
                    }
                    if requester == nil, let hasGrantForIssuer, await !hasGrantForIssuer(entryIssuer) {
                        return true
                    }
                }
                guard let requester, !requester.isInvalidated else { return false }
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
            },
            logoutMatrix: { entry in
                guard let origin = entry.matrixHomeserverOrigin,
                      let token = entry.matrixAccessToken else { return true }
                return await MatrixRoomClient.logoutConfirmed(
                    homeserverOrigin: origin,
                    matrixAccessToken: token,
                    loopback: loopback,
                    protocolClass: protocolClass
                )
            }
        )
        return logoutsDrained && storeDrained
    }

    func hasPersistedOrSharedPushState() -> Bool {
        let persisted = ownershipStore.load()
        return activeCoreRegistration != nil
            || activeMatrixPusher != nil
            || !pendingNotificationLogouts.isEmpty
            || persisted.coreRegistration != nil
            || persisted.matrixPusher != nil
            || !persisted.pendingNotificationLogouts.isEmpty
            || existingDeviceId() != nil
            || cleanupStore.hasPending()
            || hasSurvivingSharedNotificationRecords()
    }

    /// Reinstall / first-launch wipe: clears shared NSE Keychain, cleanup store, ownership store,
    /// and local refusal state. Propagates Keychain errors so `FirstLaunch.wipeIfNewInstall` NEVER
    /// marks the install initialized when a wipe fails!
    func wipeAllForNewInstall() throws {
        lifecycleGeneration &+= 1
        activeCoreRegistration = nil
        activeMatrixPusher = nil
        apnsDeviceToken = nil
        pendingNotificationLogouts.removeAll()
        try notificationSessionStore.clearAll()
        try cleanupStore.wipeAll()
        try ownershipStore.wipeAll()
        defaults.removeObject(forKey: deviceIdDefaultsKey)
        defaults.removeObject(forKey: Self.lastPermissionRefusalKey)
    }

    func hasPendingCleanups() -> Bool {
        cleanupStore.hasPending()
            || !pendingNotificationLogouts.isEmpty
            || !ownershipStore.load().pendingNotificationLogouts.isEmpty
    }

    func hasSurvivingSharedNotificationRecords() -> Bool {
        (try? notificationSessionStore.hasAnyRecords()) ?? true
    }

    private func enqueueSerialized(_ work: @escaping @MainActor () async -> Void) {
        let previous = serialQueueTail
        let next = Task { @MainActor in
            await previous?.value
            await work()
        }
        serialQueueTail = next
    }

    private func awaitSerialized<T: Sendable>(_ work: @escaping @MainActor () async -> T) async -> T {
        let previous = serialQueueTail
        let task = Task { @MainActor () async -> T in
            await previous?.value
            return await work()
        }
        serialQueueTail = Task { @MainActor in
            _ = await task.value
        }
        return await task.value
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
        // Reconcile if NSE marked `needsReexchange = true` on a lapsed `.notifications` device.
        pushCoordinator.reconcileIfAuthorized { [weak self] in
            self?.currentPushOwnerContext()
        }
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
              !retiringIssuers.contains(canonical),
              let subject = vaultSubject, !subject.isEmpty,
              let orgId = loadedOrganisationIdForMultiSpace ?? activeVaultOrganisationId else {
            return nil
        }
        let hints = buildCurrentNotificationRoomHints(canonicalIssuer: canonical, organisationId: orgId)
        let exchangeClosure = makeNotificationSessionExchanger(
            organisationId: orgId,
            coreOrigin: coreOrigin,
            requester: core.requester,
            fence: activeSessionFence
        )
        return PushOwnerContext(
            canonicalIssuer: canonical,
            subject: subject,
            organisationId: orgId,
            coreApiOrigin: coreOrigin,
            requester: core.requester,
            matrixSession: activeMatrixSession,
            roomHints: hints,
            exchangeNotificationSession: exchangeClosure
        )
    }

    /// Builds a dedicated `role: "notifications"` Matrix session exchange closure (ADR-0027 / `IO4`)
    /// using the same KDV2 `installation_id` and a fresh ID token, without touching the `.app` vault slot.
    private func makeNotificationSessionExchanger(
        organisationId: String,
        coreOrigin: String,
        requester: CoreRequester,
        fence: SessionFence
    ) -> (@Sendable (_ serverName: String, _ expectedUserId: String) async -> PersistedMatrixSession?)? {
        guard matrixSessionExchange.isEnabled,
              let service,
              let idTokens = service as? any ExchangeIDTokenSource,
              let matrixDomain = MatrixRoomClient.deriveMatrixDomain(
                fromCoreApiOrigin: coreOrigin,
                loopback: AppConfiguration.loopback
              ),
              let binding = vaultBinding() else {
            return nil
        }
        let vault = sessionVault
        let protocolClass = matrixProtocolClass
        let exchange = matrixSessionExchange
        guard let exchanger = exchange.makeExchanger(
            lookup: { serverName in
                await CoreTenantClient(requester: requester).exchangeEndpoint(
                    organisationId: organisationId,
                    serverName: serverName,
                    matrixDomain: matrixDomain
                )
            },
            installationId: {
                try vault.open(binding, isActive: { !fence.isInvalidated }, allowUnreadableSession: false).installationId
            },
            idTokens: idTokens,
            fence: fence,
            loopback: AppConfiguration.loopback,
            protocolClass: protocolClass,
            vault: nil,
            binding: nil,
            role: .notifications
        ) else {
            return nil
        }
        return { serverName, expectedUserId in
            let request = MatrixExchangeRequest(
                reason: .noSession,
                serverName: serverName,
                expectedUserId: expectedUserId
            )
            guard let result = try? await exchanger(request),
                  case let .session(session) = result else {
                return nil
            }
            return session
        }
    }

    func buildCurrentNotificationRoomHints(
        canonicalIssuer: String,
        organisationId: String
    ) -> [String: NotificationRoomHint] {
        var hints: [String: NotificationRoomHint] = [:]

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
            pushCoordinator.syncNotificationSessionHints(owner: currentPushOwnerContext())
        }
    }

    /// Foreground suppression: suppresses banner/sound ONLY when actively viewing the matching
    /// `(canonicalIssuer, organisationId, channelId/roomId)` on the currently visible tab/route.
    func shouldSuppressForegroundNotification(for target: PushTapTarget) -> Bool {
        guard isSceneVisible, isForegroundActive,
              case let .signedIn(session) = phase,
              let activeIssuer = canonicalIssuerKey(session.issuer),
              let scope = activeChannelScope,
              let targetIssuer = target.canonicalIssuer,
              let targetOrg = target.organisationId,
              targetIssuer == activeIssuer,
              targetOrg == scope.organisationId.lowercased(),
              let visibleRoute = router.activeDetailRoute else {
            return false
        }
        switch visibleRoute {
        case let .directMessage(ref):
            guard router.tab == .messages,
                  scope.isDirectMessage,
                  ref.organisationId.lowercased() == targetOrg,
                  ref.roomId == target.roomId,
                  scope.directRoomId == target.roomId else {
                return false
            }
            return true
        case let .channel(ref):
            guard router.tab == .channels,
                  !scope.isDirectMessage,
                  ref.organisationId.lowercased() == targetOrg,
                  ref.channelId.lowercased() == scope.channelId.lowercased() else {
                return false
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
    }

    func handleNotificationTap(userInfo: [AnyHashable: Any]) {
        guard let target = PushTapTarget.parse(userInfo: userInfo) else { return }
        handleValidatedPushTap(target)
    }

    func handleValidatedPushTap(_ target: PushTapTarget) {
        pendingPushTap = target
        consumePendingPushTap()
    }

    /// Routes a tapped notification through `AppSessionModel` + `AppRouter`, requiring full composite
    /// `F7` `(canonicalIssuer, organisationId)` for cross-space taps, preserving `LeaveCallGuard`,
    /// and never fabricating an unknown DM titled with a raw Matrix room ID.
    func consumePendingPushTap() {
        guard let target = pendingPushTap,
              case let .signedIn(session) = phase,
              !signingOut,
              !requestingAccountDeletion,
              !switchCommitGate.isGlobalRetirementActive else { return }

        let activeIssuer = canonicalIssuerKey(session.issuer)
        let loadedOrgId = loadedOrganisationIdForMultiSpace?.lowercased()

        // Cross-space tap routing: require FULL composite F7 `(canonicalIssuer, organisationId)`!
        if let targetOrg = target.organisationId {
            let issuerDiffers = target.canonicalIssuer != nil && target.canonicalIssuer != activeIssuer
            let orgDiffers = loadedOrgId != nil && loadedOrgId != targetOrg
            if issuerDiffers || orgDiffers {
                guard let wantedIssuer = target.canonicalIssuer,
                      let matchingSpace = knownSpaces.first(where: { space in
                          space.organisationId.lowercased() == targetOrg
                              && space.canonicalIssuer(loopback: AppConfiguration.loopback) == wantedIssuer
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
        if let targetIssuer = target.canonicalIssuer, targetIssuer != activeIssuer {
            pendingPushTap = nil
            return
        }
        if let targetOrg = target.organisationId, snapshot.organisationId.lowercased() != targetOrg {
            pendingPushTap = nil
            return
        }

        // 1. Match an active text channel in the authenticated workspace snapshot.
        let allChannels = snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels)
        let candidateChannelId = target.channelId ?? observedChannelRoomIds[target.roomId]?.channelId
        if let candidateChannelId,
           let channel = allChannels.first(where: {
               $0.id.lowercased() == candidateChannelId.lowercased()
                   && $0.kind == .text
                   && $0.lifecycle == .active
           }) {
            pendingPushTap = nil
            router.openChannel(channel, organisationId: snapshot.organisationId, highlightEventId: target.eventId)
            return
        }

        // 2. Match a verified direct message from the authenticated DM directory (NEVER fabricate a DM titled with raw roomId!).
        if let dm = directMessagesController.summaries.first(where: { $0.roomId == target.roomId }) {
            pendingPushTap = nil
            router.openDirectMessage(
                roomId: dm.roomId,
                title: dm.name,
                organisationId: snapshot.organisationId,
                highlightEventId: target.eventId
            )
            return
        }

        // 3. Cold-start DM tap retention (P1-07): if a composite-bound tap targets this active space
        //    and the authenticated DM directory has not completed its first load yet, retain `pendingPushTap`
        //    and trigger a DM refresh; `onDirectRoomsChanged` re-invokes `consumePendingPushTap()` once loaded!
        if !directMessagesController.hasLoadedOnce,
           target.canonicalIssuer != nil,
           target.organisationId != nil {
            if !directMessagesController.isRefreshing {
                refreshDirectMessages()
            }
            return
        }

        pendingPushTap = nil
    }
}
