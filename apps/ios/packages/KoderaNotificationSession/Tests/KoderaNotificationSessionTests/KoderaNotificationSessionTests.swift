import Foundation
import KoderaDomainCore
import KoderaNotificationSession
import Security
import XCTest

private final class StubEventClassifier: NotificationEventClassifier, @unchecked Sendable {
    private let lock = NSLock()
    private var classifyOutcomes: [NotificationEventClassification]
    private var refreshOutcome: NotificationRefreshResult
    private(set) var classifyCallCount = 0
    private(set) var refreshCallCount = 0
    private(set) var observedTokens: [String] = []
    private let delayNs: UInt64
    private let onClassifyStart: (@Sendable () -> Void)?

    init(
        outcomes: [NotificationEventClassification],
        refreshOutcome: NotificationRefreshResult = .lapsed,
        delayNs: UInt64 = 0,
        onClassifyStart: (@Sendable () -> Void)? = nil
    ) {
        self.classifyOutcomes = outcomes
        self.refreshOutcome = refreshOutcome
        self.delayNs = delayNs
        self.onClassifyStart = onClassifyStart
    }

    func classifyEvent(
        homeserverOrigin: String,
        accessToken: String,
        roomId: String,
        eventId: String,
        deadline: Date
    ) async -> NotificationEventClassification {
        let next: NotificationEventClassification = lock.withLock {
            classifyCallCount += 1
            observedTokens.append(accessToken)
            if classifyOutcomes.count > 1 {
                return classifyOutcomes.removeFirst()
            }
            return classifyOutcomes.first ?? .unavailable
        }
        onClassifyStart?()
        if delayNs > 0 {
            try? await Task.sleep(nanoseconds: delayNs)
        }
        return next
    }

    func refreshSession(
        homeserverOrigin: String,
        refreshToken: String,
        deadline: Date
    ) async -> NotificationRefreshResult {
        lock.withLock {
            refreshCallCount += 1
            return refreshOutcome
        }
    }
}

private final class MockNSEURLProtocol: URLProtocol {
    nonisolated(unsafe) static var handler: (@Sendable (URLRequest) throws -> (HTTPURLResponse, Data))?

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let handler = Self.handler else {
            client?.urlProtocol(self, didFailWithError: URLError(.cannotLoadFromNetwork))
            return
        }
        do {
            let (response, data) = try handler(request)
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: data)
            client?.urlProtocolDidFinishLoading(self)
        } catch {
            client?.urlProtocol(self, didFailWithError: error)
        }
    }

    override func stopLoading() {}
}

final class KoderaNotificationSessionTests: XCTestCase {
    private let issuerA = "https://auth.kodera.io/realms/acme-corp"
    private let issuerB = "https://auth.kodera.io/realms/beta-space"
    private let orgA = "11111111-1111-4111-8111-111111111111"
    private let orgB = "22222222-2222-4222-8222-222222222222"
    private let chanA = "33333333-3333-4333-8333-333333333333"
    private let roomA = "!roomA:acme.kodera.io"
    private let roomB = "!roomB:beta.kodera.io"
    private let eventA = "$event_12345"

    private func makeAlertPayload(roomId: String? = "!roomA:acme.kodera.io", eventId: String = "$event_12345", badge: Int? = 3) -> [AnyHashable: Any] {
        var aps: [String: Any] = [
            "mutable-content": 1,
            "alert": ["loc-key": "push.new_message"],
            "sound": "default",
        ]
        if let badge { aps["badge"] = badge }
        var dict: [AnyHashable: Any] = ["aps": aps, "event_id": eventId]
        if let roomId { dict["room_id"] = roomId }
        return dict
    }

    func testKeychainAccessGroupResolverUsesRuntimePrefixNeverHardcodedTeamId() {
        XCTAssertEqual(KeychainAccessGroupResolver.resolvedPrefix(from: "ABCDE12345."), "ABCDE12345.")
        XCTAssertNil(KeychainAccessGroupResolver.resolvedPrefix(from: "$(AppIdentifierPrefix)"))
        XCTAssertNil(KeychainAccessGroupResolver.resolvedPrefix(from: ""))
        XCTAssertNil(KeychainAccessGroupResolver.resolvedPrefix(from: nil))
        XCTAssertNil(KeychainAccessGroupResolver.resolvedPrefix(from: "ABCDE12345"))

        let store = SharedNotificationKeychainStore(
            accessGroup: "ABCDE12345." + KeychainAccessGroupResolver.notificationsSharedSuffix
        )
        let query = store.queryAttributes(account: "acct-1")
        XCTAssertEqual(query[kSecAttrAccessGroup as String] as? String, "ABCDE12345.io.kodera.app.notifications")
        XCTAssertEqual(query[kSecAttrService as String] as? String, "io.kodera.app.notifications.session")
        XCTAssertEqual(query[kSecAttrSynchronizable as String] as? Bool, false)
        XCTAssertEqual(query[kSecUseDataProtectionKeychain as String] as? Bool, true)

        let attrs = store.writeAttributes(data: Data("{}".utf8))
        XCTAssertEqual(
            attrs[kSecAttrAccessible as String] as? String,
            kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String
        )
    }

