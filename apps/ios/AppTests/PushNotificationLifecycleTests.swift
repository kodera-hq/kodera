import Foundation
@testable import Kodera
import KoderaAuth
@testable import KoderaClient
import KoderaDomain
import KoderaNotificationSession
import XCTest

private final class StubPushBridge: PushNotificationCenterBridge, @unchecked Sendable {
    private let lock = NSLock()
    var status: PushAuthorizationState
    var grantResult: Bool
    var requestCount = 0
    var registerRemoteCount = 0
    var clearBadgeCount = 0

    init(status: PushAuthorizationState = .notDetermined, grantResult: Bool = true) {
        self.status = status
        self.grantResult = grantResult
    }

    func authorizationStatus() async -> PushAuthorizationState {
        lock.withLock { status }
    }

    func requestAuthorization() async -> Bool {
        lock.withLock {
            requestCount += 1
            if grantResult { status = .authorized }
            return grantResult
        }
    }

    @MainActor func registerForRemoteNotifications() {
        lock.withLock { registerRemoteCount += 1 }
    }

    @MainActor func unregisterForRemoteNotifications() {}

    @MainActor func clearDeliveredNotificationsAndBadge() {
        lock.withLock { clearBadgeCount += 1 }
    }
}

private final class PushLifecycleClock: @unchecked Sendable {
    private let lock = NSLock()
    var now: Date
    init(_ date: Date) { self.now = date }
    func get() -> Date { lock.withLock { now } }
    func advance(by seconds: TimeInterval) { lock.withLock { now = now.addingTimeInterval(seconds) } }
}

private final class PushAppMockURLProtocol: URLProtocol, @unchecked Sendable {
    nonisolated(unsafe) static var handler: (@Sendable (URLRequest) -> (HTTPURLResponse, Data))?
    nonisolated(unsafe) static var requests: [URLRequest] = []
    static let lock = NSLock()

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        var copy = request
        if copy.httpBody == nil, let stream = copy.httpBodyStream {
            stream.open()
            var data = Data()
            var buf = [UInt8](repeating: 0, count: 4096)
            while stream.hasBytesAvailable {
                let n = stream.read(&buf, maxLength: buf.count)
                if n > 0 { data.append(buf, count: n) } else { break }
            }
            stream.close()
            copy.httpBody = data
        }
        Self.lock.withLock { Self.requests.append(copy) }
        guard let handler = Self.handler else {
            client?.urlProtocol(self, didFailWithError: URLError(.badServerResponse))
            return
        }
        let (resp, body) = handler(copy)
        client?.urlProtocol(self, didReceive: resp, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: body)
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

private struct PushTestTokenProvider: AccessTokenProvider {
    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        AccessToken(value: "core-access-tok", session: 1)
    }
    func signOut() async throws(SessionNotWiped) {}
    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {}
}

@MainActor
final class PushNotificationLifecycleTests: XCTestCase {
    private let issuer = "https://auth.kodera.io/realms/acme-corp"
    private let orgId = "11111111-1111-4111-8111-111111111111"
    private let channelId = "22222222-2222-4222-8222-222222222222"
    private let roomId = "!room1:matrix.kodera.io"
    private let eventId = "$evt1"
    private let tokenA = String(repeating: "aa", count: 32)
    private let tokenB = String(repeating: "bb", count: 32)

    private func makeDefaults() -> UserDefaults {
        let suite = "io.kodera.tests.push.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        return defaults
    }

    override func tearDown() {
        PushAppMockURLProtocol.handler = nil
        PushAppMockURLProtocol.lock.withLock { PushAppMockURLProtocol.requests.removeAll() }
        super.tearDown()
    }

    func testFirstChannelPermissionCooldownHandlesClockRollback() async throws {
        let defaults = makeDefaults()
        let clock = PushLifecycleClock(Date(timeIntervalSince1970: 1_700_000_000))
        let bridge = StubPushBridge(status: .notDetermined, grantResult: false)
        let coordinator = AppPushCoordinator(
            defaults: defaults,
            deviceIdDefaultsKey: "test.push.device_id",
            notificationSessionStore: InMemoryNotificationSessionStore(loopback: .refuse),
            cleanupStore: PushCleanupStore(storage: InMemoryPushCleanupStorage(), loopback: .refuse),
            bridge: bridge,
            apnsEnvironment: .sandbox,
            loopback: .refuse,
            clock: { clock.get() }
        )

        // 1. Initial denial sets cooldown timestamp.
        coordinator.requestAuthorizationAfterFirstChannelIfNeeded { nil }
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertEqual(bridge.requestCount, 1)

        // 2. Retry within 7 days is suppressed.
        clock.advance(by: 3 * 24 * 60 * 60)
        coordinator.requestAuthorizationAfterFirstChannelIfNeeded { nil }
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertEqual(bridge.requestCount, 1)

        // 3. Clock rollback backward clamps timestamp instead of locking out forever.
        clock.advance(by: -10 * 24 * 60 * 60)
        coordinator.requestAuthorizationAfterFirstChannelIfNeeded { nil }
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertEqual(bridge.requestCount, 1)

        // 4. Advancing 7 days + 1s from clamped time re-prompts and grants.
        bridge.grantResult = true
        clock.advance(by: AppPushCoordinator.refusalCooldownSeconds + 1)
        coordinator.requestAuthorizationAfterFirstChannelIfNeeded { nil }
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertEqual(bridge.requestCount, 2)
        XCTAssertEqual(bridge.registerRemoteCount, 1)
    }

