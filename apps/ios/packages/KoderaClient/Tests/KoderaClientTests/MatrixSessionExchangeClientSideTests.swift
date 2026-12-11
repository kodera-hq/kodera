import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest
@testable import KoderaClient

/// IO2's KoderaClient half: Core's advertised URL, its check, the `200` body check and the transport's
/// exchange seam. Synthetic values only.
final class MatrixSessionExchangeClientSideTests: XCTestCase {
    private static let server = "atelier.kodera.test"
    private static let orgId = "00000000-0000-4000-8000-000000000001"
    private static let channelId = "00000000-0000-4000-8000-000000000010"
    private static let subject = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    private static let deviceId = "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private static let vaultDeviceId = "01935800-0000-7000-8000-000000000042"
    private static let jsonHeaders = ["Content-Type": "application/json", "Cache-Control": "no-store"]
    private static var userId: String { "@\(subject):\(server)" }

    // MARK: The advertised URL

    func testAcceptsTheExchangePathOnTheServerNameOrAHostUnderIt() throws {
        let direct = try XCTUnwrap(MatrixSessionExchangeEndpoint.validate(
            "https://atelier.kodera.test/_kodera/matrix/session", serverName: Self.server))
        XCTAssertEqual(direct.url.absoluteString, "https://atelier.kodera.test/_kodera/matrix/session")
        XCTAssertEqual(direct.origin, "https://atelier.kodera.test")
        XCTAssertEqual(direct.signOutURL.absoluteString, "https://atelier.kodera.test/_kodera/matrix/session/sign-out")
        let under = try XCTUnwrap(MatrixSessionExchangeEndpoint.validate(
            "https://matrix.atelier.kodera.test/_kodera/matrix/session", serverName: Self.server))
        XCTAssertEqual(under.origin, "https://matrix.atelier.kodera.test")
    }

    func testRefusesEveryURLOutsideTheRule() {
        let refused: [String?] = [
            nil, "",
            "http://atelier.kodera.test/_kodera/matrix/session",
            "HTTPS://atelier.kodera.test/_kodera/matrix/session",
            "https://atelier.kodera.test:443/_kodera/matrix/session",
            "https://atelier.kodera.test:8448/_kodera/matrix/session",
            "https://user@atelier.kodera.test/_kodera/matrix/session",
            "https://user:pw@atelier.kodera.test/_kodera/matrix/session",
            "https://atelier.kodera.test/_kodera/matrix/session?next=x",
            "https://atelier.kodera.test/_kodera/matrix/session?",
            "https://atelier.kodera.test/_kodera/matrix/session#frag",
            "https://atelier.kodera.test/_kodera/matrix/session/",
            "https://atelier.kodera.test/_kodera/matrix/sessions",
            "https://atelier.kodera.test/_kodera/matrix/session/sign-out",
            "https://atelier.kodera.test/_kodera/matrix/%73ession",
            "https://atelier.kodera.test/",
            "https://evil.test/_kodera/matrix/session",
            "https://xatelier.kodera.test/_kodera/matrix/session",
            "https://kodera.test/_kodera/matrix/session",
            "https://atelier.kodera.test.evil.test/_kodera/matrix/session",
            "https://atelier.kodera.test\\@evil.test/_kodera/matrix/session",
            "https://atelier.kodera.test /_kodera/matrix/session",
            "https:///_kodera/matrix/session",
        ]
        for raw in refused {
            XCTAssertNil(MatrixSessionExchangeEndpoint.validate(raw, serverName: Self.server), raw ?? "nil")
        }
    }

    // MARK: The 200 body

    private func endpoint() throws -> MatrixSessionExchangeEndpoint {
        try XCTUnwrap(MatrixSessionExchangeEndpoint.validate("https://atelier.kodera.test/_kodera/matrix/session",
                                                            serverName: Self.server))
    }

    private func body(_ fields: [String: Any]) throws -> Data {
        try JSONSerialization.data(withJSONObject: fields)
    }