    func testStrictApnsShapesAlertAndBackgroundAndRejectsCleartext() {
        let validAlert = Dec3ApnsPayloadParser.parse(userInfo: makeAlertPayload())
        XCTAssertEqual(validAlert, Dec3ApnsPayload(eventId: eventA, roomId: roomA, badge: 3, isBackgroundWakeup: false))

        let validBackground = Dec3ApnsPayloadParser.parse(userInfo: ["aps": ["content-available": 1]])
        XCTAssertEqual(validBackground, Dec3ApnsPayload(eventId: nil, roomId: nil, badge: nil, isBackgroundWakeup: true))

        // Reject missing aps, empty alert, mixed alert+background, unchecked sound/thread-id, cleartext fields.
        XCTAssertNil(Dec3ApnsPayloadParser.parse(userInfo: ["event_id": eventA, "room_id": roomA]))
        XCTAssertNil(Dec3ApnsPayloadParser.parse(userInfo: ["aps": ["mutable-content": 1, "alert": [:]], "event_id": eventA]))
        XCTAssertNil(Dec3ApnsPayloadParser.parse(userInfo: [
            "aps": ["content-available": 1, "mutable-content": 1, "alert": ["loc-key": "push.new_message"]],
            "event_id": eventA,
        ]))
        XCTAssertNil(Dec3ApnsPayloadParser.parse(userInfo: [
            "aps": ["mutable-content": 1, "alert": ["loc-key": "push.new_message"], "sound": "custom.caf"],
            "event_id": eventA,
        ]))
        XCTAssertNil(Dec3ApnsPayloadParser.parse(userInfo: [
            "aps": ["mutable-content": 1, "alert": ["loc-key": "push.new_message"], "thread-id": "secret-room"],
            "event_id": eventA,
        ]))
        for forbidden in ["sender", "sender_display_name", "room_name", "room_alias", "content", "body", "title"] {
            var bad = makeAlertPayload()
            bad[forbidden] = "sensitive"
            XCTAssertNil(Dec3ApnsPayloadParser.parse(userInfo: bad), "must reject \(forbidden)")
        }
    }

    func testIC10ClaimForSignOutRefusesOverwriteUnlessExplicitlyAllowed() throws {
        let store = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://acme.kodera.io",
            subject: "user-sub-1",
            accessToken: "syt_notif_token",
            refreshToken: "syr_notif_refresh",
            deviceId: "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
            canonicalIssuer: issuerA,
            organisationId: orgA,
            roomHints: [roomA: NotificationRoomHint(canonicalIssuer: issuerA, organisationId: orgA, channelId: chanA, isConfidential: false, isDirect: false)]
        )
        try store.save(record)
        let claimed = try store.claimForSignOut(issuer: issuerA, nonce: "nonce-1")
        XCTAssertEqual(claimed.count, 1)
        XCTAssertTrue(claimed[0].record.claimedForSignOut)
        XCTAssertNil(claimed[0].record.accessToken)
        XCTAssertNil(claimed[0].record.refreshToken)
        XCTAssertTrue(claimed[0].record.roomHints.isEmpty)
        XCTAssertEqual(claimed[0].previousAccessToken, "syt_notif_token")

        // Ordinary save (e.g. stale room-hint sync) MUST refuse to overwrite a claimed record!
        XCTAssertThrowsError(try store.save(record)) { error in
            XCTAssertEqual(error as? NotificationKeychainFailure, .claimedForSignOut)
        }

