import Foundation
import KoderaAuth
@testable import KoderaClient
import KoderaDomain
import KoderaNotificationSession
import XCTest
@testable import Kodera

private final class RecordingPushBridge: PushNotificationCenterBridge, @unchecked Sendable {
    private let lock = NSLock()
    var status: PushAuthorizationState = .notDetermined
    var grantOnRequest = false
    private(set) var requestCount = 0
    private(set) var registerRemoteCount = 0
    private(set) var clearedCount = 0

    func authorizationStatus() async -> PushAuthorizationState {
        lock.withLock { status }
    }

    func requestAuthorization() async -> Bool {
        lock.withLock {
            requestCount += 1
            if grantOnRequest {
                status = .authorized
            }
            return grantOnRequest
        }
    }

    @MainActor func registerForRemoteNotifications() {
        lock.withLock { registerRemoteCount += 1 }
    }

    @MainActor func unregisterForRemoteNotifications() {}

    @MainActor func clearDeliveredNotificationsAndBadge() {
        lock.withLock { clearedCount += 1 }
    }
}

private struct StaticAccessTokenProvider: AccessTokenProvider {
    let token: String
    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        AccessToken(value: token, session: 1)
    }
    func signOut() async throws(SessionNotWiped) {}
    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {}
}

private final class MutableClockBox: @unchecked Sendable {
    private let lock = NSLock()
    private var seconds: TimeInterval
    init(_ seconds: TimeInterval) { self.seconds = seconds }
    func now() -> Date { lock.withLock { Date(timeIntervalSince1970: seconds) } }
    func advance(by delta: TimeInterval) { lock.withLock { seconds += delta } }
}

private final class PushAppMockURLProtocol: URLProtocol {
    nonisolated(unsafe) static var handler: (@Sendable (URLRequest) throws -> (HTTPURLResponse, Data))?
    private static let recordedLock = NSLock()
    nonisolated(unsafe) static var recordedRequests: [(method: String, url: String, body: String)] = []

    static func reset() {
        recordedLock.withLock { recordedRequests.removeAll() }
        handler = nil
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        var bodyData = request.httpBody
        if bodyData == nil, let stream = request.httpBodyStream {
            stream.open()
            var data = Data()
            let bufSize = 4096
            let buf = UnsafeMutablePointer<UInt8>.allocate(capacity: bufSize)
            defer { buf.deallocate(); stream.close() }
            while stream.hasBytesAvailable {
                let read = stream.read(buf, maxLength: bufSize)
                if read > 0 { data.append(buf, count: read) } else { break }
            }
            bodyData = data
        }
        let method = request.httpMethod ?? "GET"
        let urlString = request.url?.absoluteString ?? ""
        let bodyString = bodyData.flatMap { String(data: $0, encoding: .utf8) } ?? ""
        Self.recordedLock.withLock {
            Self.recordedRequests.append((method, urlString, bodyString))
        }
        guard let handler = Self.handler else {
            client?.urlProtocol(self, didFailWithError: URLError(.cannotLoadFromNetwork))
            return
        }
        do {
            let (resp, data) = try handler(request)
            client?.urlProtocol(self, didReceive: resp, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: data)
            client?.urlProtocolDidFinishLoading(self)
        } catch {
            client?.urlProtocol(self, didFailWithError: error)
        }
    }

    override func stopLoading() {}
}

@MainActor
final class PushNotificationLifecycleTests: XCTestCase {
    private var defaults: UserDefaults!
    private var suiteName: String!

    override func setUp() {
        super.setUp()
        suiteName = "io.kodera.push.tests.\(UUID().uuidString)"
        defaults = UserDefaults(suiteName: suiteName)!
        PushAppMockURLProtocol.reset()
    }

    override func tearDown() {
        PushAppMockURLProtocol.reset()
        defaults.removePersistentDomain(forName: suiteName)
        defaults = nil
        suiteName = nil
        super.tearDown()
    }

