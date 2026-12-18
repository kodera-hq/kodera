import Foundation
import KoderaDomainCore
@testable import KoderaNotificationSession
import Security
import XCTest

private final class StubEventClassifier: NotificationEventClassifier, @unchecked Sendable {
    private let lock = NSLock()
    private var response: NotificationEventClassification
    private var calls: [(origin: String, roomId: String, eventId: String)] = []
    private var hook: (@Sendable () -> Void)?

    init(_ response: NotificationEventClassification, onCall: (@Sendable () -> Void)? = nil) {
        self.response = response
        self.hook = onCall
    }

    var callCount: Int { lock.withLock { calls.count } }

    func classifyEvent(
        homeserverOrigin: String,
        accessToken: String,
        roomId: String,
        eventId: String
    ) async -> NotificationEventClassification {
        let h = lock.withLock { () -> (@Sendable () -> Void)? in
            calls.append((homeserverOrigin, roomId, eventId))
            return hook
        }
        h?()
        return lock.withLock { response }
    }
}

private final class NSEMockURLProtocol: URLProtocol, @unchecked Sendable {
    nonisolated(unsafe) static var handler: (@Sendable (URLRequest) -> (HTTPURLResponse, Data))?
    nonisolated(unsafe) static var redirectTo: URL?

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        if let target = Self.redirectTo, let reqURL = request.url {
            let redirect = HTTPURLResponse(
                url: reqURL,
                statusCode: 302,
                httpVersion: "HTTP/1.1",
                headerFields: ["Location": target.absoluteString]
            )!
            client?.urlProtocol(self, wasRedirectedTo: URLRequest(url: target), redirectResponse: redirect)
            return
        }
        guard let handler = Self.handler else {
            client?.urlProtocol(self, didFailWithError: URLError(.badServerResponse))
            return
        }
        let (response, data) = handler(request)
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: data)
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

final class KoderaNotificationSessionTests: XCTestCase {
    private let issuer = "https://auth.kodera.io/realms/acme-corp"
    private let secondIssuer = "https://auth.kodera.io/realms/beta-space"
    private let orgId = "11111111-1111-4111-8111-111111111111"
    private let channelId = "22222222-2222-4222-8222-222222222222"
    private let roomId = "!abc123:matrix.kodera.io"
    private let eventId = "$evt_12345"

    override func tearDown() {
        NSEMockURLProtocol.handler = nil
        NSEMockURLProtocol.redirectTo = nil
        super.tearDown()
    }

    func testKeychainAttributesMatchIC9() {
        let store = SharedNotificationKeychainStore()
        let query = store.queryAttributes(account: "acct")
        XCTAssertEqual(query[kSecClass as String] as? String, kSecClassGenericPassword as String)
        XCTAssertEqual(query[kSecAttrService as String] as? String, "io.kodera.app.notifications.session")
        XCTAssertEqual(query[kSecAttrAccessGroup as String] as? String, "UF5852SF57.io.kodera.app.notifications")
        XCTAssertEqual(query[kSecAttrAccount as String] as? String, "acct")
        XCTAssertEqual(query[kSecAttrSynchronizable as String] as? Bool, false)
        XCTAssertEqual(query[kSecUseDataProtectionKeychain as String] as? Bool, true)

        let write = store.writeAttributes(data: Data("x".utf8))
        XCTAssertEqual(
            write[kSecAttrAccessible as String] as? String,
            kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String
        )
    }

