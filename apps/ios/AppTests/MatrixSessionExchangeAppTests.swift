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

    private typealias Harness = MatrixExchangeAppFixture.Harness

    /// The exchange on, with no real waits. A new wiring each time: kept deadlines never leak between tests.
    private static var off: MatrixSessionExchangeWiring {
        MatrixSessionExchangeWiring(isEnabled: false, interactiveFallbackAvailable: false)
    }

    private static func on(fallback: Bool = false) -> MatrixSessionExchangeWiring {
        MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: fallback, sleep: { _ in }, unit: { 0 })
    }

    private func signedIn(_ wiring: MatrixSessionExchangeWiring, _ options: ExchangeAppScenario.Options = .init(),
                          vault injected: KeychainSessionVault? = nil,
                          endedStore: (any MatrixAccessEndedStore)? = nil,
                          defaultsName reused: String? = nil,
                          launchOnly: Bool = false,
                          marksFirstLaunch: Bool = true,
                          organisationId selected: String? = nil,
                          oidcStore: WipeRefusingTokenStore? = nil,
                          refusesRefresh: Bool = false,
                          beforeSignIn: (ExchangeAppScenario) -> Void = { _ in }) async throws -> Harness {
        try await MatrixExchangeAppFixture.open(self, wiring, options, vault: injected, endedStore: endedStore,
            defaultsName: reused, launchOnly: launchOnly, marksFirstLaunch: marksFirstLaunch,
            organisationId: selected, oidcStore: oidcStore, refusesRefresh: refusesRefresh, beforeSignIn: beforeSignIn)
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
        harness.model.closeChannel()
    }

    func testAnAllDeletedFirstTenantPageIsFollowedToTheActiveTenant() async throws {
        let harness = try await signedIn(Self.on(), .init(deletedFirstPage: true))
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        XCTAssertEqual(harness.scenario.tenantQueries.first, "")
        XCTAssertTrue(harness.scenario.tenantQueries.contains("cursor=page2"))
        XCTAssertEqual(harness.scenario.exchangeHosts, ["atelier.kodera.test"])
    }

    func testWithTheSwitchOffNoExchangeRequestIsMadeEvenWhereCoreAdvertisesAURL() async throws {
        let harness = try await signedIn(Self.off)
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
        // Requests in all, one attempt at workspace load and one at the channel's: 401 is retried once with a
        // fresh ID token; 404 is not. A 403 is terminal for that homeserver: the channel sends nothing more.
        for (status, total) in [(401, 4), (403, 1), (404, 2)] {
            let harness = try await signedIn(Self.on(), .init(exchangeStatuses: [status]))
            try await settled(harness)
            let conversation = try openFirstChannel(harness)
            try await loadThroughTheLoop(conversation)
            XCTAssertTrue(conversation.loadFailed, "\(status)")
            // No sheet: 401/403 never fall back, and this platform's fallback is not available for 404.
            XCTAssertEqual(harness.ssoPrompts.value, 0)
            guard case .signedIn = harness.model.phase else { return XCTFail("\(status) ended the Core session") }
            XCTAssertNotNil(try harness.grants.load(), "\(status)")
            XCTAssertEqual(harness.scenario.exchangeBodies.count, total, "\(status)")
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

    // MARK: The tenant, never the organisation's slug

    func testACoreOutageNeverStandsTheOrganisationSlugInForTheTenant() async throws {
        for fallback in [false, true] {
            let harness = try await signedIn(Self.on(fallback: fallback),
                                             .init(organisationSlug: "organisation", tenantSlug: "atelier", tenantsStatus: 503))
            try await settled(harness)
            XCTAssertEqual(harness.model.workspaceMessages, .failed(.serviceUnavailable))
            // An older session for the organisation's slug is still on the device.
            let old = try binding("organisation.kodera.test")
            let record = try PersistedMatrixSession(homeserverOrigin: "https://organisation.kodera.test",
                serverName: "organisation.kodera.test", userId: old.account.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVWX3",
                accessToken: "mat_old", refreshToken: "mar_old").encodeVaultData()
            XCTAssertTrue(try harness.vault.sealIfActive(record, binding: old) { true })

            let conversation = try openFirstChannel(harness)
            try await loadThroughTheLoop(conversation)
            XCTAssertTrue(conversation.loadFailed)
            XCTAssertEqual(conversation.loadNotice, .init(textKey: "messages.not_available", actionKey: "conversation.load_retry"))
            // Even the member's tap: Core cannot say which homeserver, so nothing is restored, sent or opened.
            conversation.reload()
            try await until("Try again returns") { !conversation.isSyncLoopRunning && conversation.loadFailed }
            XCTAssertFalse(harness.scenario.matrixHosts.contains("organisation.kodera.test"), "fallback \(fallback)")
            XCTAssertFalse(harness.scenario.hosts.contains("organisation.kodera.test"), "fallback \(fallback)")
            XCTAssertFalse(harness.scenario.bearers.contains("Bearer mat_old"))
            XCTAssertTrue(harness.scenario.exchangeBodies.isEmpty)
            XCTAssertEqual(harness.ssoPrompts.value, 0, "fallback \(fallback)")
            harness.model.closeChannel()
        }
    }

    func testOnceCoreRecoversTryAgainResolvesTheTenantAndExchanges() async throws {
        let harness = try await signedIn(Self.on(), .init(organisationSlug: "organisation", tenantSlug: "atelier",
                                                          tenantsStatus: 503))
        try await settled(harness)
        let conversation = try openFirstChannel(harness)
        try await loadThroughTheLoop(conversation)
        XCTAssertTrue(conversation.loadFailed)
        XCTAssertTrue(harness.scenario.exchangeBodies.isEmpty)

        // Core recovers and advertises `atelier`: Try again reads it again, never a cached guess.
        harness.scenario.setTenantsStatus(200)
        conversation.reload()
        try await until("the channel loads") { conversation.hasLoaded }
        XCTAssertEqual(harness.scenario.exchangeHosts, ["atelier.kodera.test"])
        XCTAssertTrue(harness.scenario.matrixHosts.allSatisfy { $0 == "atelier.kodera.test" })
        XCTAssertNotNil(try harness.vault.open(binding("atelier.kodera.test")).session)
        XCTAssertNil(try harness.vault.open(binding("organisation.kodera.test")).session)
        XCTAssertEqual(harness.ssoPrompts.value, 0)
    }

    // MARK: The member's tap is one operation's

    func testATappedRetryWhoseCoreReadFailsLeavesNoPermissionForTheNextLoad() async throws {
        let harness = try await signedIn(Self.on(fallback: true), .init(exchangeURL: .absent))
        try await settled(harness)
        let conversation = try openFirstChannel(harness)
        try await loadThroughTheLoop(conversation)
        XCTAssertEqual(conversation.loadNotice.actionKey, "messages.open")
        // The tap's load fails at its first Core read, before any exchange.
        harness.scenario.failNextWorkspaceRead()
        conversation.reload()
        try await until("the tapped load returns") { !conversation.isSyncLoopRunning && conversation.loadFailed }
        XCTAssertEqual(conversation.lastFailure, .serviceUnavailable)
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        // Background, then back: the automatic load opens no sheet.
        harness.model.handleScenePhase(.background)
        harness.model.handleScenePhase(.active)
        try await until("the return's load") { !conversation.isSyncLoopRunning && conversation.lastFailure == .interactionRequired }
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        XCTAssertEqual(conversation.loadNotice.actionKey, "messages.open")
    }

    // MARK: Access ended, terminal

    func testAFailedKeychainRemovalHoldsTheEndedAccountUntilItsRemovalSucceeds() async throws {
        let items = FlakyVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let harness = try await signedIn(Self.on(), .init(exchangeStatuses: [200, 403]), vault: vault)
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        let annexe = try binding("annexe.kodera.test")
        let other = try PersistedMatrixSession(homeserverOrigin: "https://annexe.kodera.test", serverName: "annexe.kodera.test",
            userId: annexe.account.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVWX2", accessToken: "mat_annexe",
            refreshToken: "mar_annexe").encodeVaultData()
        XCTAssertTrue(try harness.vault.sealIfActive(other, binding: annexe) { true })
        let conversation = try openFirstChannel(harness)
        do { let observed = await conversation.bootstrap(); XCTAssertTrue(observed) }

        // The homeserver refuses the session and its refresh, the re-exchange answers 403, and the Keychain
        // refuses the removal.
        items.failSaves = true
        harness.scenario.revokeExchangedSession()
        do { let observed = await conversation.refreshSync(); XCTAssertFalse(observed) }
        XCTAssertEqual(conversation.lastFailure, .accessEnded)
        XCTAssertEqual(try harness.vault.open(binding("atelier.kodera.test")).session?.accessToken, "mat_exchanged")
        let matrixRequests = harness.scenario.matrixHosts.count
        let exchanges = harness.scenario.exchangeBodies.count

        // Two polls and a reopened channel: the removal is retried first, fails, and nothing is restored or sent.
        for _ in 0..<2 { do { let observed = await conversation.refreshSync(); XCTAssertFalse(observed) } }
        harness.model.closeChannel()
        let reopened = try openFirstChannel(harness)
        do { let observed = await reopened.bootstrap(); XCTAssertFalse(observed) }
        XCTAssertEqual(reopened.lastFailure, .accessEnded)
        XCTAssertEqual(harness.scenario.matrixHosts.count, matrixRequests)
        XCTAssertEqual(harness.scenario.exchangeBodies.count, exchanges)

        // The Keychain recovers: the next automatic attempt completes the removal, and still sends nothing.
        items.failSaves = false
        do { let observed = await reopened.bootstrap(); XCTAssertFalse(observed) }
        XCTAssertNil(try harness.vault.open(binding("atelier.kodera.test")).session)
        XCTAssertEqual(try harness.vault.open(annexe).session?.accessToken, "mat_annexe")
        XCTAssertNotNil(try harness.grants.load())
        XCTAssertEqual(harness.scenario.matrixHosts.count, matrixRequests)
        XCTAssertEqual(harness.scenario.exchangeBodies.count, exchanges)
        guard case .signedIn = harness.model.phase else { return XCTFail("the Core session ended") }
        XCTAssertEqual(harness.ssoPrompts.value, 0)
    }

    func testPollingStopsOnceTheHomeserverEndedAccess() async throws {
        let harness = try await signedIn(Self.on(), .init(exchangeStatuses: [200, 403]))
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        let conversation = try openFirstChannel(harness)
        conversation.pollIntervalNanoseconds = 10_000_000
        conversation.maxPollIntervalNanoseconds = 10_000_000
        try await loadThroughTheLoop(conversation)
        XCTAssertTrue(conversation.hasLoaded)

        harness.scenario.revokeExchangedSession()
        try await until("access ends") { conversation.accessEnded }
        try await until("the loop stops by itself") { !conversation.isSyncLoopRunning }
        XCTAssertEqual(conversation.channelStatusKey, "messages.access_ended")
        let requests = harness.scenario.paths.count
        let exchanges = harness.scenario.exchangeBodies.count
        let matrixRequests = harness.scenario.matrixHosts.count
        // Many poll intervals later: nothing more was sent anywhere.
        try await Task.sleep(nanoseconds: 200_000_000)
        XCTAssertEqual(harness.scenario.paths.count, requests)
        // A return to the app reloads the workspace from Core, and sends nothing to Matrix or the exchange.
        harness.model.handleScenePhase(.background)
        harness.model.handleScenePhase(.active)
        try await Task.sleep(nanoseconds: 200_000_000)
        XCTAssertFalse(conversation.isSyncLoopRunning)
        XCTAssertTrue(harness.scenario.paths.dropFirst(requests).allSatisfy { $0.hasPrefix("/api/v1/") },
                      "\(harness.scenario.paths.dropFirst(requests))")
        XCTAssertEqual(harness.scenario.matrixHosts.count, matrixRequests)
        XCTAssertEqual(harness.scenario.exchangeBodies.count, exchanges)
        XCTAssertNotNil(try harness.grants.load())
        guard case .signedIn = harness.model.phase else { return XCTFail("the Core session ended") }
        // The member's own Try again is the only way back: one fresh exchange, never the refused session.
        let staleUses = harness.scenario.bearers.filter { $0 == "Bearer mat_exchanged" }.count
        conversation.reload()
        try await until("Try again returns") { harness.scenario.exchangeBodies.count == exchanges + 1 && !conversation.isSyncLoopRunning }
        XCTAssertEqual(harness.scenario.bearers.filter { $0 == "Bearer mat_exchanged" }.count, staleUses)
        XCTAssertEqual(harness.ssoPrompts.value, 0)
    }

    func testAnAccessEndedDuringBackfillIsReportedNotWiped() async throws {
        let channel = WorkspaceChannel(id: "33333333-3333-4333-8333-333333333333", kind: .text, name: "general",
                                       templateKey: nil, topic: "", lifecycle: .active, roomState: .ready, isConfidential: false)
        let scope = try XCTUnwrap(ChannelConversationScope(organisationId: orgId, channel: channel))
        let transport = BackfillAccessEndedTransport()
        let conversation = ChannelConversationModel(scope: scope, transport: transport, announce: { _ in },
                                                    exchangeNoticeKey: { AppSessionModel.messagesNoticeKey(for: $0) })
        do { let observed = await conversation.bootstrap(); XCTAssertTrue(observed) }
        // A limited sync succeeds; fetching its missing messages needs a re-exchange, which answers 403.
        do { let observed = await conversation.refreshSync(); XCTAssertFalse(observed) }
        XCTAssertEqual(conversation.lastFailure, .accessEnded)
        XCTAssertTrue(conversation.connectionLost)
        XCTAssertTrue(conversation.accessEnded)
        XCTAssertEqual(conversation.channelStatusKey, "messages.access_ended")
        XCTAssertEqual(conversation.connectionAnnouncementKey, "messages.access_ended")
        conversation.clear()
    }

    // MARK: The workspace start

    func testAFailedWorkspaceStartIsTriedAgainOnTheNextWorkspaceLoad() async throws {
        let harness = try await signedIn(Self.on(), .init(tenantsStatus: 503))
        try await settled(harness)
        XCTAssertEqual(harness.model.workspaceMessages, .failed(.serviceUnavailable))
        // Core recovers; the member reloads the workspace without opening a channel.
        harness.scenario.setTenantsStatus(200)
        harness.model.retryChannels()
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        XCTAssertNil(harness.model.activeConversation)
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 1)
        // A start that succeeded is not repeated by the next load.
        let tenantReads = harness.scenario.tenantQueries.count
        harness.model.retryChannels()
        try await until("the workspace loads again") { if case .loaded = harness.model.workspace { true } else { false } }
        try await Task.sleep(nanoseconds: 100_000_000)
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 1)
        XCTAssertEqual(harness.scenario.tenantQueries.count, tenantReads)
        XCTAssertEqual(harness.model.workspaceMessages, .synced)
    }

    // MARK: A loaded channel's notice

    func testALoadedChannelShowsTheExchangeNoticeAndOpenMessagesInFrenchAndEnglish() async throws {
        let cases: [(Int, Bool, String, String?, [String: (String, String?)])] = [
            (403, false, "messages.access_ended", nil,
             ["en": ("You no longer have access to this workspace.", nil),
              "fr": ("Vous n’avez plus accès à cet espace de travail.", nil)]),
            (404, false, "messages.not_available", nil,
             ["en": ("Messages are not available yet.", nil), "fr": ("Les messages ne sont pas encore disponibles.", nil)]),
            (429, false, "messages.try_again_later", nil,
             ["en": ("Try again in a moment.", nil), "fr": ("Réessayez dans un instant.", nil)]),
            (404, true, "conversation.status_connection_lost", "messages.open",
             ["en": ("Connection lost. Retrying…", "Open messages"),
              "fr": ("Connexion perdue. Nouvel essai en cours…", "Ouvrir les messages")]),
        ]
        for (status, fallback, statusKey, actionKey, rendered) in cases {
            let harness = try await signedIn(Self.on(fallback: fallback), .init(exchangeStatuses: [200, status]))
            try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
            let conversation = try openFirstChannel(harness)
            do { let observed = await conversation.bootstrap(); XCTAssertTrue(observed) }
            // Coming back to the app on a loaded channel; the refresh is refused and the re-exchange answers.
            harness.scenario.revokeExchangedSession()
            do { let observed = await conversation.refreshSync(allowsSignInPrompt: true); XCTAssertFalse(observed) }
            XCTAssertTrue(conversation.hasLoaded)
            XCTAssertEqual(conversation.channelStatusKey, statusKey, "\(status) \(fallback)")
            XCTAssertEqual(conversation.channelStatusActionKey, actionKey, "\(status) \(fallback)")
            // VoiceOver hears exactly what is shown: the action where it is the way on, else the notice.
            XCTAssertEqual(conversation.connectionAnnouncementKey, actionKey ?? statusKey, "\(status) \(fallback)")
            for (language, strings) in rendered {
                XCTAssertEqual(localized(statusKey, language), strings.0, "\(status) \(language)")
                XCTAssertEqual(actionKey.flatMap { localized($0, language) }, strings.1, "\(status) \(language)")
            }
            XCTAssertEqual(harness.ssoPrompts.value, 0)
            if actionKey != nil {
                // A poll in between cannot open the sheet, and does not take the action away.
                do { let observed = await conversation.refreshSync(); XCTAssertFalse(observed) }
                XCTAssertEqual(conversation.channelStatusActionKey, actionKey)
                // "Open messages" on the loaded channel: the member's tap, the sheet once, and the notice goes.
                conversation.reload()
                try await until("the channel updates") { !conversation.connectionLost && !conversation.isSyncing }
                XCTAssertEqual(harness.ssoPrompts.value, 1)
                XCTAssertNil(conversation.channelStatusActionKey)
            }
            harness.model.closeChannel()
        }
    }

    // MARK: Round 3b

    func testAPendingRemovalSurvivesARelaunchAndIsRetriedBeforeTheStaleSessionIsSent() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("ended-\(UUID().uuidString)")
        addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
        let items = FlakyVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let atelier = try binding("atelier.kodera.test")
        do {
            let first = try await signedIn(Self.on(), .init(exchangeStatuses: [200, 403]), vault: vault,
                                           endedStore: FileMatrixAccessEndedStore(directory: directory))
            try await until("the workspace syncs") { first.model.workspaceMessages == .synced }
            let conversation = try openFirstChannel(first)
            do { let observed = await conversation.bootstrap(); XCTAssertTrue(observed) }
            // A 403 whose Keychain removal fails; then iOS ends the process.
            items.failSaves = true
            first.scenario.revokeExchangedSession()
            do { let observed = await conversation.refreshSync(); XCTAssertFalse(observed) }
            XCTAssertEqual(conversation.lastFailure, .accessEnded)
            first.model.closeChannel()
            await first.model.stopObservingSessionEnds()
        }
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_exchanged", "the Keychain row survived")
        // Only account keys are kept, never a token.
        let persisted = try String(contentsOf: directory.appendingPathComponent(FileMatrixAccessEndedStore.fileName),
                                   encoding: .utf8)
        XCTAssertTrue(persisted.contains("atelier.kodera.test"))
        XCTAssertFalse(persisted.contains("mat_") || persisted.contains("mar_") || persisted.contains("id-"))
        let excluded = try directory.appendingPathComponent(FileMatrixAccessEndedStore.fileName)
            .resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup
        XCTAssertEqual(excluded, true)

        // Relaunch: a fresh model and a fresh account record on the same file, and the surviving row. The
        // Keychain works again: the first workspace start retries the removal and sends nothing stale.
        items.failSaves = false
        let relaunched = try await signedIn(Self.on(), .init(exchangeStatuses: [200]), vault: vault,
                                            endedStore: FileMatrixAccessEndedStore(directory: directory))
        try await settled(relaunched)
        XCTAssertEqual(relaunched.model.workspaceMessages, .failed(.accessEnded))
        XCTAssertNil(try vault.open(atelier).session, "the removal was retried and succeeded")
        XCTAssertFalse(relaunched.scenario.bearers.contains("Bearer mat_exchanged"))
        XCTAssertTrue(relaunched.scenario.matrixHosts.isEmpty)
        XCTAssertTrue(relaunched.scenario.exchangeBodies.isEmpty)
        // The removal succeeded: nothing is pending any more, so nothing is kept on disk.
        XCTAssertTrue(try FileMatrixAccessEndedStore(directory: directory).load().isEmpty)
        XCTAssertEqual(relaunched.ssoPrompts.value, 0)
    }

    func testACallerCancelledWhileWaitingForTheVaultLockStoresNothingAndLogsTheSessionOut() async throws {
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe, willSeal: { items.sealStarted() })
        // No workspace start exchange: Core cannot say which tenant until the channel opens.
        let harness = try await signedIn(Self.on(), .init(tenantsStatus: 503), vault: vault)
        try await settled(harness)
        harness.scenario.setTenantsStatus(200)
        let conversation = try openFirstChannel(harness)
        harness.scenario.holdExchange()
        let loading = Task { await conversation.bootstrap() }
        try await until("the exchange is submitted") { harness.scenario.exchangeBodies.count == 1 }
        let writes = items.saves

        // Another vault operation holds the lock while the `200` arrives and its store waits for the lock.
        let atelier = try binding("atelier.kodera.test")
        items.holdNextLoad()
        DispatchQueue.global().async { _ = try? vault.open(atelier) }
        try await until("the lock is held") { items.isHolding }
        harness.scenario.releaseExchange()
        try await until("the store waits for the vault lock") { items.seals == 1 }
        XCTAssertTrue(items.isHolding)
        // The channel goes away while the store still waits; then the lock is released.
        loading.cancel()
        items.releaseHeldLoad()
        do { let observed = await loading.value; XCTAssertFalse(observed) }

        XCTAssertEqual(items.saves, writes, "nothing was written")
        XCTAssertNil(try vault.open(atelier).session)
        try await until("the issued session is logged out") {
            harness.scenario.paths.filter { $0 == "/_matrix/client/v3/logout" }.count == 1
        }
        XCTAssertEqual(harness.ssoPrompts.value, 0)
    }

    // MARK: Round 3c

    func testACallerCancelledDuringTheSealsOwnKeychainReadStoresNothingAndLogsTheSessionOut() async throws {
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe, willSeal: { items.sealStarted() })
        let harness = try await signedIn(Self.on(), .init(tenantsStatus: 503), vault: vault)
        try await settled(harness)
        harness.scenario.setTenantsStatus(200)
        let conversation = try openFirstChannel(harness)
        harness.scenario.holdExchange()
        let loading = Task { await conversation.bootstrap() }
        try await until("the exchange is submitted") { harness.scenario.exchangeBodies.count == 1 }
        let writes = items.saves

        // The `200` arrives; the seal takes the vault lock, and its own read of the issuer entry blocks.
        items.holdNextLoad()
        harness.scenario.releaseExchange()
        try await until("the seal's own read is held") { items.isHolding }
        XCTAssertEqual(items.seals, 1)
        // The channel goes away while the read blocks; then the read completes.
        loading.cancel()
        items.releaseHeldLoad()
        do { let observed = await loading.value; XCTAssertFalse(observed) }

        XCTAssertEqual(items.saves, writes, "nothing was written")
        XCTAssertNil(try vault.open(binding("atelier.kodera.test")).session)
        try await until("the issued session is logged out") {
            harness.scenario.paths.filter { $0 == "/_matrix/client/v3/logout" }.count == 1
        }
        XCTAssertEqual(harness.ssoPrompts.value, 0)
    }

    func testABackfillThatNeedsTheMembersTapFailsTheUpdateAndOffersOpenMessages() async throws {
        let harness = try await signedIn(Self.on(fallback: true), .init(exchangeStatuses: [200, 404]))
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        let conversation = try openFirstChannel(harness)
        do { let observed = await conversation.bootstrap(); XCTAssertTrue(observed) }
        // A timer poll: the sync answers `200` limited; its backfill is refused (`401`), so is the refresh, and
        // the exchange answers `404`.
        harness.scenario.refuseBackfill()
        do { let observed = await conversation.refreshSync(allowsSignInPrompt: false); XCTAssertFalse(observed) }
        XCTAssertTrue(harness.scenario.paths.contains { $0.hasSuffix("/messages") })
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 2)
        XCTAssertEqual(conversation.lastFailure, .interactionRequired)
        XCTAssertEqual(conversation.channelStatusActionKey, "messages.open")
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        harness.model.closeChannel()
    }

    private func pendingMarkers() -> (own: String, other: String) {
        let annexe = "annexe.kodera.test"
        return (MatrixAccessEndedAccounts.accountKey(issuer: issuer, serverName: annexe, userId: "@\(subject):\(annexe)"),
                MatrixAccessEndedAccounts.accountKey(issuer: "https://auth.kodera.test/realms/other",
                                                     serverName: "atelier.kodera.test",
                                                     userId: "@\(subject):atelier.kodera.test"))
    }

    func testSignOutClearsOnlyItsOwnIssuersPendingRemovalsAcrossARelaunch() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("ended-\(UUID().uuidString)")
        addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
        let (own, other) = pendingMarkers()
        try FileMatrixAccessEndedStore(directory: directory).save([own, other])
        let harness = try await signedIn(Self.on(), endedStore: FileMatrixAccessEndedStore(directory: directory))
        try await settled(harness)

        harness.model.signOut()
        try await until("signed out") { if case .signedOut = harness.model.phase { true } else { false } }
        XCTAssertEqual(try FileMatrixAccessEndedStore(directory: directory).load(), [other])
        // Relaunch: the other issuer's account is still held back before anything is read.
        let relaunched = MatrixAccessEndedAccounts(store: FileMatrixAccessEndedStore(directory: directory))
        XCTAssertEqual(relaunched.state(other), .removalPending)
        XCTAssertNil(relaunched.state(own))
    }

    func testARetriedVaultWipeClearsTheRetriedIssuersPendingRemovalsOnly() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("ended-\(UUID().uuidString)")
        addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
        let (own, other) = pendingMarkers()
        try FileMatrixAccessEndedStore(directory: directory).save([own, other])
        let items = FlakyVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let harness = try await signedIn(Self.on(), vault: vault,
                                         endedStore: FileMatrixAccessEndedStore(directory: directory))
        try await settled(harness)

        // The sign-out's vault wipe fails: nothing is cleared, the issuer's sessions may still be stored.
        items.failWipes = true
        harness.model.signOut()
        try await until("signed out") { if case .signedOut = harness.model.phase { true } else { false } }
        XCTAssertEqual(try FileMatrixAccessEndedStore(directory: directory).load(), [own, other])

        // The next sign-in retries the wipe first: it succeeds, and only that issuer's markers go.
        items.failWipes = false
        harness.model.signIn(issuer: issuer)
        try await until("replacement waits for the scoped wipe") {
            (try? FileMatrixAccessEndedStore(directory: directory).load()) == [other]
        }
        XCTAssertEqual(try FileMatrixAccessEndedStore(directory: directory).load(), [other])
        let relaunched = MatrixAccessEndedAccounts(store: FileMatrixAccessEndedStore(directory: directory))
        XCTAssertEqual(relaunched.state(other), .removalPending)
        XCTAssertNil(relaunched.state(own))
    }

    func testATimerPollOfALoadedChannelShowsOpenMessagesWhereTheFallbackWorks() async throws {
        let harness = try await signedIn(Self.on(fallback: true), .init(exchangeStatuses: [200, 404]))
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        let conversation = try openFirstChannel(harness)
        do { let observed = await conversation.bootstrap(); XCTAssertTrue(observed) }
        // While the member reads, a timer poll (no sheet allowed) finds the token and refresh refused, and 404.
        harness.scenario.revokeExchangedSession()
        do { let observed = await conversation.refreshSync(allowsSignInPrompt: false); XCTAssertFalse(observed) }
        XCTAssertEqual(conversation.lastFailure, .interactionRequired)
        XCTAssertEqual(conversation.channelStatusActionKey, "messages.open")
        XCTAssertEqual(conversation.connectionAnnouncementKey, "messages.open")
        XCTAssertEqual(localized("messages.open", "en"), "Open messages")
        XCTAssertEqual(localized("messages.open", "fr"), "Ouvrir les messages")
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        harness.model.closeChannel()
    }

    func testAConfidentialLoadedChannelStillShowsAndAnnouncesLostAccess() async throws {
        for confidential in [true, nil] as [Bool?] {
            let channel = WorkspaceChannel(id: "33333333-3333-4333-8333-333333333333", kind: .text, name: "general",
                                           templateKey: nil, topic: "", lifecycle: .active, roomState: .ready,
                                           isConfidential: confidential)
            let scope = try XCTUnwrap(ChannelConversationScope(organisationId: orgId, channel: channel))
            let conversation = ChannelConversationModel(scope: scope, transport: SyncAccessEndedTransport(),
                                                        announce: { _ in },
                                                        exchangeNoticeKey: { AppSessionModel.messagesNoticeKey(for: $0) })
            do { let observed = await conversation.bootstrap(); XCTAssertTrue(observed) }
            XCTAssertEqual(conversation.channelStatusKey, "conversation.status_secure_transport_required")
            do { let observed = await conversation.refreshSync(); XCTAssertFalse(observed) }
            XCTAssertTrue(conversation.accessEnded)
            XCTAssertEqual(conversation.channelStatusKey, "messages.access_ended", "\(String(describing: confidential))")
            XCTAssertEqual(conversation.connectionAnnouncementKey, "messages.access_ended")
            XCTAssertEqual(localized("messages.access_ended", "en"), "You no longer have access to this workspace.")
            XCTAssertEqual(localized("messages.access_ended", "fr"), "Vous n’avez plus accès à cet espace de travail.")
            conversation.clear()
        }
    }

    func testFailedWorkspaceStartsLeaveNoHandlerOnTheSessionFence() async throws {
        let harness = try await signedIn(Self.on(), .init(tenantsStatus: 503))
        try await settled(harness)
        XCTAssertEqual(harness.model.workspaceMessages, .failed(.serviceUnavailable))
        let registrations = harness.model.activeSessionFenceRegistrations
        // The member reloads the workspace again and again during a Core outage.
        for _ in 0..<3 {
            let reads = harness.scenario.tenantQueries.count
            harness.model.retryChannels()
            try await until("the start is retried and fails") {
                harness.scenario.tenantQueries.count > reads && harness.model.workspaceMessages == .failed(.serviceUnavailable)
            }
        }
        XCTAssertEqual(harness.model.activeSessionFenceRegistrations, registrations)
        // A start that succeeds still stops with the session: its fence stays registered.
        harness.scenario.setTenantsStatus(200)
        harness.model.retryChannels()
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        XCTAssertEqual(harness.model.activeSessionFenceRegistrations, registrations + 1)
    }

    // MARK: Round 3d

    func testASiblingsAccessEndedJustBeforeTheVaultLockStoresNothingAndLogsTheSessionOut() async throws {
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe, willSeal: { items.sealStarted() })
        // No workspace start exchange: Core cannot say which tenant until the channel opens.
        let harness = try await signedIn(Self.on(), .init(tenantsStatus: 503), vault: vault)
        try await settled(harness)
        harness.scenario.setTenantsStatus(200)
        let conversation = try openFirstChannel(harness)
        let atelier = try binding("atelier.kodera.test")
        let accounts = harness.model.endedMatrixAccounts
        let key = MatrixAccessEndedAccounts.accountKey(issuer: issuer, serverName: atelier.account.serverName,
                                                       userId: atelier.account.userId)
        var writes = 0
        // The store's own check passed; a sibling's `403` and its removal complete before the seal takes the lock.
        items.atNextSeal {
            writes = items.saves
            accounts.end(key) { generation in
                (try? vault.removeSession(atelier) { accounts.isPendingRemoval(key, generation: generation) }) != nil
            }
        }
        do { let observed = await conversation.bootstrap(); XCTAssertFalse(observed) }

        XCTAssertEqual(items.seals, 1)
        XCTAssertEqual(items.saves, writes, "nothing was written")
        XCTAssertEqual(conversation.lastFailure, .accessEnded)
        XCTAssertEqual(accounts.state(key), .ended)
        XCTAssertNil(try vault.open(atelier).session)
        try await until("the issued session is logged out") {
            harness.scenario.paths.filter { $0 == "/_matrix/client/v3/logout" }.count == 1
        }
        XCTAssertFalse(harness.scenario.paths.contains("/_matrix/client/v3/sync"))
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        harness.model.closeChannel()
    }

    func testAnUnreadablePendingRemovalRecordKeepsTheKeychainSlotClosed() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("ended-\(UUID().uuidString)")
        addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data("corrupt".utf8).write(to: directory.appendingPathComponent(FileMatrixAccessEndedStore.fileName))
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe, willSeal: { items.sealStarted() })
        let harness = try await signedIn(Self.on(), vault: vault,
                                         endedStore: FileMatrixAccessEndedStore(directory: directory))
        // The workspace start resolves the tenant, then is held back: the slot is neither opened nor migrated.
        try await settled(harness)
        XCTAssertEqual(harness.model.workspaceMessages, .failed(.accessEnded))
        // A channel opened by the member, and its tap, are held back the same way.
        let conversation = try openFirstChannel(harness)
        do { let observed = await conversation.bootstrap(); XCTAssertFalse(observed) }
        do { let observed = await conversation.bootstrap(allowsInteractiveFallback: true); XCTAssertFalse(observed) }
        XCTAssertEqual(items.loads, 0, "the Keychain slot was never opened")
        XCTAssertEqual(items.saves, 0)
        XCTAssertTrue(harness.scenario.exchangeBodies.isEmpty)
        XCTAssertTrue(harness.scenario.matrixHosts.isEmpty)
        harness.model.closeChannel()
    }

    func testAWipedIssuersMarkersTheRecordCouldNotDropAreClearedOnTheNextLaunch() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("ended-\(UUID().uuidString)")
        addTeardownBlock {
            try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: directory.path)
            try? FileManager.default.removeItem(at: directory)
        }
        let (own, other) = pendingMarkers()
        try FileMatrixAccessEndedStore(directory: directory).save([own, other])
        let harness = try await signedIn(Self.on(), endedStore: FileMatrixAccessEndedStore(directory: directory))
        try await settled(harness)

        // The record's directory takes no write while the member signs out: the vault is wiped, the record is not.
        try FileManager.default.setAttributes([.posixPermissions: 0o500], ofItemAtPath: directory.path)
        harness.model.signOut()
        try await until("signed out") { if case .signedOut = harness.model.phase { true } else { false } }
        // Read as bytes: the record itself refuses to load from a directory that takes no write.
        XCTAssertEqual(try markersOnDisk(directory), [own, other])
        await harness.model.stopObservingSessionEnds()

        // Relaunch with the directory writable again: the wipe is retried first and clears that issuer's markers.
        try FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: directory.path)
        let relaunched = try await signedIn(Self.on(), endedStore: FileMatrixAccessEndedStore(directory: directory),
                                            defaultsName: harness.defaultsName)
        try await settled(relaunched)
        XCTAssertEqual(try FileMatrixAccessEndedStore(directory: directory).load(), [other])
        // And it stays clear: a later launch finds only the other issuer's account held back.
        let later = MatrixAccessEndedAccounts(store: FileMatrixAccessEndedStore(directory: directory))
        XCTAssertNil(later.state(own))
        XCTAssertEqual(later.state(other), .removalPending)
    }

    // MARK: Round 3e

    private func markersOnDisk(_ directory: URL) throws -> Set<String> {
        let url = directory.appendingPathComponent(FileMatrixAccessEndedStore.fileName)
        return Set(try JSONDecoder().decode([String].self, from: Data(contentsOf: url)))
    }

    func testARetriedWipeThatFailsAgainAtRelaunchNeverWipesAnotherIssuersVault() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("ended-\(UUID().uuidString)")
        addTeardownBlock {
            try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: directory.path)
            try? FileManager.default.removeItem(at: directory)
        }
        let (own, other) = pendingMarkers()
        try FileMatrixAccessEndedStore(directory: directory).save([own, other])
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        // Another issuer's sign-in left its session, key and installation ID in the same vault.
        let otherIssuer = "https://auth.kodera.test/realms/other"
        let otherBinding = SessionVaultBinding(issuer: otherIssuer,
            account: try VaultAccount(serverName: "atelier.kodera.test", userId: "@\(subject):atelier.kodera.test"),
            organisationId: orgId, deviceId: "fixture-device")
        let otherSession = try PersistedMatrixSession(homeserverOrigin: "https://atelier.kodera.test",
            serverName: "atelier.kodera.test", userId: "@\(subject):atelier.kodera.test",
            deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVW99", accessToken: "mat_other", refreshToken: "mar_other").encodeVaultData()
        XCTAssertTrue(try vault.sealIfActive(otherSession, binding: otherBinding) { true })
        let otherInstallation = try vault.open(otherBinding).installationId
        let wipeIssuerKey = "io.kodera.app.session.vault_wipe_issuer"

        let harness = try await signedIn(Self.on(), vault: vault, endedStore: FileMatrixAccessEndedStore(directory: directory))
        try await settled(harness)
        // The record's directory takes no write while the member signs out: the issuer's vault is wiped, its
        // markers are not, and the wipe is kept to retry.
        try FileManager.default.setAttributes([.posixPermissions: 0o500], ofItemAtPath: directory.path)
        harness.model.signOut()
        try await until("signed out") { if case .signedOut = harness.model.phase { true } else { false } }
        await harness.model.stopObservingSessionEnds()
        let defaults = try XCTUnwrap(UserDefaults(suiteName: harness.defaultsName))
        XCTAssertEqual(defaults.string(forKey: wipeIssuerKey), issuer)

        // Relaunch while the directory still takes no write: the retried wipe fails again. Only the saved
        // issuer's vault is wiped; the other issuer keeps everything.
        let stillReadOnly = try await signedIn(Self.on(), vault: vault, endedStore: FileMatrixAccessEndedStore(directory: directory),
                                               defaultsName: harness.defaultsName, launchOnly: true)
        try await until("the relaunch settles") { stillReadOnly.model.phase != .restoring }
        await stillReadOnly.model.stopObservingSessionEnds()
        let kept = try vault.open(otherBinding)
        XCTAssertEqual(kept.session?.accessToken, "mat_other", "the other issuer's session and key survive")
        XCTAssertEqual(kept.installationId, otherInstallation)
        XCTAssertEqual(defaults.string(forKey: wipeIssuerKey), issuer, "the retry still names the signed-out issuer")
        XCTAssertEqual(try markersOnDisk(directory), [own, other])

        // The directory takes writes again: the next launch's retry clears that issuer's marker only.
        try FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: directory.path)
        let recovered = try await signedIn(Self.on(), vault: vault, endedStore: FileMatrixAccessEndedStore(directory: directory),
                                           defaultsName: harness.defaultsName, launchOnly: true)
        try await until("the relaunch settles") { recovered.model.phase != .restoring }
        XCTAssertEqual(try FileMatrixAccessEndedStore(directory: directory).load(), [other])
        XCTAssertNil(defaults.string(forKey: wipeIssuerKey))
        XCTAssertEqual(try vault.open(otherBinding).session?.accessToken, "mat_other")
        XCTAssertEqual(try vault.open(otherBinding).installationId, otherInstallation)
    }

    func testALate403OnARetiredSessionNeverHoldsBackOrRemovesTheReplacementSession() throws {
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        let accounts = MatrixAccessEndedAccounts()
        let atelier = try binding("atelier.kodera.test")
        let key = MatrixAccessEndedAccounts.accountKey(issuer: issuer, serverName: atelier.account.serverName,
                                                       userId: atelier.account.userId)
        // The signed-out session's fence is retired; the replacement sign-in stored its own session.
        let retired = SessionFence()
        retired.invalidate()
        let replacement = try PersistedMatrixSession(homeserverOrigin: "https://atelier.kodera.test",
            serverName: "atelier.kodera.test", userId: atelier.account.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVWXYZ",
            accessToken: "mat_replacement", refreshToken: "mar_replacement").encodeVaultData()
        XCTAssertTrue(try vault.sealIfActive(replacement, binding: atelier) { true })

        XCTAssertFalse(AppSessionModel.endAccess(vault, binding: atelier, fence: retired, endedAccounts: accounts))
        XCTAssertNil(accounts.state(key), "nothing is held back")
        XCTAssertTrue(accounts.isClear(key))
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_replacement")
        // A next admission has no removal to retry: the replacement row stays.
        XCTAssertNotNil(accounts.admission(key, memberTapped: false) { _ in XCTFail("no removal"); return false })
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_replacement")

        // The same `403` on a live fence still holds the account back and removes its row.
        XCTAssertTrue(AppSessionModel.endAccess(vault, binding: atelier, fence: SessionFence(), endedAccounts: accounts))
        XCTAssertEqual(accounts.state(key), .ended)
        XCTAssertNil(try vault.open(atelier).session)
    }

    func testSwitchedOffAWorkspaceLoadNeverOpensTheSlotOfAnAccountHeldBack() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("ended-\(UUID().uuidString)")
        addTeardownBlock { try? FileManager.default.removeItem(at: directory) }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data("corrupt".utf8).write(to: directory.appendingPathComponent(FileMatrixAccessEndedStore.fileName))
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let harness = try await signedIn(Self.off, vault: vault,
                                         endedStore: FileMatrixAccessEndedStore(directory: directory))
        XCTAssertEqual(harness.model.workspaceMessages, .idle)
        XCTAssertEqual(items.loads, 0, "the Keychain slot was never opened")
        XCTAssertEqual(items.saves, 0)
    }

    // MARK: Round 3f

    private func otherIssuersSession(in vault: KeychainSessionVault) throws -> (SessionVaultBinding, String) {
        let otherBinding = SessionVaultBinding(issuer: "https://auth.kodera.test/realms/other",
            account: try VaultAccount(serverName: "atelier.kodera.test", userId: "@\(subject):atelier.kodera.test"),
            organisationId: orgId, deviceId: "fixture-device")
        let otherSession = try PersistedMatrixSession(homeserverOrigin: "https://atelier.kodera.test",
            serverName: "atelier.kodera.test", userId: "@\(subject):atelier.kodera.test",
            deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVW99", accessToken: "mat_other", refreshToken: "mar_other").encodeVaultData()
        XCTAssertTrue(try vault.sealIfActive(otherSession, binding: otherBinding) { true })
        return (otherBinding, try vault.open(otherBinding).installationId)
    }

    /// Issuer A signs out while the marker record takes no write; the relaunch's retried wipe fails once more,
    /// then the record recovers: `.ended` wipes A and clears it, and the `.requireWipe` right after clears the
    /// first-launch marker and announces the OIDC copy as not wiped. Issuer B's session is in the same vault.
    private struct RequireWipeAfterEnded {
        let items: HeldVaultItems
        let vault: KeychainSessionVault
        let other: SessionVaultBinding
        let otherInstallation: String
        let store: ScriptedEndedStore
        let relaunched: Harness
        let defaults: UserDefaults
    }

    private func relaunchWhoseEndedWipedTheSavedIssuer() async throws -> RequireWipeAfterEnded {
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let (otherBinding, otherInstallation) = try otherIssuersSession(in: vault)
        let store = ScriptedEndedStore()
        let wipeIssuerKey = "io.kodera.app.session.vault_wipe_issuer"
        let vaultUnwipedKey = "io.kodera.app.session.vault_unwiped"

        let harness = try await signedIn(Self.on(), vault: vault, endedStore: store)
        try await settled(harness)
        store.failsSaves = true
        harness.model.signOut()
        try await until("signed out") { if case .signedOut = harness.model.phase { true } else { false } }
        await harness.model.stopObservingSessionEnds()
        let defaults = try XCTUnwrap(UserDefaults(suiteName: harness.defaultsName))
        XCTAssertEqual(defaults.string(forKey: wipeIssuerKey), issuer)

        store.failsSaves = false
        store.failNextSaves(1)
        let relaunched = try await signedIn(Self.on(), vault: vault, endedStore: store,
                                            defaultsName: harness.defaultsName, launchOnly: true)
        try await until("the relaunch settles") { relaunched.model.phase != .restoring }

        XCTAssertEqual(items.wipes, 0, "the whole vault is never wiped")
        XCTAssertNil(defaults.string(forKey: wipeIssuerKey))
        XCTAssertFalse(defaults.bool(forKey: vaultUnwipedKey))
        XCTAssertEqual(relaunched.model.noticeKey, "session.not_wiped", "the OIDC copy is announced")
        XCTAssertFalse(defaults.bool(forKey: FirstLaunch.markerKey), "the OIDC copy is wiped at the next launch")
        let kept = try vault.open(otherBinding)
        XCTAssertEqual(kept.session?.accessToken, "mat_other", "the other issuer's session and key survive")
        XCTAssertEqual(kept.installationId, otherInstallation)
        return RequireWipeAfterEnded(items: items, vault: vault, other: otherBinding, otherInstallation: otherInstallation,
                                     store: store, relaunched: relaunched, defaults: defaults)
    }

    private func assertTheOtherIssuerSurvives(_ state: RequireWipeAfterEnded, _ when: String) throws {
        XCTAssertEqual(state.items.wipes, 0, "\(when): the whole vault is never wiped")
        let kept = try state.vault.open(state.other)
        XCTAssertEqual(kept.session?.accessToken, "mat_other", "\(when): the other issuer's session survives")
        XCTAssertEqual(kept.session?.deviceId, "KDRABCDEFGHIJKLMNOPQRSTUVW99")
        XCTAssertEqual(kept.installationId, state.otherInstallation, "\(when): its installation ID survives")
    }

    func testARelaunchWipeThatRecoversOnEndedNeverWidensTheFollowingWipeToTheWholeVault() async throws {
        let state = try await relaunchWhoseEndedWipedTheSavedIssuer()
        await state.relaunched.model.stopObservingSessionEnds()
    }

    func testASignInAfterTheRequireWipeWipesOnlyTheOIDCCopyNeverTheWholeVault() async throws {
        let state = try await relaunchWhoseEndedWipedTheSavedIssuer()
        let model = state.relaunched.model
        model.signIn(issuer: issuer)
        try await until("signed in again") { if case .signedIn = model.phase { true } else { false } }
        XCTAssertNil(model.noticeKey)
        XCTAssertTrue(state.defaults.bool(forKey: FirstLaunch.markerKey), "the OIDC copy was wiped")
        try assertTheOtherIssuerSurvives(state, "sign-in")
        await model.stopObservingSessionEnds()
    }

    func testARelaunchAfterTheRequireWipeIsNeverTakenForAReinstall() async throws {
        let state = try await relaunchWhoseEndedWipedTheSavedIssuer()
        await state.relaunched.model.stopObservingSessionEnds()
        // The next launch finds the first-launch marker cleared (for the OIDC copy only).
        let next = try await signedIn(Self.on(), vault: state.vault, endedStore: state.store,
                                      defaultsName: state.relaunched.defaultsName, launchOnly: true,
                                      marksFirstLaunch: false)
        try await until("the next launch settles") { next.model.phase != .restoring }
        XCTAssertEqual(next.model.phase, .signedOut)
        XCTAssertTrue(state.defaults.bool(forKey: FirstLaunch.markerKey), "the OIDC copy was wiped")
        try assertTheOtherIssuerSurvives(state, "relaunch")
        await next.model.stopObservingSessionEnds()
    }

    func testAnAccessEndedHeardAsTheChannelClosesStillEndsTheAccountWhileTheMemberStaysSignedIn() async throws {
        let store = ScriptedEndedStore()
        let harness = try await signedIn(Self.on(), .init(exchangeStatuses: [200, 403]), endedStore: store)
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        let atelier = try binding("atelier.kodera.test")
        XCTAssertEqual(try harness.vault.open(atelier).session?.accessToken, "mat_exchanged")
        let accounts = harness.model.endedMatrixAccounts
        let key = MatrixAccessEndedAccounts.accountKey(issuer: issuer, serverName: atelier.account.serverName,
                                                       userId: atelier.account.userId)

        // The homeserver refuses the session and its refresh; the re-exchange answers `403`. The member closes
        // the channel just as that `403` is recorded, before its removal runs.
        harness.scenario.revokeExchangedSession()
        let conversation = try openFirstChannel(harness)
        let channelFence = conversation.fence
        store.atNextSave { channelFence.invalidate() }
        do { let observed = await conversation.bootstrap(); XCTAssertFalse(observed) }
        harness.model.closeChannel()

        guard case .signedIn = harness.model.phase else { return XCTFail("the Core session ended") }
        XCTAssertTrue(channelFence.isInvalidated)
        XCTAssertEqual(accounts.state(key), .ended, "the account's `403` is the realm session's, not the channel's")
        XCTAssertNil(try harness.vault.open(atelier).session, "the refused session is removed")
        XCTAssertEqual(try store.load(), [], "nothing left pending")

        // A reopened channel never restores or exchanges for that account without the member's tap.
        let syncs = harness.scenario.syncBearers.count
        let exchanges = harness.scenario.exchangeBodies.count
        let reopened = try openFirstChannel(harness)
        do { let observed = await reopened.bootstrap(); XCTAssertFalse(observed) }
        XCTAssertEqual(reopened.lastFailure, .accessEnded)
        XCTAssertEqual(harness.scenario.syncBearers.count, syncs, "no `/sync`")
        XCTAssertEqual(harness.scenario.exchangeBodies.count, exchanges)
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        harness.model.closeChannel()
    }

    func testAKeychainReadThatFailsOnceIsNeverTakenForAnEmptySlotByTheExchange() async throws {
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        // A valid session is already stored for this account.
        let atelier = try binding("atelier.kodera.test")
        let stored = try PersistedMatrixSession(homeserverOrigin: "https://atelier.kodera.test",
            serverName: "atelier.kodera.test", userId: atelier.account.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVW77",
            accessToken: "mat_stored", refreshToken: "mar_stored").encodeVaultData()
        XCTAssertTrue(try vault.sealIfActive(stored, binding: atelier) { true })
        // No workspace start exchange: Core cannot say which tenant until the channel opens.
        let harness = try await signedIn(Self.on(), .init(tenantsStatus: 503), vault: vault)
        try await settled(harness)
        harness.scenario.setTenantsStatus(200)
        let conversation = try openFirstChannel(harness)

        // The channel resolves its homeserver and opens the slot; the session read right after fails once, and
        // the Keychain is readable again by the time the exchange would ask for the installation ID.
        items.failEntryLoad(skipping: 1)
        let readsBefore = items.issuerEntryReads
        do { let observed = await conversation.bootstrap(); XCTAssertFalse(observed) }

        XCTAssertEqual(items.failedLoads, 1)
        // The homeserver's resolution read the slot, the session read failed, and nothing read it again: the
        // exchange never asked for the installation ID.
        XCTAssertEqual(items.issuerEntryReads - readsBefore, 2)
        XCTAssertEqual(conversation.lastFailure, .serviceUnavailable)
        XCTAssertTrue(harness.scenario.exchangeBodies.isEmpty, "no exchange `POST`")
        XCTAssertFalse(harness.scenario.paths.contains("/_matrix/client/v3/sync"))
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_stored", "the stored session is kept")
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        harness.model.closeChannel()
    }
}

