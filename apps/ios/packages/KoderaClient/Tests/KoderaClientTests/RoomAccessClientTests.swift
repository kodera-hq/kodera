import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest
import KoderaDomain
@testable import KoderaClient

final class RoomAccessClientTests: XCTestCase {
    private let origin = "https://community.kodera.example"
    private let serverName = "community.kodera.example"
    private let roomId = "!voice123:community.kodera.example"
    private let validToken = "syt_matrix_token_abc123"

    private func makeClient(loopback: LoopbackPolicy = .refuse, fence: SessionFence? = nil) -> RoomAccessClient {
        RoomAccessClient(loopback: loopback, timeout: 5, protocolClass: URLProtocolFixture.self, fence: fence)
    }

    private func jsonResponse(status: Int, object: [String: Any], headers: [String: String] = [:]) throws -> URLProtocolFixture.Response {
        let data = try JSONSerialization.data(withJSONObject: object)
        var allHeaders = headers
        allHeaders["Content-Type"] = "application/json"
        return .body(status: status, headers: allHeaders, chunks: [data])
    }

    func testRequestRoomTokenSendsExpectedPostRequestAndParsesGrant() async throws {
        URLProtocolFixture.install(try jsonResponse(status: 200, object: [
            "url": "wss://lk.community.kodera.example/",
            "token": "stub-media-token-1",
            "listen_only": false,
            "e2ee_required": false,
        ]))

        let grant = try await makeClient().requestRoomToken(
            homeserverOrigin: origin,
            accessToken: validToken,
            roomId: roomId,
            serverName: serverName
        )

        XCTAssertEqual(grant.url.absoluteString, "wss://lk.community.kodera.example/")
        XCTAssertEqual(grant.token, "stub-media-token-1")
        XCTAssertFalse(grant.listenOnly)
        XCTAssertFalse(grant.e2eeRequired)
        XCTAssertEqual(grant.roomId, roomId)

        let requests = URLProtocolFixture.requests
        XCTAssertEqual(requests.count, 1)
        let req = try XCTUnwrap(requests.first)
        XCTAssertEqual(req.httpMethod, "POST")
        XCTAssertEqual(req.url?.absoluteString, "\(origin)/_kodera/rooms/token")
        XCTAssertEqual(req.cachePolicy, .reloadIgnoringLocalCacheData)
        XCTAssertEqual(req.value(forHTTPHeaderField: "Authorization"), "Bearer \(validToken)")
        XCTAssertEqual(req.value(forHTTPHeaderField: "Content-Type"), "application/json")
        let bodyData = try URLProtocolFixture.bodyData(req)
        let bodyObj = try XCTUnwrap(try JSONSerialization.jsonObject(with: bodyData) as? [String: String])
        XCTAssertEqual(bodyObj, ["room_id": roomId])
    }

    func testGrantRedactsTokenInDescriptionDebugDescriptionAndMirror() {
        let secret = "livekit-secret-jwt-999"
        let grant = RoomGrant(
            url: URL(string: "wss://community.kodera.example/")!,
            token: secret,
            listenOnly: true,
            e2eeRequired: false
        )
        XCTAssertFalse(String(describing: grant).contains(secret))
        XCTAssertFalse(String(reflecting: grant).contains(secret))
        let mirrorValues = Mirror(reflecting: grant).children.map { "\($0.value)" }.joined(separator: " ")
        XCTAssertFalse(mirrorValues.contains(secret))
        XCTAssertTrue(String(describing: grant).contains("<redacted>"))
    }

    func testE2eeRequiredFailsClosedWithoutConnecting() async throws {
        URLProtocolFixture.install(try jsonResponse(status: 200, object: [
            "url": "wss://community.kodera.example/",
            "token": "eyJ.secret",
            "listen_only": false,
            "e2ee_required": true,
        ]))

        do {
            _ = try await makeClient().requestRoomToken(
                homeserverOrigin: origin,
                accessToken: validToken,
                roomId: roomId,
                serverName: serverName
            )
            XCTFail("Expected confidentialVoiceUnavailable")
        } catch {
            XCTAssertEqual(error, .confidentialVoiceUnavailable)
        }
    }

