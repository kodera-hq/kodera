import Foundation
import Security
import XCTest
import KoderaClient
import KoderaDomain
@testable import KoderaAuth

final class SignOutIntentStoreTests: XCTestCase {
    private let issuer = "https://id.example.test/realms/work"
    private let origin = "https://edge.chat.example.test"
    private let server = "chat.example.test"

    private func binding(_ subject: String, issuer other: String? = nil, server otherServer: String? = nil)
        throws -> SessionVaultBinding {
        let name = otherServer ?? server
        return try SessionVaultBinding(issuer: other ?? issuer,
            account: VaultAccount(serverName: name, userId: "@\(subject):\(name)"),
            organisationId: subject + "-" + name, deviceId: "ios-test-device")
    }

    private func endpoint() throws -> MatrixSessionExchangeEndpoint {
        try XCTUnwrap(MatrixSessionExchangeEndpoint.validate(origin + MatrixSessionExchangeEndpoint.path, serverName: server))
    }

    private func vault() -> KeychainSessionVault {
        KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
    }

    @discardableResult
    private func store(_ token: String, at binding: SessionVaultBinding, vault: KeychainSessionVault,
                       exchanged: Bool = true, issuedAt: Date = Date()) throws -> String {
        let installation = try vault.open(binding).installationId
        try vault.rememberWorkspace(binding, fence: SessionFence())
        let session = try PersistedMatrixSession(homeserverOrigin: origin, serverName: binding.account.serverName,
            userId: binding.account.userId, deviceId: exchanged ? "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ" : "OLDDEVICE",
            accessToken: token, refreshToken: "old-refresh")
        XCTAssertTrue(try vault.sealIfActive(session.encodeVaultData(), binding: binding, isActive: { true },
                                             issuedAt: issuedAt))
        return installation
    }