    func testFirstChannelPermissionCooldownHandlesClockRollback() async throws {
        let bridge = RecordingPushBridge()
        bridge.status = .notDetermined
        bridge.grantOnRequest = false

        let clockBox = MutableClockBox(1_750_000_000)
        let coordinator = AppPushCoordinator(
            defaults: defaults,
            deviceIdDefaultsKey: "test.push.device_id",
            notificationSessionStore: InMemoryNotificationSessionStore(loopback: .admitForDevelopment),
            cleanupStore: PushCleanupStore(storage: InMemoryPushCleanupStorage(), loopback: .admitForDevelopment),
            ownershipStore: PushOwnershipStore(storage: InMemoryPushCleanupStorage()),
            bridge: bridge,
            apnsEnvironment: .sandbox,
            loopback: .admitForDevelopment,
            clock: { clockBox.now() }
        )

        coordinator.requestAuthorizationAfterFirstChannelIfNeeded { nil }
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(bridge.requestCount, 1)

        // Within 7 days: suppressed.
        clockBox.advance(by: 3 * 24 * 60 * 60)
        coordinator.requestAuthorizationAfterFirstChannelIfNeeded { nil }
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(bridge.requestCount, 1)

        // Clock rolled backward 10 years: clamps refusal timestamp to `now` and stays suppressed!
        clockBox.advance(by: -10 * 365 * 24 * 60 * 60)
        coordinator.requestAuthorizationAfterFirstChannelIfNeeded { nil }
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(bridge.requestCount, 1)

        // 7 days after the clamped time: eligible to prompt again.
        clockBox.advance(by: 7 * 24 * 60 * 60 + 1)
        bridge.grantOnRequest = true
        coordinator.requestAuthorizationAfterFirstChannelIfNeeded { nil }
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(bridge.requestCount, 2)
        XCTAssertEqual(bridge.registerRemoteCount, 1)
    }

    func testDedicatedNotificationSessionExchangeNeverCopiesAppTokenAndSupersedesDisplacedPusher() async throws {
        let issuer = "https://auth.kodera.io/realms/acme-corp"
        let subject = "user-sub-1"
        let orgId = "11111111-1111-4111-8111-111111111111"
        let coreOrigin = "https://api.kodera.io"
        let hsOrigin = "https://acme.kodera.io"
        let token1 = String(repeating: "aa", count: 32)
        let token2 = String(repeating: "bb", count: 32)

        PushAppMockURLProtocol.handler = { req in
            let url = req.url!
            if url.path.hasPrefix("/api/v1/push/subscriptions/") {
                return (HTTPURLResponse(url: url, statusCode: 204, httpVersion: nil, headerFields: nil)!, Data())
            }
            if url.path == "/_matrix/client/v3/pushers/set" || url.path == "/_matrix/client/v3/logout" {
                return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!, Data("{}".utf8))
            }
            return (HTTPURLResponse(url: url, statusCode: 404, httpVersion: nil, headerFields: nil)!, Data())
        }

        let requester = try CoreRequester(
            coreApiOrigin: coreOrigin,
            loopback: .refuse,
            tokens: StaticAccessTokenProvider(token: "oidc-access"),
            protocolClass: PushAppMockURLProtocol.self,
            timeout: 15
        )
        let appMatrixSession = try PersistedMatrixSession(
            homeserverOrigin: hsOrigin,
            serverName: "acme.kodera.io",
            userId: "@alice:acme.kodera.io",
            deviceId: "KDRAPPAAAAAAAAAAAAAAAAAAAAAAA",
            accessToken: "syt_app_secret_never_shared",
            refreshToken: "syr_app_refresh"
        )
        let notifMatrixSession = try PersistedMatrixSession(
            homeserverOrigin: hsOrigin,
            serverName: "acme.kodera.io",
            userId: "@alice:acme.kodera.io",
            deviceId: "KDRNOTIFAAAAAAAAAAAAAAAAAAAAA",
            accessToken: "syt_dedicated_notif_token",
            refreshToken: "syr_dedicated_notif_refresh"
        )

        let notifStore = InMemoryNotificationSessionStore(loopback: .refuse)
        let cleanupStore = PushCleanupStore(storage: InMemoryPushCleanupStorage(), loopback: .refuse)
        let ownershipStore = PushOwnershipStore(storage: InMemoryPushCleanupStorage())
        let bridge = RecordingPushBridge()
        bridge.status = .authorized