    func testResponseURLValidationRejectsInvalidSchemesPortsPathsUserinfoAndForeignHosts() throws {
        // Valid: exact host, subdomain, empty path, root path
        XCTAssertEqual(
            try RoomAccessClient.validatedMediaURL("wss://community.kodera.example", serverName: serverName).absoluteString,
            "wss://community.kodera.example"
        )
        XCTAssertEqual(
            try RoomAccessClient.validatedMediaURL("wss://rtc.community.kodera.example/", serverName: serverName).absoluteString,
            "wss://rtc.community.kodera.example/"
        )

        let invalidURLs = [
            "ws://community.kodera.example/",                 // non-loopback ws:
            "https://community.kodera.example/",              // https instead of wss
            "wss://community.kodera.example:8443/",           // explicit port
            "wss://user:pass@community.kodera.example/",      // userinfo
            "wss://community.kodera.example/#frag",           // fragment
            "wss://community.kodera.example/?a=b",            // query
            "wss://community.kodera.example/rtc",             // non-root path
            "wss://other-tenant.kodera.example/",             // different tenant
            "wss://evil-community.kodera.example/",           // suffix attack without dot
            "wss://community.kodera.example.evil.test/",      // host spoofing
        ]
        for candidate in invalidURLs {
            XCTAssertThrowsError(
                try RoomAccessClient.validatedMediaURL(candidate, serverName: serverName),
                "Expected rejection for \(candidate)"
            ) { error in
                XCTAssertEqual(error as? RoomAccessProblem, .malformed)
            }
        }

        #if DEBUG
        // DEBUG allows ws:// loopback only when loopback policy permits it (and still no explicit port).
        XCTAssertEqual(
            try RoomAccessClient.validatedMediaURL("ws://127.0.0.1/", serverName: serverName, loopback: .admitForDevelopment).absoluteString,
            "ws://127.0.0.1/"
        )
        XCTAssertThrowsError(
            try RoomAccessClient.validatedMediaURL("ws://127.0.0.1/", serverName: serverName, loopback: .refuse)
        )
        #endif
    }

    func testInputValidationRejectsBadTokensAndRoomIdsBeforeNetwork() async {
        URLProtocolFixture.install(.failure(.cannotConnectToHost))
        let client = makeClient()

        let badTokens = ["", "has space", "has\nnewline", String(repeating: "a", count: 2049)]
        for bad in badTokens {
            do {
                _ = try await client.requestRoomToken(
                    homeserverOrigin: origin,
                    accessToken: bad,
                    roomId: roomId,
                    serverName: serverName
                )
                XCTFail("Expected malformed for token")
            } catch {
                XCTAssertEqual(error, .malformed)
            }
        }

        let badRoomIds = ["", "#alias:example.com", "!", "!\(String(repeating: "x", count: 255))", "!bad room:example.com"]
        for bad in badRoomIds {
            do {
                _ = try await client.requestRoomToken(
                    homeserverOrigin: origin,
                    accessToken: validToken,
                    roomId: bad,
                    serverName: serverName
                )
                XCTFail("Expected malformed for roomId \(bad)")
            } catch {
                XCTAssertEqual(error, .malformed)
            }
        }

        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
    }