    func testRecordRejectsAppRoleAndCapsRoomHintsAt512() throws {
        XCTAssertThrowsError(try NotificationSessionRecord(
            role: .app,
            homeserverOrigin: "https://matrix.kodera.io",
            accessToken: "tok",
            deviceId: "dev1",
            canonicalIssuer: issuer,
            organisationId: orgId
        ))

        var hints: [String: NotificationRoomHint] = [:]
        for idx in 0..<600 {
            hints["!room\(idx):matrix.kodera.io"] = NotificationRoomHint(
                canonicalIssuer: issuer,
                organisationId: orgId,
                channelId: channelId,
                isConfidential: false,
                isDirect: false
            )
        }
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://matrix.kodera.io",
            accessToken: "tok",
            deviceId: "dev1",
            canonicalIssuer: issuer,
            organisationId: orgId,
            roomHints: hints
        )
        XCTAssertEqual(record.roomHints.count, 512)
        let data = try record.encoded()
        let roundTrip = try NotificationSessionRecord.decoded(from: data)
        XCTAssertEqual(roundTrip, record)
    }

    func testParserAcceptsStrictDec3AndRejectsCleartextFields() {
        let valid: [AnyHashable: Any] = [
            "aps": [
                "mutable-content": 1,
                "alert": ["loc-key": "push.new_message"],
                "sound": "default",
                "badge": 3,
            ],
            "event_id": eventId,
            "room_id": roomId,
        ]
        let parsed = Dec3ApnsPayloadParser.parse(userInfo: valid)
        XCTAssertEqual(parsed, Dec3ApnsPayload(eventId: eventId, roomId: roomId, badge: 3, isBackgroundWakeup: false))

        let background: [AnyHashable: Any] = ["aps": ["content-available": 1]]
        let bgParsed = Dec3ApnsPayloadParser.parse(userInfo: background)
        XCTAssertEqual(bgParsed, Dec3ApnsPayload(eventId: nil, roomId: nil, badge: nil, isBackgroundWakeup: true))

        for forbidden in ["sender", "sender_display_name", "room_name", "room_alias", "content", "body", "title"] {
            var bad = valid
            bad[forbidden] = "secret"
            XCTAssertNil(Dec3ApnsPayloadParser.parse(userInfo: bad), "Must reject cleartext key \(forbidden)")
        }

        let badAlert: [AnyHashable: Any] = [
            "aps": ["alert": ["body": "plaintext secret"]],
            "event_id": eventId,
            "room_id": roomId,
        ]
        XCTAssertNil(Dec3ApnsPayloadParser.parse(userInfo: badAlert))
    }

    func testIC10ClaimForSignOutBlocksNetworkAndFailsClosed() async throws {
        let store = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://matrix.kodera.io",
            accessToken: "notif_tok",
            refreshToken: "notif_ref",
            deviceId: "notif_dev",
            canonicalIssuer: issuer,
            organisationId: orgId,
            roomHints: [
                roomId: NotificationRoomHint(
                    canonicalIssuer: issuer,
                    organisationId: orgId,
                    channelId: channelId,
                    isConfidential: false,
                    isDirect: false
                ),
            ]
        )
        try store.save(record)
        let claimed = try store.claimForSignOut(issuer: issuer, nonce: "nonce-1")
        XCTAssertEqual(claimed.count, 1)
        XCTAssertTrue(claimed[0].claimedForSignOut)
        XCTAssertNil(claimed[0].refreshToken)
        XCTAssertEqual(claimed[0].claimNonce, "nonce-1")

        let classifier = StubEventClassifier(.ordinary)
        let handler = NotificationServiceHandler(store: store, classifier: classifier, loopback: .refuse)
        let result = await handler.process(userInfo: [
            "aps": ["mutable-content": 1, "alert": ["loc-key": "push.new_message"], "badge": 2],
            "event_id": eventId,
            "room_id": roomId,
        ])

        XCTAssertEqual(classifier.callCount, 0)
        XCTAssertEqual(result.bodyKey, NotificationRenderCopy.genericMessageKey)
        XCTAssertEqual(result.routingUserInfo, [:])
        XCTAssertFalse(result.performedNetworkLookup)
    }

    func testConfidentialRoomHintEmitsConfidentialCopyWithoutNetwork() async throws {
        let store = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://matrix.kodera.io",
            accessToken: "notif_tok",
            deviceId: "notif_dev",
            canonicalIssuer: issuer,
            organisationId: orgId,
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
        try store.save(record)
        let classifier = StubEventClassifier(.ordinary)
        let handler = NotificationServiceHandler(store: store, classifier: classifier, loopback: .refuse)
        let result = await handler.process(userInfo: [
            "aps": ["mutable-content": 1, "alert": ["loc-key": "push.new_message"]],
            "event_id": eventId,
            "room_id": roomId,
        ])

        XCTAssertEqual(classifier.callCount, 0)
        XCTAssertEqual(result.bodyKey, NotificationRenderCopy.confidentialMessageKey)
        XCTAssertTrue(result.isConfidential)
        XCTAssertEqual(result.routingUserInfo[Dec3ApnsPayloadParser.routingRoomIdKey], roomId)
        XCTAssertEqual(result.routingUserInfo[Dec3ApnsPayloadParser.routingEventIdKey], eventId)
        XCTAssertEqual(result.routingUserInfo[Dec3ApnsPayloadParser.routingOrganisationIdKey], orgId)
        XCTAssertEqual(result.routingUserInfo[Dec3ApnsPayloadParser.routingCanonicalIssuerKey], issuer)
        XCTAssertEqual(result.routingUserInfo[Dec3ApnsPayloadParser.routingChannelIdKey], channelId)
    }

    func testEncryptedMatrixEventTriggersConfidentialCopy() async throws {
        let store = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://matrix.kodera.io",
            accessToken: "notif_tok",
            deviceId: "notif_dev",
            canonicalIssuer: issuer,
            organisationId: orgId
        )
        try store.save(record)
        let classifier = StubEventClassifier(.encrypted)
        let handler = NotificationServiceHandler(store: store, classifier: classifier, loopback: .refuse)
        let result = await handler.process(userInfo: [
            "aps": ["mutable-content": 1, "alert": ["loc-key": "push.new_message"]],
            "event_id": eventId,
            "room_id": roomId,
        ])

        XCTAssertEqual(classifier.callCount, 1)
        XCTAssertEqual(result.bodyKey, NotificationRenderCopy.confidentialMessageKey)
        XCTAssertTrue(result.isConfidential)
        XCTAssertTrue(result.performedNetworkLookup)
    }

    func testMidFlightSignOutClaimStripsRoutingMetadata() async throws {
        let store = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://matrix.kodera.io",
            accessToken: "notif_tok",
            deviceId: "notif_dev",
            canonicalIssuer: issuer,
            organisationId: orgId
        )
        try store.save(record)
        let targetIssuer = issuer
        let classifier = StubEventClassifier(.ordinary) {
            _ = try? store.claimForSignOut(issuer: targetIssuer, nonce: "midflight")
        }
        let handler = NotificationServiceHandler(store: store, classifier: classifier, loopback: .refuse)
        let result = await handler.process(userInfo: [
            "aps": ["mutable-content": 1, "alert": ["loc-key": "push.new_message"]],
            "event_id": eventId,
            "room_id": roomId,
        ])

        XCTAssertEqual(result.bodyKey, NotificationRenderCopy.genericMessageKey)
        XCTAssertEqual(result.routingUserInfo, [:])
    }

    func testMultiSpaceUnknownRoomFailsClosedWithoutCrossSpaceProbing() async throws {
        let store = InMemoryNotificationSessionStore(loopback: .refuse)
        try store.save(NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://matrix-a.kodera.io",
            accessToken: "tokA",
            deviceId: "devA",
            canonicalIssuer: issuer,
            organisationId: orgId
        ))
        try store.save(NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://matrix-b.kodera.io",
            accessToken: "tokB",
            deviceId: "devB",
            canonicalIssuer: secondIssuer,
            organisationId: "33333333-3333-4333-8333-333333333333"
        ))
        let classifier = StubEventClassifier(.ordinary)
        let handler = NotificationServiceHandler(store: store, classifier: classifier, loopback: .refuse)
        let result = await handler.process(userInfo: [
            "aps": ["mutable-content": 1, "alert": ["loc-key": "push.new_message"]],
            "event_id": eventId,
            "room_id": roomId,
        ])

        XCTAssertEqual(classifier.callCount, 0)
        XCTAssertEqual(result.routingUserInfo, [:])
        XCTAssertEqual(result.bodyKey, NotificationRenderCopy.genericMessageKey)
    }

    func testEphemeralClassifierConfigurationBoundsRedirectsAndSizeCap() async {
        let config = EphemeralNotificationEventClassifier.makeSessionConfiguration(timeout: 25)
        XCTAssertNil(config.urlCache)
        XCTAssertNil(config.httpCookieStorage)
        XCTAssertNil(config.urlCredentialStorage)
        XCTAssertFalse(config.httpShouldSetCookies)
        XCTAssertLessThanOrEqual(config.timeoutIntervalForResource, 10)
        XCTAssertLessThanOrEqual(config.timeoutIntervalForRequest, 8)

        let classifier = EphemeralNotificationEventClassifier(
            loopback: .refuse,
            protocolClass: NSEMockURLProtocol.self,
            timeout: 5
        )

        // 1. Encrypted event classification.
        NSEMockURLProtocol.handler = { req in
            let resp = HTTPURLResponse(url: req.url!, statusCode: 200, httpVersion: "HTTP/1.1", headerFields: nil)!
            return (resp, Data(#"{"type":"m.room.encrypted","content":{"ciphertext":"abc"}}"#.utf8))
        }
        let encrypted = await classifier.classifyEvent(
            homeserverOrigin: "https://matrix.kodera.io",
            accessToken: "tok",
            roomId: roomId,
            eventId: eventId
        )
        XCTAssertEqual(encrypted, .encrypted)

        // 2. Oversized (> 64 KiB) response fails closed to unavailable.
        NSEMockURLProtocol.handler = { req in
            let resp = HTTPURLResponse(url: req.url!, statusCode: 200, httpVersion: "HTTP/1.1", headerFields: nil)!
            return (resp, Data(repeating: UInt8(ascii: "a"), count: 70_000))
        }
        let oversized = await classifier.classifyEvent(
            homeserverOrigin: "https://matrix.kodera.io",
            accessToken: "tok",
            roomId: roomId,
            eventId: eventId
        )
        XCTAssertEqual(oversized, .unavailable)

        // 3. HTTP redirect is refused fail-closed.
        NSEMockURLProtocol.handler = nil
        NSEMockURLProtocol.redirectTo = URL(string: "https://evil.example.org/steal")
        let redirected = await classifier.classifyEvent(
            homeserverOrigin: "https://matrix.kodera.io",
            accessToken: "tok",
            roomId: roomId,
            eventId: eventId
        )
        XCTAssertEqual(redirected, .unavailable)
    }

    func testExpiredFallbackRespectsLocalConfidentialHintWithoutNetwork() throws {
        let store = InMemoryNotificationSessionStore(loopback: .refuse)
        try store.save(NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://matrix.kodera.io",
            accessToken: "tok",
            deviceId: "dev",
            canonicalIssuer: issuer,
            organisationId: orgId,
            roomHints: [
                roomId: NotificationRoomHint(
                    canonicalIssuer: issuer,
                    organisationId: orgId,
                    channelId: channelId,
                    isConfidential: true,
                    isDirect: false
                ),
            ]
        ))
        let handler = NotificationServiceHandler(
            store: store,
            classifier: StubEventClassifier(.ordinary),
            loopback: .refuse
        )
        let fallback = handler.expiredFallback(userInfo: [
            "aps": ["mutable-content": 1, "alert": ["loc-key": "push.new_message"]],
            "event_id": eventId,
            "room_id": roomId,
        ])
        XCTAssertEqual(fallback.bodyKey, NotificationRenderCopy.confidentialMessageKey)
        XCTAssertTrue(fallback.isConfidential)
        XCTAssertFalse(fallback.performedNetworkLookup)
    }
}