    private var good: [String: Any] {
        ["user_id": Self.userId, "device_id": Self.deviceId, "access_token": "mat_1",
         "refresh_token": "mar_1", "expires_in_ms": 300_000]
    }

    func testAWellFormedSessionForTheMemberIsAccepted() throws {
        guard case let .session(session) = try endpoint().decodeSession(body(good), expectedUserId: Self.userId) else {
            return XCTFail("expected a session")
        }
        XCTAssertEqual(session.userId, Self.userId)
        XCTAssertEqual(session.serverName, Self.server)
        XCTAssertEqual(session.homeserverOrigin, "https://atelier.kodera.test")
        XCTAssertEqual(session.deviceId, Self.deviceId)
        XCTAssertEqual(session.refreshToken, "mar_1")
    }

    func testAnotherMembersOrAnotherHomeserversSessionIsRefused() throws {
        for user in ["@00000000-0000-4000-8000-0000000000ff:\(Self.server)", "@\(Self.subject):evil.test",
                     "@\(Self.subject):\(Self.server).evil.test"] {
            var fields = good
            fields["user_id"] = user
            XCTAssertEqual(try endpoint().decodeSession(body(fields), expectedUserId: Self.userId),
                           .wrongUser(accessToken: "mat_1"), user)
        }
        // The expected user ID itself must be on the server name.
        var fields = good
        fields["user_id"] = "@\(Self.subject):evil.test"
        XCTAssertEqual(try endpoint().decodeSession(body(fields), expectedUserId: "@\(Self.subject):evil.test"),
                       .wrongUser(accessToken: "mat_1"))
    }

    func testMalformedBodiesAreRefusedAndTheirTokenIsReturnedForLogout() throws {
        var extra = good; extra["well_known"] = [:] as [String: Any]
        var badDevice = good; badDevice["device_id"] = "KDR1BCDEFGHIJKLMNOPQRSTUVWXYZ"
        var shortDevice = good; shortDevice["device_id"] = "KDRABC"
        var zero = good; zero["expires_in_ms"] = 0
        var noRefresh = good; noRefresh.removeValue(forKey: "refresh_token")
        var spaced = good; spaced["refresh_token"] = "a b"
        for fields in [extra, badDevice, shortDevice, zero, noRefresh, spaced] {
            XCTAssertEqual(try endpoint().decodeSession(body(fields), expectedUserId: Self.userId),
                           .malformed(accessToken: "mat_1"))
        }
        XCTAssertEqual(try endpoint().decodeSession(Data("[]".utf8), expectedUserId: Self.userId),
                       .malformed(accessToken: nil))
    }

    // MARK: Core's tenant read

    private func tenants(_ rows: [[String: Any]]) throws -> Data {
        try JSONSerialization.data(withJSONObject: ["data": rows, "next_cursor": NSNull()])
    }

    private func row(_ slug: String, status: String = "active", created: String,
                     url: Any = NSNull(), flag: Bool = true) -> [String: Any] {
        ["id": UUID().uuidString.lowercased(), "slug": slug, "status": status, "created_at": created,
         "matrix_session_exchange": flag, "matrix_session_exchange_url": url]
    }

    func testTheNewestTenantThatIsNotDeletedIsRead() throws {
        let newest = try XCTUnwrap(CoreTenantClient.newestTenant(tenants([
            row("old", created: "2026-01-01T00:00:00Z"),
            row("gone", status: "deleted", created: "2026-12-01T00:00:00Z", url: "https://gone.kodera.test/_kodera/matrix/session"),
            row("atelier", created: "2026-06-01T00:00:00.250Z", url: "https://atelier.kodera.test/_kodera/matrix/session"),
        ])))
        XCTAssertEqual(newest.slug, "atelier")
        XCTAssertEqual(newest.exchangeURL, "https://atelier.kodera.test/_kodera/matrix/session")
        XCTAssertNil(try CoreTenantClient.newestTenant(tenants([row("gone", status: "deleted", created: "2026-12-01T00:00:00Z")])))
        XCTAssertThrowsError(try CoreTenantClient.newestTenant(tenants([row("a", created: "2026-12-01T00:00:00Z", url: 3)])))
        XCTAssertThrowsError(try CoreTenantClient.newestTenant(Data("{}".utf8)))
    }