    func testStatusErrorMapping400_403_429_503AndRedirectRefusal() async throws {
        let client = makeClient()

        URLProtocolFixture.install(.body(status: 400, headers: [:], chunks: []))
        await assertProblem(.malformed) {
            try await client.requestRoomToken(homeserverOrigin: origin, accessToken: validToken, roomId: roomId, serverName: serverName)
        }

        URLProtocolFixture.install(.body(status: 403, headers: [:], chunks: []))
        await assertProblem(.forbidden) {
            try await client.requestRoomToken(homeserverOrigin: origin, accessToken: validToken, roomId: roomId, serverName: serverName)
        }

        URLProtocolFixture.install(try jsonResponse(status: 429, object: ["retry_after_s": 12]))
        await assertProblem(.rateLimited(retryAfterSeconds: 12)) {
            try await client.requestRoomToken(homeserverOrigin: origin, accessToken: validToken, roomId: roomId, serverName: serverName)
        }

        // Huge finite float retry_after_s must clamp cleanly without trapping Int(ceil(...)).
        for huge in [#"{"retry_after_s": 1e308}"#, #"{"retry_after_s": 1e20}"#] {
            URLProtocolFixture.install(.body(status: 429, headers: ["Content-Type": "application/json"], chunks: [Data(huge.utf8)]))
            await assertProblem(.rateLimited(retryAfterSeconds: 86_400)) {
                try await client.requestRoomToken(homeserverOrigin: origin, accessToken: validToken, roomId: roomId, serverName: serverName)
            }
        }

        URLProtocolFixture.install(.body(status: 429, headers: ["Retry-After": "7"], chunks: []))
        await assertProblem(.rateLimited(retryAfterSeconds: 7)) {
            try await client.requestRoomToken(homeserverOrigin: origin, accessToken: validToken, roomId: roomId, serverName: serverName)
        }

        URLProtocolFixture.install(.body(status: 503, headers: [:], chunks: []))
        await assertProblem(.unavailable) {
            try await client.requestRoomToken(homeserverOrigin: origin, accessToken: validToken, roomId: roomId, serverName: serverName)
        }

        URLProtocolFixture.install(.redirect(status: 302, location: "https://evil.example/steal"))
        await assertProblem(.network) {
            try await client.requestRoomToken(homeserverOrigin: origin, accessToken: validToken, roomId: roomId, serverName: serverName)
        }
        XCTAssertEqual(URLProtocolFixture.requests.count, 1)
    }

