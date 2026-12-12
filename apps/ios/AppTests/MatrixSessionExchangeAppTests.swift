import Foundation
import SwiftUI
import XCTest
import KoderaAuth
import KoderaDomain
@testable import Kodera
@testable import KoderaClient

/// IO2's app-level rows, through the real `AppSessionModel`, its production Matrix transport and the real
/// `ChannelConversationModel` loop, with fake sign-in, Core, exchange and Matrix answers. A new class:
/// `AppSessionModelTests` keeps its closed method list (`scripts/ci/validate-app-session-results.py`).
@MainActor
final class MatrixSessionExchangeAppTests: XCTestCase {
    private let orgId = "11111111-1111-4111-8111-111111111111"
    private let subject = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    private let issuer = "https://auth.kodera.test/realms/atelier"

    private struct Harness {
        let model: AppSessionModel
        let scenario: ExchangeAppScenario
        let backend: ExchangeAppBackend
        let ssoPrompts: ExchangeAppCounter
        let vault: KeychainSessionVault
        let grants: InMemoryTokenStore
    }

    /// The exchange on, with no real waits. A new wiring each time: kept deadlines never leak between tests.
    private static func on(fallback: Bool = false) -> MatrixSessionExchangeWiring {
        MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: fallback, sleep: { _ in }, unit: { 0 })
    }

    private func signedIn(_ wiring: MatrixSessionExchangeWiring, _ options: ExchangeAppScenario.Options = .init(),
                          beforeSignIn: (ExchangeAppScenario) -> Void = { _ in }) async throws -> Harness {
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
        let scenario = ExchangeAppScenario(organisationId: orgId, subject: subject, options: options)
        ExchangeAppProtocol.install(scenario)
        let prompts = ExchangeAppCounter()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        let model = AppSessionModel(
            configuration: configuration, service: service, store: store, defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokens in
                try CoreRequester(coreApiOrigin: origin, loopback: policy, tokens: tokens,
                                  protocolClass: ExchangeAppProtocol.self, timeout: 5)
            },
            sessionVault: vault,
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
        beforeSignIn(scenario)
        model.setForeground(true)
        model.handleScenePhase(.active)
        await model.start()
        model.signIn(issuer: issuer)
        try await until("the workspace loads") { if case .loaded = model.workspace { true } else { false } }
        return Harness(model: model, scenario: scenario, backend: backend, ssoPrompts: prompts, vault: vault, grants: store)
    }

    private func until(_ what: String, timeout: TimeInterval = 5, _ condition: () -> Bool) async throws {
        let deadline = Date().addingTimeInterval(timeout)
        while !condition() {
            guard Date() < deadline else {
                XCTFail("timed out: \(what)")
                throw CancellationError()
            }
            try await Task.sleep(nanoseconds: 10_000_000)
        }
    }

    private func settled(_ harness: Harness) async throws {
        try await until("the workspace start settles") {
            switch harness.model.workspaceMessages { case .synced, .failed: true; default: false }
        }
    }

    private func openFirstChannel(_ harness: Harness) throws -> ChannelConversationModel {
        guard case let .loaded(snapshot) = harness.model.workspace else { throw CancellationError() }
        let channel = try XCTUnwrap(snapshot.categories.first?.channels.first)
        harness.model.openChannel(channel, organisationId: orgId)
        return try XCTUnwrap(harness.model.activeConversation)
    }

    /// The production loop, as the view's `onAppear` starts it, until its first load returned.
    private func loadThroughTheLoop(_ conversation: ChannelConversationModel) async throws {
        conversation.startSyncLoop()
        try await until("the first load returns") { conversation.hasLoaded || conversation.loadFailed }
    }

    private func binding(_ server: String) throws -> SessionVaultBinding {
        SessionVaultBinding(issuer: issuer, account: try VaultAccount(serverName: server, userId: "@\(subject):\(server)"),
                            organisationId: orgId, deviceId: "fixture-device")
    }

    private func localized(_ key: String, _ language: String) -> String? {
        Bundle.main.path(forResource: language, ofType: "lproj").flatMap(Bundle.init(path:))?
            .localizedString(forKey: key, value: nil, table: nil)
    }

    // MARK: First launch

    func testFirstLaunchReachesASyncedWorkspaceBeforeAnyChannelOpens() async throws {
        let harness = try await signedIn(Self.on())
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        // No channel was opened: the exchange and the first sync came from the workspace load alone.
        XCTAssertNil(harness.model.activeConversation)
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        XCTAssertEqual(harness.scenario.paths.filter { $0 == "/_matrix/client/v3/login" }.count, 0)
        XCTAssertFalse(harness.scenario.paths.contains { $0.hasPrefix("/_matrix/client/v3/directory/room/") })
        XCTAssertEqual(harness.scenario.exchangeBodies, [["installation_id": harness.scenario.exchangeBodies.first?["installation_id"] ?? "", "role": "app"]])
        XCTAssertEqual(harness.scenario.exchangeBearers, ["Bearer id-1"])
        XCTAssertEqual(harness.scenario.syncBearers, ["Bearer mat_exchanged"])
        XCTAssertNotNil(try harness.vault.open(binding("atelier.kodera.test")).session)

        // Opening a channel then uses the stored session: no second exchange, no sheet.
        let conversation = try openFirstChannel(harness)
        try await loadThroughTheLoop(conversation)
        XCTAssertTrue(conversation.hasLoaded)
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 1)
        XCTAssertEqual(harness.ssoPrompts.value, 0)
    }

    func testAnOrganisationSlugThatDiffersFromTheTenantSlugExchangesForTheTenant() async throws {
        let harness = try await signedIn(Self.on(), .init(organisationSlug: "organisation", tenantSlug: "atelier"))
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        XCTAssertEqual(harness.scenario.exchangeHosts, ["atelier.kodera.test"])
        XCTAssertFalse(harness.scenario.hosts.contains("organisation.kodera.test"))
        // The vault slot, the expected user and the transport are the tenant's.
        XCTAssertNotNil(try harness.vault.open(binding("atelier.kodera.test")).session)
        XCTAssertNil(try harness.vault.open(binding("organisation.kodera.test")).session)

        let conversation = try openFirstChannel(harness)
        try await loadThroughTheLoop(conversation)
        XCTAssertTrue(conversation.hasLoaded)
        // The exchanged session for `@sub:atelier.kodera.test` was accepted (another user would have been refused).
        XCTAssertEqual(harness.scenario.syncBearers.last, "Bearer mat_exchanged")
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 1)
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        XCTAssertTrue(harness.scenario.matrixHosts.allSatisfy { $0 == "atelier.kodera.test" })
    }

    func testAnAllDeletedFirstTenantPageIsFollowedToTheActiveTenant() async throws {
        let harness = try await signedIn(Self.on(), .init(deletedFirstPage: true))
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        XCTAssertEqual(harness.scenario.tenantQueries.first, "")
        XCTAssertTrue(harness.scenario.tenantQueries.contains("cursor=page2"))
        XCTAssertEqual(harness.scenario.exchangeHosts, ["atelier.kodera.test"])
    }

    func testWithTheSwitchOffNoExchangeRequestIsMadeEvenWhereCoreAdvertisesAURL() async throws {
        let harness = try await signedIn(.production)
        XCTAssertEqual(harness.model.workspaceMessages, .idle)
        let conversation = try openFirstChannel(harness)
        _ = await conversation.bootstrap()
        XCTAssertFalse(harness.scenario.paths.contains { $0.hasPrefix("/_kodera/") })
        XCTAssertFalse(harness.scenario.paths.contains { $0.hasSuffix("/tenants") })
        XCTAssertTrue(harness.scenario.exchangeBodies.isEmpty)
        // Today's interactive path is unchanged, and so is its copy.
        XCTAssertEqual(harness.ssoPrompts.value, 1)
        XCTAssertEqual(conversation.loadNotice, .generic)
        let forced = await harness.backend.forcedIDTokens
        XCTAssertEqual(forced, 0)
    }

    // MARK: SI-03

    func testTheSceneGoingInactiveDuringTheExchangeKeepsTheChannelLoopRunning() async throws {
        let harness = try await signedIn(Self.on()) { $0.holdExchange() }
        try await until("the exchange is in flight") { harness.scenario.exchangeBodies.count == 1 }
        let conversation = try openFirstChannel(harness)
        conversation.pollIntervalNanoseconds = 20_000_000
        // The view's own loop (`onAppear`), waiting on the workspace's exchange.
        conversation.startSyncLoop()
        XCTAssertTrue(conversation.isSyncLoopRunning)
        // A system alert or Control Center over the app, mid-exchange.
        harness.model.handleScenePhase(.inactive)
        XCTAssertTrue(conversation.isSyncLoopRunning)
        harness.scenario.releaseExchange()
        try await until("the channel loads") { conversation.hasLoaded }
        XCTAssertTrue(conversation.isSyncLoopRunning)
        let syncsAtLoad = harness.scenario.syncBearers.count
        // The loop goes on polling while the scene is still inactive.
        try await until("a later poll") { harness.scenario.syncBearers.count > syncsAtLoad }
        XCTAssertTrue(conversation.isSyncLoopRunning)
        XCTAssertFalse(conversation.connectionLost)
        XCTAssertTrue(harness.model.activeConversation === conversation)
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 1)
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        XCTAssertEqual(harness.model.workspaceMessages, .synced)
        // Closing leaves no task behind.
        harness.model.closeChannel()
        await conversation.waitUntilIdle()
        XCTAssertFalse(conversation.isSyncLoopRunning)
    }

    // MARK: Refusals and the fallback gate

    func testAnExchangeRefusalNeverEndsTheCoreSessionOrOpensTheSheet() async throws {
        // Requests per attempt: 401 is retried once with a fresh ID token; 403 and 404 are not.
        for (status, perAttempt) in [(401, 2), (403, 1), (404, 1)] {
            let harness = try await signedIn(Self.on(), .init(exchangeStatuses: [status]))
            try await settled(harness)
            let conversation = try openFirstChannel(harness)
            try await loadThroughTheLoop(conversation)
            XCTAssertTrue(conversation.loadFailed, "\(status)")
            // No sheet: 401/403 never fall back, and this platform's fallback is not available for 404.
            XCTAssertEqual(harness.ssoPrompts.value, 0)
            guard case .signedIn = harness.model.phase else { return XCTFail("\(status) ended the Core session") }
            XCTAssertNotNil(try harness.grants.load(), "\(status)")
            // One attempt at workspace load, one at the channel's.
            XCTAssertEqual(harness.scenario.exchangeBodies.count, 2 * perAttempt, "\(status)")
            harness.model.closeChannel()
        }
    }

    func testWithoutThePlatformFallbackNothingEverOpensTheSheet() async throws {
        for options in [ExchangeAppScenario.Options(exchangeURL: .absent), .init(exchangeURL: .rejected),
                        .init(tenantsStatus: 503)] {
            let harness = try await signedIn(Self.on(fallback: false), options)
            try await settled(harness)
            let conversation = try openFirstChannel(harness)
            try await loadThroughTheLoop(conversation)
            XCTAssertTrue(conversation.loadFailed)
            XCTAssertEqual(conversation.loadNotice, .init(textKey: "messages.not_available", actionKey: "conversation.load_retry"))
            // Even Try again cannot open a sheet the platform does not support.
            conversation.reload()
            try await until("Try again returns") { !conversation.isSyncLoopRunning && conversation.loadFailed }
            XCTAssertEqual(harness.ssoPrompts.value, 0, "\(options)")
            XCTAssertTrue(harness.scenario.exchangeBodies.isEmpty)
            XCTAssertFalse(harness.scenario.paths.contains("/_matrix/client/v3/login"))
            harness.model.closeChannel()
        }
    }

    func testWhereTheFallbackWorksOnlyTheMembersTapOpensTheSheet() async throws {
        let harness = try await signedIn(Self.on(fallback: true), .init(exchangeURL: .absent))
        try await settled(harness)
        // The workspace start never opens a sheet.
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        let conversation = try openFirstChannel(harness)
        try await loadThroughTheLoop(conversation)
        // Opening the channel is not the tap: "Open messages" is offered, nothing opened.
        XCTAssertEqual(conversation.loadNotice, .init(textKey: nil, actionKey: "messages.open"))
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        // Coming back to the app is not the tap either.
        harness.model.handleScenePhase(.background)
        harness.model.handleScenePhase(.active)
        try await until("the return's load") { !conversation.isSyncLoopRunning && conversation.loadFailed }
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        XCTAssertEqual(conversation.loadNotice.actionKey, "messages.open")
        // "Open messages": the sheet, once.
        conversation.reload()
        try await until("the channel loads") { conversation.hasLoaded }
        XCTAssertEqual(harness.ssoPrompts.value, 1)
        XCTAssertTrue(harness.scenario.exchangeBodies.isEmpty)
    }

    // MARK: Access ended

    func testAccessEndedRemovesOnlyThisHomeserverAndItsSessionIsNeverReused() async throws {
        let harness = try await signedIn(Self.on(), .init(exchangeStatuses: [200, 403]))
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        // Another homeserver of the same realm, stored on this device.
        let annexe = try binding("annexe.kodera.test")
        let other = try PersistedMatrixSession(homeserverOrigin: "https://annexe.kodera.test", serverName: "annexe.kodera.test",
            userId: annexe.account.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVWX2", accessToken: "mat_annexe",
            refreshToken: "mar_annexe").encodeVaultData()
        XCTAssertTrue(try harness.vault.sealIfActive(other, binding: annexe) { true })
        XCTAssertEqual(try harness.vault.open(binding("atelier.kodera.test")).session?.accessToken, "mat_exchanged")

        // The homeserver refuses the session and its refresh; the re-exchange answers 403.
        harness.scenario.revokeExchangedSession()
        let conversation = try openFirstChannel(harness)
        try await loadThroughTheLoop(conversation)
        XCTAssertTrue(conversation.loadFailed)
        XCTAssertEqual(conversation.loadNotice, .init(textKey: "messages.access_ended", actionKey: "conversation.load_retry"))
        XCTAssertNil(try harness.vault.open(binding("atelier.kodera.test")).session)
        XCTAssertEqual(try harness.vault.open(annexe).session?.accessToken, "mat_annexe")
        XCTAssertNotNil(try harness.grants.load())
        guard case .signedIn = harness.model.phase else { return XCTFail("the Core session ended") }

        // Try again and a reopened channel never send the refused session again.
        let staleUses = harness.scenario.bearers.filter { $0 == "Bearer mat_exchanged" }.count
        conversation.reload()
        try await until("Try again returns") { !conversation.isSyncLoopRunning && conversation.loadFailed }
        harness.model.closeChannel()
        let reopened = try openFirstChannel(harness)
        try await loadThroughTheLoop(reopened)
        XCTAssertTrue(reopened.loadFailed)
        XCTAssertEqual(harness.scenario.bearers.filter { $0 == "Bearer mat_exchanged" }.count, staleUses)
        XCTAssertEqual(try harness.vault.open(annexe).session?.accessToken, "mat_annexe")
        XCTAssertEqual(harness.ssoPrompts.value, 0)
    }

    // MARK: What the member reads

    func testTheExchangeNoticesAreShownInFrenchAndEnglish() async throws {
        let expected: [(ExchangeAppScenario.Options, Bool, String?, String, [String: (String?, String)])] = [
            (.init(exchangeStatuses: [403]), false, "messages.access_ended", "conversation.load_retry",
             ["en": ("You no longer have access to this workspace.", "Try again"),
              "fr": ("Vous n’avez plus accès à cet espace de travail.", "Réessayer")]),
            (.init(exchangeStatuses: [404]), false, "messages.not_available", "conversation.load_retry",
             ["en": ("Messages are not available yet.", "Try again"),
              "fr": ("Les messages ne sont pas encore disponibles.", "Réessayer")]),
            (.init(exchangeStatuses: [429]), false, "messages.try_again_later", "conversation.load_retry",
             ["en": ("Try again in a moment.", "Try again"), "fr": ("Réessayez dans un instant.", "Réessayer")]),
            (.init(exchangeStatuses: [401]), false, "messages.try_again_later", "conversation.load_retry",
             ["en": ("Try again in a moment.", "Try again"), "fr": ("Réessayez dans un instant.", "Réessayer")]),
            (.init(exchangeStatuses: [404]), true, nil, "messages.open",
             ["en": (nil, "Open messages"), "fr": (nil, "Ouvrir les messages")]),
        ]
        for (options, fallback, textKey, actionKey, rendered) in expected {
            let harness = try await signedIn(Self.on(fallback: fallback), options)
            try await settled(harness)
            let conversation = try openFirstChannel(harness)
            try await loadThroughTheLoop(conversation)
            XCTAssertEqual(conversation.timelinePlaceholder, .failed)
            XCTAssertEqual(conversation.loadNotice, .init(textKey: textKey, actionKey: actionKey), "\(options)")
            for (language, strings) in rendered {
                XCTAssertEqual(textKey.flatMap { localized($0, language) }, strings.0, "\(options) \(language)")
                XCTAssertEqual(localized(actionKey, language), strings.1, "\(options) \(language)")
            }
            XCTAssertEqual(harness.ssoPrompts.value, 0)
            harness.model.closeChannel()
        }
        XCTAssertEqual(AppSessionModel.messagesNoticeKey(for: .accessEnded), "messages.access_ended")
        XCTAssertNil(AppSessionModel.messagesNoticeKey(for: .forbidden))
        XCTAssertNil(AppSessionModel.messagesNoticeKey(for: .unauthorized))
        XCTAssertNil(AppSessionModel.messagesNoticeKey(for: .interactionRequired))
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
    enum ExchangeURL: Sendable { case valid, absent, rejected }
    struct Options: Sendable, CustomStringConvertible {
        var organisationSlug = "atelier"
        var tenantSlug = "atelier"
        var exchangeURL = ExchangeURL.valid
        var tenantsStatus = 200
        /// A first tenants page of deleted tenants only, with `next_cursor`.
        var deletedFirstPage = false
        /// One per exchange request; the last repeats.
        var exchangeStatuses = [200]
        var description: String { "\(exchangeURL) tenants \(tenantsStatus) exchange \(exchangeStatuses)" }
    }

    let organisationId: String
    let subject: String
    let options: Options
    private let lock = NSLock()
    private var _paths: [String] = []
    private var _hosts: [String] = []
    private var _matrixHosts: [String] = []
    private var _bearers: [String] = []
    private var _tenantQueries: [String] = []
    private var _exchangeBodies: [[String: String]] = []
    private var _exchangeBearers: [String] = []
    private var _exchangeHosts: [String] = []
    private var _syncBearers: [String] = []
    private var _revoked = false
    private var held = false
    private var pending: [@Sendable () -> Void] = []

    init(organisationId: String, subject: String, options: Options) {
        self.organisationId = organisationId
        self.subject = subject
        self.options = options
    }

    var server: String { "\(options.tenantSlug).kodera.test" }
    var paths: [String] { lock.withLock { _paths } }
    var hosts: [String] { lock.withLock { _hosts } }
    var matrixHosts: [String] { lock.withLock { _matrixHosts } }
    /// The Authorization header of every Matrix request.
    var bearers: [String] { lock.withLock { _bearers } }
    var tenantQueries: [String] { lock.withLock { _tenantQueries } }
    var exchangeBodies: [[String: String]] { lock.withLock { _exchangeBodies } }
    var exchangeBearers: [String] { lock.withLock { _exchangeBearers } }
    var exchangeHosts: [String] { lock.withLock { _exchangeHosts } }
    var syncBearers: [String] { lock.withLock { _syncBearers } }
    var revoked: Bool { lock.withLock { _revoked } }
    func revokeExchangedSession() { lock.withLock { _revoked = true } }
    func record(_ path: String, host: String) { lock.withLock { _paths.append(path); _hosts.append(host) } }
    func recordMatrix(host: String, bearer: String?) {
        lock.withLock { _matrixHosts.append(host); if let bearer { _bearers.append(bearer) } }
    }
    func recordTenants(query: String) { lock.withLock { _tenantQueries.append(query) } }
    /// Records the exchange and returns its status.
    func recordExchange(_ body: [String: String], bearer: String, host: String) -> Int {
        lock.withLock {
            _exchangeBodies.append(body); _exchangeBearers.append(bearer); _exchangeHosts.append(host)
            let statuses = options.exchangeStatuses
            return statuses[min(_exchangeBodies.count - 1, statuses.count - 1)]
        }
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
        let host = url.host ?? ""
        let bearer = request.value(forHTTPHeaderField: "Authorization")
        scenario.record(path, host: host)
        if path.hasPrefix("/_matrix/") { scenario.recordMatrix(host: host, bearer: bearer) }
        let server = scenario.server
        let room = "!general:\(server)"
        let options = scenario.options
        let refused = #"{"errcode":"M_UNKNOWN_TOKEN","error":"x"}"#
        var status = 200
        var body = "{}"
        switch (method, path) {
        case ("GET", "/api/v1/me"):
            body = #"{"id":"22222222-2222-4222-8222-222222222222","email":"m@kodera.test","display_name":"M","organisations":[{"organisation":{"id":"\#(scenario.organisationId)","slug":"\#(options.organisationSlug)","name":"Atelier","realm":"atelier"},"role":"org_member","state":"active"}]}"#
        case ("GET", "/api/v1/organisations/\(scenario.organisationId)/workspace"):
            body = #"{"organisation_id":"\#(scenario.organisationId)","state":"initialised","setup":{"state":"ready","reason":null},"can_initialise":false,"id":"99999999-9999-4999-8999-999999999999","categories":[{"id":"88888888-8888-4888-8888-888888888888","name":"General","template_key":null,"channels":[{"id":"33333333-3333-4333-8333-333333333333","kind":"text","name":"general","template_key":"general","topic":"","lifecycle":"active","room_state":"ready","is_confidential":false}]}],"uncategorised_channels":[]}"#
        case ("GET", "/api/v1/organisations/\(scenario.organisationId)/tenants"):
            let query = url.query ?? ""
            scenario.recordTenants(query: query)
            status = options.tenantsStatus
            let advertised: String
            switch options.exchangeURL {
            case .valid: advertised = #""https://\#(server)/_kodera/matrix/session""#
            case .absent: advertised = "null"
            case .rejected: advertised = #""https://\#(server):8448/_kodera/matrix/session""#
            }
            let active = #"{"id":"44444444-4444-4444-8444-444444444444","slug":"\#(options.tenantSlug)","status":"active","created_at":"2026-06-01T00:00:00Z","matrix_session_exchange":true,"matrix_session_exchange_url":\#(advertised)}"#
            if status != 200 {
                body = #"{"type":"https://kodera.io/problems/unavailable","title":"x","status":\#(status),"request_id":"r1"}"#
            } else if options.deletedFirstPage && query.isEmpty {
                let deleted = (0..<50).map { #"{"id":"55555555-5555-4555-8555-5555555555\#(String(format: "%02d", $0))","slug":"gone\#($0)","status":"deleted","created_at":"2026-12-01T00:00:00Z","matrix_session_exchange":false,"matrix_session_exchange_url":null}"# }
                body = #"{"data":[\#(deleted.joined(separator: ","))],"has_more":true,"next_cursor":"page2"}"#
            } else {
                body = #"{"data":[\#(active)],"has_more":false,"next_cursor":null}"#
            }
        case ("POST", "/_kodera/matrix/session"):
            let raw = Self.readBody(request)
            let status = scenario.recordExchange((try? JSONSerialization.jsonObject(with: raw)) as? [String: String] ?? [:],
                                                 bearer: bearer ?? "", host: host)
            let answer = status == 200
                ? #"{"user_id":"@\#(scenario.subject):\#(server)","device_id":"KDRABCDEFGHIJKLMNOPQRSTUVWXYZ","access_token":"mat_exchanged","refresh_token":"mar_exchanged","expires_in_ms":300000}"#
                : #"{"type":"https://kodera.io/problems/x","title":"x","status":\#(status),"request_id":"r1"}"#
            let headers = status == 429 || status == 503 ? ["Retry-After": "1"] : [:]
            let reply = Reply(protocol: self, url: url, status: status, body: Data(answer.utf8), headers: headers)
            scenario.answerExchange { reply.send() }
            return
        case ("POST", "/_matrix/client/v3/login"):
            body = #"{"user_id":"@\#(scenario.subject):\#(server)","access_token":"mat_sso","refresh_token":"mar_sso","device_id":"DEV1"}"#
        case ("POST", "/_matrix/client/v3/refresh"):
            if scenario.revoked { status = 401; body = refused } else { body = #"{"access_token":"mat_refreshed"}"# }
        case ("GET", _) where path.hasPrefix("/_matrix/client/v3/directory/room/"):
            if scenario.revoked && bearer == "Bearer mat_exchanged" { status = 401; body = refused; break }
            body = #"{"room_id":"\#(room)"}"#
        case ("POST", _) where path.hasSuffix("/join"):
            if scenario.revoked && bearer == "Bearer mat_exchanged" { status = 401; body = refused; break }
            body = #"{"room_id":"\#(room)"}"#
        case ("GET", "/_matrix/client/v3/sync"):
            scenario.recordSync(bearer ?? "")
            if scenario.revoked && bearer == "Bearer mat_exchanged" { status = 401; body = refused; break }
            body = #"{"next_batch":"s\#(scenario.syncBearers.count)","rooms":{"join":{"\#(room)":{"state":{"events":[]},"timeline":{"events":[]}}}}}"#
        case ("POST", "/_matrix/client/v3/logout"):
            body = "{}"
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
        let headers: [String: String]
        init(protocol load: URLProtocol, url: URL, status: Int, body: Data, headers: [String: String] = [:]) {
            self.load = load; self.url = url; self.status = status; self.body = body; self.headers = headers
        }
        func send() {
            let type = status == 200 ? "application/json" : "application/problem+json"
            let fields = ["Content-Type": type, "Cache-Control": "no-store"].merging(headers) { $1 }
            load.client?.urlProtocol(load, didReceive: HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1",
                headerFields: fields)!, cacheStoragePolicy: .notAllowed)
            load.client?.urlProtocol(load, didLoad: body)
            load.client?.urlProtocolDidFinishLoading(load)
        }
    }
}