    private func makeRequester() throws -> CoreRequester {
        try CoreRequester(coreApiOrigin: "https://core.test", loopback: .refuse, tokens: FakeTokens(),
                          protocolClass: URLProtocolFixture.self, timeout: 2)
    }

    private func lookup(_ page: Data, status: Int = 200) async throws -> TenantExchangeLookup {
        URLProtocolFixture.install(.body(status: status, headers: Self.jsonHeaders, chunks: [page]))
        let result = await CoreTenantClient(requester: try makeRequester()).exchangeEndpoint(
            organisationId: Self.orgId, serverName: Self.server, matrixDomain: "kodera.test")
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/api/v1/organisations/\(Self.orgId)/tenants"])
        return result
    }

    func testOnlyTheAdvertisedURLIsUsedNeverTheDesiredStateFlag() async throws {
        let advertised = try await lookup(tenants([
            row("atelier", created: "2026-06-01T00:00:00Z", url: "https://atelier.kodera.test/_kodera/matrix/session"),
        ]))
        XCTAssertEqual(advertised, .advertised(try endpoint()))
        // The flag on with no URL: nothing is advertised.
        let flagOnly = try await lookup(tenants([row("atelier", created: "2026-06-01T00:00:00Z", flag: true)]))
        XCTAssertEqual(flagOnly, .notAdvertised)
        // A URL with the flag reading false still counts: clients act on the URL alone.
        let urlOnly = try await lookup(tenants([
            row("atelier", created: "2026-06-01T00:00:00Z", url: "https://atelier.kodera.test/_kodera/matrix/session", flag: false),
        ]))
        XCTAssertEqual(urlOnly, .advertised(try endpoint()))
    }

    func testAURLOutsideTheRuleOrAnotherHomeserverIsNotAdvertised() async throws {
        let outside = try await lookup(tenants([
            row("atelier", created: "2026-06-01T00:00:00Z", url: "https://evil.test/_kodera/matrix/session"),
        ]))
        XCTAssertEqual(outside, .notAdvertised)
        // The newest tenant names another homeserver than this session's.
        let other = try await lookup(tenants([
            row("atelier", created: "2026-06-01T00:00:00Z", url: "https://atelier.kodera.test/_kodera/matrix/session"),
            row("annexe", created: "2026-07-01T00:00:00Z", url: "https://annexe.kodera.test/_kodera/matrix/session"),
        ]))
        XCTAssertEqual(other, .notAdvertised)
        let failed = try await lookup(Data("{}".utf8), status: 500)
        XCTAssertEqual(failed, .unavailable)
    }

    // MARK: The transport's exchange seam

    private func session(user: String = userId, origin: String = "https://atelier.kodera.test") throws -> PersistedMatrixSession {
        try PersistedMatrixSession(homeserverOrigin: origin, serverName: Self.server, userId: user,
                                   deviceId: Self.deviceId, accessToken: "mat_x", refreshToken: "mar_x")
    }

    private final class Calls: @unchecked Sendable {
        private let lock = NSLock()
        private var _reasons: [MatrixExchangeReason] = []
        private var _prompts = 0
        private var _saved: Data?
        var reasons: [MatrixExchangeReason] { lock.withLock { _reasons } }
        var prompts: Int { lock.withLock { _prompts } }
        var saved: Data? { lock.withLock { _saved } }
        func reason(_ r: MatrixExchangeReason) { lock.withLock { _reasons.append(r) } }
        func prompt() { lock.withLock { _prompts += 1 } }
        func save(_ d: Data) { lock.withLock { _saved = d } }
    }