// MARK: Round 3g

extension MatrixSessionExchangeAppTests {
    private var secondOrgId: String { "66666666-6666-4666-8666-666666666666" }

    private func atelierKey() throws -> (SessionVaultBinding, String) {
        let atelier = try binding("atelier.kodera.test")
        return (atelier, MatrixAccessEndedAccounts.accountKey(issuer: issuer, serverName: atelier.account.serverName,
                                                              userId: atelier.account.userId))
    }

    func testAnUnkeptRowWhoseKeychainRemovalFailedIsNeverRestoredOnceTheRecordRecovers() async throws {
        let items = FlakyVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let store = ScriptedEndedStore()
        let (atelier, key) = try atelierKey()
        let other = MatrixAccessEndedAccounts.accountKey(issuer: "https://auth.kodera.test/realms/b",
                                                         serverName: atelier.account.serverName, userId: atelier.account.userId)
        let harness = try await signedIn(Self.on(), vault: vault, endedStore: store) { $0.holdExchange() }
        let accounts = harness.model.endedMatrixAccounts
        // The slot is open and the exchange `POST` is in. The workspace start seals A's exchanged row; right
        // after the write, another account's `403` meets a marker write that fails, and the Keychain refuses
        // the removal of A's now unkept row.
        try await until("the exchange is sent") { harness.scenario.exchangeBodies.count == 1 }
        items.atNextEntrySave {
            store.failsSaves = true
            XCTAssertFalse(accounts.end(other) { _ in false })
            items.failSaves = true
        }
        harness.scenario.releaseExchange()
        try await settled(harness)
        XCTAssertEqual(harness.model.workspaceMessages, .failed(.accessEnded))
        XCTAssertEqual(accounts.state(key), .removalPending, "a failed removal is held back, never forgotten")
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_exchanged", "the Keychain kept the row")
        XCTAssertEqual(harness.scenario.paths.filter { $0 == "/_matrix/client/v3/logout" }.count, 1)

        // The record and the Keychain recover. The next untapped start retries the removal first.
        store.failsSaves = false
        items.failSaves = false
        let conversation = try openFirstChannel(harness)
        do { let observed = await conversation.bootstrap(); XCTAssertFalse(observed) }
        XCTAssertEqual(conversation.lastFailure, .accessEnded)
        XCTAssertEqual(accounts.state(key), .ended)
        XCTAssertTrue(accounts.isPersisted)
        XCTAssertNil(try vault.open(atelier).session, "the unkept row is removed")
        XCTAssertTrue(harness.scenario.syncBearers.isEmpty, "no `/sync`")
        XCTAssertFalse(harness.scenario.bearers.dropFirst().contains("Bearer mat_exchanged"),
                       "the logged-out bearer is never restored (only its `/logout` carried it)")
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 1)
        harness.model.closeChannel()
    }

    func testAnOrganisationSwitchDuringA403sCleanupStillEndsTheAccount() async throws {
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let store = ScriptedEndedStore()
        let harness = try await signedIn(Self.on(), .init(exchangeStatuses: [200, 403], secondOrganisationId: secondOrgId),
                                         vault: vault, endedStore: store, organisationId: orgId)
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        let (atelier, key) = try atelierKey()
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_exchanged")
        let accounts = harness.model.endedMatrixAccounts

        // The re-exchange answers `403`; its cleanup is held before vault removal while the member switches to B.
        harness.scenario.revokeExchangedSession()
        let conversation = try openFirstChannel(harness)
        store.holdNextSave()
        let boot = Task { await conversation.bootstrap() }
        try await until("the cleanup is held") { store.isHolding }
        harness.model.selectOrganisation(id: secondOrgId)
        try await until("B's workspace loads") {
            if case let .loaded(snapshot) = harness.model.workspace { snapshot.organisationId == secondOrgId } else { false }
        }
        XCTAssertTrue(store.isHolding, "A's `403` cleanup is still held when B takes ownership")
        store.releaseHeldSave()
        do { let observed = await boot.value; XCTAssertFalse(observed) }
        XCTAssertFalse(store.didTimeOut, "cleanup hold must be released explicitly, never by timeout")
        try await settled(harness)

        guard case .signedIn = harness.model.phase else { return XCTFail("the Core session ended") }
        XCTAssertEqual(accounts.state(key), .ended, "A's `403` is the sign-in's, not the organisation's")
        XCTAssertNil(try vault.open(atelier).session, "A's refused session is removed")
        XCTAssertEqual(try store.load(), [], "nothing left pending")

        // Back on A: nothing is restored or exchanged without the member's tap.
        let syncs = harness.scenario.syncBearers.count
        let exchanges = harness.scenario.exchangeBodies.count
        harness.model.selectOrganisation(id: orgId)
        try await until("A's workspace loads") {
            if case let .loaded(snapshot) = harness.model.workspace { snapshot.organisationId == orgId } else { false }
        }
        try await settled(harness)
        XCTAssertEqual(harness.model.workspaceMessages, .failed(.accessEnded))
        let reopened = try openFirstChannel(harness)
        do { let observed = await reopened.bootstrap(); XCTAssertFalse(observed) }
        XCTAssertEqual(reopened.lastFailure, .accessEnded)
        XCTAssertEqual(harness.scenario.syncBearers.count, syncs, "no `/sync`")
        XCTAssertEqual(harness.scenario.exchangeBodies.count, exchanges)
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        harness.model.closeChannel()
    }

    func testA403CompletedAsTheChannelClosesStillRemovesTheAccountsRow() async throws {
        guard #available(iOS 18.0, *) else { throw XCTSkip("task executors need iOS 18") }
        let store = ScriptedEndedStore()
        let harness = try await signedIn(Self.on(), .init(exchangeStatuses: [200, 403]), endedStore: store)
        try await until("the workspace syncs") { harness.model.workspaceMessages == .synced }
        let (atelier, key) = try atelierKey()
        let accounts = harness.model.endedMatrixAccounts

        // The re-exchange's `403` arrives whole; the channel closes on the very step that resumes the exchange.
        harness.scenario.revokeExchangedSession()
        let conversation = try openFirstChannel(harness)
        let channelFence = conversation.fence
        let executor = AppFenceClosingExecutor()
        harness.scenario.atNextExchange { executor.arm(channelFence) }
        let observed = await withTaskExecutorPreference(executor) { await conversation.bootstrap() }
        XCTAssertFalse(observed)
        XCTAssertEqual(executor.closings, 1)
        XCTAssertTrue(channelFence.isInvalidated)
        harness.model.closeChannel()

        XCTAssertEqual(accounts.state(key), .ended, "the `403` is classified before the closed channel")
        XCTAssertNil(try harness.vault.open(atelier).session, "the refused session is removed")
        let syncs = harness.scenario.syncBearers.count
        let reopened = try openFirstChannel(harness)
        do { let again = await reopened.bootstrap(); XCTAssertFalse(again) }
        XCTAssertEqual(reopened.lastFailure, .accessEnded)
        XCTAssertEqual(harness.scenario.syncBearers.count, syncs, "no `/sync`")
        harness.model.closeChannel()
    }

    func testAFailedVaultReadStopsOnlyItsOwnOperationWhileAConcurrentReadSucceeds() async throws {
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let atelier = try binding("atelier.kodera.test")
        let stored = try PersistedMatrixSession(homeserverOrigin: "https://atelier.kodera.test",
            serverName: "atelier.kodera.test", userId: atelier.account.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVW77",
            accessToken: "mat_stored", refreshToken: "mar_stored").encodeVaultData()
        XCTAssertTrue(try vault.sealIfActive(stored, binding: atelier) { true })
        // Switched off: the stored session is restored, or the interactive sign-in stands in for an empty slot.
        let harness = try await signedIn(Self.off, vault: vault)
        let conversation = try openFirstChannel(harness)
        let transport = try XCTUnwrap(Mirror(reflecting: conversation).children
            .first { $0.label == "transport" }?.value as? MatrixChannelConversationTransport)
        guard case let .loaded(snapshot) = harness.model.workspace,
              let channel = snapshot.categories.first?.channels.first else { return XCTFail() }

        // Operation 1's read fails; were it read as an empty slot, its sign-in would wait on discovery while
        // operation 2 reads the row successfully.
        harness.scenario.holdDiscovery()
        items.failEntryLoad(skipping: 0)
        let first = Task { () -> MatrixClientFailure? in
            do throws(MatrixClientFailure) {
                _ = try await transport.bootstrapRoom(organisationId: orgId, channelId: channel.id)
                return nil
            } catch { return error }
        }
        let firstDone = FlagBox()
        Task { _ = await first.value; firstDone.set() }
        try await until("operation 1 fails or waits on discovery") { firstDone.isSet || harness.scenario.heldDiscoveries > 0 }
        XCTAssertEqual(items.failedLoads, 1)
        _ = try await transport.syncWorkspace()
        XCTAssertEqual(harness.scenario.syncBearers, ["Bearer mat_stored"], "operation 2 restored the stored row")
        harness.scenario.releaseDiscovery()

        let failure = await first.value
        XCTAssertEqual(failure, .serviceUnavailable, "only the failing operation aborts")
        XCTAssertEqual(harness.ssoPrompts.value, 0, "no sign-in over a row that could not be read")
        XCTAssertTrue(harness.scenario.exchangeBodies.isEmpty, "no exchange `POST`")
        XCTAssertFalse(harness.scenario.paths.contains("/_matrix/client/v3/login"))
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_stored", "the valid row is kept")
        harness.model.closeChannel()
    }
}