        let coordinator = AppPushCoordinator(
            defaults: defaults,
            deviceIdDefaultsKey: "test.push.device_id",
            notificationSessionStore: notifStore,
            cleanupStore: cleanupStore,
            ownershipStore: ownershipStore,
            bridge: bridge,
            apnsEnvironment: .production,
            loopback: .refuse,
            matrixProtocolClass: PushAppMockURLProtocol.self
        )

        let owner = PushOwnerContext(
            canonicalIssuer: issuer,
            subject: subject,
            organisationId: orgId,
            coreApiOrigin: coreOrigin,
            requester: requester,
            matrixSession: appMatrixSession,
            roomHints: [
                "!room1:acme.kodera.io": NotificationRoomHint(
                    canonicalIssuer: issuer,
                    organisationId: orgId,
                    channelId: "33333333-3333-4333-8333-333333333333",
                    isConfidential: true,
                    isDirect: false
                ),
            ],
            exchangeNotificationSession: { _, _ in notifMatrixSession }
        )

        // Seed stale Matrix cleanup for token2 to verify #528 r7 supersession before displaced cleanup.
        try cleanupStore.enqueue(PendingPushCleanup(
            appId: "io.kodera.app",
            pushkey: token2,
            matrixHomeserverOrigin: hsOrigin,
            matrixAccessToken: "syt_old",
            corePending: false,
            matrixPending: true
        ))

        coordinator.didReceiveApnsToken(token1) { owner }
        await coordinator.awaitPendingQueue()

        let storedKey = NotificationSessionRecord.makeRecordKey(
            canonicalIssuer: issuer,
            subject: subject,
            homeserverOrigin: hsOrigin
        )
        let storedNotif = try notifStore.load(recordKey: storedKey)
        // P0-02: shared store MUST hold dedicated `.notifications` credentials, NEVER `.app` token/device!
        XCTAssertEqual(storedNotif?.accessToken, "syt_dedicated_notif_token")
        XCTAssertEqual(storedNotif?.deviceId, "KDRNOTIFAAAAAAAAAAAAAAAAAAAAA")
        XCTAssertNotEqual(storedNotif?.accessToken, appMatrixSession.accessToken)
        XCTAssertNotEqual(storedNotif?.deviceId, appMatrixSession.deviceId)

        // Rotate to token2: supersedes stale token2 cleanup BEFORE cleaning displaced token1!
        coordinator.didReceiveApnsToken(token2) { owner }
        await coordinator.awaitPendingQueue()

        let matrixDeletes = PushAppMockURLProtocol.recordedRequests.filter {
            $0.url.hasSuffix("/_matrix/client/v3/pushers/set") && $0.body.contains("\"kind\":null")
        }
        XCTAssertEqual(matrixDeletes.count, 1)
        XCTAssertTrue(matrixDeletes[0].body.contains(token1))
        XCTAssertFalse(matrixDeletes[0].body.contains(token2))