    func testRotationSupersedesNewPusherBeforeCleaningDisplacedPusherAndIC10Claim() async throws {
        let defaults = makeDefaults()
        let nsStore = InMemoryNotificationSessionStore(loopback: .refuse)
        let cleanupStore = PushCleanupStore(storage: InMemoryPushCleanupStorage(), loopback: .refuse)
        let bridge = StubPushBridge(status: .authorized, grantResult: true)

        PushAppMockURLProtocol.handler = { req in
            let status = req.httpMethod == "PUT" ? 204 : 200
            let resp = HTTPURLResponse(url: req.url!, statusCode: status, httpVersion: "HTTP/1.1", headerFields: nil)!
            return (resp, Data("{}".utf8))
        }

        let requester = try CoreRequester(
            coreApiOrigin: "https://core.kodera.io",
            loopback: .refuse,
            tokens: PushTestTokenProvider(),
            protocolClass: PushAppMockURLProtocol.self,
            timeout: 5
        )
        let session = try PersistedMatrixSession(
            homeserverOrigin: "https://matrix.kodera.io",
            serverName: "matrix.kodera.io",
            userId: "@alice:matrix.kodera.io",
            deviceId: "DEV1",
            accessToken: "mat-access-1",
            refreshToken: nil
        )
        let owner = PushOwnerContext(
            canonicalIssuer: issuer,
            organisationId: orgId,
            coreApiOrigin: "https://core.kodera.io",
            requester: requester,
            matrixSession: session,
            roomHints: [
                roomId: NotificationRoomHint(
                    canonicalIssuer: issuer,
                    organisationId: orgId,
                    channelId: channelId,
                    isConfidential: true,
                    isDirect: false
                ),
            ]
        )

        let coordinator = AppPushCoordinator(
            defaults: defaults,
            deviceIdDefaultsKey: "test.push.device_id",
            notificationSessionStore: nsStore,
            cleanupStore: cleanupStore,
            bridge: bridge,
            apnsEnvironment: .production,
            loopback: .refuse,
            matrixProtocolClass: PushAppMockURLProtocol.self
        )

        // Register token A.
        coordinator.didReceiveApnsToken(tokenA) { owner }
        await coordinator.awaitPendingQueue()

        let storedRecord = try XCTUnwrap(try nsStore.load(issuer: issuer))
        XCTAssertEqual(storedRecord.role, .notifications)
        XCTAssertFalse(storedRecord.claimedForSignOut)
        XCTAssertEqual(storedRecord.roomHints[roomId]?.isConfidential, true)

        // Seed a stale pending deletion for token B before rotating A -> B (#528 r7 regression).
        try cleanupStore.enqueue(PendingPushCleanup(
            appId: "io.kodera.app",
            pushkey: tokenB,
            coreDeviceId: nil,
            issuer: issuer,
            organisationId: orgId,
            matrixHomeserverOrigin: "https://matrix.kodera.io",
            matrixAccessToken: "old-tok",
            corePending: false,
            matrixPending: true
        ))

        PushAppMockURLProtocol.lock.withLock { PushAppMockURLProtocol.requests.removeAll() }

        // Rotate A -> B: must register B, supersede stale deletion for B, and delete displaced A ONLY!
        coordinator.didReceiveApnsToken(tokenB) { owner }
        await coordinator.awaitPendingQueue()

        let rotationRequests = PushAppMockURLProtocol.lock.withLock { PushAppMockURLProtocol.requests }
        let matrixDeletes = rotationRequests.compactMap { req -> String? in
            guard req.url?.path == "/_matrix/client/v3/pushers/set",
                  let body = req.httpBody,
                  let obj = try? JSONSerialization.jsonObject(with: body) as? [String: Any],
                  obj["kind"] is NSNull else { return nil }
            return obj["pushkey"] as? String
        }
        XCTAssertEqual(matrixDeletes, [tokenA], "Only displaced pusher A may be deleted; stale deletion for B must be superseded")

        // IC-10 retirement: claim -> delete Core + Matrix -> clear shared Keychain + badge.
        await coordinator.retirePushForBoundary(issuer: issuer, requester: requester, isGlobalBoundary: true)
        XCTAssertNil(try nsStore.load(issuer: issuer))
        XCTAssertFalse(cleanupStore.hasPending())
        XCTAssertEqual(bridge.clearBadgeCount, 1)
    }

    func testPushTapTargetParserValidatesOpaqueFieldsAndRejectsInvalid() {
        let valid = PushTapTarget.parse(
            userInfo: [
                Dec3ApnsPayloadParser.routingRoomIdKey: roomId,
                Dec3ApnsPayloadParser.routingEventIdKey: eventId,
                Dec3ApnsPayloadParser.routingOrganisationIdKey: orgId,
                Dec3ApnsPayloadParser.routingCanonicalIssuerKey: issuer,
                Dec3ApnsPayloadParser.routingChannelIdKey: channelId,
                Dec3ApnsPayloadParser.routingIsDirectKey: "0",
            ],
            loopback: .refuse
        )
        XCTAssertEqual(
            valid,
            PushTapTarget(
                canonicalIssuer: issuer,
                organisationId: orgId,
                roomId: roomId,
                eventId: eventId,
                channelId: channelId,
                isDirect: false
            )
        )

        XCTAssertNil(PushTapTarget.parse(userInfo: ["kodera_room_id": "not-a-room-id"], loopback: .refuse))
    }
}