// MARK: Round 3h

extension MatrixSessionExchangeAppTests {
    private static let vaultInstalledKey = "io.kodera.app.session.vault_installed"
    private static let reinstallWipePendingKey = "io.kodera.app.session.reinstall_vault_wipe_pending"

    func testAnUpgradedInstallWhoseFirstResumeIsNotWipedNeverWipesTheWholeVaultAtTheNextLaunch() async throws {
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let (otherBinding, otherInstallation) = try otherIssuersSession(in: vault)
        let oidc = WipeRefusingTokenStore()
        // An install made by a build that predates the installed-vault record: launched before, signed in, and
        // no record of it.
        let first = try await signedIn(Self.on(), vault: vault, oidcStore: oidc)
        try await settled(first)
        await first.model.stopObservingSessionEnds()
        let defaults = try XCTUnwrap(UserDefaults(suiteName: first.defaultsName))
        defaults.removeObject(forKey: Self.vaultInstalledKey)
        XCTAssertTrue(defaults.bool(forKey: FirstLaunch.markerKey))

        // The upgrade's first launch: the refresh is refused and the OIDC copy cannot be deleted, so the resume
        // fails before any session is entered and the first-launch marker is cleared for that copy.
        oidc.refusesWipe = true
        let upgraded = try await signedIn(Self.on(), vault: vault, defaultsName: first.defaultsName, launchOnly: true,
                                          oidcStore: oidc, refusesRefresh: true)
        try await until("the upgrade's launch settles") { upgraded.model.phase != .restoring }
        XCTAssertEqual(upgraded.model.noticeKey, "session.not_wiped")
        XCTAssertFalse(defaults.bool(forKey: FirstLaunch.markerKey), "cleared for the OIDC copy")
        await upgraded.model.stopObservingSessionEnds()

        // The next launch wipes the OIDC copy only.
        oidc.refusesWipe = false
        let next = try await signedIn(Self.on(), vault: vault, defaultsName: first.defaultsName, launchOnly: true,
                                      marksFirstLaunch: false, oidcStore: oidc)
        try await until("the next launch settles") { next.model.phase != .restoring }
        XCTAssertEqual(items.wipes, 0, "never a reinstall: the whole vault is never wiped")
        let kept = try vault.open(otherBinding)
        XCTAssertEqual(kept.session?.accessToken, "mat_other", "the other issuer's session survives")
        XCTAssertEqual(kept.installationId, otherInstallation)
        XCTAssertNil(try oidc.inner.load(), "the OIDC copy is wiped")
        await next.model.stopObservingSessionEnds()
    }

