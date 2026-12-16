import Foundation
import XCTest
import KoderaDomain
@testable import Kodera
@testable import KoderaAuth
@testable import KoderaClient

@MainActor
final class SessionP24aHardeningTests: XCTestCase {
    private var off: MatrixSessionExchangeWiring {
        MatrixSessionExchangeWiring(isEnabled: false, interactiveFallbackAvailable: false)
    }

    private var on: MatrixSessionExchangeWiring {
        MatrixSessionExchangeWiring(isEnabled: true, interactiveFallbackAvailable: false, sleep: { _ in }, unit: { 0 })
    }

    func testOpenChannelRequiresReadySetupEvenWithALoadedMemberAndCurrentChannel() async throws {
        let channels = OrganisationChannelsLoader()
        let harness = try await MatrixExchangeAppFixture.open(self, off, channels: channels)
        guard case let .loaded(snapshot) = harness.model.workspace else { return XCTFail("workspace missing") }
        let channel = try XCTUnwrap(snapshot.categories.first?.channels.first)
        for setup in [WorkspaceSetupState.pending, .running, .failed] {
            let blocked = WorkspaceSnapshot(organisationId: snapshot.organisationId, state: snapshot.state,
                setup: WorkspaceSetup(state: setup, reason: nil), canInitialise: snapshot.canInitialise,
                id: snapshot.id, categories: snapshot.categories, uncategorisedChannels: snapshot.uncategorisedChannels)
            var state = channels.state
            state.workspace = .loaded(blocked)
            state.presentationWorkspace = blocked
            channels.onChange(state)
            guard case .loaded = harness.model.member else { return XCTFail("member missing") }
            XCTAssertEqual(harness.model.workspace, .loaded(blocked))
            harness.model.openChannel(channel, organisationId: snapshot.organisationId)
            XCTAssertNil(harness.model.activeConversation, "setup: \(setup)")
        }
        // The same current row becomes usable when setup is ready.
        channels.onChange(channels.state)
        harness.model.openChannel(channel, organisationId: snapshot.organisationId)
        XCTAssertNotNil(harness.model.activeConversation)
    }

    private func withWorkspaceNotice() async throws -> MatrixExchangeAppFixture.Harness {
        let harness = try await MatrixExchangeAppFixture.open(self, on,
            .init(secondOrganisationId: "22222222-2222-4222-8222-222222222222", secondTenantSlug: "atelier"),
            organisationId: MatrixExchangeAppFixture.orgId)
        try await MatrixExchangeAppFixture.wait("workspace ready") { harness.model.workspaceMessages == .synced }
        harness.model.signOutWorkspace()
        try await MatrixExchangeAppFixture.wait("workspace sign-out notice") {
            harness.model.workspaceSignOutNotice == "session.workspace_sign_out_shared"
        }
        return harness
    }

    func testGlobalSignOutClearsWorkspaceNoticeBeforeTheNextSignIn() async throws {
        let harness = try await withWorkspaceNotice()
        harness.model.signOut()
        XCTAssertNil(harness.model.workspaceSignOutNotice)
        await harness.model.signOutTask?.value
        XCTAssertEqual(harness.model.phase, .signedOut)
        XCTAssertNil(harness.model.workspaceSignOutNotice)
        harness.model.signIn(issuer: MatrixExchangeAppFixture.issuer)
        await harness.model.signInTask?.value
        guard case .signedIn = harness.model.phase else { return XCTFail("new session missing") }
        XCTAssertNil(harness.model.workspaceSignOutNotice)
    }

    func testServiceSessionEndClearsWorkspaceNotice() async throws {
        let harness = try await withWorkspaceNotice()
        try await harness.service.signOut()
        try await MatrixExchangeAppFixture.wait("session-end notice cleanup") {
            harness.model.workspaceSignOutNotice == nil
        }
    }

