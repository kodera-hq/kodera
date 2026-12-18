import Foundation
@testable import KoderaAuth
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

    func testFailedEnqueueAndDirectLogoutRetainsPendingNotificationLogoutAcrossColdRestart() async throws {
        let issuer = "https://auth.kodera.io/realms/acme-corp"
        let subject = "user-sub-p104"
        let orgId = "11111111-1111-4111-8111-111111111111"
        let hsOrigin = "https://acme.kodera.io"

        let notifStore = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: hsOrigin,
            subject: subject,
            accessToken: "syt_notif_survives_double_fail",
            refreshToken: "syr_notif_refresh",
            deviceId: "KDRNOTIFP104AAAAAAAAAAAAAAAAA",
            canonicalIssuer: issuer,
            organisationId: orgId,
            roomHints: [:]
        )
        try notifStore.save(record)

        // Both cleanupStore.enqueue AND direct /_matrix/client/v3/logout fail!
        let cleanupStorage = InMemoryPushCleanupStorage()
        cleanupStorage.setInjectedFailure(.keychain(errSecInteractionNotAllowed))
        let cleanupStore = PushCleanupStore(storage: cleanupStorage, loopback: .refuse)
        let ownershipStorage = InMemoryPushCleanupStorage()
        let ownershipStore = PushOwnershipStore(storage: ownershipStorage)

        PushAppMockURLProtocol.handler = { req in
            let url = req.url!
            return (HTTPURLResponse(url: url, statusCode: 503, httpVersion: nil, headerFields: nil)!, Data())
        }

        let coordinator = AppPushCoordinator(
            defaults: defaults,
            deviceIdDefaultsKey: "test.push.device_id",
            notificationSessionStore: notifStore,
            cleanupStore: cleanupStore,
            ownershipStore: ownershipStore,
            bridge: RecordingPushBridge(),
            apnsEnvironment: .production,
            loopback: .refuse,
            matrixProtocolClass: PushAppMockURLProtocol.self
        )

        let retired = await coordinator.retirePushForBoundary(
            issuer: issuer,
            requester: nil,
            isGlobalBoundary: true
        )
        XCTAssertFalse(retired)
        XCTAssertTrue(coordinator.hasPendingCleanups())
        XCTAssertEqual(ownershipStore.load().pendingNotificationLogouts.count, 1)
        XCTAssertEqual(ownershipStore.load().pendingNotificationLogouts[0].accessToken, "syt_notif_survives_double_fail")

        // Simulate cold restart into a brand-new coordinator sharing the persisted ownership & cleanup stores.
        cleanupStorage.setInjectedFailure(nil)
        PushAppMockURLProtocol.reset()
        PushAppMockURLProtocol.handler = { req in
            let url = req.url!
            return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!, Data("{}".utf8))
        }

        let recoveredCoordinator = AppPushCoordinator(
            defaults: defaults,
            deviceIdDefaultsKey: "test.push.device_id",
            notificationSessionStore: notifStore,
            cleanupStore: PushCleanupStore(storage: cleanupStorage, loopback: .refuse),
            ownershipStore: PushOwnershipStore(storage: ownershipStorage),
            bridge: RecordingPushBridge(),
            apnsEnvironment: .production,
            loopback: .refuse,
            matrixProtocolClass: PushAppMockURLProtocol.self
        )
        XCTAssertTrue(recoveredCoordinator.hasPendingCleanups())
        let replayed = await recoveredCoordinator.replayPendingCleanupsNow(requester: nil, activeIssuer: nil)
        XCTAssertTrue(replayed)
        XCTAssertFalse(recoveredCoordinator.hasPendingCleanups())
        XCTAssertTrue(ownershipStore.load().pendingNotificationLogouts.isEmpty)
        XCTAssertTrue(PushAppMockURLProtocol.recordedRequests.contains { $0.url.contains("/_matrix/client/v3/logout") })
    }

    func testAccountDeletionForwardsInitialClaimedNotificationLogout() async throws {
        let issuer = "https://auth.kodera.test/realms/acme-corp"
        let subject = "sub-acme"
        let orgId = "11111111-1111-4111-8111-111111111111"
        let hsOrigin = "https://acme-corp.kodera.test"
        let deletionId = UUID().uuidString.lowercased()

        let notifStore = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: hsOrigin,
            subject: subject,
            accessToken: "syt_acct_del_notif_token",
            refreshToken: "syr_acct_del",
            deviceId: "KDRACCTDELAAAAAAAAAAAAAAAAAAA",
            canonicalIssuer: issuer,
            organisationId: orgId,
            roomHints: [:]
        )
        try notifStore.save(record)

        let cleanupStorage = InMemoryPushCleanupStorage()
        let cleanupStore = PushCleanupStore(storage: cleanupStorage, loopback: .refuse)
        let signInConfig = try SignInConfiguration(
            clientID: "kodera-ios",
            admittedIssuerOrigins: ["https://auth.kodera.test"],
            loopback: .refuse
        )
        let appConfig = AppConfiguration(
            discoveryConfiguration: nil,
            signIn: signInConfig,
            coreApiOrigin: "https://core.kodera.test",
            developmentIssuer: nil,
            consoleOrigin: nil
        )
        let issuerStore = InMemoryMultiIssuerTokenStore()

        actor StaticAuthBackend: AuthorizationBackend {
            func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure) -> StoredGrant {
                StoredGrant(issuer: issuer.issuer, archive: Data("g".utf8), subject: "sub-acme")
            }
            func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
                FreshToken(accessToken: "core-tok", grant: grant, idToken: "id-tok")
            }
            func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {}
        }

        let service = KoderaSignInService(configuration: signInConfig, issuerStore: issuerStore, backend: StaticAuthBackend())
        _ = try await service.signIn(issuer: issuer)
        defaults.set(true, forKey: FirstLaunch.markerKey)

        PushAppMockURLProtocol.handler = { req in
            let url = req.url!
            if url.path == "/api/v1/me/privacy/deletions" {
                let body = """
                {"id":"\(deletionId)","scope":"account","kind":"deletion","status":"queued"}
                """
                return (HTTPURLResponse(url: url, statusCode: 202, httpVersion: nil, headerFields: ["Content-Type": "application/json"])!, Data(body.utf8))
            }
            if url.path == "/_matrix/client/v3/logout" {
                return (HTTPURLResponse(url: url, statusCode: 503, httpVersion: nil, headerFields: nil)!, Data())
            }
            if url.path.hasSuffix("/me") {
                let me = """
                {"id":"11111111-2222-4333-8444-555555555555","email":"a@kodera.test","display_name":"Ada","organisations":[{"organisation":{"id":"\(orgId)","slug":"acme-corp","name":"Acme","realm":"acme-corp"},"role":"member","state":"active"}]}
                """
                return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: ["Content-Type": "application/json"])!, Data(me.utf8))
            }
            return (HTTPURLResponse(url: url, statusCode: 204, httpVersion: nil, headerFields: nil)!, Data())
        }

        let model = AppSessionModel(
            configuration: appConfig,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokens in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: tokens,
                    protocolClass: PushAppMockURLProtocol.self,
                    timeout: 5
                )
            },
            matrixProtocolClass: PushAppMockURLProtocol.self,
            confidentialTrustStoreWipe: {},
            issuerStore: issuerStore,
            notificationSessionStore: notifStore,
            pushCleanupStore: cleanupStore,
            pushOwnershipStore: PushOwnershipStore(storage: InMemoryPushCleanupStorage()),
            pushBridge: RecordingPushBridge()
        )
        await model.start()
        guard case .signedIn = model.phase else {
            return XCTFail("Expected signedIn phase, got \(model.phase)")
        }

        let result = await model.requestAccountDeletion(reason: nil, idempotencyKey: UUID())
        guard case .success = result else {
            return XCTFail("Expected successful account deletion receipt")
        }
        // Wait for async sign-out task & push coordinator queue to drain.
        for _ in 0..<50 where model.signingOut || cleanupStore.pending().isEmpty {
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
        await model.pushCoordinator.awaitPendingQueue()

        let pending = cleanupStore.pending()
        XCTAssertTrue(
            pending.contains { $0.matrixLogoutPending && $0.matrixAccessToken == "syt_acct_del_notif_token" },
            "Account deletion MUST forward its initial claimed .notifications credential into signOut logout cleanup"
        )
    }

    func testSameIssuerScopedNotificationCleanupRetriesByRecordKeyPreservingLiveSibling() async throws {
        let issuer = "https://auth.kodera.test/realms/shared-realm"
        let subject = "sub-shared"
        let outgoingOrgId = "11111111-1111-4111-8111-111111111111"
        let siblingOrgId = "22222222-2222-4222-8222-222222222222"
        let outgoingOrigin = "https://ws-a.kodera.test"
        let siblingOrigin = "https://ws-b.kodera.test"

        let notifStore = InMemoryNotificationSessionStore(loopback: .refuse)
        let outgoingRecord = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: outgoingOrigin,
            subject: subject,
            accessToken: "syt_ws_a_outgoing",
            refreshToken: "syr_a",
            deviceId: "KDRWSAOUTGOINGAAAAAAAAAAAAAAA",
            canonicalIssuer: issuer,
            organisationId: outgoingOrgId,
            roomHints: [:]
        )
        let siblingRecord = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: siblingOrigin,
            subject: subject,
            accessToken: "syt_ws_b_live",
            refreshToken: "syr_b",
            deviceId: "KDRWSBLIVEAAAAAAAAAAAAAAAAAAA",
            canonicalIssuer: issuer,
            organisationId: siblingOrgId,
            roomHints: [:]
        )
        try notifStore.save(outgoingRecord)
        try notifStore.save(siblingRecord)

        let signInConfig = try SignInConfiguration(
            clientID: "kodera-ios",
            admittedIssuerOrigins: ["https://auth.kodera.test"],
            loopback: .refuse
        )
        let appConfig = AppConfiguration(
            discoveryConfiguration: nil,
            signIn: signInConfig,
            coreApiOrigin: "https://core.kodera.test",
            developmentIssuer: nil,
            consoleOrigin: nil
        )
        let issuerStore = InMemoryMultiIssuerTokenStore()

        actor StaticAuthBackend: AuthorizationBackend {
            func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure) -> StoredGrant {
                StoredGrant(issuer: issuer.issuer, archive: Data("g".utf8), subject: "sub-shared")
            }
            func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
                FreshToken(accessToken: "core-tok", grant: grant, idToken: "id-tok")
            }
            func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {}
        }

        let service = KoderaSignInService(configuration: signInConfig, issuerStore: issuerStore, backend: StaticAuthBackend())
        _ = try await service.signIn(issuer: issuer)

        PushAppMockURLProtocol.handler = { req in
            let url = req.url!
            if url.path.hasSuffix("/me") {
                let me = """
                {
                  "id":"11111111-2222-4333-8444-555555555555",
                  "email":"a@kodera.test",
                  "display_name":"Ada",
                  "organisations":[
                    {"organisation":{"id":"\(outgoingOrgId)","slug":"ws-alpha","name":"WS A","realm":"shared-realm"},"role":"member","state":"active"},
                    {"organisation":{"id":"\(siblingOrgId)","slug":"ws-bravo","name":"WS B","realm":"shared-realm"},"role":"member","state":"active"}
                  ]
                }
                """
                return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: ["Content-Type": "application/json"])!, Data(me.utf8))
            }
            if url.path.hasSuffix("/tenants") {
                return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: ["Content-Type": "application/json"])!, Data(#"{"data":[],"has_more":false}"#.utf8))
            }
            if url.path.hasPrefix("/_matrix/") {
                return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!, Data("{}".utf8))
            }
            return (HTTPURLResponse(url: url, statusCode: 404, httpVersion: nil, headerFields: nil)!, Data())
        }

        defaults.set(true, forKey: FirstLaunch.markerKey)
        let model = AppSessionModel(
            configuration: appConfig,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokens in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: tokens,
                    protocolClass: PushAppMockURLProtocol.self,
                    timeout: 5
                )
            },
            matrixProtocolClass: PushAppMockURLProtocol.self,
            fetchWorkspace: { orgId in
                let snapshot = WorkspaceSnapshot(
                    organisationId: orgId,
                    state: .initialised,
                    setup: WorkspaceSetup(state: .ready, reason: nil),
                    canInitialise: false,
                    id: "ws-\(orgId)",
                    categories: [],
                    uncategorisedChannels: []
                )
                return .loaded(snapshot)
            },
            matrixSessionExchange: MatrixSessionExchangeWiring(isEnabled: false, interactiveFallbackAvailable: false),
            confidentialTrustStoreWipe: {},
            issuerStore: issuerStore,
            notificationSessionStore: notifStore,
            pushCleanupStore: PushCleanupStore(storage: InMemoryPushCleanupStorage(), loopback: .refuse),
            pushOwnershipStore: PushOwnershipStore(storage: InMemoryPushCleanupStorage()),
            pushBridge: RecordingPushBridge()
        )
        model.setForeground(true)
        await model.start()
        for _ in 0..<50 {
            if case .loaded = model.member { break }
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
        model.selectOrganisation(id: outgoingOrgId)
        for _ in 0..<50 where model.presentationWorkspace?.organisationId != outgoingOrgId {
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
        guard case .signedIn = model.phase, model.presentationWorkspace?.organisationId == outgoingOrgId else {
            return XCTFail("Expected signedIn phase on outgoing workspace A (phase=\(model.phase), member=\(model.member), ws=\(String(describing: model.presentationWorkspace?.organisationId)))")
        }

        // Seed outgoing WS A active Matrix session AND inject a notification clear failure BEFORE calling `signOutWorkspace()`.
        model.activeMatrixSession = try PersistedMatrixSession(
            homeserverOrigin: outgoingOrigin,
            serverName: "ws-a.kodera.test",
            userId: "@sub-shared:ws-a.kodera.test",
            deviceId: "KDRAPPWSAAAAAAAAAAAAAAAAAAAAA",
            accessToken: "syt_app_ws_a",
            refreshToken: nil
        )
        let outgoingKey = outgoingRecord.recordKey
        notifStore.setInjectedClearFailure(.keychain(errSecInteractionNotAllowed))

        // Exercise the REAL same-issuer `signOutWorkspace()` path (which calls `retrySignOut()` immediately!).
        model.signOutWorkspace()
        for _ in 0..<80 where model.presentationWorkspace?.organisationId != siblingOrgId || !model.pendingFailedRecordKeyNotificationCleanups.contains(outgoingKey) {
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
        await model.pushCoordinator.awaitPendingQueue()

        // `signOutWorkspace()` MUST have cleared `activeMatrixSession` BEFORE `retrySignOut()` so the outgoing
        // `recordKey` is NOT falsely dropped as `liveRecordKey` while the sibling is still loading!
        XCTAssertNil(model.activeMatrixSession)
        XCTAssertTrue(
            model.pendingFailedRecordKeyNotificationCleanups.contains(outgoingKey),
            "Failed outgoing recordKey MUST survive immediate retrySignOut() during same-issuer signOutWorkspace()"
        )
        // Verify UserDefaults persistence round-trip of recordKey containing NUL separator!
        model.pendingFailedRecordKeyNotificationCleanups.removeAll()
        model.loadPendingFailedIssuerCleanups()
        XCTAssertTrue(model.pendingFailedRecordKeyNotificationCleanups.contains(outgoingKey))

        // Now storage recovers and sibling WS B becomes active on the SAME issuer -> retry retires ONLY WS A!
        notifStore.setInjectedClearFailure(nil)
        model.activeMatrixSession = try PersistedMatrixSession(
            homeserverOrigin: siblingOrigin,
            serverName: "ws-b.kodera.test",
            userId: "@sub-shared:ws-b.kodera.test",
            deviceId: "KDRAPPWSBBBBBBBBBBBBBBBBBBBBB",
            accessToken: "syt_app_ws_b",
            refreshToken: nil
        )
        await model.retryPendingFailedIssuerCleanups()

        XCTAssertTrue(model.pendingFailedRecordKeyNotificationCleanups.isEmpty)
        XCTAssertNil(try notifStore.load(recordKey: outgoingKey), "Outgoing workspace A record MUST be retired on retry")
        let survivingSibling = try notifStore.load(recordKey: siblingRecord.recordKey)
        XCTAssertEqual(survivingSibling?.accessToken, "syt_ws_b_live", "Live same-issuer sibling workspace B record MUST remain untouched")
    }
}