    func testAReinstallWhoseVaultWipeFailedWipesItBeforeTheNextSignInCanEnter() async throws {
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        // The previous installation's session for this very account is still in the Keychain.
        let atelier = try binding("atelier.kodera.test")
        let leftover = try PersistedMatrixSession(homeserverOrigin: "https://atelier.kodera.test",
            serverName: "atelier.kodera.test", userId: atelier.account.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVW55",
            accessToken: "mat_old", refreshToken: "mar_old").encodeVaultData()
        XCTAssertTrue(try vault.sealIfActive(leftover, binding: atelier) { true })
        // A locked Keychain: the reinstall's wipe fails at launch, and once more at the first sign-in.
        items.failWipes(2)
        let harness = try await signedIn(Self.on(), vault: vault, launchOnly: true, marksFirstLaunch: false)
        try await until("the launch settles") { harness.model.phase != .restoring }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: harness.defaultsName))
        XCTAssertEqual(harness.model.noticeKey, "signin.storage")
        XCTAssertTrue(defaults.bool(forKey: Self.reinstallWipePendingKey))
        XCTAssertFalse(defaults.bool(forKey: Self.vaultInstalledKey))

        harness.model.signIn(issuer: issuer)
        try await until("the sign-in stops") { harness.model.noticeKey == "signin.storage" && harness.model.phase == .signedOut }
        XCTAssertFalse(defaults.bool(forKey: Self.vaultInstalledKey), "never marked installed while the wipe is owed")
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_old")
        XCTAssertTrue(harness.scenario.exchangeBodies.isEmpty)

        // The Keychain recovered: the sign-in wipes the old installation's vault first.
        harness.model.signIn(issuer: issuer)
        try await until("the workspace loads") { if case .loaded = harness.model.workspace { true } else { false } }
        try await settled(harness)
        XCTAssertEqual(items.wipes, 1)
        XCTAssertFalse(defaults.bool(forKey: Self.reinstallWipePendingKey))
        XCTAssertTrue(defaults.bool(forKey: Self.vaultInstalledKey))
        XCTAssertTrue(defaults.bool(forKey: FirstLaunch.markerKey))
        XCTAssertFalse(harness.scenario.bearers.contains("Bearer mat_old"), "the old installation's session is never used")
        XCTAssertEqual(harness.scenario.exchangeBodies.count, 1)
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_exchanged")
    }

    func testAStoredRowThatCannotBeOpenedIsNeverTakenForAnEmptySlotByTheWorkspaceStart() async throws {
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let atelier = try binding("atelier.kodera.test")
        let stored = try PersistedMatrixSession(homeserverOrigin: "https://atelier.kodera.test",
            serverName: "atelier.kodera.test", userId: atelier.account.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVW77",
            accessToken: "mat_stored", refreshToken: "mar_stored").encodeVaultData()
        XCTAssertTrue(try vault.sealIfActive(stored, binding: atelier) { true })
        // The row's ciphertext no longer opens under the issuer's key; the issuer entry itself still reads.
        items.replaceIssuerKeys()
        XCTAssertNil(try vault.open(atelier).session)
        XCTAssertThrowsError(try vault.open(atelier, allowUnreadableSession: false))
        let before = items.snapshot()

        let harness = try await signedIn(Self.on(), vault: vault)
        try await settled(harness)
        XCTAssertEqual(harness.model.workspaceMessages, .failed(.serviceUnavailable))
        XCTAssertTrue(harness.scenario.exchangeBodies.isEmpty, "no exchange `POST`")
        XCTAssertEqual(harness.ssoPrompts.value, 0)
        XCTAssertFalse(harness.scenario.paths.contains("/_matrix/client/v3/sync"))
        XCTAssertEqual(items.snapshot(), before, "the stored bytes are kept as they were")
    }

    // MARK: Round 3i

    private func leftoverSession(in vault: KeychainSessionVault) throws -> SessionVaultBinding {
        let atelier = try binding("atelier.kodera.test")
        let leftover = try PersistedMatrixSession(homeserverOrigin: "https://atelier.kodera.test",
            serverName: "atelier.kodera.test", userId: atelier.account.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVW66",
            accessToken: "mat_old", refreshToken: "mar_old").encodeVaultData()
        XCTAssertTrue(try vault.sealIfActive(leftover, binding: atelier) { true })
        return atelier
    }

    func testAReinstallWhoseLaunchOIDCWipeFailedWipesBothBeforeTheNextSignInEnters() async throws {
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let atelier = try leftoverSession(in: vault)
        // The previous installation's OIDC copy is still there, and the locked Keychain refuses its deletion.
        let oidc = WipeRefusingTokenStore()
        try oidc.inner.save(Data("leftover-grant".utf8))
        oidc.refusesWipe = true
        let harness = try await signedIn(Self.on(), vault: vault, launchOnly: true, marksFirstLaunch: false,
                                         oidcStore: oidc)
        try await until("the launch settles") { harness.model.phase != .restoring }
        let defaults = try XCTUnwrap(UserDefaults(suiteName: harness.defaultsName))
        XCTAssertEqual(harness.model.noticeKey, "signin.storage")
        XCTAssertTrue(defaults.bool(forKey: Self.reinstallWipePendingKey), "owed before the launch wipe could fail")
        XCTAssertFalse(defaults.bool(forKey: Self.vaultInstalledKey))
        XCTAssertFalse(defaults.bool(forKey: FirstLaunch.markerKey))
        XCTAssertEqual(items.wipes, 0)
        XCTAssertEqual(oidc.wipes, 0)

        // The Keychain recovered: the sign-in wipes the OIDC copy and the whole vault before it enters.
        oidc.refusesWipe = false
        harness.model.signIn(issuer: issuer)
        try await until("the workspace loads") { if case .loaded = harness.model.workspace { true } else { false } }
        try await settled(harness)
        XCTAssertEqual(items.wipes, 1)
        XCTAssertEqual(oidc.wipes, 1, "the old installation's grant is deleted before the sign-in")
        XCTAssertNotEqual(try oidc.inner.load(), Data("leftover-grant".utf8), "the old grant is gone")
        XCTAssertFalse(defaults.bool(forKey: Self.reinstallWipePendingKey))
        XCTAssertTrue(defaults.bool(forKey: Self.vaultInstalledKey))
        XCTAssertTrue(defaults.bool(forKey: FirstLaunch.markerKey))
        XCTAssertFalse(harness.scenario.bearers.contains("Bearer mat_old"), "the old installation's session is never used")
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_exchanged")
    }

    func testAReinstallEndedAfterItsMarkerWasWrittenStillWipesTheVaultOnTheNextLaunch() async throws {
        let items = HeldVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let atelier = try leftoverSession(in: vault)
        let oidc = WipeRefusingTokenStore()
        // The process ends as the first launch's vault wipe starts: what the defaults held then is all the next
        // launch sees, and the leftover vault is untouched.
        let keys = [FirstLaunch.markerKey, Self.reinstallWipePendingKey, Self.vaultInstalledKey]
        let atDeath = DefaultsSnapshot()
        let secondName = "matrix-exchange-app-\(UUID().uuidString)"
        items.atNextWipe {
            let defaults = UserDefaults(suiteName: secondName)
            atDeath.capture(keys.map { ($0, defaults?.bool(forKey: $0) ?? false) })
        }
        items.failWipes(1)
        let dying = try await signedIn(Self.on(), vault: vault, defaultsName: secondName, launchOnly: true,
                                       marksFirstLaunch: false, oidcStore: oidc)
        try await until("the dying launch reaches its vault wipe") { atDeath.values != nil }
        await dying.model.stopObservingSessionEnds()
        let captured = try XCTUnwrap(atDeath.values)
        XCTAssertEqual(captured[FirstLaunch.markerKey], true, "the OIDC wipe already set the marker")
        XCTAssertEqual(captured[Self.reinstallWipePendingKey], true, "the vault wipe was owed before it started")
        XCTAssertEqual(captured[Self.vaultInstalledKey], false)

        // Relaunch on exactly those defaults.
        let relaunchName = "matrix-exchange-app-\(UUID().uuidString)"
        let relaunchDefaults = try XCTUnwrap(UserDefaults(suiteName: relaunchName))
        for (key, value) in captured where value { relaunchDefaults.set(true, forKey: key) }
        let relaunched = try await signedIn(Self.on(), vault: vault, defaultsName: relaunchName, launchOnly: true,
                                            marksFirstLaunch: false, oidcStore: oidc)
        try await until("the relaunch settles") { relaunched.model.phase != .restoring }
        XCTAssertEqual(items.wipes, 1, "the leftover vault is wiped although the marker says launched")
        XCTAssertNil(try vault.open(atelier).session)
        XCTAssertFalse(relaunchDefaults.bool(forKey: Self.reinstallWipePendingKey))
        XCTAssertTrue(relaunchDefaults.bool(forKey: Self.vaultInstalledKey))
        relaunched.model.signIn(issuer: issuer)
        try await until("the workspace loads") { if case .loaded = relaunched.model.workspace { true } else { false } }
        try await settled(relaunched)
        XCTAssertFalse(relaunched.scenario.bearers.contains("Bearer mat_old"), "the prior install's session is never adopted")
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_exchanged")
    }

    func testAnUnkeptRowWhoseRemovalARepairedRecordRefusedIsHeldBackUntilItIsRemoved() async throws {
        let items = FlakyVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let store = ScriptedEndedStore()
        let (atelier, key) = try atelierKey()
        let other = MatrixAccessEndedAccounts.accountKey(issuer: "https://auth.kodera.test/realms/b",
                                                         serverName: atelier.account.serverName, userId: atelier.account.userId)
        let harness = try await signedIn(Self.on(), vault: vault, endedStore: store) { $0.holdExchange() }
        let accounts = harness.model.endedMatrixAccounts
        // A's exchanged row is written; right after, another account's marker write fails, so the row is unkept.
        // While the removal reads that row, sibling C's own write repairs the record: the account is clear again
        // at the same generation, and the removal is refused under the vault lock.
        try await until("the exchange is sent") { harness.scenario.exchangeBodies.count == 1 }
        items.atNextEntrySave {
            store.failsSaves = true
            XCTAssertFalse(accounts.end(other) { _ in false })
            XCTAssertFalse(accounts.isPersisted)
            items.atNextEntryLoad {
                store.failsSaves = false
                accounts.record(other, removed: true)
                XCTAssertTrue(accounts.isPersisted, "C repaired the record")
            }
        }
        harness.scenario.releaseExchange()
        try await settled(harness)
        XCTAssertEqual(harness.model.workspaceMessages, .failed(.accessEnded))
        XCTAssertEqual(accounts.state(key), .removalPending, "a refused removal is held back, never forgotten")
        XCTAssertTrue(accounts.isPersisted)
        try assertOwedSlotKept(store, key: key, binding: atelier)
        XCTAssertEqual(try vault.open(atelier).session?.accessToken, "mat_exchanged", "the row is still stored")

        // The next untapped start is refused, and retries the removal first.
        let conversation = try openFirstChannel(harness)
        do { let observed = await conversation.bootstrap(); XCTAssertFalse(observed) }
        XCTAssertEqual(conversation.lastFailure, .accessEnded)
        XCTAssertEqual(accounts.state(key), .ended)
        XCTAssertNil(try vault.open(atelier).session, "the leftover row is removed")
        XCTAssertTrue(harness.scenario.syncBearers.isEmpty, "no `/sync`")
        XCTAssertFalse(harness.scenario.bearers.dropFirst().contains("Bearer mat_exchanged"))
        harness.model.closeChannel()
    }

    func testALate403CleanupAfterATappedRecoveryOfTheSameAccountKeepsItForTheSignOut() async throws {
        let store = ScriptedEndedStore()
        let (atelier, key) = try atelierKey()
        // An earlier run's `403` whose removal is still owed.
        try store.save([key])
        let harness = try await signedIn(Self.on(), endedStore: store)
        try await settled(harness)
        XCTAssertEqual(harness.model.workspaceMessages, .failed(.accessEnded))
        let accounts = harness.model.endedMatrixAccounts
        XCTAssertEqual(accounts.state(key), .ended)
        let endedGeneration = accounts.generation(key)

        // The member's tap recovers the same homeserver account before that `403`'s cleanup has run.
        let conversation = try openFirstChannel(harness)
        do { let observed = await conversation.bootstrap(allowsInteractiveFallback: true); XCTAssertTrue(observed) }
        XCTAssertNil(accounts.state(key))
        XCTAssertGreaterThan(accounts.generation(key), endedGeneration)
        XCTAssertEqual(try harness.vault.open(atelier).session?.accessToken, "mat_exchanged")
        for _ in 0..<5 { await Task.yield() }

        // The delayed cleanup runs now, scoped to the `403`'s generation.
        await harness.model.matrixAccessEnded(fence: SessionFence(), account: atelier.account, accountKey: key,
                                              endedGeneration: endedGeneration)
        harness.model.signOut()
        try await until("signed out") { if case .signedOut = harness.model.phase { true } else { false } }
        try await until("the recovered session is logged out") {
            harness.scenario.logoutBearers.contains("Bearer mat_exchanged")
        }
    }

    func testAnotherOrganisationsLate403CleanupKeepsThisOrganisationsSessionForItsSignOut() async throws {
        let harness = try await signedIn(Self.on(), .init(secondOrganisationId: secondOrgId, secondTenantSlug: "annexe"),
                                         organisationId: orgId)
        try await until("A's workspace syncs") { harness.model.workspaceMessages == .synced }
        harness.model.selectOrganisation(id: secondOrgId)
        try await until("B's workspace loads") {
            if case let .loaded(snapshot) = harness.model.workspace { snapshot.organisationId == secondOrgId } else { false }
        }
        try await until("B's workspace syncs") { harness.model.workspaceMessages == .synced }
        guard case let .loaded(snapshot) = harness.model.workspace else { return XCTFail() }
        let channel = try XCTUnwrap(snapshot.uncategorisedChannels.first)
        harness.model.openChannel(channel, organisationId: secondOrgId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)
        do { let observed = await conversation.bootstrap(); XCTAssertTrue(observed) }
        XCTAssertTrue(harness.scenario.syncBearers.contains("Bearer mat_annexe"))

        // A's `403` cleanup, delayed until now, completes under the same sign-in.
        let atelier = try VaultAccount(serverName: "atelier.kodera.test", userId: "@\(subject):atelier.kodera.test")
        let atelierKey = MatrixAccessEndedAccounts.accountKey(issuer: issuer, serverName: atelier.serverName,
                                                              userId: atelier.userId)
        await harness.model.matrixAccessEnded(fence: SessionFence(), account: atelier, accountKey: atelierKey,
                                              endedGeneration: harness.model.endedMatrixAccounts.generation(atelierKey))

        // B's session is still cached by its channel's transport: the sign-out, which asks that transport,
        // logs it out (nothing re-reads the vault in between).
        let logoutsBefore = harness.scenario.logoutBearers.count
        harness.model.signOut()
        try await until("signed out") { if case .signedOut = harness.model.phase { true } else { false } }
        try await until("B is logged out") { harness.scenario.logoutBearers.contains("Bearer mat_annexe") }
        XCTAssertEqual(logoutsBefore, 0)
        try await until("global sign-out also ends A") {
            harness.scenario.logoutBearers.contains("Bearer mat_exchanged")
        }
    }
}