    func testAccessEndedHasNoRetryActionAndKeepsTheCoreSession() async throws {
        let harness = try await MatrixExchangeAppFixture.open(self, on, .init(exchangeStatuses: [403]))
        try await MatrixExchangeAppFixture.wait("workspace access ends") {
            harness.model.workspaceMessages == .failed(.accessEnded)
        }
        guard case let .loaded(snapshot) = harness.model.workspace else { return XCTFail("workspace missing") }
        let channel = try XCTUnwrap(snapshot.categories.first?.channels.first)
        harness.model.openChannel(channel, organisationId: snapshot.organisationId)
        let conversation = try XCTUnwrap(harness.model.activeConversation)
        _ = await conversation.bootstrap()
        XCTAssertTrue(conversation.accessEnded)
        XCTAssertEqual(conversation.timelinePlaceholder, .failed)
        XCTAssertEqual(conversation.loadNotice.textKey, "messages.access_ended")
        XCTAssertNil(conversation.loadNotice.actionKey)
        XCTAssertNil(conversation.channelStatusActionKey)
        guard case .signedIn = harness.model.phase else { return XCTFail("Core session ended") }
        // Explicit callers retain the reload entry point even though the terminal UI has no retry.
        conversation.reload()
        try await MatrixExchangeAppFixture.wait("programmatic reload settles") {
            !conversation.isSyncLoopRunning && conversation.loadFailed
        }
        XCTAssertNil(conversation.loadNotice.actionKey)
    }

    func testBrokerDepartureRemovesRemotePeerAndScrubsLocallyObservedMetadata() throws {
        let session = VoluntaryProximityRadioSession(gattDriver: HardeningGattDriver(), bonjourDriver: HardeningBonjourDriver())
        let now: UInt64 = 1_800_000
        let organisation = "01950000-0000-7000-8000-0000000000a1"
        let key = Data((1...32).map(UInt8.init))
        try session.provision(organisationId: organisation, workspaceMasterKey: key, deviceSeed: Data((33...64).map(UInt8.init)))
        try session.grantForegroundConsent()
        try session.startVoluntarySession(nowUnixSeconds: now)
        defer { session.leaveProximity() }
        let token = try EphemeralHkdfTokenCodec.mint(organisationId: organisation, workspaceMasterKey: key,
            deviceSeed: Data((65...96).map(UInt8.init)), nowUnixSeconds: now)
        let local = try session.ingestBleObservation(tokenData: token.raw, rssiDbm: -48, nowUnixSeconds: now)
        let remote = ProximityBrokerPeer(handle: "carol", statusNote: "Meeting", rollingPseudonym: "0123456789abcdef",
            transport: "ble", distanceBand: "near", expiresInSeconds: 900, expiresAt: now + 900)
        let observed = ProximityBrokerPeer(handle: "bob", statusNote: "Coffee", rollingPseudonym: local.id,
            transport: "ble", distanceBand: "ambient", expiresInSeconds: 900, expiresAt: now + 900)
        session.mergeBrokerPeers([remote, observed], nowUnixSeconds: now, reconcileRoster: true)
        session.mergeBrokerPeers([], nowUnixSeconds: now + 1, reconcileRoster: false)
        XCTAssertEqual(session.peers.count, 2)
        session.mergeBrokerPeers([], nowUnixSeconds: now + 2, reconcileRoster: true)
        XCTAssertEqual(session.peers, [local])
        XCTAssertEqual(session.observedTokens.first?.beaconTokenHex, token.tokenHex)
    }
}

@MainActor
private final class HardeningGattDriver: ProximityGattRadioDriver {
    var onPeerTokenObserved: (@MainActor (Data, Int) -> Void)?
    func startAdvertisingAndScanning(ephemeralToken: Data) throws {}
    func stopAll() {}
}

@MainActor
private final class HardeningBonjourDriver: ProximityBonjourLanDriver {
    var onPeerTxtObserved: (@MainActor ([String: String]) -> Void)?
    func startAdvertisingAndBrowsing(txtRecord: [String: String], quicPort: UInt16) throws {}
    func stopAll() {}
}