        // Explicit post-sign-out fresh provisioning succeeds.
        try store.save(record, allowReplacingClaimed: true)
        let reloaded = try store.load(recordKey: record.recordKey)
        XCTAssertEqual(reloaded?.claimedForSignOut, false)
        XCTAssertGreaterThan(reloaded?.recordGeneration ?? 0, claimed[0].record.recordGeneration)
    }

    func testHandlerRefusesLoneRecordGuessingWithoutMatchingRoomHint() async throws {
        let store = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://acme.kodera.io",
            subject: "user-sub-1",
            accessToken: "syt_notif_token",
            deviceId: "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
            canonicalIssuer: issuerA,
            organisationId: orgA,
            roomHints: [roomA: NotificationRoomHint(canonicalIssuer: issuerA, organisationId: orgA, channelId: chanA, isConfidential: false, isDirect: false)]
        )
        try store.save(record)

        let classifier = StubEventClassifier(outcomes: [.ordinary])
        let handler = NotificationServiceHandler(store: store, classifier: classifier, loopback: .refuse)

        // Room B is NOT in roomHints -> MUST NOT guess lone record A and MUST emit empty routing!
        let result = await handler.process(userInfo: makeAlertPayload(roomId: roomB, eventId: eventA, badge: 1))
        XCTAssertEqual(result.bodyKey, NotificationRenderCopy.genericMessageKey)
        XCTAssertTrue(result.routingUserInfo.isEmpty)
        XCTAssertFalse(result.performedNetworkLookup)
        XCTAssertEqual(classifier.classifyCallCount, 0)
    }

    func testSoftLogout401TriggersSingleEphemeralRefreshAndCasPersistence() async throws {
        let store = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://acme.kodera.io",
            subject: "user-sub-1",
            accessToken: "syt_expired_token",
            refreshToken: "syr_valid_refresh",
            deviceId: "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
            canonicalIssuer: issuerA,
            organisationId: orgA,
            roomHints: [roomA: NotificationRoomHint(canonicalIssuer: issuerA, organisationId: orgA, channelId: chanA, isConfidential: false, isDirect: false)]
        )
        try store.save(record)

        let classifier = StubEventClassifier(
            outcomes: [.unauthorized(softLogout: true), .ordinary],
            refreshOutcome: .refreshed(accessToken: "syt_rotated_token", refreshToken: "syr_rotated_refresh")
        )
        let handler = NotificationServiceHandler(store: store, classifier: classifier, loopback: .refuse)
        let result = await handler.process(userInfo: makeAlertPayload())

        XCTAssertEqual(result.bodyKey, NotificationRenderCopy.genericMessageKey)
        XCTAssertEqual(result.routingUserInfo[Dec3ApnsPayloadParser.routingRoomIdKey], roomA)
        XCTAssertEqual(classifier.refreshCallCount, 1)
        XCTAssertEqual(classifier.observedTokens, ["syt_expired_token", "syt_rotated_token"])

        let updated = try store.load(recordKey: record.recordKey)
        XCTAssertEqual(updated?.accessToken, "syt_rotated_token")
        XCTAssertEqual(updated?.refreshToken, "syr_rotated_refresh")
        XCTAssertEqual(updated?.needsReexchange, false)
    }

    func testHard401MarksNeedsReexchangeAndWipesTokens() async throws {
        let store = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://acme.kodera.io",
            subject: "user-sub-1",
            accessToken: "syt_swept_token",
            refreshToken: "syr_swept_refresh",
            deviceId: "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
            canonicalIssuer: issuerA,
            organisationId: orgA,
            roomHints: [roomA: NotificationRoomHint(canonicalIssuer: issuerA, organisationId: orgA, channelId: chanA, isConfidential: false, isDirect: false)]
        )
        try store.save(record)

        let classifier = StubEventClassifier(outcomes: [.unauthorized(softLogout: false)])
        let handler = NotificationServiceHandler(store: store, classifier: classifier, loopback: .refuse)
        let result = await handler.process(userInfo: makeAlertPayload())

        XCTAssertEqual(result.bodyKey, NotificationRenderCopy.genericMessageKey)
        XCTAssertTrue(result.routingUserInfo.isEmpty)
        XCTAssertEqual(classifier.refreshCallCount, 0)

        let updated = try store.load(recordKey: record.recordKey)
        XCTAssertEqual(updated?.needsReexchange, true)
        XCTAssertNil(updated?.accessToken)
        XCTAssertNil(updated?.refreshToken)
        XCTAssertEqual(updated?.canPerformNetworkWakeup, false)
    }

    func testAllFourProtectionMarkersAndNon404StateFailureFailClosedToEncrypted() async {
        let classifier = EphemeralNotificationEventClassifier(
            loopback: .refuse,
            protocolClass: MockNSEURLProtocol.self,
            timeout: 5
        )
        let deadline = Date().addingTimeInterval(5)

        // 1. All 3 state endpoints return 404 -> ordinary.
        MockNSEURLProtocol.handler = { req in
            let url = req.url!
            if url.path.contains("/event/") {
                return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!,
                        Data(#"{"type":"m.room.message"}"#.utf8))
            }
            return (HTTPURLResponse(url: url, statusCode: 404, httpVersion: nil, headerFields: nil)!, Data("{}".utf8))
        }
        let ordinary = await classifier.classifyEvent(
            homeserverOrigin: "https://acme.kodera.io",
            accessToken: "syt_tok",
            roomId: roomA,
            eventId: eventA,
            deadline: deadline
        )
        XCTAssertEqual(ordinary, .ordinary)

        // 2. Each of the 3 protection state markers returning 200 -> encrypted.
        for marker in ["m.room.encryption", "io.kodera.room.confidential", "io.kodera.room.security"] {
            MockNSEURLProtocol.handler = { req in
                let url = req.url!
                if url.path.contains("/event/") {
                    return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!,
                            Data(#"{"type":"m.room.message"}"#.utf8))
                }
                if url.path.hasSuffix("/state/\(marker)") {
                    return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!,
                            Data(#"{"enabled":true}"#.utf8))
                }
                return (HTTPURLResponse(url: url, statusCode: 404, httpVersion: nil, headerFields: nil)!, Data("{}".utf8))
            }
            let res = await classifier.classifyEvent(
                homeserverOrigin: "https://acme.kodera.io",
                accessToken: "syt_tok",
                roomId: roomA,
                eventId: eventA,
                deadline: deadline
            )
            XCTAssertEqual(res, .encrypted, "marker \(marker) must fail closed to .encrypted")
        }

        // 3. Non-404 state check failure (503) -> MUST fail closed to .encrypted, NEVER .ordinary!
        MockNSEURLProtocol.handler = { req in
            let url = req.url!
            if url.path.contains("/event/") {
                return (HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!,
                        Data(#"{"type":"m.room.message"}"#.utf8))
            }
            return (HTTPURLResponse(url: url, statusCode: 503, httpVersion: nil, headerFields: nil)!, Data("{}".utf8))
        }
        let stateFailure = await classifier.classifyEvent(
            homeserverOrigin: "https://acme.kodera.io",
            accessToken: "syt_tok",
            roomId: roomA,
            eventId: eventA,
            deadline: deadline
        )
        XCTAssertEqual(stateFailure, .encrypted)
        MockNSEURLProtocol.handler = nil
    }

    func testKernelAtomicCasRefusesOverwriteWhenClaimedOrDeletedBetweenReadAndWrite() async throws {
        let store = InMemoryNotificationSessionStore(loopback: .refuse)
        let record = try NotificationSessionRecord(
            role: .notifications,
            homeserverOrigin: "https://acme.kodera.io",
            subject: "user-sub-1",
            accessToken: "syt_expired_token",
            refreshToken: "syr_valid_refresh",
            deviceId: "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
            canonicalIssuer: issuerA,
            organisationId: orgA,
            roomHints: [roomA: NotificationRoomHint(canonicalIssuer: issuerA, organisationId: orgA, channelId: chanA, isConfidential: false, isDirect: false)]
        )
        try store.save(record)

        // Case A: Main app claims the record across processes between NSE read and SecItemUpdate.
        let issuerToClaim = issuerA
        store.setBeforeCompareAndSwapWriteHook { [store, issuerToClaim] in
            _ = try? store.claimForSignOut(issuer: issuerToClaim, nonce: "cross-proc-claim")
        }
        let classifier = StubEventClassifier(
            outcomes: [.unauthorized(softLogout: true), .ordinary],
            refreshOutcome: .refreshed(accessToken: "syt_rotated_token", refreshToken: "syr_rotated_refresh")
        )
        let handler = NotificationServiceHandler(store: store, classifier: classifier, loopback: .refuse)
        let resClaimed = await handler.process(userInfo: makeAlertPayload())
        XCTAssertEqual(resClaimed.bodyKey, NotificationRenderCopy.genericMessageKey)
        XCTAssertTrue(resClaimed.routingUserInfo.isEmpty)
        let afterClaim = try store.load(recordKey: record.recordKey)
        XCTAssertEqual(afterClaim?.claimedForSignOut, true)
        XCTAssertNil(afterClaim?.accessToken)

        // Case B: Main app deletes the record across processes between NSE read and SecItemUpdate (must NEVER resurrect!).
        store.setBeforeCompareAndSwapWriteHook(nil)
        try store.save(record, allowReplacingClaimed: true)
        let saved = try XCTUnwrap(try store.load(recordKey: record.recordKey))
        let keyToDelete = saved.recordKey
        store.setBeforeCompareAndSwapWriteHook { [store, keyToDelete] in
            try? store.clear(recordKey: keyToDelete)
        }
        let swapped = try store.compareAndSwap(
            recordKey: saved.recordKey,
            expectedDeviceId: "KDRAAAAAAAAAAAAAAAAAAAAAAAAAA",
            expectedGeneration: saved.recordGeneration,
            transform: { current throws(NotificationKeychainFailure) in
                try current.withRotatedTokens(accessToken: "syt_ghost", refreshToken: "syr_ghost")
            }
        )
        XCTAssertNil(swapped)
        XCTAssertNil(try store.load(recordKey: saved.recordKey))
        XCTAssertEqual(try store.hasAnyRecords(), false)
    }
}