    private func transport(_ calls: Calls, fallback: Bool = true, stored: Data? = nil,
                           exchanger: @escaping @Sendable (MatrixExchangeReason) throws(MatrixClientFailure) -> MatrixExchangeResult)
        throws -> MatrixChannelConversationTransport {
        let client = MatrixRoomClient(coreRequester: try makeRequester(), loopback: .refuse, protocolClass: URLProtocolFixture.self)
        let snapshot = WorkspaceSnapshot(organisationId: Self.orgId, state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil), canInitialise: false,
            id: "00000000-0000-4000-8000-000000000020", categories: [],
            uncategorisedChannels: [WorkspaceChannel(id: Self.channelId, kind: .text, name: "general", templateKey: nil,
                topic: "", lifecycle: .active, roomState: .ready, isConfidential: false)])
        return MatrixChannelConversationTransport(
            roomClient: client, organisationId: Self.orgId, organisationSlug: "atelier", matrixDomain: "kodera.test",
            vaultDeviceId: Self.vaultDeviceId, initialExpectedSubject: Self.subject,
            expectedSubjectProvider: { Self.subject },
            ssoAuthorizer: { req throws(MatrixClientFailure) -> MatrixSsoTokenGrant in
                calls.prompt()
                return try MatrixRoomClient.consumeSsoCallbackURI("\(req.callbackURI)&loginToken=sso_tok", expectedState: req.state)
            },
            loadVault: { _, _ in stored },
            saveVault: { _, _, data in calls.save(data); return true },
            fetchWorkspace: { _ in .loaded(snapshot) },
            sessionExchanger: { reason throws(MatrixClientFailure) in
                calls.reason(reason)
                return try exchanger(reason)
            },
            interactiveFallbackAvailable: fallback)
    }

    private var roomAnswers: [URLProtocolFixture.Response] {
        let dir = Data(#"{"room_id":"!room:atelier.kodera.test"}"#.utf8)
        return [.body(status: 200, headers: Self.jsonHeaders, chunks: [dir]),
                .body(status: 200, headers: Self.jsonHeaders, chunks: [dir]),
                .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s1","rooms":{"join":{"!room:atelier.kodera.test":{"state":{"events":[]},"timeline":{"events":[]}}}}}"#.utf8)])]
    }

    func testAnExchangedSessionIsStoredAndUsedWithNoSignInSheet() async throws {
        let calls = Calls()
        let exchanged = try session()
        let transport = try transport(calls) { _ in .session(exchanged) }
        URLProtocolFixture.install(sequence: roomAnswers)
        let boot = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)
        XCTAssertEqual(boot.roomId, "!room:atelier.kodera.test")
        XCTAssertEqual(calls.reasons, [.noSession])
        XCTAssertEqual(calls.prompts, 0)
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), exchanged)
        XCTAssertEqual(transport.ownUserId, Self.userId)
        // No discovery and no Matrix login: the exchanged session carries its origin.
        XCTAssertFalse(URLProtocolFixture.requests.contains { ["/.well-known/matrix/client", "/_matrix/client/v3/login"].contains($0.url?.path) })
        XCTAssertTrue(URLProtocolFixture.requests.allSatisfy { $0.url?.host == "atelier.kodera.test" })
    }

    func testNotOfferedKeepsTodaysInteractivePath() async throws {
        let calls = Calls()
        let transport = try transport(calls) { _ in .notOffered }
        URLProtocolFixture.install(sequence: [
            .body(status: 404, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"user_id":"\#(Self.userId)","access_token":"mtx_1","refresh_token":"mtr_1","device_id":"\#(Self.vaultDeviceId)"}"#.utf8)]),
        ] + roomAnswers)
        _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)
        XCTAssertEqual(calls.prompts, 1)
    }

    func testUnavailableFallsBackOnlyBehindTheMembersActionAndOnlyWhereTheFallbackWorks() async throws {
        // Polling: never the sheet, a lost connection.
        let polling = Calls()
        let first = try transport(polling) { _ in .unavailable }
        URLProtocolFixture.install(.body(status: 500, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        do { _ = try await first.syncRoom(roomId: "!room:atelier.kodera.test", since: nil, allowsSignInPrompt: false); XCTFail() }
        catch { XCTAssertEqual(error, .unauthorized) }
        XCTAssertEqual(polling.prompts, 0)
        XCTAssertTrue(URLProtocolFixture.requests.isEmpty)

        // The member's action on a platform without the fallback: "not available yet", no sheet.
        let blocked = Calls()
        let second = try transport(blocked, fallback: false) { _ in .unavailable }
        do { _ = try await second.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId); XCTFail() }
        catch { XCTAssertEqual(error, .serviceUnavailable) }
        XCTAssertEqual(blocked.prompts, 0)

        // The member's action where the fallback works: the sheet.
        let allowed = Calls()
        let third = try transport(allowed) { _ in .unavailable }
        URLProtocolFixture.install(sequence: [
            .body(status: 404, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"user_id":"\#(Self.userId)","access_token":"mtx_1","refresh_token":"mtr_1","device_id":"\#(Self.vaultDeviceId)"}"#.utf8)]),
        ] + roomAnswers)
        _ = try await third.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)
        XCTAssertEqual(allowed.prompts, 1)
    }

    func testTerminalAnswersNeverFallBack() async throws {
        for failure in [MatrixClientFailure.forbidden, .rateLimited, .identityUnavailable] {
            let calls = Calls()
            let transport = try transport(calls) { _ throws(MatrixClientFailure) in throw failure }
            URLProtocolFixture.install(.body(status: 500, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
            do { _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId); XCTFail() }
            catch { XCTAssertEqual(error, failure) }
            XCTAssertEqual(calls.prompts, 0)
            XCTAssertTrue(URLProtocolFixture.requests.isEmpty)
        }
    }

    func testASessionForAnotherMemberIsLoggedOutAndRefused() async throws {
        let calls = Calls()
        let foreign = try session(user: "@00000000-0000-4000-8000-0000000000ff:\(Self.server)")
        let transport = try transport(calls) { _ in .session(foreign) }
        URLProtocolFixture.install(.body(status: 200, headers: Self.jsonHeaders, chunks: [Data("{}".utf8)]))
        do { _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId); XCTFail() }
        catch { XCTAssertEqual(error, .forbidden) }
        XCTAssertNil(calls.saved)
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }, ["/_matrix/client/v3/logout"])
        XCTAssertEqual(URLProtocolFixture.requests.first?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_x")
    }

    func testARefusedMatrixRefreshLeadsToASilentReExchange() async throws {
        let calls = Calls()
        let first = try session()
        let renewed = try PersistedMatrixSession(homeserverOrigin: first.homeserverOrigin, serverName: Self.server,
            userId: Self.userId, deviceId: Self.deviceId, accessToken: "mat_2", refreshToken: "mar_2")
        let transport = try transport(calls) { reason in .session(reason == .noSession ? first : renewed) }
        URLProtocolFixture.install(sequence: roomAnswers)
        _ = try await transport.bootstrapRoom(organisationId: Self.orgId, channelId: Self.channelId)

        // A poll (no sheet allowed): the sync is refused, Synapse refuses the refresh, the re-exchange is silent.
        URLProtocolFixture.install(sequence: [
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 401, headers: Self.jsonHeaders, chunks: [Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8)]),
            .body(status: 200, headers: Self.jsonHeaders, chunks: [Data(#"{"next_batch":"s2","rooms":{"join":{}}}"#.utf8)]),
        ])
        _ = try await transport.syncRoom(roomId: "!room:atelier.kodera.test", since: "s1", allowsSignInPrompt: false)
        XCTAssertEqual(calls.reasons, [.noSession, .refreshRefused])
        XCTAssertEqual(calls.prompts, 0)
        XCTAssertEqual(URLProtocolFixture.requests.map { $0.url?.path }.dropFirst(), ["/_matrix/client/v3/refresh", "/_matrix/client/v3/sync"])
        XCTAssertEqual(URLProtocolFixture.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer mat_2")
        XCTAssertEqual(try PersistedMatrixSession.decodeVaultData(XCTUnwrap(calls.saved)), renewed)
    }
}
