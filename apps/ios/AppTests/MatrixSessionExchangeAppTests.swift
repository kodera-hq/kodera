import Foundation
import SwiftUI
import XCTest
import KoderaAuth
import KoderaDomain
@testable import Kodera
@testable import KoderaClient

/// IO2's app-level rows, through the real `AppSessionModel` and its production Matrix transport, with fake
/// sign-in, Core, exchange and Matrix answers. A new class: `AppSessionModelTests` keeps its closed method
/// list (`scripts/ci/validate-app-session-results.py`).
@MainActor
final class MatrixSessionExchangeAppTests: XCTestCase {
    private let orgId = "11111111-1111-4111-8111-111111111111"
    private let subject = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"

    private struct Harness {
        let model: AppSessionModel
        let scenario: ExchangeAppScenario
        let backend: ExchangeAppBackend
        let ssoPrompts: ExchangeAppCounter
        let defaultsName: String
    }

    private func signedIn(_ wiring: MatrixSessionExchangeWiring, exchangeStatus: Int = 200) async throws -> Harness {
        let defaultsName = "matrix-exchange-app-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: defaultsName))
        defaults.set(true, forKey: FirstLaunch.markerKey)
        let configuration = AppConfiguration.read({ key in
            switch key {
            case "KoderaCoreOrigin": "https://api.kodera.test"
            case "KoderaIssuerOrigins": "https://auth.kodera.test"
            case "KoderaClientID": "synthetic-client"
            default: ""
            }
        }, loopback: .refuse, admitsDevelopmentIssuer: false)
        let store = InMemoryTokenStore()
        let backend = ExchangeAppBackend(subject: subject)
        let service = KoderaSignInService(configuration: try XCTUnwrap(configuration.signIn), store: store, backend: backend)
        let scenario = ExchangeAppScenario(organisationId: orgId, subject: subject, exchangeStatus: exchangeStatus)
        ExchangeAppProtocol.install(scenario)
        let prompts = ExchangeAppCounter()
        let model = AppSessionModel(
            configuration: configuration, service: service, store: store, defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokens in
                try CoreRequester(coreApiOrigin: origin, loopback: policy, tokens: tokens,
                                  protocolClass: ExchangeAppProtocol.self, timeout: 5)
            },
            sessionVault: KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore()),
            matrixSsoAuthorizerFactory: { _ in
                { request throws(MatrixClientFailure) -> MatrixSsoTokenGrant in
                    prompts.increment()
                    return try MatrixRoomClient.consumeSsoCallbackURI("\(request.callbackURI)&loginToken=sso_tok",
                                                                     expectedState: request.state)
                }
            },
            matrixProtocolClass: ExchangeAppProtocol.self,
            matrixSessionExchange: wiring
        )
        addTeardownBlock {
            await model.stopObservingSessionEnds()
            ExchangeAppProtocol.install(nil)
            UserDefaults().removePersistentDomain(forName: defaultsName)
        }
        model.setForeground(true)
        model.handleScenePhase(.active)
        await model.start()
        model.signIn(issuer: "https://auth.kodera.test/realms/atelier")
        let deadline = Date().addingTimeInterval(5)
        while Date() < deadline {
            if case .loaded = model.workspace { break }
            try await Task.sleep(nanoseconds: 20_000_000)
        }
        guard case .loaded = model.workspace else {
            XCTFail("the workspace did not load")
            throw CancellationError()
        }
        return Harness(model: model, scenario: scenario, backend: backend, ssoPrompts: prompts, defaultsName: defaultsName)
    }

    private func openFirstChannel(_ harness: Harness) throws -> ChannelConversationModel {
        guard case let .loaded(snapshot) = harness.model.workspace else { throw CancellationError() }
        let channel = try XCTUnwrap(snapshot.categories.first?.channels.first)
        harness.model.openChannel(channel, organisationId: orgId)
        return try XCTUnwrap(harness.model.activeConversation)
    }

    private static let on = MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false,
                                                        sleep: { _ in }, unit: { 0 })

    func testFirstLaunchReachesASyncedWorkspaceWithNoBrowserSheet() async throws {
        let harness = try await signedIn(Self.on)
        let conversation = try openFirstChannel(harness)
        let loaded = await conversation.bootstrap()
        XCTAssertTrue(loaded)
        XCTAssertFalse(conversation.loadFailed)
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        XCTAssertEqual(harness.scenario.paths.filter { $0 == "/_matrix/client/v3/login" }.count, 0)
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 1)
        XCTAssertEqual(harness.scenario.exchangeBodies.first?["role"], "app")
        XCTAssertEqual(harness.scenario.exchangeBearers, ["Bearer id-1"])
        XCTAssertTrue(harness.scenario.paths.contains("/_matrix/client/v3/sync"))
        XCTAssertEqual(harness.scenario.syncBearers.last, "Bearer mat_exchanged")
    }

    func testWithTheSwitchOffNoExchangeRequestIsMadeEvenWhereCoreAdvertisesAURL() async throws {
        let harness = try await signedIn(.production)
        let conversation = try openFirstChannel(harness)
        _ = await conversation.bootstrap()
        XCTAssertFalse(harness.scenario.paths.contains { $0.hasPrefix("/_kodera/") })
        XCTAssertFalse(harness.scenario.paths.contains { $0.hasSuffix("/tenants") })
        XCTAssertTrue(harness.scenario.exchangeBodies.isEmpty)
        // Today's interactive path is unchanged.
        XCTAssertEqual(harness.ssoPrompts.value, 1)
        let forced = await harness.backend.forcedIDTokens
        XCTAssertEqual(forced, 0)
    }

    func testTheSceneGoingInactiveDuringTheExchangeCancelsNothing() async throws {
        let harness = try await signedIn(Self.on)
        harness.scenario.holdExchange()
        let conversation = try openFirstChannel(harness)
        let load = Task { await conversation.bootstrap() }
        let deadline = Date().addingTimeInterval(5)
        while harness.scenario.exchangeBodies.isEmpty, Date() < deadline {
            try await Task.sleep(nanoseconds: 10_000_000)
        }
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 1)
        // A system alert or Control Center over the app, mid-exchange.
        harness.model.handleScenePhase(.inactive)
        harness.scenario.releaseExchange()
        let loaded = await load.value
        XCTAssertTrue(loaded)
        XCTAssertFalse(conversation.loadFailed)
        XCTAssertTrue(harness.model.activeConversation === conversation)
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 1)
        XCTAssertEqual(harness.ssoPrompts.value, 0)
    }

    func testAnExchangeRefusalNeverEndsTheCoreSessionOrOpensTheSheet() async throws {
        for status in [401, 403, 404] {
            let harness = try await signedIn(Self.on, exchangeStatus: status)
            let conversation = try openFirstChannel(harness)
            let loaded = await conversation.bootstrap()
            XCTAssertFalse(loaded, "\(status)")
            XCTAssertTrue(conversation.loadFailed)
            // No sheet: 401/403 never fall back, and this platform's fallback is not available for 404.
            XCTAssertEqual(harness.ssoPrompts.value, 0)
            guard case .signedIn = harness.model.phase else { return XCTFail("\(status) ended the Core session") }
            XCTAssertEqual(harness.scenario.exchangeBodies.count, 1)
            harness.model.closeChannel()
        }
    }

    func testTheExchangeCopyIsPlainAndTranslated() {
        XCTAssertEqual(AppSessionModel.messagesNoticeKey(for: .forbidden), "messages.access_ended")
        XCTAssertEqual(AppSessionModel.messagesNoticeKey(for: .serviceUnavailable), "messages.not_available")
        XCTAssertEqual(AppSessionModel.messagesNoticeKey(for: .rateLimited), "messages.try_again_later")
        XCTAssertEqual(AppSessionModel.messagesNoticeKey(for: .identityUnavailable), "messages.try_again_later")
        XCTAssertNil(AppSessionModel.messagesNoticeKey(for: .unauthorized))
        for key in ["messages.open", "messages.not_available", "messages.access_ended", "messages.try_again_later"] {
            for language in ["fr", "en"] {
                let bundle = Bundle.main.path(forResource: language, ofType: "lproj").flatMap(Bundle.init(path:))
                let text = bundle?.localizedString(forKey: key, value: nil, table: nil)
                XCTAssertNotNil(text, "\(key) \(language)")
                XCTAssertNotEqual(text, key, "\(key) \(language)")
            }
        }
    }
}

