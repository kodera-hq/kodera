import Foundation
import XCTest
import KoderaDomain
@testable import Kodera
@testable import KoderaAuth
@testable import KoderaClient

@MainActor
enum MatrixExchangeAppFixture {
    static let orgId = "11111111-1111-4111-8111-111111111111"
    static let subject = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    static let issuer = "https://auth.kodera.test/realms/atelier"

    struct Harness {
        let model: AppSessionModel
        let scenario: ExchangeAppScenario
        let backend: ExchangeAppBackend
        let service: KoderaSignInService
        let ssoPrompts: ExchangeAppCounter
        let vault: KeychainSessionVault
        let grants: InMemoryTokenStore
        let defaultsName: String
    }

    static func open(_ test: XCTestCase, _ wiring: MatrixSessionExchangeWiring, _ options: ExchangeAppScenario.Options = .init(),
                          vault injected: KeychainSessionVault? = nil,
                          endedStore: (any MatrixAccessEndedStore)? = nil,
                          defaultsName reused: String? = nil,
                          launchOnly: Bool = false,
                          marksFirstLaunch: Bool = true,
                          organisationId selected: String? = nil,
                          oidcStore: WipeRefusingTokenStore? = nil,
                          refusesRefresh: Bool = false,
                          backend injectedBackend: ExchangeAppBackend? = nil,
                          pusher: MatrixPusherRegistration? = nil,
                          channels: OrganisationChannelsLoader = OrganisationChannelsLoader(),
                          beforeSignIn: (ExchangeAppScenario) -> Void = { _ in }) async throws -> Harness {
        let defaultsName = reused ?? "matrix-exchange-app-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: defaultsName))
        // A relaunch after `FirstLaunch.requireWipe` keeps the marker as that launch left it.
        if marksFirstLaunch { defaults.set(true, forKey: FirstLaunch.markerKey) }
        let configuration = AppConfiguration.read({ key in
            switch key {
            case "KoderaCoreOrigin": "https://api.kodera.test"
            case "KoderaIssuerOrigins": "https://auth.kodera.test"
            case "KoderaClientID": "synthetic-client"
            default: ""
            }
        }, loopback: .refuse, admitsDevelopmentIssuer: false)
        let store: any TokenStore = oidcStore ?? InMemoryTokenStore()
        let grants = oidcStore?.inner ?? (store as? InMemoryTokenStore) ?? InMemoryTokenStore()
        let backend = injectedBackend ?? ExchangeAppBackend(subject: subject, refusesRefresh: refusesRefresh)
        let service = KoderaSignInService(configuration: try XCTUnwrap(configuration.signIn), store: store, backend: backend)
        let scenario = ExchangeAppScenario(organisationId: orgId, subject: subject, options: options)
        ExchangeAppProtocol.install(scenario)
        let prompts = ExchangeAppCounter()
        let vault = injected ?? KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        let model = AppSessionModel(
            configuration: configuration, service: service, store: store, defaults: defaults,
            channels: channels,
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
            matrixSessionExchange: wiring,
            matrixAccessEndedStore: endedStore, matrixPusher: pusher
        )
        test.addTeardownBlock {
            await model.stopForTeardown()
            ExchangeAppProtocol.install(nil)
            UserDefaults().removePersistentDomain(forName: defaultsName)
        }
        beforeSignIn(scenario)
        model.setForeground(true)
        model.handleScenePhase(.active)
        await model.start()
        // A relaunch that only restores: no sign-in, nothing waited for.
        if !launchOnly {
            model.signIn(issuer: issuer, organisationId: selected)
            try await wait("the workspace loads") { if case .loaded = model.workspace { true } else { false } }
        }
        return Harness(model: model, scenario: scenario, backend: backend, service: service, ssoPrompts: prompts, vault: vault, grants: grants,
                       defaultsName: defaultsName)
    }

    static func wait(_ description: String, condition: @MainActor () async -> Bool) async throws {
        let until = Date().addingTimeInterval(5)
        while await !condition() {
            guard Date() < until else {
                XCTFail("Timed out waiting for \(description)")
                throw CancellationError()
            }
            try await Task.sleep(for: .milliseconds(10))
        }
    }
}

