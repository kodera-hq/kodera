import Foundation
@testable import KoderaClient
import KoderaDomain
import Security
import XCTest

private struct PushTestAccessTokenProvider: AccessTokenProvider {
    let token: String
    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        AccessToken(value: token, session: 1)
    }
    func signOut() async throws(SessionNotWiped) {}
    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {}
}

private final class PushMockURLProtocol: URLProtocol, @unchecked Sendable {
    nonisolated(unsafe) static var handler: (@Sendable (URLRequest) -> (HTTPURLResponse, Data))?
    nonisolated(unsafe) static var recordedRequests: [URLRequest] = []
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
        Self.lock.withLock { Self.recordedRequests.append(copy) }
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

final class NativePushSubscriptionTests: XCTestCase {
    private let validHexToken = String(repeating: "ab", count: 32)
    private let deviceId = "11111111-1111-4111-8111-111111111111"
    private let orgId = "22222222-2222-4222-8222-222222222222"

    override func tearDown() {
        PushMockURLProtocol.handler = nil
        PushMockURLProtocol.lock.withLock { PushMockURLProtocol.recordedRequests.removeAll() }
        super.tearDown()
    }

    func testApnsPayloadStrictWireFormatAndValidation() throws {
        let rawToken = Data(repeating: 0x0F, count: 32)
        XCTAssertEqual(ApnsPushSubscriptionPayload.hexToken(from: rawToken), String(repeating: "0f", count: 32))

        let payload = try ApnsPushSubscriptionPayload(
            token: validHexToken,
            appId: "io.kodera.app",
            apnsEnvironment: .production
        )
        let data = try payload.strictJSONData()
        let obj = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: String])
        XCTAssertEqual(Set(obj.keys), ["transport", "platform", "token", "appId", "apnsEnvironment"])
        XCTAssertEqual(obj["transport"], "apns")
        XCTAssertEqual(obj["platform"], "ios")
        XCTAssertEqual(obj["token"], validHexToken)
        XCTAssertEqual(obj["appId"], "io.kodera.app")
        XCTAssertEqual(obj["apnsEnvironment"], "production")