// MARK: Round 3j

extension MatrixSessionExchangeAppTests {
    func testA403sCleanupIsScopedToTheGenerationItWasRecordedAtNotASiblingsLaterRecovery() async throws {
        let (atelier, key) = try atelierKey()
        let harness = try await signedIn(Self.on())
        try await settled(harness)
        XCTAssertEqual(harness.model.workspaceMessages, .synced)
        let accounts = harness.model.endedMatrixAccounts
        // A hears the `403`: the record and its removal hand back the generation assigned under the lock.
        let ended = AppSessionModel.endAccessRecordingGeneration(harness.vault, binding: atelier, fence: SessionFence(),
                                                                 endedAccounts: accounts)
        XCTAssertTrue(ended.removed)
        let endedGeneration = try XCTUnwrap(ended.generation)
        XCTAssertEqual(accounts.state(key), .ended)
        XCTAssertEqual(accounts.generation(key), endedGeneration)

        // Before A's cleanup runs, sibling B's tapped try recovers the account: a newer generation.
        let conversation = try openFirstChannel(harness)
        do { let observed = await conversation.bootstrap(allowsInteractiveFallback: true); XCTAssertTrue(observed) }
        XCTAssertNil(accounts.state(key))
        XCTAssertGreaterThan(accounts.generation(key), endedGeneration, "re-reading now would give B's generation")
        for _ in 0..<5 { await Task.yield() }

        // A's cleanup, scoped to its own `403`: B's session stays cached and is logged out by the sign-out.
        await harness.model.matrixAccessEnded(fence: SessionFence(), account: atelier.account, accountKey: key,
                                              endedGeneration: endedGeneration)
        harness.model.signOut()
        try await until("signed out") { if case .signedOut = harness.model.phase { true } else { false } }
        try await until("B's session is logged out") { harness.scenario.logoutBearers.contains("Bearer mat_exchanged") }
        // A refused record (the sign-in ended) gives no generation, and records nothing.
        let retired = SessionFence(); retired.invalidate()
        let refused = AppSessionModel.endAccessRecordingGeneration(harness.vault, binding: atelier, fence: retired,
                                                                   endedAccounts: accounts)
        XCTAssertFalse(refused.removed)
        XCTAssertNil(refused.generation)
    }