@MainActor
final class MatrixSignOutReexchangeAppTests: XCTestCase {
    private let secondOrg = "12121212-1212-4212-8212-121212121212"

    private func wiring(clock: IO3Clock) -> MatrixSessionExchangeWiring {
        MatrixSessionExchangeWiring(isEnabled: MatrixSessionExchangeSwitch.isCompiledOn,
            interactiveFallbackAvailable: false, wallClock: { clock.now })
    }

    private func pusher() throws -> MatrixPusherRegistration {
        try MatrixPusherRegistration(pushKey: "test-push-key", gateway: XCTUnwrap(URL(string: "https://push.example.test/notify")),
                                      appId: "io.kodera.test", appName: "Kodera", deviceName: "Test phone", language: "en")
    }

    private func binding(_ slug: String, organisationId: String = MatrixExchangeAppFixture.orgId) throws -> SessionVaultBinding {
        let server = "\(slug).kodera.test"
        return try SessionVaultBinding(issuer: MatrixExchangeAppFixture.issuer,
            account: VaultAccount(serverName: server, userId: "@\(MatrixExchangeAppFixture.subject):\(server)"),
            organisationId: organisationId, deviceId: "ios-test-device")
    }

    func testColdLaunchFinishesRealmOnlySignOutInterruptedAsTheSignedOutScreenAppears() async throws {
        let wiring = wiring(clock: IO3Clock())
        let active = try await MatrixExchangeAppFixture.open(self, wiring, .init(exchangeURL: .absent))
        try await MatrixExchangeAppFixture.wait("the workspace has no messaging sign-in") {
            active.model.workspaceMessages == .failed(.unauthorized)
        }
        let originalDefaults = try XCTUnwrap(UserDefaults(suiteName: active.defaultsName))
        let coldName = "realm-retirement-\(UUID().uuidString)"
        let coldDefaults = try XCTUnwrap(UserDefaults(suiteName: coldName))
        let coldStore = WipeRefusingTokenStore()
        active.model.signOut()
        XCTAssertEqual(active.model.phase, .signedOut)
        // Snapshot immediately, before the queued sign-out can call the realm service.
        try coldStore.save(XCTUnwrap(active.grants.load()))
        coldDefaults.setPersistentDomain(try XCTUnwrap(originalDefaults.persistentDomain(forName: active.defaultsName)),
                                         forName: coldName)
        await active.model.signOutTask?.value
        XCTAssertFalse(active.model.signOutFinishing)

        let relaunched = try await MatrixExchangeAppFixture.open(self, wiring, defaultsName: coldName,
            launchOnly: true, marksFirstLaunch: false, oidcStore: coldStore)
        let revocations = await relaunched.backend.revocations
        XCTAssertEqual(relaunched.model.phase, .signedOut)
        XCTAssertNil(try coldStore.load())
        XCTAssertEqual(revocations, 1)
        XCTAssertFalse(relaunched.model.signOutFinishing)
    }