// MARK: Fakes

private actor ExchangeAppBackend: AuthorizationBackend {
    let subject: String
    private(set) var forcedIDTokens = 0
    init(subject: String) { self.subject = subject }

    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure) -> StoredGrant {
        StoredGrant(issuer: issuer.issuer, archive: Data("grant".utf8), subject: subject)
    }

    func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
        guard forceRefresh else { return FreshToken(accessToken: "core-token", grant: grant) }
        forcedIDTokens += 1
        return FreshToken(accessToken: "core-token", grant: grant, idToken: "id-\(forcedIDTokens)")
    }

    func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async {}

    nonisolated func authenticatedSubject(for grant: StoredGrant) -> String? { grant.subject ?? subject }
}

private final class ExchangeAppCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0
    var value: Int { lock.withLock { count } }
    func increment() { lock.withLock { count += 1 } }
}

private final class ExchangeAppScenario: @unchecked Sendable {
    let organisationId: String
    let subject: String
    let exchangeStatus: Int
    private let lock = NSLock()
    private var _paths: [String] = []
    private var _exchangeBodies: [[String: String]] = []
    private var _exchangeBearers: [String] = []
    private var _syncBearers: [String] = []
    private var held = false
    private var pending: [@Sendable () -> Void] = []

    init(organisationId: String, subject: String, exchangeStatus: Int) {
        self.organisationId = organisationId
        self.subject = subject
        self.exchangeStatus = exchangeStatus
    }