    /// The unkept row's removal is kept across a relaunch as the whole account's: KDV2 keeps one row per
    /// `(issuer, account)`, whichever organisation stored it, so the entry is the account key itself.
    private func assertOwedSlotKept(_ store: some MatrixAccessEndedStore, key: String, binding: SessionVaultBinding,
                                    file: StaticString = #filePath, line: UInt = #line) throws {
        XCTAssertEqual(MatrixAccessEndedAccounts(store: store).state(key), .removalPending, "kept across a relaunch",
                       file: file, line: line)
        XCTAssertEqual(try store.load(), [key], "one entry, the account's own", file: file, line: line)
        let entries = try store.load().map { try JSONDecoder().decode([String].self, from: Data($0.utf8)) }
        XCTAssertEqual(entries, [[binding.issuer, binding.account.serverName, binding.account.userId]],
                       "the account's three parts, never narrowed to an organisation", file: file, line: line)
    }

    func testAnUnkeptRowWhoseRecordWasRepairedBeforeItsRemovalStartedIsHeldBackUntilItIsRemoved() async throws {
        let store = ScriptedEndedStore()
        let (atelier, key) = try atelierKey()
        let other = MatrixAccessEndedAccounts.accountKey(issuer: "https://auth.kodera.test/realms/b",
                                                         serverName: atelier.account.serverName, userId: atelier.account.userId)
        let harness = try await signedIn(Self.on(), endedStore: store)
        try await settled(harness)
        XCTAssertEqual(harness.model.workspaceMessages, .synced)
        let accounts = harness.model.endedMatrixAccounts
        let admission = try XCTUnwrap(accounts.admission(key, memberTapped: false) { _ in false })
        // A's row is written; right after, another account's marker write fails, so A finds its write unkept.
        store.failsSaves = true
        XCTAssertFalse(accounts.end(other) { _ in false })
        XCTAssertFalse(accounts.isCurrent(key, admission), "A's write is unkept")
        // Sibling C repairs the record before A's removal even starts: the account is clear again at A's generation.
        store.failsSaves = false
        accounts.record(other, removed: true)
        XCTAssertTrue(accounts.isPersisted, "C repaired the record")

        let removed = AppSessionModel.removeStoredSessionOfUnkeptWrite(harness.vault, binding: atelier,
                                                                       admission: admission, accessToken: "mat_exchanged",
                                                                       fence: SessionFence(), endedAccounts: accounts)
        XCTAssertFalse(removed)
        XCTAssertEqual(accounts.state(key), .removalPending, "the unkept row is held back, never forgotten")
        XCTAssertTrue(accounts.isPersisted)
        try assertOwedSlotKept(store, key: key, binding: atelier)
        XCTAssertEqual(try harness.vault.open(atelier).session?.accessToken, "mat_exchanged", "the row is still stored")

        // The next untapped start is refused, and removes the row first; nothing is synced with it.
        let syncs = harness.scenario.syncBearers.count
        let conversation = try openFirstChannel(harness)
        do { let observed = await conversation.bootstrap(); XCTAssertFalse(observed) }
        XCTAssertEqual(conversation.lastFailure, .accessEnded)
        XCTAssertEqual(accounts.state(key), .ended)
        XCTAssertNil(try harness.vault.open(atelier).session, "the leftover row is removed")
        XCTAssertEqual(harness.scenario.syncBearers.count, syncs, "no `/sync`")
        harness.model.closeChannel()
    }

    /// An upgraded KDV2 entry with no installation ID, whose row for this account cannot be opened (`tampered`)
    /// or decoded (`invalid JSON`), or decodes as canonical KDV2 JSON with a device ID the app refuses
    /// (`appRefused`).
    private func upgradedEntryWithUnreadableRow(_ items: HeldVaultItems, vault: KeychainSessionVault,
                                                tampered: Bool, appRefused: Bool = false) throws -> SessionVaultBinding {
        let atelier = try binding("atelier.kodera.test")
        let valid = try PersistedMatrixSession(homeserverOrigin: "https://atelier.kodera.test",
            serverName: "atelier.kodera.test", userId: atelier.account.userId, deviceId: "KDRABCDEFGHIJKLMNOPQRSTUVW55",
            accessToken: "mat_stored", refreshToken: "mar_stored").encodeVaultData()
        XCTAssertTrue(try vault.sealIfActive(valid, binding: atelier) { true })
        let current = items.snapshot()
        let keyName = try XCTUnwrap(current.keys.first { $0.hasPrefix("key-") })
        let entryName = String(keyName.dropFirst("key-".count))
        let key = try XCTUnwrap(current[keyName])
        let stored = try IssuerVaultEntry.decode(XCTUnwrap(current[entryName]))
        var row: Data
        if appRefused {
            row = try Kdv2SessionVaultCodec.seal(MatrixSessionRecord(role: .app, homeserverOrigin: "https://atelier.kodera.test",
                deviceId: "D!", accessToken: "mat_stored", refreshToken: "mar_stored", issuedAtMs: 1, pusherIds: []).encoded(),
                issuer: issuer, account: atelier.account, key: key)
        } else if tampered {
            row = try XCTUnwrap(stored.sessions[atelier.account])
            row[row.count - 1] ^= 1
        } else {
            row = try Kdv2SessionVaultCodec.seal(Data("invalid".utf8), issuer: issuer, account: atelier.account, key: key)
        }
        var entry = try IssuerVaultEntry(issuer: issuer, installationId: nil)
        try entry.insert(row, for: atelier.account)
        try items.item(entryName).save(entry.encoded())
        XCTAssertNil(try IssuerVaultEntry.decode(XCTUnwrap(items.snapshot()[entryName])).installationId)
        // A row the vault reads but the app refuses passes the vault's own strict check: not asked here, where
        // it would mint an installation ID.
        if !appRefused { XCTAssertThrowsError(try vault.open(atelier, allowUnreadableSession: false)) }
        return atelier
    }

    func testAnUpgradedEntryWithAnUnreadableRowIsLeftByteForByteAloneByEveryOpenBeforeTheChannelFails() async throws {
        for exchangeOn in [false, true] {
            for (tampered, appRefused) in [(false, false), (true, false), (false, true)] {
                let label = "exchange \(exchangeOn ? "on" : "off"), "
                    + (appRefused ? "device ID the app refuses" : tampered ? "tampered" : "invalid JSON")
                let items = HeldVaultItems()
                let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                                 items: items.item, wipe: items.wipe)
                _ = try upgradedEntryWithUnreadableRow(items, vault: vault, tampered: tampered, appRefused: appRefused)
                let before = items.snapshot()
                // The workspace open (switched off), or the workspace start's tenant resolution (exchange on).
                let harness = try await signedIn(exchangeOn ? Self.on() : Self.off, vault: vault)
                if exchangeOn {
                    try await settled(harness)
                    XCTAssertEqual(harness.model.workspaceMessages, .failed(.serviceUnavailable), label)
                }
                XCTAssertEqual(items.snapshot(), before, "the workspace open wrote nothing: \(label)")
                // The channel's transport set-up (`.organisation`) or its tenant resolution (`.tenant`).
                let conversation = try openFirstChannel(harness)
                do { let observed = await conversation.bootstrap(); XCTAssertFalse(observed, label) }
                XCTAssertEqual(items.snapshot(), before, "the channel's opens wrote nothing: \(label)")
                XCTAssertEqual(harness.ssoPrompts.value, 0, "no sign-in over an unreadable row: \(label)")
                XCTAssertTrue(harness.scenario.exchangeBodies.isEmpty, "no exchange `POST`: \(label)")
                XCTAssertFalse(harness.scenario.paths.contains("/_matrix/client/v3/sync"), label)
                harness.model.closeChannel()
                await harness.model.stopObservingSessionEnds()
            }
        }
    }
}

// MARK: Round 3p

extension MatrixSessionExchangeAppTests {
    /// Two organisations' bindings on the same homeserver account: KDV2 keeps one row for both.
    private func sharedAccountBindings() throws -> (orgA: SessionVaultBinding, orgB: SessionVaultBinding, key: String) {
        let (orgA, key) = try atelierKey()
        let orgB = SessionVaultBinding(issuer: orgA.issuer, account: orgA.account, organisationId: secondOrgId,
                                       deviceId: orgA.deviceId)
        return (orgA, orgB, key)
    }

    /// Seals `accessToken` for `binding`, recording the row under the vault lock as the app's transport does.
    private func storeRow(_ accessToken: String, device: String, binding: SessionVaultBinding, in vault: KeychainSessionVault,
                       key: String, accounts: MatrixAccessEndedAccounts,
                       recovering: MatrixAccountAdmission? = nil) throws -> MatrixAccountAdmission? {
        let data = try PersistedMatrixSession(homeserverOrigin: "https://atelier.kodera.test",
            serverName: binding.account.serverName, userId: binding.account.userId, deviceId: device,
            accessToken: accessToken, refreshToken: "mar_\(accessToken)").encodeVaultData()
        var recovered: MatrixAccountAdmission?
        XCTAssertTrue(try vault.sealIfActive(data, binding: binding, isActive: { true }, onSaved: {
            recovered = accounts.recoverAndStoreSession(key, slot: AppSessionModel.vaultSlotKey(binding), deviceId: device,
                                                        accessToken: accessToken, recovering: recovering)
        }))
        return recovered
    }

    func testAnotherOrganisationsReplacementInTheSameKDV2RowIsNeverRemovedByAnUnkeptRowsCleanup() throws {
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore())
        let store = ScriptedEndedStore()
        let accounts = MatrixAccessEndedAccounts(store: store)
        let (orgA, orgB, key) = try sharedAccountBindings()
        let other = MatrixAccessEndedAccounts.accountKey(issuer: "https://auth.kodera.test/realms/b",
                                                         serverName: orgA.account.serverName, userId: orgA.account.userId)
        let admission = try XCTUnwrap(accounts.admission(key, memberTapped: false) { _ in false })
        // A's row is written while another account's marker write failed: A's row is unkept.
        store.failsSaves = true
        XCTAssertTrue(accounts.end(other) { _ in true })
        XCTAssertFalse(accounts.isPersisted)
        _ = try storeRow("mat_a", device: "KDRAAAAAAAAAAAAAAAAAAAAAAAAA", binding: orgA, in: vault, key: key, accounts: accounts)
        XCTAssertTrue(accounts.isUnkeptStoredSession(key, accessToken: "mat_a"))
        // The record is repaired, and B stores its own healthy session: KDV2's one row for the account is B's now.
        store.failsSaves = false
        accounts.record(other, removed: true)
        XCTAssertTrue(accounts.isPersisted)
        _ = try storeRow("mat_b", device: "KDRBBBBBBBBBBBBBBBBBBBBBBBBB", binding: orgB, in: vault, key: key, accounts: accounts)
        XCTAssertFalse(accounts.isUnkeptStoredSession(key, accessToken: "mat_b"))
        XCTAssertEqual(try vault.open(orgA).session?.accessToken, "mat_b", "one row per account, whichever organisation")

        // A's delayed cleanup of its unkept row: B's replacement superseded it, so nothing is removed or owed.
        let removed = AppSessionModel.removeStoredSessionOfUnkeptWrite(vault, binding: orgA, admission: admission,
                                                                       accessToken: "mat_a", fence: SessionFence(),
                                                                       endedAccounts: accounts)
        XCTAssertFalse(removed)
        XCTAssertNil(accounts.state(key), "no removal is owed over B's row")
        XCTAssertEqual(try store.load(), [], "nothing is kept for a relaunch")
        XCTAssertEqual(try vault.open(orgB).session?.accessToken, "mat_b", "B's row stays")
        // A later admission, from either organisation, retries nothing and keeps B's row.
        XCTAssertNotNil(AppSessionModel.admitAccount(vault, binding: orgA, memberTapped: false, fence: SessionFence(),
                                                     endedAccounts: accounts))
        XCTAssertEqual(try vault.open(orgB).session?.accessToken, "mat_b")
    }

    func testAnUnkeptRowWhoseRemovalFailedIsRemovedByASiblingOrganisationsRetryWhichThenRecoversCleanly() throws {
        let items = FlakyVaultItems()
        let vault = KeychainSessionVault(keyStore: InMemoryTokenStore(), sealedStore: InMemoryTokenStore(),
                                         items: items.item, wipe: items.wipe)
        let store = ScriptedEndedStore()
        let accounts = MatrixAccessEndedAccounts(store: store)
        let (orgA, orgB, key) = try sharedAccountBindings()
        let other = MatrixAccessEndedAccounts.accountKey(issuer: "https://auth.kodera.test/realms/b",
                                                         serverName: orgA.account.serverName, userId: orgA.account.userId)
        let admission = try XCTUnwrap(accounts.admission(key, memberTapped: false) { _ in false })
        store.failsSaves = true
        XCTAssertTrue(accounts.end(other) { _ in true })
        _ = try storeRow("mat_a", device: "KDRAAAAAAAAAAAAAAAAAAAAAAAAA", binding: orgA, in: vault, key: key, accounts: accounts)
        XCTAssertTrue(accounts.isUnkeptStoredSession(key, accessToken: "mat_a"))

        // A's removal of its unkept row fails in the Keychain: the whole account's removal is owed, persisted.
        store.failsSaves = false
        items.failSaves = true
        XCTAssertFalse(AppSessionModel.removeStoredSessionOfUnkeptWrite(vault, binding: orgA, admission: admission,
                                                                        accessToken: "mat_a", fence: SessionFence(),
                                                                        endedAccounts: accounts))
        XCTAssertEqual(accounts.state(key), .removalPending)
        try assertOwedSlotKept(store, key: key, binding: orgA)
        XCTAssertEqual(try vault.open(orgB).session?.accessToken, "mat_a", "the Keychain kept the row")

        // B's untapped retry removes the account's one row and ends it, with no slot left recorded.
        items.failSaves = false
        XCTAssertNil(AppSessionModel.admitAccount(vault, binding: orgB, memberTapped: false, fence: SessionFence(),
                                                  endedAccounts: accounts))
        XCTAssertEqual(accounts.state(key), .ended)
        XCTAssertEqual(try store.load(), [])
        XCTAssertNil(try vault.open(orgA).session)
        XCTAssertNil(try vault.open(orgB).session)
        let probe = MatrixAccountAdmission(generation: accounts.generation(key), memberTapped: true)
        XCTAssertFalse(accounts.wasSupersededByRecovery(key, admission: probe, deviceId: "KDRAAAAAAAAAAAAAAAAAAAAAAAAA",
                                                        accessToken: "mat_b"), "no phantom row is left recorded")

        // B's tap is admitted and recovers the account cleanly with its own session.
        let tapped = try XCTUnwrap(AppSessionModel.admitAccount(vault, binding: orgB, memberTapped: true,
                                                               fence: SessionFence(), endedAccounts: accounts))
        XCTAssertTrue(tapped.wasEnded)
        XCTAssertNotNil(try storeRow("mat_b", device: "KDRBBBBBBBBBBBBBBBBBBBBBBBBB", binding: orgB, in: vault, key: key,
                                     accounts: accounts, recovering: tapped))
        XCTAssertTrue(accounts.isClear(key))
        XCTAssertFalse(accounts.isUnkeptStoredSession(key, accessToken: "mat_b"))
        XCTAssertEqual(try store.load(), [])
        XCTAssertEqual(try vault.open(orgB).session?.accessToken, "mat_b")
    }
}