    func testFailedWipeDuringReplacementSignInLeavesRealmRetirementForColdLaunch() async throws {
        let issuerA = MatrixExchangeAppFixture.issuer
        let issuerB = "https://auth.kodera.test/realms/annexe"
        let refreshPause = IO3BackendPause(), authorizationPause = IO3BackendPause()
        let backend = ExchangeAppBackend(subject: MatrixExchangeAppFixture.subject, beforeAuthorize: { issuer in
            if issuer.issuer == issuerB { await authorizationPause.wait() }
        }, beforeForcedRefresh: { await refreshPause.wait() })
        let store = WipeRefusingTokenStore()
        let wiring = wiring(clock: IO3Clock())
        let active = try await MatrixExchangeAppFixture.open(self, wiring, .init(exchangeURL: .absent),
                                                             oidcStore: store, backend: backend)
        addTeardownBlock {
            await refreshPause.release()
            await authorizationPause.release()
        }
        try await MatrixExchangeAppFixture.wait("no messaging sign-in") {
            active.model.workspaceMessages == .failed(.unauthorized)
        }
        let originalGrant = try XCTUnwrap(store.load())
        let refresh = Task { try? await active.service.accessToken(forceRefresh: true) }
        try await MatrixExchangeAppFixture.wait("the refresh is in flight") { await refreshPause.isWaiting }
        store.refusesWipe = true
        active.model.signOut()
        let signOut = try XCTUnwrap(active.model.signOutTask)
        try await MatrixExchangeAppFixture.wait("the app's sign-out is queued") { await active.service.queuedForRefresh == 1 }
        // A second waiter at the same generation observes the service's typed result directly.
        let serviceSignOut = Task { () -> Result<Void, SessionNotWiped> in
            do throws(SessionNotWiped) {
                try await active.service.signOut()
                return .success(())
            } catch { return .failure(error) }
        }
        try await MatrixExchangeAppFixture.wait("both sign-outs are queued") { await active.service.queuedForRefresh == 2 }
        active.model.signIn(issuer: issuerB)
        try await MatrixExchangeAppFixture.wait("issuer B reaches authorization after the failed wipe") {
            await authorizationPause.isWaiting
        }
        await refreshPause.release()
        let obsoleteRefresh = await refresh.value
        XCTAssertNil(obsoleteRefresh)
        await signOut.value
        switch await serviceSignOut.value {
        case .success: XCTFail("the superseded generation's wipe failed")
        case let .failure(error): XCTAssertEqual(error, SessionNotWiped())
        }
        XCTAssertTrue(active.model.signOutFinishing)
        XCTAssertEqual(try store.load(), originalGrant)
        let defaults = try XCTUnwrap(UserDefaults(suiteName: active.defaultsName))
        let persisted = try XCTUnwrap(defaults.persistentDomain(forName: active.defaultsName))
        XCTAssertEqual(persisted["io.kodera.app.session.explicit_retirement"] as? String, issuerA)

        let coldName = "realm-retirement-\(UUID().uuidString)"
        let coldDefaults = try XCTUnwrap(UserDefaults(suiteName: coldName))
        coldDefaults.setPersistentDomain(persisted, forName: coldName)
        let coldStore = WipeRefusingTokenStore()
        try coldStore.save(XCTUnwrap(store.load()))
        await authorizationPause.release()
        await active.model.signInTask?.value
        let relaunched = try await MatrixExchangeAppFixture.open(self, wiring, defaultsName: coldName,
            launchOnly: true, marksFirstLaunch: false, oidcStore: coldStore)
        let revocations = await relaunched.backend.revocations
        XCTAssertEqual(relaunched.model.phase, .signedOut)
        XCTAssertNil(try coldStore.load())
        XCTAssertEqual(revocations, 1)
        XCTAssertFalse(relaunched.model.signOutFinishing)
    }