    func testJournalAndKeyAreDeviceOnlyAndCiphertextIsAuthenticated() throws {
        for account in ["key", "journal"] {
            let item = KeychainTokenStore(service: SignOutIntentStore.service, account: account)
            let attributes = item.addAttributes(Data())
            XCTAssertEqual(attributes[kSecAttrAccessible as String] as? String,
                           kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
            XCTAssertEqual(attributes[kSecAttrSynchronizable as String] as? Bool, false)
        }
        let bytes = InMemoryTokenStore()
        let journal = SignOutIntentStore(key: InMemoryTokenStore(), sealed: bytes)
        try journal.save(.init())
        var data = try XCTUnwrap(bytes.load())
        data[data.startIndex + 15] ^= 1
        try bytes.save(data)
        XCTAssertThrowsError(try journal.read())
    }

    func testOfflineSignOutKeepsRouteAndReconnectUsesOriginalInstallation() async throws {
        let vault = vault()
        let alice = try binding("alice")
        let installation = try store("old-alice", at: alice, vault: vault)
        try vault.retireSessions(issuer: issuer) {}
        XCTAssertNil(try vault.existingSession(alice))
        let endpoint = try endpoint()
        let replay = MatrixSignOutReplay(vault: vault, protocolClass: RetirementHTTP.self, loopback: .refuse)
        RetirementHTTP.load([.offline])
        try await replay.run(lookup: { _ in .advertised(endpoint) },
                             token: { _ async throws(AccessTokenFailure) in "fresh-alice" })
        XCTAssertFalse(try XCTUnwrap(vault.pendingSignOuts().first).directLogout)

        RetirementHTTP.load([.answer(204)])
        try await replay.run(lookup: { _ in .advertised(endpoint) },
                             token: { _ async throws(AccessTokenFailure) in "fresh-alice-again" })
        XCTAssertTrue(try vault.pendingSignOuts().isEmpty)
        let request = try XCTUnwrap(RetirementHTTP.requests.first)
        XCTAssertEqual(request.path, "/_kodera/matrix/session/sign-out")
        XCTAssertEqual(request.bearer, "Bearer fresh-alice-again")
        XCTAssertEqual(request.installation, installation)
        XCTAssertNotEqual(try vault.open(alice).installationId, installation)
    }

    func testConfirmedLogoutOfExpiredSSOSessionAndRollback() async throws {
        let replies: [(RetirementHTTP.Reply, Bool)] = [
            (.answer(200), true),
            (.answer(401, body: #"{"errcode":"M_UNKNOWN_TOKEN"}"#), true),
            (.answer(401, body: #"{"errcode":"M_UNKNOWN_TOKEN","soft_logout":true}"#), false),
            (.answer(503), false),
        ]
        for (index, (answer, done)) in replies.enumerated() {
            let vault = vault()
            let alice = try binding("alice")
            let expired = Date().addingTimeInterval(-25 * 3600)
            try store("expired", at: alice, vault: vault, exchanged: index != 0, issuedAt: expired)
            try vault.retireSessions(issuer: issuer) {}
            RetirementHTTP.load([answer])
            try await MatrixSignOutReplay(vault: vault, protocolClass: RetirementHTTP.self, loopback: .refuse)
                .run(lookup: { _ in .notAdvertised }, token: { _ async throws(AccessTokenFailure) in
                    XCTFail("the grant was asked for on a direct logout")
                    throw .signedOut
                })
            XCTAssertEqual(try vault.pendingSignOuts().isEmpty, done)
            XCTAssertEqual(RetirementHTTP.requests.map(\.path), ["/_matrix/client/v3/logout"])
            XCTAssertEqual(RetirementHTTP.requests.map(\.bearer), ["Bearer expired"])
        }
    }

    func testSecond503DowngradesOnlyItsOwnIntentAndHonoursRetryAfter() async throws {
        let vault = vault()
        let alice = try binding("alice")
        let bob = try binding("bob")
        try store("alice-old", at: alice, vault: vault)
        try store("bob-old", at: bob, vault: vault)
        try vault.retireSessions(issuer: issuer, workspace: alice) {}
        let endpoint = try endpoint()
        let clock = RetirementClock()
        RetirementHTTP.load([.answer(503, wait: "2"), .answer(503), .answer(200)])
        try await MatrixSignOutReplay(vault: vault, protocolClass: RetirementHTTP.self, loopback: .refuse,
            sleep: { duration in clock.advance(duration) }, now: { clock.now })
            .run(lookup: { _ in .advertised(endpoint) }, token: { _ async throws(AccessTokenFailure) in
                "fresh-\(clock.now.timeIntervalSince1970)"
            })
        XCTAssertEqual(clock.now.timeIntervalSince1970, 2)
        XCTAssertEqual(RetirementHTTP.requests.map(\.path), [
            "/_kodera/matrix/session/sign-out", "/_kodera/matrix/session/sign-out", "/_matrix/client/v3/logout",
        ])
        XCTAssertEqual(RetirementHTTP.requests.map(\.bearer), ["Bearer fresh-0.0", "Bearer fresh-2.0", "Bearer alice-old"])
        XCTAssertTrue(try vault.pendingSignOuts().isEmpty)
        XCTAssertEqual(try vault.existingSession(bob)?.accessToken, "bob-old")
    }

    func testUnknownOutcomeThen401SurvivesAndBobCannotDischargeAlice() async throws {
        let vault = vault()
        let alice = try binding("alice")
        let bob = try binding("bob")
        let endpoint = try endpoint()
        let installation = try vault.open(alice).installationId
        let clock = RetirementClock()
        let wiring = MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false,
            sleep: { duration in clock.advance(duration) }, unit: { 0 }, now: { clock.now.timeIntervalSince1970 })
        guard let exchange = wiring.makeExchanger(lookup: { _ in .advertised(endpoint) },
            installationId: { installation }, idTokens: RetirementIDTokens(), fence: SessionFence(),
            loopback: .refuse, protocolClass: RetirementHTTP.self, vault: vault, binding: { alice }) else {
            return XCTFail("exchange is enabled")
        }
        RetirementHTTP.load([.answer(503), .answer(401), .answer(401)])
        do {
            _ = try await exchange(MatrixExchangeRequest(reason: .noSession, serverName: server, expectedUserId: alice.account.userId))
            XCTFail("401 should end the exchange")
        } catch { XCTAssertEqual(error, .identityUnavailable) }
        XCTAssertEqual(RetirementHTTP.requests.count, 3)
        try vault.retireSessions(issuer: issuer, workspace: alice) {}
        let intent = try XCTUnwrap(vault.pendingSignOuts().first)
        XCTAssertEqual(intent.target.subject, "alice")
        XCTAssertNil(intent.accessToken)
        XCTAssertEqual(intent.installationId, installation)

        RetirementHTTP.load([])
        let replay = MatrixSignOutReplay(vault: vault, protocolClass: RetirementHTTP.self, loopback: .refuse)
        try await replay.run(lookup: { _ in .advertised(endpoint) }, hasGrant: { $0.subject == "bob" },
                             token: { _ async throws(AccessTokenFailure) in "bob-id" })
        XCTAssertEqual(try vault.pendingSignOuts(), [intent])
        guard let bobExchange = wiring.makeExchanger(lookup: { _ in .advertised(endpoint) },
            installationId: { installation }, idTokens: RetirementIDTokens(), fence: SessionFence(),
            loopback: .refuse, protocolClass: RetirementHTTP.self, vault: vault, binding: { bob }) else {
            return XCTFail("exchange is enabled")
        }
        do {
            _ = try await bobExchange(MatrixExchangeRequest(reason: .noSession, serverName: server, expectedUserId: bob.account.userId))
            XCTFail("a pending Alice intent blocked Bob")
        } catch { XCTAssertEqual(error, .serviceUnavailable) }
        XCTAssertTrue(RetirementHTTP.requests.isEmpty)

        RetirementHTTP.load([.answer(204), .answer(200, body: """
          {"user_id":"@bob:\(server)","device_id":"KDRABCDEFGHIJKLMNOPQRSTUVWXYZ","access_token":"bob-new","refresh_token":"bob-refresh","expires_in_ms":300000}
          """)])
        try await replay.run(lookup: { _ in .advertised(endpoint) }, hasGrant: { $0.subject == "alice" },
                             token: { _ async throws(AccessTokenFailure) in "alice-id" })
        let result = try await bobExchange(MatrixExchangeRequest(reason: .noSession, serverName: server,
                                                                  expectedUserId: bob.account.userId))
        guard case let .session(session) = result else { return XCTFail("Bob should exchange after Alice's retirement") }
        XCTAssertTrue(try vault.sealIfActive(session.encodeVaultData(), binding: bob, isActive: { true }))
        XCTAssertEqual(RetirementHTTP.requests.map(\.path), ["/_kodera/matrix/session/sign-out", "/_kodera/matrix/session"])
        XCTAssertEqual(try vault.existingSession(bob)?.accessToken, "bob-new")
    }

    func testOriginMismatchAndUnavailableGrantUseOnlyTheirOwnLogout() async throws {
        let vault = vault()
        let alice = try binding("alice")
        try store("alice-old", at: alice, vault: vault)
        try vault.retireSessions(issuer: issuer) {}
        let otherEdge = try XCTUnwrap(MatrixSessionExchangeEndpoint.validate("https://chat.example.test/_kodera/matrix/session",
                                                                            serverName: server))
        RetirementHTTP.load([.answer(200)])
        try await MatrixSignOutReplay(vault: vault, protocolClass: RetirementHTTP.self, loopback: .refuse)
            .run(lookup: { _ in .advertised(otherEdge) }, token: { _ async throws(AccessTokenFailure) in
                XCTFail("the changed origin must not receive the ID token")
                throw .signedOut
            })
        XCTAssertEqual(RetirementHTTP.requests.map(\.path), ["/_matrix/client/v3/logout"])
        XCTAssertEqual(RetirementHTTP.requests.map(\.bearer), ["Bearer alice-old"])
        XCTAssertTrue(try vault.pendingSignOuts().isEmpty)
    }

    func testOversizedSignOutTokenIsRetryableAnd8192IsAccepted() async throws {
        let vault = vault()
        let alice = try binding("alice")
        try store("alice-old", at: alice, vault: vault)
        try vault.retireSessions(issuer: issuer) {}
        let endpoint = try endpoint()
        let replay = MatrixSignOutReplay(vault: vault, protocolClass: RetirementHTTP.self, loopback: .refuse)
        RetirementHTTP.load([])
        try await replay.run(lookup: { _ in .advertised(endpoint) },
                             token: { _ async throws(AccessTokenFailure) in String(repeating: "a", count: 8193) })
        XCTAssertTrue(RetirementHTTP.requests.isEmpty)
        XCTAssertEqual(try vault.pendingSignOuts().count, 1)
        RetirementHTTP.load([.answer(204)])
        try await replay.run(lookup: { _ in .advertised(endpoint) },
                             token: { _ async throws(AccessTokenFailure) in String(repeating: "a", count: 8192) })
        XCTAssertEqual(RetirementHTTP.requests.count, 1)
        XCTAssertTrue(try vault.pendingSignOuts().isEmpty)
    }
}

private struct RetirementIDTokens: ExchangeIDTokenSource {
    func exchangeIDToken() async throws(AccessTokenFailure) -> String { "fresh-exchange-id" }
}

private final class RetirementClock: @unchecked Sendable {
    private let lock = NSLock()
    private var seconds: Double = 0
    var now: Date { lock.withLock { Date(timeIntervalSince1970: seconds) } }

    func advance(_ duration: Duration) {
        lock.withLock { seconds += Double(duration.components.seconds) }
    }
}

private final class RetirementHTTP: URLProtocol, @unchecked Sendable {
    enum Reply {
        case offline
        case answer(Int, wait: String? = nil, body: String = "{}")
    }

    struct Receipt {
        let path: String
        let bearer: String?
        let installation: String?
    }

    private static let lock = NSLock()
    private nonisolated(unsafe) static var replies: [Reply] = []
    private nonisolated(unsafe) static var receipts: [Receipt] = []
    static var requests: [Receipt] { lock.withLock { receipts } }

    static func load(_ replies: [Reply]) {
        lock.withLock {
            self.replies = replies
            receipts = []
        }
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let url = request.url else { return }
        let body = request.httpBody ?? Self.read(request.httpBodyStream)
        let json = (try? JSONSerialization.jsonObject(with: body)) as? [String: String]
        let reply = Self.lock.withLock {
            Self.receipts.append(Receipt(path: url.path, bearer: request.value(forHTTPHeaderField: "Authorization"),
                                         installation: json?["installation_id"]))
            return Self.replies.isEmpty ? Reply.offline : Self.replies.removeFirst()
        }
        switch reply {
        case .offline: client?.urlProtocol(self, didFailWithError: URLError(.notConnectedToInternet))
        case let .answer(status, wait, body):
            guard let answer = HTTPURLResponse(url: url, statusCode: status, httpVersion: nil,
                                              headerFields: wait.map { ["Retry-After": $0] }) else { return }
            client?.urlProtocol(self, didReceive: answer, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: Data(body.utf8))
            client?.urlProtocolDidFinishLoading(self)
        }
    }

    override func stopLoading() {}

    private static func read(_ stream: InputStream?) -> Data {
        guard let stream else { return Data() }
        stream.open()
        defer { stream.close() }
        var result = Data()
        var buffer = [UInt8](repeating: 0, count: 1024)
        while true {
            let count = stream.read(&buffer, maxLength: buffer.count)
            guard count > 0 else { return result }
            result.append(contentsOf: buffer.prefix(count))
        }
    }
}