        // Global retirement: claims IC-10, deletes Core + Matrix pusher + logs out `.notifications` device, clears shared store!
        let cleared = await coordinator.retirePushForBoundary(issuer: issuer, requester: requester, isGlobalBoundary: true)
        XCTAssertTrue(cleared)
        XCTAssertEqual(try notifStore.hasAnyRecords(), false)
        XCTAssertFalse(cleanupStore.hasPending())
        XCTAssertTrue(PushAppMockURLProtocol.recordedRequests.contains {
            $0.method == "DELETE" && $0.url.contains("/api/v1/push/subscriptions/")
        })
        XCTAssertTrue(PushAppMockURLProtocol.recordedRequests.contains {
            $0.method == "POST" && $0.url.hasSuffix("/_matrix/client/v3/logout")
        })
    }

    func testTokensNeverLeakedWhenNotificationExchangeUnavailable() async throws {
        let issuer = "https://auth.kodera.io/realms/acme-corp"
        let subject = "user-sub-1"
        let orgId = "11111111-1111-4111-8111-111111111111"
        let hsOrigin = "https://acme.kodera.io"

        let requester = try CoreRequester(
            coreApiOrigin: "https://api.kodera.io",
            loopback: .refuse,
            tokens: StaticAccessTokenProvider(token: "oidc-access"),
            protocolClass: PushAppMockURLProtocol.self,
            timeout: 15
        )
        let appMatrixSession = try PersistedMatrixSession(
            homeserverOrigin: hsOrigin,
            serverName: "acme.kodera.io",
            userId: "@alice:acme.kodera.io",
            deviceId: "KDRAPPAAAAAAAAAAAAAAAAAAAAAAA",
            accessToken: "syt_app_secret_never_shared",
            refreshToken: "syr_app_refresh"
        )
        let notifStore = InMemoryNotificationSessionStore(loopback: .refuse)
        let coordinator = AppPushCoordinator(
            defaults: defaults,
            deviceIdDefaultsKey: "test.push.device_id",
            notificationSessionStore: notifStore,
            cleanupStore: PushCleanupStore(storage: InMemoryPushCleanupStorage(), loopback: .refuse),
            ownershipStore: PushOwnershipStore(storage: InMemoryPushCleanupStorage()),
            bridge: RecordingPushBridge(),
            apnsEnvironment: .production,
            loopback: .refuse
        )

        let owner = PushOwnerContext(
            canonicalIssuer: issuer,
            subject: subject,
            organisationId: orgId,
            coreApiOrigin: "https://api.kodera.io",
            requester: requester,
            matrixSession: appMatrixSession,
            roomHints: [
                "!room1:acme.kodera.io": NotificationRoomHint(
                    canonicalIssuer: issuer,
                    organisationId: orgId,
                    channelId: nil,
                    isConfidential: true,
                    isDirect: true
                ),
            ],
            exchangeNotificationSession: nil
        )

        coordinator.syncNotificationSessionHints(owner: owner)
        let stored = try notifStore.load(
            recordKey: NotificationSessionRecord.makeRecordKey(
                canonicalIssuer: issuer,
                subject: subject,
                homeserverOrigin: hsOrigin
            )
        )
        XCTAssertNotNil(stored)
        XCTAssertNil(stored?.accessToken)
        XCTAssertNil(stored?.deviceId)
        XCTAssertEqual(stored?.canPerformNetworkWakeup, false)
    }

    func testPushTapTargetParserValidatesOpaqueFieldsAndRejectsInvalid() {
        let valid = PushTapTarget.parse(
            userInfo: [
                Dec3ApnsPayloadParser.routingRoomIdKey: "!room1:acme.kodera.io",
                Dec3ApnsPayloadParser.routingEventIdKey: "$ev123",
                Dec3ApnsPayloadParser.routingOrganisationIdKey: "11111111-1111-4111-8111-111111111111",
                Dec3ApnsPayloadParser.routingCanonicalIssuerKey: "https://auth.kodera.io/realms/acme-corp",
                Dec3ApnsPayloadParser.routingChannelIdKey: "33333333-3333-4333-8333-333333333333",
                Dec3ApnsPayloadParser.routingIsDirectKey: "0",
            ],
            loopback: .refuse
        )
        XCTAssertEqual(valid?.roomId, "!room1:acme.kodera.io")
        XCTAssertEqual(valid?.eventId, "$ev123")
        XCTAssertEqual(valid?.organisationId, "11111111-1111-4111-8111-111111111111")
        XCTAssertEqual(valid?.canonicalIssuer, "https://auth.kodera.io/realms/acme-corp")
        XCTAssertEqual(valid?.channelId, "33333333-3333-4333-8333-333333333333")
        XCTAssertEqual(valid?.isDirect, false)

        XCTAssertNil(PushTapTarget.parse(userInfo: [Dec3ApnsPayloadParser.routingRoomIdKey: "not-a-room"], loopback: .refuse))
    }

    func testCorePutFailureRetriesAndSupersededSuccessReRegistersAndSupersedesCleanup() async throws {
        let issuer = "https://auth.kodera.io/realms/acme-corp"
        let subject = "user-sub-core-retry"
        let orgId = "11111111-1111-4111-8111-111111111111"
        let coreOrigin = "https://api.kodera.io"
        let token = String(repeating: "cc", count: 32)

        final class CounterBox: @unchecked Sendable {
            private let lock = NSLock()
            var corePutAttempts = 0
            var failFirst = true
            var onPutStart: (@Sendable () -> Void)?
            func nextAttempt() -> (Int, Bool, (@Sendable () -> Void)?) {
                lock.withLock {
                    corePutAttempts += 1
                    return (corePutAttempts, failFirst, onPutStart)
                }
            }
        }
        let counter = CounterBox()

        PushAppMockURLProtocol.handler = { [counter] req in
            let url = req.url!
            if req.httpMethod == "PUT", url.path.hasPrefix("/api/v1/push/subscriptions/") {
                let (attempt, failFirst, hook) = counter.nextAttempt()
                hook?()
                if attempt == 1 && failFirst {
                    return (HTTPURLResponse(url: url, statusCode: 503, httpVersion: nil, headerFields: nil)!, Data())
                }
                return (HTTPURLResponse(url: url, statusCode: 204, httpVersion: nil, headerFields: nil)!, Data())
            }
            return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!, Data("{}".utf8))
        }

        let requester = try CoreRequester(
            coreApiOrigin: coreOrigin,
            loopback: .refuse,
            tokens: StaticAccessTokenProvider(token: "oidc-access"),
            protocolClass: PushAppMockURLProtocol.self,
            timeout: 15
        )
        let cleanupStore = PushCleanupStore(storage: InMemoryPushCleanupStorage(), loopback: .refuse)
        let ownershipStore = PushOwnershipStore(storage: InMemoryPushCleanupStorage())
        let coordinator = AppPushCoordinator(
            defaults: defaults,
            deviceIdDefaultsKey: "test.push.device_id",
            notificationSessionStore: InMemoryNotificationSessionStore(loopback: .refuse),
            cleanupStore: cleanupStore,
            ownershipStore: ownershipStore,
            bridge: RecordingPushBridge(),
            apnsEnvironment: .production,
            loopback: .refuse,
            matrixProtocolClass: PushAppMockURLProtocol.self
        )
        let owner = PushOwnerContext(
            canonicalIssuer: issuer,
            subject: subject,
            organisationId: orgId,
            coreApiOrigin: coreOrigin,
            requester: requester,
            matrixSession: nil,
            roomHints: [:],
            exchangeNotificationSession: nil
        )

        // (a) Core PUT fails with 503 -> persisted provisional registration MUST stay `confirmed == false`!
        coordinator.didReceiveApnsToken(token) { owner }
        await coordinator.awaitPendingQueue()
        XCTAssertEqual(counter.corePutAttempts, 1)
        XCTAssertEqual(coordinator.activeCoreRegistration?.confirmed, false)

        // Next reconcile MUST retry Core PUT and flip `confirmed == true`!
        coordinator.scheduleReconcile { owner }
        await coordinator.awaitPendingQueue()
        XCTAssertEqual(counter.corePutAttempts, 2)
        XCTAssertEqual(coordinator.activeCoreRegistration?.confirmed, true)

        // (b) Supersession during PUT: rotate token2, claim/bump generation while PUT is in flight ->
        // enqueues Core cleanup and leaves `confirmed == false`, then next reconcile re-registers & supersedes cleanup!
        final class OnceFlag: @unchecked Sendable {
            private let lock = NSLock()
            private var fired = false
            func tryFire() -> Bool {
                lock.withLock {
                    if fired { return false }
                    fired = true
                    return true
                }
            }
        }
        let token2 = String(repeating: "dd", count: 32)
        let onceFlag = OnceFlag()
        counter.onPutStart = { [coordinator, onceFlag] in
            if onceFlag.tryFire() {
                Task { @MainActor [coordinator] in
                    _ = coordinator.claimSharedNotificationSessionsForSignOut(issuer: nil)
                }
                Thread.sleep(forTimeInterval: 0.05)
            }
        }
        coordinator.didReceiveApnsToken(token2) { owner }
        await coordinator.awaitPendingQueue()
        XCTAssertEqual(counter.corePutAttempts, 3)
        XCTAssertTrue(cleanupStore.hasPending())
        XCTAssertEqual(coordinator.activeCoreRegistration?.confirmed, false)

        counter.onPutStart = nil
        coordinator.scheduleReconcile { owner }
        await coordinator.awaitPendingQueue()
        XCTAssertEqual(counter.corePutAttempts, 4)
        XCTAssertEqual(coordinator.activeCoreRegistration?.confirmed, true)
        XCTAssertFalse(cleanupStore.hasPending())
    }

    func testInitialClaimPreservesNotifLogoutDurablyAndPropagatesCleanupEnqueueFailures() async throws {
        let issuer = "https://auth.kodera.io/realms/acme-corp"
        let subject = "user-sub-logout"
        let orgId = "11111111-1111-4111-8111-111111111111"
        let hsOrigin = "https://acme.kodera.io"

        let notifStore = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: hsOrigin,
            subject: subject,
            accessToken: "syt_notif_to_logout",
            refreshToken: "syr_notif_refresh",
            deviceId: "KDRNOTIFLOGOUTAAAAAAAAAAAAAAA",
            canonicalIssuer: issuer,
            organisationId: orgId,
            roomHints: [:]
        )
        try notifStore.save(record)

        // First fail `/logout` transiently (503) so durable `matrixLogoutPending` entry persists in `PushCleanupStore`.
        PushAppMockURLProtocol.handler = { req in
            let url = req.url!
            if url.path == "/_matrix/client/v3/logout" {
                return (HTTPURLResponse(url: url, statusCode: 503, httpVersion: nil, headerFields: nil)!, Data())
            }
            return (HTTPURLResponse(url: url, statusCode: 204, httpVersion: nil, headerFields: nil)!, Data())
        }

        let cleanupStorage = InMemoryPushCleanupStorage()
        let cleanupStore = PushCleanupStore(storage: cleanupStorage, loopback: .refuse)
        let coordinator = AppPushCoordinator(
            defaults: defaults,
            deviceIdDefaultsKey: "test.push.device_id",
            notificationSessionStore: notifStore,
            cleanupStore: cleanupStore,
            ownershipStore: PushOwnershipStore(storage: InMemoryPushCleanupStorage()),
            bridge: RecordingPushBridge(),
            apnsEnvironment: .production,
            loopback: .refuse,
            matrixProtocolClass: PushAppMockURLProtocol.self
        )

        // Initial synchronous claim (like signOutAllMultiIssuer) extracts `.notifications` credentials BEFORE retire!
        let initialClaim = coordinator.claimSharedNotificationSessionsForSignOut(issuer: nil)
        XCTAssertEqual(initialClaim.claimed.count, 1)
        XCTAssertEqual(initialClaim.claimed[0].previousAccessToken, "syt_notif_to_logout")

        let retired = await coordinator.retirePushForBoundary(
            issuer: issuer,
            requester: nil,
            isGlobalBoundary: true,
            initialClaimedSessions: initialClaim.claimed
        )
        XCTAssertTrue(retired)
        // Durable logout obligation survived the 503 outage in `cleanupStore`!
        let pending = cleanupStore.pending()
        XCTAssertEqual(pending.count, 1)
        XCTAssertTrue(pending[0].matrixLogoutPending)
        XCTAssertEqual(pending[0].matrixAccessToken, "syt_notif_to_logout")

        // Now `/logout` recovers (200) -> replay discharges the durable `.notifications` logout!
        PushAppMockURLProtocol.handler = { req in
            let url = req.url!
            return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!, Data("{}".utf8))
        }
        let replayed = await coordinator.replayPendingCleanupsNow(requester: nil, activeIssuer: nil)
        XCTAssertTrue(replayed)
        XCTAssertFalse(cleanupStore.hasPending())

        // P1-04: Enqueue failure + unavailable remote delete MUST return `false` and preserve device ID!
        let deviceId = coordinator.reserveOrLoadDeviceId()
        cleanupStorage.setInjectedFailure(.keychain(errSecInteractionNotAllowed))
        let failedRetire = await coordinator.retirePushForBoundary(issuer: issuer, requester: nil, isGlobalBoundary: true)
        XCTAssertFalse(failedRetire)
        XCTAssertEqual(coordinator.existingDeviceId(), deviceId)
        cleanupStorage.setInjectedFailure(nil)

        // P1-06: Scoped workspace notification clear failure MUST propagate `false`!
        try notifStore.save(record, allowReplacingClaimed: true)
        notifStore.setInjectedClearFailure(.keychain(errSecInteractionNotAllowed))
        let scopedOk = await coordinator.retireMatrixOwnershipForWorkspace(
            issuer: issuer,
            organisationId: orgId,
            homeserverOrigin: hsOrigin,
            subject: subject
        )
        XCTAssertFalse(scopedOk)
        notifStore.setInjectedClearFailure(nil)
    }
}