    func testFetchRoomGrantRefreshesAtMostOnceOn401() async throws {
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: [:], chunks: []),
            try jsonResponse(status: 200, object: [
                "url": "wss://community.kodera.example/",
                "token": "fresh-livekit-jwt",
                "listen_only": true,
            ]),
        ])

        final class Counter: @unchecked Sendable {
            let lock = NSLock()
            var renews: [String] = []
            func record(_ token: String) { lock.withLock { renews.append(token) } }
            var values: [String] { lock.withLock { renews } }
        }
        let counter = Counter()

        let grant = try await makeClient().fetchRoomGrant(
            homeserverOrigin: origin,
            roomId: roomId,
            serverName: serverName,
            currentToken: { "stale_token" },
            renewToken: { stale in
                counter.record(stale)
                return .renewed("fresh_matrix_token")
            }
        )

        XCTAssertEqual(grant.token, "fresh-livekit-jwt")
        XCTAssertTrue(grant.listenOnly)
        XCTAssertEqual(counter.values, ["stale_token"])
        XCTAssertEqual(URLProtocolFixture.requests.count, 2)
        XCTAssertEqual(URLProtocolFixture.requests[0].value(forHTTPHeaderField: "Authorization"), "Bearer stale_token")
        XCTAssertEqual(URLProtocolFixture.requests[1].value(forHTTPHeaderField: "Authorization"), "Bearer fresh_matrix_token")
    }

    func testFetchRoomGrantStopsAfterSecond401() async {
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: [:], chunks: []),
            .body(status: 401, headers: [:], chunks: []),
        ])

        final class Counter: @unchecked Sendable {
            let lock = NSLock()
            var count = 0
            func inc() { lock.withLock { count += 1 } }
            var value: Int { lock.withLock { count } }
        }
        let counter = Counter()

        await assertProblem(.unauthenticated) {
            try await self.makeClient().fetchRoomGrant(
                homeserverOrigin: self.origin,
                roomId: self.roomId,
                serverName: self.serverName,
                currentToken: { "stale_1" },
                renewToken: { _ in
                    counter.inc()
                    return .renewed("stale_2")
                }
            )
        }
        XCTAssertEqual(counter.value, 1)
        XCTAssertEqual(URLProtocolFixture.requests.count, 2)
    }

    func testVoiceRoomGrant401RefusedVaultWriteIsNonDestructiveAndNeverCallsLogout() async throws {
        let server = "atelier.kodera.io"
        let orgId = "11111111-1111-4111-8111-111111111111"
        let channelId = "22222222-2222-4222-8222-222222222222"
        let original = try PersistedMatrixSession(
            homeserverOrigin: "https://\(server)",
            serverName: server,
            userId: "@alice:\(server)",
            deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ",
            accessToken: "matrix-token-1",
            refreshToken: "matrix-refresh-1"
        )
        let originalBytes = try original.encodeVaultData()
        let requester = try CoreRequester(
            coreApiOrigin: "https://core.test",
            loopback: .refuse,
            tokens: FakeTokens(),
            protocolClass: URLProtocolFixture.self,
            timeout: 2
        )
        let roomClient = MatrixRoomClient(
            coreRequester: requester,
            loopback: .refuse,
            protocolClass: URLProtocolFixture.self
        )
        let transport = MatrixChannelConversationTransport(
            roomClient: roomClient,
            organisationId: orgId,
            organisationSlug: "atelier",
            matrixDomain: "kodera.io",
            vaultDeviceId: "33333333-3333-4333-8333-333333333333",
            initialExpectedSubject: "alice",
            expectedSubjectProvider: { () async throws(MatrixClientFailure) -> String in "alice" },
            ssoAuthorizer: { (_: MatrixSsoRedirectRequest) async throws(MatrixClientFailure) -> MatrixSsoTokenGrant in
                throw .identityUnavailable
            },
            loadVault: { (_: String, _: String) throws(MatrixClientFailure) -> Data? in originalBytes },
            saveVault: { (_: String, _: String, _: Data, _: () -> Bool, _: () -> Void) throws(MatrixClientFailure) -> Bool in
                // Refuse the vault write to prove voice refresh NEVER calls discard() or /logout.
                return false
            },
            interactiveFallbackAvailable: false
        )

        URLProtocolFixture.install(sequence: [
            // 1. joinRoom succeeds
            try jsonResponse(status: 200, object: ["room_id": "!voice:\(server)"]),
            // 2. /_kodera/rooms/token returns 401 -> triggers voice-scoped refresh
            .body(status: 401, headers: [:], chunks: []),
            // 3. Matrix /refresh succeeds, then saveVault returns false -> MUST return .unauthenticated without /logout!
            try jsonResponse(status: 200, object: ["access_token": "matrix-token-2", "refresh_token": "matrix-refresh-2"]),
        ])

        await assertProblem(.unauthenticated) {
            try await transport.requestVoiceRoomGrant(
                organisationId: orgId,
                channelId: channelId,
                knownRoomId: "!voice:\(server)",
                allowsInteractiveFallback: false
            )
        }

        let paths = URLProtocolFixture.requests.compactMap { $0.url?.path }
        XCTAssertFalse(paths.contains(where: { $0.contains("/logout") }), "Voice refresh refusal must never call /logout: \(paths)")
        XCTAssertEqual(paths.filter { $0 == "/_kodera/rooms/token" }.count, 1)
    }

    private func assertProblem(
        _ expected: RoomAccessProblem,
        file: StaticString = #filePath,
        line: UInt = #line,
        _ work: () async throws -> RoomGrant
    ) async {
        do {
            _ = try await work()
            XCTFail("Expected \(expected)", file: file, line: line)
        } catch let error as RoomAccessProblem {
            XCTAssertEqual(error, expected, file: file, line: line)
        } catch {
            XCTFail("Unexpected error \(error)", file: file, line: line)
        }
    }
}