private final class FlagBox: @unchecked Sendable {
    private let lock = NSLock()
    private var flag = false
    var isSet: Bool { lock.withLock { flag } }
    func set() { lock.withLock { flag = true } }
}

/// Runs every job on the global queue; once armed, the next job first closes the armed fence.
@available(iOS 18.0, *)
private final class AppFenceClosingExecutor: TaskExecutor, @unchecked Sendable {
    private let lock = NSLock()
    private var armed: SessionFence?
    private var closed = 0
    var closings: Int { lock.withLock { closed } }
    func arm(_ fence: SessionFence) { lock.withLock { armed = fence } }
    func enqueue(_ job: consuming ExecutorJob) {
        let unowned = UnownedJob(job)
        let fence: SessionFence? = lock.withLock {
            defer { armed = nil }
            if armed != nil { closed += 1 }
            return armed
        }
        DispatchQueue.global().async {
            fence?.invalidate()
            unowned.runSynchronously(on: self.asUnownedTaskExecutor())
        }
    }
}

/// A loaded room whose next sync meets an exchange `403`.
private final class SyncAccessEndedTransport: ChannelConversationTransport, @unchecked Sendable {
    let ownUserId = "@6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f:atelier.kodera.test"
    private let room = "!general:atelier.kodera.test"

    func bootstrapRoom(organisationId: String, channelId: String) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch) {
        (room, MatrixSyncBatch(nextBatch: "s0", roomEvents: [:]))
    }
    func syncRoom(roomId: String, since: String?) async throws(MatrixClientFailure) -> MatrixSyncBatch {
        throw .accessEnded
    }
    func backfillRoomMessages(roomId: String, fromToken: String, limit: Int,
                              allowsSignInPrompt: Bool) async throws(MatrixClientFailure) -> [MatrixRawTimelineEvent] { [] }
    func sendMessage(roomId: String, transactionId: String, body: String, replyToEventId: String?,
                     attachments: [AttachmentMetadataRef]) async throws(MatrixClientFailure) -> String { throw .forbidden }
    func editMessage(roomId: String, transactionId: String, targetEventId: String,
                     newBody: String) async throws(MatrixClientFailure) -> String { throw .forbidden }
    func redactEvent(roomId: String, transactionId: String, targetEventId: String) async throws(MatrixClientFailure) -> String {
        throw .forbidden
    }
    func sendReaction(roomId: String, transactionId: String, targetEventId: String,
                      emojiKey: String) async throws(MatrixClientFailure) -> String { throw .forbidden }
    func uploadAttachment(organisationId: String, channelId: String,
                          payload: AttachmentUploadPayload) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        throw .forbidden
    }
}

/// The vault's Keychain items, counting writes; one load can be held (inside the vault lock) until released.
private final class HeldVaultItems: @unchecked Sendable {
    private let lock = NSLock()
    private var stores: [String: InMemoryTokenStore] = [:]
    private var writes = 0
    private var armed = false
    private var holding = false
    private var sealsStarted = 0
    private let released = DispatchSemaphore(value: 0)

    private var reads = 0
    private var onNextSeal: (() -> Void)?
    private var wipeCount = 0
    private var failSkips: Int?
    private var failures = 0
    private var entryReads = 0

    /// Whole-vault wipes (`retireAndWipe(issuer: nil)`).
    var wipes: Int { lock.withLock { wipeCount } }
    /// Issuer-entry reads (each vault open or seal reads its issuer's entry once).
    var issuerEntryReads: Int { lock.withLock { entryReads } }
    /// Issuer-entry reads made to fail.
    var failedLoads: Int { lock.withLock { failures } }
    /// The issuer-entry read after the next `skipping` ones fails once (a locked Keychain).
    func failEntryLoad(skipping: Int) { lock.withLock { failSkips = skipping } }
    fileprivate func loadFails(_ name: String) -> Bool {
        lock.withLock {
            guard !name.hasPrefix("key-") else { return false }
            entryReads += 1
            guard let skips = failSkips else { return false }
            guard skips == 0 else { failSkips = skips - 1; return false }
            failSkips = nil
            failures += 1
            return true
        }
    }

    var saves: Int { lock.withLock { writes } }
    var loads: Int { lock.withLock { reads } }
    /// Seals started (each told before it waits for the vault lock).
    var seals: Int { lock.withLock { sealsStarted } }
    func sealStarted() {
        let action: (() -> Void)? = lock.withLock {
            sealsStarted += 1
            defer { onNextSeal = nil }
            return onNextSeal
        }
        action?()
    }
    /// Runs `action` as the next seal starts, before it waits for the vault lock.
    func atNextSeal(_ action: @escaping () -> Void) { lock.withLock { onNextSeal = action } }
    var isHolding: Bool { lock.withLock { holding } }
    func holdNextLoad() { lock.withLock { armed = true } }
    func releaseHeldLoad() { released.signal() }

    func item(_ name: String) -> any TokenStore {
        let inner: InMemoryTokenStore = lock.withLock {
            if let store = stores[name] { return store }
            let store = InMemoryTokenStore()
            stores[name] = store
            return store
        }
        return HeldVaultItem(name: name, inner: inner, owner: self)
    }

    private var wipeFailures = 0
    struct WipeRefused: Error {}
    /// The next `count` whole-vault wipes throw (a locked Keychain) and remove nothing.
    func failWipes(_ count: Int) { lock.withLock { wipeFailures = count } }
    private var onNextWipe: (() -> Void)?
    /// Runs `action` as the next whole-vault wipe starts.
    func atNextWipe(_ action: @escaping () -> Void) { lock.withLock { onNextWipe = action } }
    func wipe() throws {
        let action: (() -> Void)? = lock.withLock { defer { onNextWipe = nil }; return onNextWipe }
        action?()
        try lock.withLock {
            if wipeFailures > 0 { wipeFailures -= 1; throw WipeRefused() }
            wipeCount += 1; stores.removeAll()
        }
    }

    /// Every item's bytes, by name.
    func snapshot() -> [String: Data] {
        let current = lock.withLock { stores }
        return current.compactMapValues { try? $0.load() }
    }

    /// Every issuer key is replaced: each row sealed under the old key no longer opens.
    func replaceIssuerKeys() {
        let current = lock.withLock { stores }
        for (name, store) in current where name.hasPrefix("key-") { try? store.save(Data(repeating: 0x5A, count: 32)) }
    }

    fileprivate func willLoad() {
        let hold: Bool = lock.withLock {
            reads += 1
            guard armed else { return false }
            armed = false; holding = true
            return true
        }
        guard hold else { return }
        _ = released.wait(timeout: .now() + 5)
        lock.withLock { holding = false }
    }

    fileprivate func didSave() { lock.withLock { writes += 1 } }
}

private final class HeldVaultItem: TokenStore, @unchecked Sendable {
    private let name: String
    private let inner: InMemoryTokenStore
    private let owner: HeldVaultItems
    init(name: String, inner: InMemoryTokenStore, owner: HeldVaultItems) {
        self.name = name; self.inner = inner; self.owner = owner
    }
    func load() throws(TokenStoreFailure) -> Data? {
        owner.willLoad()
        if owner.loadFails(name) { throw .keychain(errSecInteractionNotAllowed) }
        return try inner.load()
    }
    func save(_ data: Data) throws(TokenStoreFailure) {
        try inner.save(data)
        owner.didSave()
    }
    func wipe() throws(TokenStoreFailure) { try inner.wipe() }
}

/// A loaded room whose next sync is limited and whose backfill meets an exchange `403`.
private final class BackfillAccessEndedTransport: ChannelConversationTransport, @unchecked Sendable {
    let ownUserId = "@6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f:atelier.kodera.test"
    private let room = "!general:atelier.kodera.test"

    private func batch(_ next: String, limited: Bool) -> MatrixSyncBatch {
        var batch = MatrixSyncBatch(nextBatch: next, roomDeltas: [room: MatrixRoomSyncDelta(
            events: [], limited: limited, prevBatch: limited ? "p1" : nil)])
        batch.plaintextAllowedRooms = [room]
        return batch
    }

    func bootstrapRoom(organisationId: String, channelId: String) async throws(MatrixClientFailure) -> (roomId: String, initialBatch: MatrixSyncBatch) {
        (room, batch("s0", limited: false))
    }
    func syncRoom(roomId: String, since: String?) async throws(MatrixClientFailure) -> MatrixSyncBatch {
        batch("s1", limited: true)
    }
    func backfillRoomMessages(roomId: String, fromToken: String, limit: Int,
                              allowsSignInPrompt: Bool) async throws(MatrixClientFailure) -> [MatrixRawTimelineEvent] {
        throw .accessEnded
    }
    func sendMessage(roomId: String, transactionId: String, body: String, replyToEventId: String?,
                     attachments: [AttachmentMetadataRef]) async throws(MatrixClientFailure) -> String { throw .forbidden }
    func editMessage(roomId: String, transactionId: String, targetEventId: String,
                     newBody: String) async throws(MatrixClientFailure) -> String { throw .forbidden }
    func redactEvent(roomId: String, transactionId: String, targetEventId: String) async throws(MatrixClientFailure) -> String {
        throw .forbidden
    }
    func sendReaction(roomId: String, transactionId: String, targetEventId: String,
                      emojiKey: String) async throws(MatrixClientFailure) -> String { throw .forbidden }
    func uploadAttachment(organisationId: String, channelId: String,
                          payload: AttachmentUploadPayload) async throws(MatrixClientFailure) -> AttachmentMetadataRef {
        throw .forbidden
    }
}

/// The vault's Keychain items, whose writes can be made to fail.
private final class FlakyVaultItems: @unchecked Sendable {
    private let lock = NSLock()
    private var stores: [String: FlakyVaultItem] = [:]
    private var failing = false
    private var failingWipes = false
    var failSaves: Bool {
        get { lock.withLock { failing } }
        set { lock.withLock { failing = newValue } }
    }
    var failWipes: Bool {
        get { lock.withLock { failingWipes } }
        set { lock.withLock { failingWipes = newValue } }
    }

    private var afterEntrySave: (() -> Void)?
    private var atEntryLoad: (() -> Void)?
    /// Runs `hook` once, as the next issuer-entry read returns (inside the vault lock).
    func atNextEntryLoad(_ hook: @escaping () -> Void) { lock.withLock { atEntryLoad = hook } }
    fileprivate func entryLoaded(_ name: String) {
        guard !name.hasPrefix("key-") else { return }
        let hook: (() -> Void)? = lock.withLock { defer { atEntryLoad = nil }; return atEntryLoad }
        hook?()
    }
    /// Runs `hook` once, right after the next issuer-entry write (inside the vault lock).
    func atNextEntrySave(_ hook: @escaping () -> Void) { lock.withLock { afterEntrySave = hook } }
    fileprivate func entrySaved(_ name: String) {
        guard !name.hasPrefix("key-") else { return }
        let hook: (() -> Void)? = lock.withLock { defer { afterEntrySave = nil }; return afterEntrySave }
        hook?()
    }

    func item(_ name: String) -> any TokenStore {
        lock.withLock {
            if let store = stores[name] { return store }
            let store = FlakyVaultItem(failing: { [unowned self] in self.failSaves },
                                       failingWipes: { [unowned self] in self.failWipes },
                                       saved: { [unowned self] in self.entrySaved(name) },
                                       loaded: { [unowned self] in self.entryLoaded(name) })
            stores[name] = store
            return store
        }
    }

    func wipe() { lock.withLock { stores.removeAll() } }
}

private final class FlakyVaultItem: TokenStore, @unchecked Sendable {
    private let inner = InMemoryTokenStore()
    private let failing: @Sendable () -> Bool
    private let failingWipes: @Sendable () -> Bool
    private let saved: @Sendable () -> Void
    private let loaded: @Sendable () -> Void
    init(failing: @escaping @Sendable () -> Bool, failingWipes: @escaping @Sendable () -> Bool,
         saved: @escaping @Sendable () -> Void = {}, loaded: @escaping @Sendable () -> Void = {}) {
        self.failing = failing
        self.failingWipes = failingWipes
        self.saved = saved
        self.loaded = loaded
    }
    func load() throws(TokenStoreFailure) -> Data? {
        let data = try inner.load()
        loaded()
        return data
    }
    func save(_ data: Data) throws(TokenStoreFailure) {
        guard !failing() else { throw .keychain(errSecInteractionNotAllowed) }
        try inner.save(data)
        saved()
    }
    func wipe() throws(TokenStoreFailure) {
        guard !failingWipes() else { throw .keychain(errSecInteractionNotAllowed) }
        try inner.wipe()
    }
}

/// A pending-removal record kept in memory, whose writes can be made to fail, block, and run a hook first.
private final class ScriptedEndedStore: MatrixAccessEndedStore, @unchecked Sendable {
    struct Unavailable: Error {}
    private let lock = NSLock()
    private var keys: Set<String> = []
    private var failing = false
    private var failuresLeft = 0
    private var onNextSave: (@Sendable () -> Void)?
    private var armedHold = false
    private var holding = false
    private var timedOut = false
    private let released = DispatchSemaphore(value: 0)
    /// Every write fails while this is set.
    var failsSaves: Bool {
        get { lock.withLock { failing } }
        set { lock.withLock { failing = newValue } }
    }
    var isHolding: Bool { lock.withLock { holding } }
    var didTimeOut: Bool { lock.withLock { timedOut } }
    func holdNextSave() { lock.withLock { armedHold = true; timedOut = false } }
    func releaseHeldSave() { released.signal() }
    /// The next `count` writes fail.
    func failNextSaves(_ count: Int) { lock.withLock { failuresLeft = count } }
    /// Runs `hook` as the next write starts.
    func atNextSave(_ hook: @escaping @Sendable () -> Void) { lock.withLock { onNextSave = hook } }
    func load() throws -> Set<String> { lock.withLock { keys } }
    func save(_ keys: Set<String>) throws {
        let (hook, fails, shouldHold): ((@Sendable () -> Void)?, Bool, Bool) = lock.withLock {
            defer { onNextSave = nil }
            var fails = failing
            if failuresLeft > 0 { failuresLeft -= 1; fails = true }
            let hold = armedHold
            if hold { armedHold = false; holding = true }
            return (onNextSave, fails, hold)
        }
        if shouldHold {
            let result = released.wait(timeout: .now() + 5)
            lock.withLock {
                holding = false
                if result == .timedOut { timedOut = true }
            }
        }
        hook?()
        if fails { throw Unavailable() }
        lock.withLock { self.keys = keys }
    }
}