    var paths: [String] { lock.withLock { _paths } }
    var exchangeBodies: [[String: String]] { lock.withLock { _exchangeBodies } }
    var exchangeBearers: [String] { lock.withLock { _exchangeBearers } }
    var syncBearers: [String] { lock.withLock { _syncBearers } }
    func record(_ path: String) { lock.withLock { _paths.append(path) } }
    func recordExchange(_ body: [String: String], bearer: String) {
        lock.withLock { _exchangeBodies.append(body); _exchangeBearers.append(bearer) }
    }
    func recordSync(_ bearer: String) { lock.withLock { _syncBearers.append(bearer) } }
    func holdExchange() { lock.withLock { held = true } }
    /// Runs `answer` now, or once the exchange is released.
    func answerExchange(_ answer: @escaping @Sendable () -> Void) {
        let now: Bool = lock.withLock {
            if held { pending.append(answer); return false }
            return true
        }
        if now { answer() }
    }
    func releaseExchange() {
        let waiting: [@Sendable () -> Void] = lock.withLock {
            held = false
            defer { pending = [] }
            return pending
        }
        waiting.forEach { $0() }
    }
}

private final class ExchangeAppProtocol: URLProtocol, @unchecked Sendable {
    private static let lock = NSLock()
    private nonisolated(unsafe) static var scenario: ExchangeAppScenario?
    static func install(_ value: ExchangeAppScenario?) { lock.withLock { scenario = value } }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let scenario = Self.lock.withLock({ Self.scenario }), let url = request.url else {
            client?.urlProtocol(self, didFailWithError: URLError(.unsupportedURL))
            return
        }
        let method = request.httpMethod ?? "GET"
        let path = url.path
        scenario.record(path)
        let server = "atelier.kodera.test"
        let room = "!general:\(server)"
        var status = 200
        var body = "{}"
        switch (method, path) {
        case ("GET", "/api/v1/me"):
            body = #"{"id":"22222222-2222-4222-8222-222222222222","email":"m@kodera.test","display_name":"M","organisations":[{"organisation":{"id":"\#(scenario.organisationId)","slug":"atelier","name":"Atelier","realm":"atelier"},"role":"org_member","state":"active"}]}"#
        case ("GET", "/api/v1/organisations/\(scenario.organisationId)/workspace"):
            body = #"{"organisation_id":"\#(scenario.organisationId)","state":"initialised","setup":{"state":"ready","reason":null},"can_initialise":false,"id":"99999999-9999-4999-8999-999999999999","categories":[{"id":"88888888-8888-4888-8888-888888888888","name":"General","template_key":null,"channels":[{"id":"33333333-3333-4333-8333-333333333333","kind":"text","name":"general","template_key":"general","topic":"","lifecycle":"active","room_state":"ready","is_confidential":false}]}],"uncategorised_channels":[]}"#
        case ("GET", "/api/v1/organisations/\(scenario.organisationId)/tenants"):
            body = #"{"data":[{"id":"44444444-4444-4444-8444-444444444444","slug":"atelier","status":"active","created_at":"2026-06-01T00:00:00Z","matrix_session_exchange":true,"matrix_session_exchange_url":"https://\#(server)/_kodera/matrix/session"}],"next_cursor":null}"#
        case ("POST", "/_kodera/matrix/session"):
            let raw = Self.readBody(request)
            scenario.recordExchange((try? JSONSerialization.jsonObject(with: raw)) as? [String: String] ?? [:],
                                    bearer: request.value(forHTTPHeaderField: "Authorization") ?? "")
            let status = scenario.exchangeStatus
            let answer = status == 200
                ? #"{"user_id":"@\#(scenario.subject):\#(server)","device_id":"KDRABCDEFGHIJKLMNOPQRSTUVWXYZ","access_token":"mat_exchanged","refresh_token":"mar_exchanged","expires_in_ms":300000}"#
                : #"{"type":"https://kodera.io/problems/unauthenticated","title":"x","status":\#(status),"request_id":"r1"}"#
            let reply = Reply(protocol: self, url: url, status: status, body: Data(answer.utf8))
            scenario.answerExchange { reply.send() }
            return
        case ("POST", "/_matrix/client/v3/login"):
            body = #"{"user_id":"@\#(scenario.subject):\#(server)","access_token":"mat_sso","refresh_token":"mar_sso","device_id":"DEV1"}"#
        case ("GET", _) where path.hasPrefix("/_matrix/client/v3/directory/room/"):
            body = #"{"room_id":"\#(room)"}"#
        case ("POST", _) where path.hasSuffix("/join"):
            body = #"{"room_id":"\#(room)"}"#
        case ("GET", "/_matrix/client/v3/sync"):
            scenario.recordSync(request.value(forHTTPHeaderField: "Authorization") ?? "")
            body = #"{"next_batch":"s1","rooms":{"join":{"\#(room)":{"state":{"events":[]},"timeline":{"events":[]}}}}}"#
        default:
            status = 404
        }
        Reply(protocol: self, url: url, status: status, body: Data(body.utf8)).send()
    }

    override func stopLoading() {}

    private static func readBody(_ request: URLRequest) -> Data {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return Data() }
        stream.open(); defer { stream.close() }
        var out = Data(), buffer = [UInt8](repeating: 0, count: 4096)
        while stream.hasBytesAvailable {
            let n = stream.read(&buffer, maxLength: buffer.count)
            if n <= 0 { break }
            out.append(buffer, count: n)
        }
        return out
    }

    /// One answer, sendable across the hold.
    private final class Reply: @unchecked Sendable {
        let load: URLProtocol
        let url: URL
        let status: Int
        let body: Data
        init(protocol load: URLProtocol, url: URL, status: Int, body: Data) {
            self.load = load; self.url = url; self.status = status; self.body = body
        }
        func send() {
            let type = status == 200 ? "application/json" : "application/problem+json"
            load.client?.urlProtocol(load, didReceive: HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1",
                headerFields: ["Content-Type": type, "Cache-Control": "no-store"])!, cacheStoragePolicy: .notAllowed)
            load.client?.urlProtocol(load, didLoad: body)
            load.client?.urlProtocolDidFinishLoading(load)
        }
    }
}