        // Reject short/non-hex tokens and invalid app IDs.
        XCTAssertThrowsError(try ApnsPushSubscriptionPayload(token: "short", apnsEnvironment: .sandbox))
        XCTAssertThrowsError(try ApnsPushSubscriptionPayload(token: String(repeating: "zz", count: 32), apnsEnvironment: .sandbox))
        XCTAssertThrowsError(try ApnsPushSubscriptionPayload(token: validHexToken, appId: "-bad", apnsEnvironment: .sandbox))
    }

    func testCoreApnsPutAndDelete() async throws {
        PushMockURLProtocol.handler = { req in
            let status = req.httpMethod == "PUT" ? 204 : 404
            let resp = HTTPURLResponse(url: req.url!, statusCode: status, httpVersion: "HTTP/1.1", headerFields: nil)!
            return (resp, Data())
        }
        let requester = try CoreRequester(
            coreApiOrigin: "https://core.kodera.io",
            loopback: .refuse,
            tokens: PushTestAccessTokenProvider(token: "bearer-tok"),
            protocolClass: PushMockURLProtocol.self,
            timeout: 5
        )
        let coordinator = PushWakeupCoordinator(requester: requester)
        let payload = try ApnsPushSubscriptionPayload(token: validHexToken, apnsEnvironment: .sandbox)
        try await coordinator.registerApnsSubscription(deviceId: deviceId, payload: payload)
        try await coordinator.revokeOnSignOut(deviceId: deviceId)

        let requests = PushMockURLProtocol.lock.withLock { PushMockURLProtocol.recordedRequests }
        XCTAssertEqual(requests.count, 2)
        XCTAssertEqual(requests[0].httpMethod, "PUT")
        XCTAssertEqual(requests[0].url?.path, "/api/v1/push/subscriptions/\(deviceId)")
        let putBody = try XCTUnwrap(requests[0].httpBody)
        let putJSON = try XCTUnwrap(JSONSerialization.jsonObject(with: putBody) as? [String: String])
        XCTAssertEqual(putJSON["apnsEnvironment"], "sandbox")
        XCTAssertEqual(requests[1].httpMethod, "DELETE")
    }

    func testMatrixPusherBodyIncludesOrganisationIdAndDeleteUsesNullKind() throws {
        let gateway = try XCTUnwrap(ApnsPushSubscriptionPayload.matrixGatewayURL(fromCoreApiOrigin: "https://core.kodera.io"))
        XCTAssertEqual(gateway.absoluteString, "https://core.kodera.io/_matrix/push/v1/notify")

        let reg = MatrixPusherRegistration(
            pushKey: validHexToken,
            gateway: gateway,
            appId: "io.kodera.app",
            appName: "Kodera",
            deviceName: "iOS",
            language: "en",
            organisationId: orgId
        )
        let body = try reg.requestBody()
        let obj = try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? [String: Any])
        XCTAssertEqual(obj["kind"] as? String, "http")
        XCTAssertEqual(obj["app_id"] as? String, "io.kodera.app")
        XCTAssertEqual(obj["pushkey"] as? String, validHexToken)
        let data = try XCTUnwrap(obj["data"] as? [String: String])
        XCTAssertEqual(data["format"], "event_id_only")
        XCTAssertEqual(data["url"], "https://core.kodera.io/_matrix/push/v1/notify")
        XCTAssertEqual(data["organisation_id"], orgId)

        let deleteData = try MatrixPusherRegistration.deleteBody(pushKey: validHexToken, appId: "io.kodera.app")
        let deleteObj = try XCTUnwrap(JSONSerialization.jsonObject(with: deleteData) as? [String: Any])
        XCTAssertTrue(deleteObj["kind"] is NSNull)
        XCTAssertEqual(deleteObj["app_id"] as? String, "io.kodera.app")
        XCTAssertEqual(deleteObj["pushkey"] as? String, validHexToken)

        // Reject overlong app_id (>64) or pushkey (>512).
        let badAppId = MatrixPusherRegistration(
            pushKey: validHexToken,
            gateway: gateway,
            appId: String(repeating: "a", count: 65),
            appName: "Kodera",
            deviceName: "iOS",
            language: "en"
        )
        XCTAssertThrowsError(try badAppId.requestBody())
    }

    func testDeletePusherStandaloneHandlesUnknownTokenAsTerminal() async {
        PushMockURLProtocol.handler = { req in
            let resp = HTTPURLResponse(url: req.url!, statusCode: 401, httpVersion: "HTTP/1.1", headerFields: nil)!
            return (resp, Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8))
        }
        let ok = await MatrixRoomClient.deletePusherStandalone(
            homeserverOrigin: "https://matrix.kodera.io",
            matrixAccessToken: "dead-tok",
            pushKey: validHexToken,
            appId: "io.kodera.app",
            loopback: .refuse,
            protocolClass: PushMockURLProtocol.self
        )
        XCTAssertTrue(ok)

        PushMockURLProtocol.handler = { req in
            let resp = HTTPURLResponse(url: req.url!, statusCode: 503, httpVersion: "HTTP/1.1", headerFields: nil)!
            return (resp, Data())
        }
        let retry = await MatrixRoomClient.deletePusherStandalone(
            homeserverOrigin: "https://matrix.kodera.io",
            matrixAccessToken: "live-tok",
            pushKey: validHexToken,
            appId: "io.kodera.app",
            loopback: .refuse,
            protocolClass: PushMockURLProtocol.self
        )
        XCTAssertFalse(retry)
    }

    func testPushCleanupStoreSupersessionTtlAndKeychainAttributes() async throws {
        let kc = KeychainPushCleanupStorage()
        let q = kc.baseQuery(account: "id1")
        XCTAssertEqual(q[kSecAttrService as String] as? String, "io.kodera.app.push.cleanup")
        XCTAssertEqual(q[kSecAttrSynchronizable as String] as? Bool, false)
        XCTAssertEqual(q[kSecUseDataProtectionKeychain as String] as? Bool, true)
        XCTAssertEqual(
            kc.writeAttributes(Data("x".utf8))[kSecAttrAccessible as String] as? String,
            kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String
        )

        let nowLock = NSLock()
        let box = ClockBox(1_000_000)
        let store = PushCleanupStore(
            storage: InMemoryPushCleanupStorage(),
            loopback: .refuse,
            clockMs: { box.get() }
        )

        let cleanup = PendingPushCleanup(
            appId: "io.kodera.app",
            pushkey: validHexToken,
            coreDeviceId: deviceId,
            issuer: "https://auth.kodera.io/realms/acme-corp",
            organisationId: orgId,
            matrixHomeserverOrigin: "https://matrix.kodera.io",
            matrixAccessToken: "mat-tok",
            createdAtMs: 1_000_000
        )
        try store.enqueue(cleanup)
        XCTAssertTrue(store.hasPending())

        // Supersede Core leg (e.g., rollback confirmed); Matrix leg must remain!
        XCTAssertEqual(store.supersedeCoreCleanup(issuer: "https://auth.kodera.io/realms/acme-corp", coreDeviceId: deviceId), 1)
        let afterCoreSupersede = store.pending()
        XCTAssertEqual(afterCoreSupersede.count, 1)
        XCTAssertFalse(afterCoreSupersede[0].corePending)
        XCTAssertTrue(afterCoreSupersede[0].matrixPending)

        // Supersede Matrix leg (e.g., new pusher confirmed); entry must disappear!
        XCTAssertEqual(store.supersedeMatrixCleanup(homeserverOrigin: "https://matrix.kodera.io", pushkey: validHexToken), 1)
        XCTAssertFalse(store.hasPending())

        // 7-day TTL purge test.
        try store.enqueue(cleanup)
        box.set(1_000_000 + PushCleanupStore.maxPendingAgeMs + 1)
        let cleared = await store.replay(
            deleteCore: { _ in XCTFail("Expired record must be purged without network"); return false },
            deleteMatrix: { _ in XCTFail("Expired record must be purged without network"); return false }
        )
        XCTAssertTrue(cleared)
        XCTAssertFalse(store.hasPending())
        _ = nowLock
    }
}

private final class ClockBox: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Int64
    init(_ value: Int64) { self.value = value }
    func get() -> Int64 { lock.withLock { value } }
    func set(_ newValue: Int64) { lock.withLock { value = newValue } }
}