// MARK: Fakes

actor ExchangeAppBackend: AuthorizationBackend {
    let subject: String
    /// The provider refuses every refresh: the stored grant is no longer usable.
    let refusesRefresh: Bool
    private let beforeAuthorize: (@Sendable (AdmittedIssuer) async -> Void)?
    private let beforeForcedRefresh: (@Sendable () async -> Void)?
    private(set) var forcedIDTokens = 0
    private(set) var revocations = 0
    init(subject: String, refusesRefresh: Bool = false,
         beforeAuthorize: (@Sendable (AdmittedIssuer) async -> Void)? = nil,
         beforeForcedRefresh: (@Sendable () async -> Void)? = nil) {
        self.subject = subject
        self.refusesRefresh = refusesRefresh
        self.beforeAuthorize = beforeAuthorize
        self.beforeForcedRefresh = beforeForcedRefresh
    }

    func authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) async throws(BackendFailure) -> StoredGrant {
        await beforeAuthorize?(issuer)
        return StoredGrant(issuer: issuer.issuer, archive: Data("grant".utf8), subject: subject)
    }

    func freshAccessToken(grant: StoredGrant, forceRefresh: Bool) async throws(BackendFailure) -> FreshToken {
        if refusesRefresh { throw .refused }
        guard forceRefresh else { return FreshToken(accessToken: "core-token", grant: grant) }
        await beforeForcedRefresh?()
        forcedIDTokens += 1
        return FreshToken(accessToken: "core-token", grant: grant, idToken: "id-\(forcedIDTokens)")
    }

    func revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) async { revocations += 1 }

    nonisolated func authenticatedSubject(for grant: StoredGrant) -> String? { grant.subject ?? subject }
}

/// The OIDC grant's Keychain item; while `refusesWipe`, its deletion fails and the copy stays.
final class WipeRefusingTokenStore: TokenStore, @unchecked Sendable {
    let inner = InMemoryTokenStore()
    private let lock = NSLock()
    private var refusing = false
    private var refusingRead = false
    var refusesWipe: Bool {
        get { lock.withLock { refusing } }
        set { lock.withLock { refusing = newValue } }
    }
    var refusesRead: Bool {
        get { lock.withLock { refusingRead } }
        set { lock.withLock { refusingRead = newValue } }
    }
    func load() throws(TokenStoreFailure) -> Data? {
        if refusesRead { throw .keychain(errSecInteractionNotAllowed) }
        return try inner.load()
    }
    func save(_ data: Data) throws(TokenStoreFailure) { try inner.save(data) }
    private var wipeCount = 0
    /// Deletions that went through.
    var wipes: Int { lock.withLock { wipeCount } }
    func wipe() throws(TokenStoreFailure) {
        if refusesWipe { throw .keychain(errSecInteractionNotAllowed) }
        try inner.wipe()
        lock.withLock { wipeCount += 1 }
    }
}

final class ExchangeAppCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0
    var value: Int { lock.withLock { count } }
    func increment() { lock.withLock { count += 1 } }
}

final class ExchangeAppScenario: @unchecked Sendable {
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
        /// A second organisation of the same realm, with a workspace and no tenant.
        var secondOrganisationId: String?
        /// The second organisation's own tenant (and a channel in its workspace); `nil`: no tenant.
        var secondTenantSlug: String?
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
    private var _refuseBackfill = false
    private var _tenantsStatus: Int?
    private var _tenantsOffline = false
    private var _retirementOffline = false
    private var _advertises = true
    private var _issueDistinctTokens = false
    private var _signOutStatus = 404
    private var _pushers: Set<String> = []
    private var _signOutBearers: [String] = []

    var pushes: Set<String> { lock.withLock { _pushers } }
    var signOutBearers: [String] { lock.withLock { _signOutBearers } }
    var retirementOffline: Bool {
        get { lock.withLock { _retirementOffline } }
        set { lock.withLock { _retirementOffline = newValue } }
    }
    var advertises: Bool {
        get { lock.withLock { _advertises } }
        set { lock.withLock { _advertises = newValue } }
    }
    var issueDistinctTokens: Bool {
        get { lock.withLock { _issueDistinctTokens } }
        set { lock.withLock { _issueDistinctTokens = newValue } }
    }
    var signOutStatus: Int {
        get { lock.withLock { _signOutStatus } }
        set { lock.withLock { _signOutStatus = newValue } }
    }
    func recordSignOut(bearer: String) {
        lock.withLock {
            _signOutBearers.append(bearer)
            if _signOutStatus == 204 {
                _pushers.removeAll()
                _revoked = true
            }
        }
    }
    func recordPusher(bearer: String) { lock.withLock { _ = _pushers.insert(bearer) } }
    func endPusher(bearer: String) { lock.withLock { _ = _pushers.remove(bearer) } }

    private var _failWorkspaceRead = false
    private var held = false
    private var pending: [@Sendable () -> Void] = []
    private var discoveryHeld = false
    private var pendingDiscovery: [@Sendable () -> Void] = []
    private var onExchange: (@Sendable () -> Void)?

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
    /// The next sync is limited, and its backfill (`/messages`) finds the session refused.
    func refuseBackfill() { lock.withLock { _refuseBackfill = true } }
    var refusesBackfill: Bool { lock.withLock { _refuseBackfill } }
    /// Core's tenants answer from now on (initially `options.tenantsStatus`).
    var tenantsStatus: Int { lock.withLock { _tenantsStatus ?? options.tenantsStatus } }
    func setTenantsStatus(_ status: Int) { lock.withLock { _tenantsStatus = status } }
    var tenantsOffline: Bool {
        get { lock.withLock { _tenantsOffline } }
        set { lock.withLock { _tenantsOffline = newValue } }
    }
    /// The next workspace read answers `503`.
    func failNextWorkspaceRead() { lock.withLock { _failWorkspaceRead = true } }
    func takeWorkspaceFailure() -> Bool { lock.withLock { defer { _failWorkspaceRead = false }; return _failWorkspaceRead } }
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
    private var _logoutBearers: [String] = []
    /// The Authorization header of every `/logout`.
    var logoutBearers: [String] { lock.withLock { _logoutBearers } }
    func recordLogout(_ bearer: String) { lock.withLock { _logoutBearers.append(bearer) } }
    func holdExchange() { lock.withLock { held = true } }
    /// Runs `answer` now, or once the exchange is released.
    func answerExchange(_ answer: @escaping @Sendable () -> Void) {
        let now: Bool = lock.withLock {
            if held { pending.append(answer); return false }
            return true
        }
        if now { answer() }
    }
    /// Runs `hook` as the next exchange request arrives, before it is answered.
    func atNextExchange(_ hook: @escaping @Sendable () -> Void) { lock.withLock { onExchange = hook } }
    func takeExchangeHook() -> (@Sendable () -> Void)? { lock.withLock { defer { onExchange = nil }; return onExchange } }
    /// Holds every `/.well-known/matrix/client` answer until `releaseDiscovery()`.
    func holdDiscovery() { lock.withLock { discoveryHeld = true } }
    var heldDiscoveries: Int { lock.withLock { pendingDiscovery.count } }
    func answerDiscovery(_ answer: @escaping @Sendable () -> Void) {
        let now: Bool = lock.withLock {
            if discoveryHeld { pendingDiscovery.append(answer); return false }
            return true
        }
        if now { answer() }
    }
    func releaseDiscovery() {
        let waiting: [@Sendable () -> Void] = lock.withLock {
            discoveryHeld = false
            defer { pendingDiscovery = [] }
            return pendingDiscovery
        }
        waiting.forEach { $0() }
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

final class ExchangeAppProtocol: URLProtocol, @unchecked Sendable {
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
        if path.hasSuffix("/tenants"), scenario.tenantsOffline {
            client?.urlProtocol(self, didFailWithError: URLError(.notConnectedToInternet))
            return
        }
        if path.hasPrefix("/_matrix/") { scenario.recordMatrix(host: host, bearer: bearer) }
        let server = scenario.server
        // Each homeserver's own room; Core requests never use it.
        let room = "!general:\(path.hasPrefix("/_matrix/") ? host : server)"
        let options = scenario.options
        let refused = scenario.issueDistinctTokens
            ? #"{"errcode":"M_UNKNOWN_TOKEN","error":"x"}"#
            : #"{"errcode":"M_UNKNOWN_TOKEN","error":"x","soft_logout":true}"#
        var status = 200
        var body = "{}"
        switch (method, path) {
        case ("GET", "/api/v1/me"):
            var memberships = [#"{"organisation":{"id":"\#(scenario.organisationId)","slug":"\#(options.organisationSlug)","name":"Atelier","realm":"atelier"},"role":"org_member","state":"active"}"#]
            if let second = options.secondOrganisationId {
                memberships.append(#"{"organisation":{"id":"\#(second)","slug":"annexe","name":"Annexe","realm":"atelier"},"role":"org_member","state":"active"}"#)
            }
            body = #"{"id":"22222222-2222-4222-8222-222222222222","email":"m@kodera.test","display_name":"M","organisations":[\#(memberships.joined(separator: ","))]}"#
        case ("GET", "/api/v1/organisations/\(scenario.organisationId)/workspace") where scenario.takeWorkspaceFailure():
            status = 503
            body = #"{"type":"https://kodera.io/problems/unavailable","title":"x","status":503,"request_id":"r1"}"#
        case ("GET", "/api/v1/organisations/\(scenario.organisationId)/workspace"):
            body = #"{"organisation_id":"\#(scenario.organisationId)","state":"initialised","setup":{"state":"ready","reason":null},"can_initialise":false,"id":"99999999-9999-4999-8999-999999999999","categories":[{"id":"88888888-8888-4888-8888-888888888888","name":"General","template_key":null,"channels":[{"id":"33333333-3333-4333-8333-333333333333","kind":"text","name":"general","template_key":"general","topic":"","lifecycle":"active","room_state":"ready","is_confidential":false}]}],"uncategorised_channels":[]}"#
        case ("GET", _) where options.secondOrganisationId.map { path == "/api/v1/organisations/\($0)/workspace" } ?? false:
            let second = options.secondOrganisationId ?? ""
            let channels = options.secondTenantSlug == nil ? "" : #"{"id":"34343434-3434-4343-8343-343434343434","kind":"text","name":"annexe","template_key":null,"topic":"","lifecycle":"active","room_state":"ready","is_confidential":false}"#
            body = #"{"organisation_id":"\#(second)","state":"initialised","setup":{"state":"ready","reason":null},"can_initialise":false,"id":"77777777-7777-4777-8777-777777777777","categories":[],"uncategorised_channels":[\#(channels)]}"#
        case ("GET", _) where options.secondOrganisationId.map { path == "/api/v1/organisations/\($0)/tenants" } ?? false:
            if let slug = options.secondTenantSlug {
                body = #"{"data":[{"id":"45454545-4545-4545-8545-454545454545","slug":"\#(slug)","status":"active","created_at":"2026-06-01T00:00:00Z","matrix_session_exchange":true,"matrix_session_exchange_url":"https://\#(slug).kodera.test/_kodera/matrix/session"}],"has_more":false,"next_cursor":null}"#
            } else {
                body = #"{"data":[],"has_more":false,"next_cursor":null}"#
            }
        case ("GET", "/api/v1/organisations/\(scenario.organisationId)/tenants"):
            let query = url.query ?? ""
            scenario.recordTenants(query: query)
            status = scenario.tenantsStatus
            let advertised: String
            switch options.exchangeURL {
            case .valid: advertised = scenario.advertises ? #""https://\#(server)/_kodera/matrix/session""# : "null"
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
            // Each homeserver issues its own member and token; the first tenant's stays `mat_exchanged`.
            let base = host == server ? "exchanged" : String(host.prefix { $0 != "." })
            let token = scenario.issueDistinctTokens ? "\(base)-\(scenario.exchangeBodies.count)" : base
            let answer = status == 200
                ? #"{"user_id":"@\#(scenario.subject):\#(host)","device_id":"KDRABCDEFGHIJKLMNOPQRSTUVWXYZ","access_token":"mat_\#(token)","refresh_token":"mar_\#(token)","expires_in_ms":300000}"#
                : #"{"type":"https://kodera.io/problems/x","title":"x","status":\#(status),"request_id":"r1"}"#
            let headers = status == 429 || status == 503 ? ["Retry-After": "1"] : [:]
            let reply = Reply(protocol: self, url: url, status: status, body: Data(answer.utf8), headers: headers)
            scenario.takeExchangeHook()?()
            scenario.answerExchange { reply.send() }
            return
        case ("GET", "/.well-known/matrix/client"):
            let reply = Reply(protocol: self, url: url, status: 404, body: Data("{}".utf8))
            scenario.answerDiscovery { reply.send() }
            return
        case ("POST", "/_matrix/client/v3/login"):
            body = #"{"user_id":"@\#(scenario.subject):\#(server)","access_token":"mat_sso","refresh_token":"mar_sso","device_id":"DEV1"}"#
        case ("POST", "/_matrix/client/v3/refresh"):
            if scenario.revoked { status = 401; body = refused } else { body = #"{"access_token":"mat_refreshed"}"# }
        case ("GET", _) where path.hasPrefix("/_matrix/client/v3/directory/room/"):
            if scenario.revoked && (bearer == "Bearer mat_exchanged" || bearer == "Bearer mat_exchanged-1") { status = 401; body = refused; break }
            body = #"{"room_id":"\#(room)"}"#
        case ("POST", _) where path.hasSuffix("/join"):
            if scenario.revoked && (bearer == "Bearer mat_exchanged" || bearer == "Bearer mat_exchanged-1") { status = 401; body = refused; break }
            body = #"{"room_id":"\#(room)"}"#
        case ("GET", "/_matrix/client/v3/sync"):
            scenario.recordSync(bearer ?? "")
            if scenario.revoked && (bearer == "Bearer mat_exchanged" || bearer == "Bearer mat_exchanged-1") { status = 401; body = refused; break }
            let timeline = scenario.refusesBackfill ? #""events":[],"limited":true,"prev_batch":"p1""# : #""events":[]"#
            body = #"{"next_batch":"s\#(scenario.syncBearers.count)","rooms":{"join":{"\#(room)":{"state":{"events":[]},"timeline":{\#(timeline)}}}}}"#
        case ("GET", _) where path.hasSuffix("/messages") && scenario.refusesBackfill:
            scenario.revokeExchangedSession()
            status = 401
            body = refused
        case ("POST", "/_kodera/matrix/session/sign-out"):
            if scenario.retirementOffline {
                client?.urlProtocol(self, didFailWithError: URLError(.notConnectedToInternet))
                return
            }
            scenario.recordSignOut(bearer: bearer ?? "")
            status = scenario.signOutStatus
        case ("POST", "/_matrix/client/v3/pushers/set"):
            if scenario.revoked && (bearer == "Bearer mat_exchanged" || bearer == "Bearer mat_exchanged-1") {
                status = 401
                body = refused
            } else {
                scenario.recordPusher(bearer: bearer ?? "")
            }
        case ("POST", "/_matrix/client/v3/logout"):
            if scenario.retirementOffline {
                client?.urlProtocol(self, didFailWithError: URLError(.notConnectedToInternet))
                return
            }
            scenario.recordLogout(bearer ?? "")
            scenario.endPusher(bearer: bearer ?? "")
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

private final class DefaultsSnapshot: @unchecked Sendable {
    private let lock = NSLock()
    private var captured: [String: Bool]?
    var values: [String: Bool]? { lock.withLock { captured } }
    func capture(_ pairs: [(String, Bool)]) { lock.withLock { captured = Dictionary(uniqueKeysWithValues: pairs) } }
}