    func testOfflineSignOutFinishesLocallyAndRetryEndsTheDeviceAndPusher() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, wiring(clock: IO3Clock()), pusher: pusher()) {
            $0.retirementOffline = true
        }
        try await MatrixExchangeAppFixture.wait("initial ready") { harness.model.workspaceMessages == .synced }
        XCTAssertEqual(harness.scenario.pushes, ["Bearer mat_exchanged"])
        harness.model.signOut()
        try await MatrixExchangeAppFixture.wait("local sign-out") { harness.model.phase == .signedOut }
        await harness.model.signOutTask?.value
        XCTAssertTrue(harness.model.signOutFinishing)
        XCTAssertEqual(harness.scenario.pushes, ["Bearer mat_exchanged"])
        XCTAssertNil(try harness.vault.existingSession(binding("atelier")))

        harness.scenario.retirementOffline = false
        harness.model.retrySignOut()
        try await MatrixExchangeAppFixture.wait("the pending device sign-out") { !harness.model.signOutFinishing }
        XCTAssertEqual(harness.scenario.logoutBearers, ["Bearer mat_exchanged"])
        XCTAssertTrue(harness.scenario.pushes.isEmpty)
    }

    func testOfflineTokenlessRetirementKeepsItsRealmOwnerForReconnect() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, wiring(clock: IO3Clock())) {
            $0.retirementOffline = true
            $0.signOutStatus = 204
            $0.holdExchange()
        }
        try await MatrixExchangeAppFixture.wait("an exchange reached HTTP") {
            harness.scenario.exchangeBodies.count == 1
        }
        harness.model.signOut()
        try await MatrixExchangeAppFixture.wait("local sign-out") { harness.model.phase == .signedOut }
        await harness.model.signOutTask?.value
        harness.scenario.releaseExchange()
        XCTAssertTrue(harness.model.signOutFinishing)
        XCTAssertTrue(try XCTUnwrap(harness.vault.pendingSignOuts().first).needsRealmGrant)
        let before = await harness.backend.revocations
        XCTAssertEqual(before, 0)
        XCTAssertTrue(harness.model.canSignIn)

        harness.scenario.retirementOffline = false
        harness.model.retrySignOut()
        try await MatrixExchangeAppFixture.wait("tokenless retirement") { !harness.model.signOutFinishing }
        XCTAssertEqual(harness.scenario.signOutBearers.count, 1)
        XCTAssertTrue(harness.scenario.logoutBearers.isEmpty)
        XCTAssertTrue(try harness.vault.pendingSignOuts().isEmpty)
    }

    func testTwentyHourMaintenanceKeepsInstallationAndSetsPusherBeforeReady() async throws {
        let clock = IO3Clock()
        let harness = try await MatrixExchangeAppFixture.open(self, wiring(clock: clock), pusher: pusher()) {
            $0.issueDistinctTokens = true
        }
        try await MatrixExchangeAppFixture.wait("initial ready") { harness.model.workspaceMessages == .synced }
        let slot = try binding("atelier")
        let initial = try XCTUnwrap(harness.vault.existingSession(slot))
        let installation = try harness.vault.open(slot).installationId
        XCTAssertEqual(harness.model.nextBackgroundRefresh(), clock.now.addingTimeInterval(20 * 3600))
        clock.advance(20 * 3600 - 1)
        let before = await harness.model.refreshStoredWorkspaces(fence: SessionFence())
        XCTAssertTrue(before)
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 1)

        clock.advance(1)
        let start = harness.scenario.paths.count
        let renewed = await harness.model.refreshStoredWorkspaces(fence: SessionFence())
        XCTAssertTrue(renewed)
        XCTAssertEqual(try harness.vault.open(slot).installationId, installation)
        let current = try XCTUnwrap(harness.vault.existingSession(slot))
        XCTAssertEqual(current.deviceId, initial.deviceId)
        XCTAssertGreaterThan(current.issuedAtMs, initial.issuedAtMs)
        XCTAssertEqual(harness.scenario.exchangeBodies.map { $0["installation_id"] }, [installation, installation])
        XCTAssertEqual(Array(harness.scenario.paths.dropFirst(start).suffix(3)),
                       ["/_kodera/matrix/session", "/_matrix/client/v3/pushers/set", "/_matrix/client/v3/sync"])

        harness.model.handleScenePhase(.background)
        harness.model.handleScenePhase(.active)
        try await MatrixExchangeAppFixture.wait("foreground restarts the ready session") {
            harness.scenario.paths.filter { $0 == "/_matrix/client/v3/pushers/set" }.count == 3
        }
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 2)
        XCTAssertEqual(harness.ssoPrompts.value, 0)
    }

    func testLateDeviceDeletionRechecksCoreAndSetsPusherAgainBeforeSync() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, wiring(clock: IO3Clock()), pusher: pusher()) {
            $0.issueDistinctTokens = true
        }
        try await MatrixExchangeAppFixture.wait("initial ready") { harness.model.workspaceMessages == .synced }
        harness.scenario.revokeExchangedSession()
        let start = harness.scenario.paths.count
        harness.model.handleScenePhase(.background)
        harness.model.handleScenePhase(.active)
        try await MatrixExchangeAppFixture.wait("silent replacement used by sync") {
            harness.scenario.syncBearers.contains("Bearer mat_exchanged-2")
        }
        let requests = Array(harness.scenario.paths.dropFirst(start))
        let firstPusher = try XCTUnwrap(requests.firstIndex(of: "/_matrix/client/v3/pushers/set"))
        let exchange = try XCTUnwrap(requests.firstIndex(of: "/_kodera/matrix/session"))
        XCTAssertTrue(requests[firstPusher..<exchange].contains { $0.hasSuffix("/tenants") })
        XCTAssertEqual(Array(requests.suffix(3)),
                       ["/_kodera/matrix/session", "/_matrix/client/v3/pushers/set", "/_matrix/client/v3/sync"])
        XCTAssertFalse(requests.contains("/_matrix/client/v3/refresh"))
        XCTAssertEqual(harness.ssoPrompts.value, 0)
    }

    func testForegroundRollbackDoesNotReuseExchangedCredentialAndNoPushKeySkipsRegistration() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, wiring(clock: IO3Clock()))
        try await MatrixExchangeAppFixture.wait("ready without a pusher") { harness.model.workspaceMessages == .synced }
        XCTAssertFalse(harness.scenario.paths.contains("/_matrix/client/v3/pushers/set"))
        let bearers = harness.scenario.bearers
        harness.model.handleScenePhase(.background)
        harness.scenario.advertises = false
        harness.model.handleScenePhase(.active)
        try await MatrixExchangeAppFixture.wait("current Core advertisement withheld") {
            harness.model.workspaceMessages == .failed(.serviceUnavailable)
        }
        guard case let .loaded(snapshot) = harness.model.workspace else { return XCTFail("workspace shell stays") }
        let channel = try XCTUnwrap(snapshot.categories.first?.channels.first)
        harness.model.openChannel(channel, organisationId: snapshot.organisationId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)
        conversation.startSyncLoop()
        try await MatrixExchangeAppFixture.wait("new channel rejects stored sign-in") { conversation.loadFailed }
        harness.model.closeChannel()
        await conversation.waitUntilIdle()
        XCTAssertEqual(harness.scenario.bearers, bearers)
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 1)
    }

    private func openBothWorkspaces(vault: KeychainSessionVault? = nil) async throws -> MatrixExchangeAppFixture.Harness {
        let first = MatrixExchangeAppFixture.orgId
        let harness = try await MatrixExchangeAppFixture.open(self, wiring(clock: IO3Clock()),
            .init(secondOrganisationId: secondOrg, secondTenantSlug: "annexe"), vault: vault, organisationId: first)
        try await MatrixExchangeAppFixture.wait("first workspace ready") { harness.model.workspaceMessages == .synced }
        harness.model.selectOrganisation(id: secondOrg)
        try await MatrixExchangeAppFixture.wait("sibling workspace ready") {
            harness.scenario.syncBearers.contains("Bearer mat_annexe")
        }
        harness.model.selectOrganisation(id: first)
        try await MatrixExchangeAppFixture.wait("first workspace ready again") {
            harness.model.presentationWorkspace?.organisationId == first && harness.model.workspaceMessages == .synced
        }
        return harness
    }

    func testUnreadableRetirementJournalDoesNotSignOutEitherWorkspaceOrTheRealm() async throws {
        let journalBytes = WipeRefusingTokenStore()
        let journal = SignOutIntentStore(key: InMemoryTokenStore(), sealed: journalBytes)
        let realm = InMemoryTokenStore(), realmKey = InMemoryTokenStore()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
            item: { $0.hasPrefix("key-") ? realmKey : realm }, wipeItems: {}, retirement: journal)
        let harness = try await openBothWorkspaces(vault: vault)
        let phase = harness.model.phase
        journalBytes.refusesRead = true
        harness.model.signOutWorkspace()
        XCTAssertEqual(harness.model.workspaceSignOutNotice, "session.workspace_sign_out_retry")
        XCTAssertNil(harness.model.signOutTask)
        XCTAssertEqual(harness.model.phase, phase)
        journalBytes.refusesRead = false
        XCTAssertNotNil(try harness.grants.load())
        XCTAssertNotNil(try vault.existingSession(binding("atelier")))
        XCTAssertNotNil(try vault.existingSession(binding("annexe", organisationId: secondOrg)))
        let revocations = await harness.backend.revocations
        XCTAssertEqual(revocations, 0)
    }

    func testOfflineWorkspaceRetirementUsesPersistedSiblingAuthorityAndReplaysOnReconnect() async throws {
        let harness = try await openBothWorkspaces()
        guard case let .loaded(snapshot) = harness.model.workspace else { return XCTFail("workspace shell stays") }
        let channel = try XCTUnwrap(snapshot.categories.first?.channels.first)
        harness.model.openChannel(channel, organisationId: snapshot.organisationId)
        let closedConversation = try XCTUnwrap(harness.model.activeConversation)
        harness.scenario.signOutStatus = 204
        harness.scenario.tenantsOffline = true
        harness.scenario.retirementOffline = true
        harness.model.signOutWorkspace()
        try await MatrixExchangeAppFixture.wait("offline workspace retirement closes its channel") {
            harness.model.activeConversation == nil && harness.model.signOutFinishing
        }
        XCTAssertTrue(closedConversation.fence.isInvalidated)
        await closedConversation.waitUntilIdle()
        let selected = try binding("atelier"), sibling = try binding("annexe", organisationId: secondOrg)
        XCTAssertTrue(try harness.vault.workspaceIsRetired(issuer: selected.issuer,
            subject: MatrixExchangeAppFixture.subject, organisationId: selected.organisationId))
        XCTAssertNil(try harness.vault.existingSession(selected))
        XCTAssertEqual(try harness.vault.pendingSignOuts().map(\.organisationId), [selected.organisationId])
        XCTAssertEqual(try harness.vault.existingSession(sibling)?.accessToken, "mat_annexe")
        harness.model.openChannel(channel, organisationId: snapshot.organisationId)
        XCTAssertNil(harness.model.activeConversation)
        XCTAssertTrue(harness.scenario.signOutBearers.isEmpty)
        if case .signedIn = harness.model.phase {} else { XCTFail("the realm still serves the sibling workspace") }

        harness.scenario.tenantsOffline = false
        harness.scenario.retirementOffline = false
        try await MatrixExchangeAppFixture.wait("the pending sign-out finishes on reconnect") {
            if !harness.model.signOutFinishing { return true }
            harness.model.retrySignOut()
            return false
        }
        try await MatrixExchangeAppFixture.wait("the sibling workspace is selected") {
            harness.model.presentationWorkspace?.organisationId == secondOrg
        }
        XCTAssertEqual(harness.scenario.signOutBearers.count, 1)
        XCTAssertEqual(try harness.vault.existingSession(sibling)?.accessToken, "mat_annexe")
    }

    func testWorkspaceRetirementPreservesTheSiblingAndAnUnopenedSlotIsSkipped() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, wiring(clock: IO3Clock()),
            .init(secondOrganisationId: secondOrg, secondTenantSlug: "annexe"), organisationId: MatrixExchangeAppFixture.orgId) {
            $0.signOutStatus = 204
        }
        try await MatrixExchangeAppFixture.wait("first workspace ready") { harness.model.workspaceMessages == .synced }
        let other = try binding("annexe", organisationId: secondOrg)
        try harness.vault.rememberWorkspace(other, fence: SessionFence())
        let before = harness.scenario.exchangeBodies.count
        let maintained = await harness.model.refreshStoredWorkspaces(fence: SessionFence())
        XCTAssertTrue(maintained)
        XCTAssertEqual(harness.scenario.exchangeBodies.count, before)
        XCTAssertNil(try harness.vault.existingSession(other))

        harness.model.selectOrganisation(id: secondOrg)
        try await MatrixExchangeAppFixture.wait("sibling workspace ready") {
            harness.scenario.syncBearers.contains("Bearer mat_annexe")
        }
        harness.model.selectOrganisation(id: MatrixExchangeAppFixture.orgId)
        try await MatrixExchangeAppFixture.wait("first workspace ready again") {
            harness.model.presentationWorkspace?.organisationId == MatrixExchangeAppFixture.orgId
                && harness.model.workspaceMessages == .synced
        }
        harness.model.signOutWorkspace()
        try await MatrixExchangeAppFixture.wait("the first workspace was retired") {
            !harness.model.signOutFinishing && !harness.scenario.signOutBearers.isEmpty
        }
        XCTAssertNil(try harness.vault.existingSession(binding("atelier")))
        XCTAssertEqual(try harness.vault.existingSession(other)?.accessToken, "mat_annexe")
        if case .signedIn = harness.model.phase {} else { XCTFail("the realm still serves the sibling workspace") }
    }

    func testWorkspaceSignOutSwitchesToSiblingWithoutMessaging() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, wiring(clock: IO3Clock()),
            .init(secondOrganisationId: secondOrg), organisationId: MatrixExchangeAppFixture.orgId) {
            $0.signOutStatus = 204
        }
        try await MatrixExchangeAppFixture.wait("workspace ready") { harness.model.workspaceMessages == .synced }
        let selected = try binding("atelier")
        XCTAssertNotNil(try harness.vault.existingSession(selected))
        guard case let .loaded(snapshot) = harness.model.workspace else { return XCTFail("workspace shell stays") }
        let channel = try XCTUnwrap(snapshot.categories.first?.channels.first)
        harness.model.openChannel(channel, organisationId: snapshot.organisationId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)

        harness.model.signOutWorkspace()
        try await MatrixExchangeAppFixture.wait("the sibling is selected and retirement finishes") {
            harness.model.presentationWorkspace?.organisationId == secondOrg && !harness.model.signOutFinishing
        }
        XCTAssertNil(harness.model.workspaceSignOutNotice)
        XCTAssertNil(harness.model.activeConversation)
        XCTAssertTrue(conversation.fence.isInvalidated)
        await conversation.waitUntilIdle()
        XCTAssertTrue(try harness.vault.workspaceIsRetired(issuer: selected.issuer,
            subject: MatrixExchangeAppFixture.subject, organisationId: selected.organisationId))
        XCTAssertNil(try harness.vault.existingSession(selected))
        XCTAssertEqual(harness.scenario.signOutBearers.count, 1)
        if case .signedIn = harness.model.phase {} else { XCTFail("the realm still serves the sibling workspace") }
    }

    func testSameAccountRetiresTheOldInstallationBeforeTheReplacementExchanges() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, wiring(clock: IO3Clock()), pusher: pusher()) {
            $0.issueDistinctTokens = true
            $0.signOutStatus = 204
        }
        try await MatrixExchangeAppFixture.wait("first device ready") { harness.model.workspaceMessages == .synced }
        let first = try XCTUnwrap(harness.scenario.exchangeBodies.first?["installation_id"])
        let old = try XCTUnwrap(harness.vault.existingSession(binding("atelier")))
        harness.model.signOut()
        try await MatrixExchangeAppFixture.wait("realm detached") { harness.model.phase == .signedOut }
        await harness.model.signOutTask?.value
        XCTAssertFalse(harness.model.signOutFinishing)
        XCTAssertTrue(harness.scenario.pushes.isEmpty)

        harness.model.signIn(issuer: MatrixExchangeAppFixture.issuer)
        try await MatrixExchangeAppFixture.wait("replacement device ready") { harness.model.workspaceMessages == .synced }
        let next = try XCTUnwrap(harness.scenario.exchangeBodies.last?["installation_id"])
        XCTAssertNotEqual(first, next)
        XCTAssertEqual(harness.scenario.paths.filter { $0.hasPrefix("/_kodera/") }, [
            "/_kodera/matrix/session", "/_kodera/matrix/session/sign-out", "/_kodera/matrix/session",
        ])
        XCTAssertEqual(harness.scenario.pushes, ["Bearer mat_exchanged-2"])
        let requester = try CoreRequester(coreApiOrigin: "https://api.kodera.test", loopback: .refuse,
            tokens: IO3CoreTokens(), protocolClass: ExchangeAppProtocol.self, timeout: 2)
        let client = MatrixRoomClient(coreRequester: requester, loopback: .refuse, protocolClass: ExchangeAppProtocol.self)
        do {
            _ = try await client.refreshSession(homeserverOrigin: old.homeserverOrigin, refreshToken: XCTUnwrap(old.refreshToken))
            XCTFail("the old device's refresh must be refused")
        } catch {
            XCTAssertTrue(error as? MatrixClientFailure == .unauthorized || error as? MatrixClientFailure == .deviceDeleted)
        }
        XCTAssertEqual(try harness.vault.existingSession(binding("atelier"))?.accessToken, "mat_exchanged-2")
    }

    func testSharedWorkspaceExplainsWhenAllWorkspacesMustBeSignedOut() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, wiring(clock: IO3Clock()),
            .init(secondOrganisationId: secondOrg, secondTenantSlug: "atelier"), organisationId: MatrixExchangeAppFixture.orgId)
        try await MatrixExchangeAppFixture.wait("workspace ready") { harness.model.workspaceMessages == .synced }
        harness.model.signOutWorkspace()
        try await MatrixExchangeAppFixture.wait("shared sign-in explanation") {
            harness.model.workspaceSignOutNotice == "session.workspace_sign_out_shared"
        }
        XCTAssertNotNil(try harness.vault.existingSession(binding("atelier")))
        XCTAssertTrue(harness.scenario.signOutBearers.isEmpty)
        XCTAssertTrue(harness.scenario.logoutBearers.isEmpty)
    }

    func testExpiredMaintenanceCannotReplaceTheStoredSession() async throws {
        let clock = IO3Clock()
        let harness = try await MatrixExchangeAppFixture.open(self, wiring(clock: clock)) { $0.issueDistinctTokens = true }
        try await MatrixExchangeAppFixture.wait("workspace ready") { harness.model.workspaceMessages == .synced }
        clock.advance(20 * 3600)
        harness.scenario.holdExchange()
        let receipt = IO3Receipt()
        let run = MatrixBackgroundRefresh(completion: receipt.add)
        let worker = Task { await harness.model.refreshStoredWorkspaces(fence: run.fence) }
        try await MatrixExchangeAppFixture.wait("renewal submitted") { harness.scenario.exchangeBodies.count == 2 }
        run.expire()
        harness.scenario.releaseExchange()
        let success = await worker.value
        run.complete(success)
        XCTAssertFalse(success)
        XCTAssertEqual(receipt.values, [false])
        XCTAssertEqual(try harness.vault.existingSession(binding("atelier"))?.accessToken, "mat_exchanged-1")
    }

    func testBackgroundExpirationFencesOnlyItsRunAndCompletesOnce() async throws {
        let receipt = IO3Receipt()
        let first = MatrixBackgroundRefresh(completion: receipt.add)
        let next = MatrixBackgroundRefresh(completion: receipt.add)
        first.expire()
        first.complete(true)
        next.complete(true)
        next.expire()
        XCTAssertTrue(first.fence.isInvalidated)
        XCTAssertEqual(receipt.values, [false, true])
        XCTAssertEqual(MatrixBackgroundRefresh.identifier, "io.kodera.app.matrix-reexchange")
    }
}

private actor IO3BackendPause {
    private var continuation: CheckedContinuation<Void, Never>?
    private var released = false
    var isWaiting: Bool { continuation != nil }

    func wait() async {
        guard !released else { return }
        await withCheckedContinuation { continuation = $0 }
    }

    func release() {
        released = true
        continuation?.resume()
        continuation = nil
    }
}

private final class IO3Clock: @unchecked Sendable {
    private let lock = NSLock()
    private var value = Date(timeIntervalSince1970: 1_800_000_000)
    var now: Date { lock.withLock { value } }
    func advance(_ seconds: TimeInterval) { lock.withLock { value.addTimeInterval(seconds) } }
}

private final class IO3Receipt: @unchecked Sendable {
    private let lock = NSLock()
    private var results: [Bool] = []
    var values: [Bool] { lock.withLock { results } }
    func add(_ value: Bool) { lock.withLock { results.append(value) } }
}


private struct IO3CoreTokens: AccessTokenProvider {
    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        AccessToken(value: "test-core", session: 0)
    }
    func signOut() async throws(SessionNotWiped) {}
    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {}
}
