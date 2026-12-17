import CallKit
import Foundation
import SwiftUI
import XCTest
@testable import KoderaAuth
import KoderaDomain
@testable import Kodera
@testable import KoderaClient

@MainActor
final class VoiceCallSessionAppTests: XCTestCase {
    private let orgId = "11111111-1111-4111-8111-111111111111"
    private let secondOrgId = "11111111-1111-4111-8111-111111111112"
    private let textChannelId = "22222222-2222-4222-8222-222222222222"
    private let voiceChannelId = "22222222-2222-4222-8222-222222222224"
    private let confidentialVoiceChannelId = "22222222-2222-4222-8222-222222222225"

    private var textChannel: WorkspaceChannel {
        WorkspaceChannel(
            id: textChannelId,
            kind: .text,
            name: "general",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: false
        )
    }

    private var voiceChannel: WorkspaceChannel {
        WorkspaceChannel(
            id: voiceChannelId,
            kind: .audio,
            name: "office-hours",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: false
        )
    }

    private var confidentialVoiceChannel: WorkspaceChannel {
        WorkspaceChannel(
            id: confidentialVoiceChannelId,
            kind: .audio,
            name: "board-secret",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: true
        )
    }

    func testActiveVoiceCallSurvivesChannelSwitchTabSwitchAndBackgroundingAndEndsOnSignOut() async throws {
        let engine = AppTestVoiceMediaEngine()
        let bridge = AppTestVoiceSystemBridge()
        let (session, cleanup) = try await makeLoadedSession(
            engine: engine,
            bridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-app-test", listenOnly: false)
            }
        )
        defer { cleanup() }

        session.enterVoiceChannel(voiceChannel, organisationId: orgId)
        try await waitUntil { session.voiceCallSession.phase == .connected }

        XCTAssertEqual(session.voiceCallSession.target?.channelId, voiceChannelId)
        XCTAssertEqual(bridge.outgoingStarts.count, 1)
        XCTAssertTrue(session.isPresentingVoiceCallSheet)

        // Survives opening and closing a text channel.
        session.openChannel(textChannel, organisationId: orgId)
        XCTAssertNotNil(session.activeConversation)
        XCTAssertEqual(session.voiceCallSession.phase, .connected)
        XCTAssertEqual(engine.disconnectCount, 0)

        session.closeChannel()
        XCTAssertNil(session.activeConversation)
        XCTAssertEqual(session.voiceCallSession.phase, .connected)
        XCTAssertEqual(engine.disconnectCount, 0)

        // Survives tab switches.
        session.router.tab = .aroundMe
        session.router.tab = .you
        session.router.tab = .channels
        XCTAssertEqual(session.voiceCallSession.phase, .connected)
        XCTAssertEqual(engine.disconnectCount, 0)

        // Survives backgrounding (CallKit + UIBackgroundModes audio).
        session.handleScenePhase(.background)
        XCTAssertEqual(session.voiceCallSession.phase, .connected)
        XCTAssertEqual(engine.disconnectCount, 0)

        // Disconnects cleanly on sign-out.
        session.signOut()
        try await waitUntil { !session.voiceCallSession.isActive && engine.disconnectCount >= 1 }
        XCTAssertEqual(session.voiceCallSession.phase, .idle)
        XCTAssertFalse(session.isPresentingVoiceCallSheet)

        await session.stopForTeardown()
    }

    func testConfidentialVoiceRefusesInUIAndOnServerE2eeRequired() async throws {
        let engine = AppTestVoiceMediaEngine()
        let bridge = AppTestVoiceSystemBridge()
        var grantCalls = 0
        let (session, cleanup) = try await makeLoadedSession(
            engine: engine,
            bridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                grantCalls += 1
                throw .confidentialVoiceUnavailable
            }
        )
        defer { cleanup() }

        // 1. UI-level confidential voice channel refusal: never hits token provider.
        session.enterVoiceChannel(confidentialVoiceChannel, organisationId: orgId)
        XCTAssertEqual(grantCalls, 0)
        XCTAssertEqual(session.voiceCallSession.phase, .idle)
        XCTAssertFalse(session.isPresentingVoiceCallSheet)
        XCTAssertEqual(
            session.confidentialUnsupportedPrompt,
            AppSessionModel.ConfidentialUnsupportedPrompt(
                reason: .confidentialCalls,
                channelName: confidentialVoiceChannel.name
            )
        )
        session.confidentialUnsupportedPrompt = nil

        // 2. Server-level e2ee_required == true refusal: aborts before media connect and shows D-G5 sheet.
        session.enterVoiceChannel(voiceChannel, organisationId: orgId)
        try await waitUntil { session.confidentialUnsupportedPrompt != nil }
        XCTAssertEqual(grantCalls, 1)
        XCTAssertTrue(engine.connectCalls.isEmpty)
        XCTAssertFalse(session.voiceCallSession.isActive)
        XCTAssertFalse(session.isPresentingVoiceCallSheet)
        XCTAssertEqual(
            session.confidentialUnsupportedPrompt,
            AppSessionModel.ConfidentialUnsupportedPrompt(
                reason: .confidentialCalls,
                channelName: voiceChannel.name
            )
        )

        await session.stopForTeardown()
    }

    func testVoiceCallDisconnectsOnWorkspaceSwitch() async throws {
        let engine = AppTestVoiceMediaEngine()
        let bridge = AppTestVoiceSystemBridge()
        let loader = OrganisationChannelsLoader()
        let (session, cleanup) = try await makeLoadedSession(
            channels: loader,
            engine: engine,
            bridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-org1", listenOnly: false)
            }
        )
        defer { cleanup() }

        session.enterVoiceChannel(voiceChannel, organisationId: orgId)
        try await waitUntil { session.voiceCallSession.phase == .connected }

        loader.selectOrganisation(id: secondOrgId)
        try await waitUntil { !session.voiceCallSession.isActive && engine.disconnectCount >= 1 }
        XCTAssertEqual(session.voiceCallSession.phase, .idle)

        await session.stopForTeardown()
    }

    func testUnclassifiedVoiceChannelRefusedFailClosedAndLiveEncryptionDisconnectsActiveCall() async throws {
        let engine = AppTestVoiceMediaEngine()
        let bridge = AppTestVoiceSystemBridge()
        var grantCalls = 0
        let (session, cleanup) = try await makeLoadedSession(
            engine: engine,
            bridge: bridge,
            grantProvider: { (_: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                grantCalls += 1
                return RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-live-enc", listenOnly: false)
            }
        )
        defer { cleanup() }

        // 1. Unclassified (isConfidential == nil) voice channel MUST be refused fail-closed.
        let unclassifiedVoice = WorkspaceChannel(
            id: "22222222-2222-4222-8222-222222222229",
            kind: .audio,
            name: "unclassified-voice",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: nil
        )
        session.enterVoiceChannel(unclassifiedVoice, organisationId: orgId)
        XCTAssertEqual(grantCalls, 0)
        XCTAssertEqual(session.voiceCallSession.phase, .idle)
        XCTAssertEqual(
            session.confidentialUnsupportedPrompt,
            AppSessionModel.ConfidentialUnsupportedPrompt(
                reason: .confidentialCalls,
                channelName: unclassifiedVoice.name
            )
        )
        session.confidentialUnsupportedPrompt = nil

        // 2. Join ordinary voice channel, then observe live Matrix encryption -> immediate teardown!
        session.enterVoiceChannel(voiceChannel, organisationId: orgId)
        try await waitUntil { session.voiceCallSession.phase == .connected }
        XCTAssertEqual(grantCalls, 1)

        session.observeConfidentialAlgorithm("m.megolm.v1.aes-sha2", organisationId: orgId, channelId: voiceChannelId)
        try await waitUntil { !session.voiceCallSession.isActive && engine.disconnectCount >= 1 }
        XCTAssertEqual(session.voiceCallSession.phase, .ended)
        XCTAssertEqual(session.voiceCallSession.errorBanner, .confidentialVoiceUnavailable)

        await session.stopForTeardown()
    }

    func testVoiceCallKitSystemBridgeIgnoresStaleCallUUIDActions() async throws {
        var submittedTransactions: [CXTransaction] = []
        let bridge = VoiceCallKitSystemBridge(
            requestTransaction: { transaction, completion in
                submittedTransactions.append(transaction)
                completion(nil)
            },
            registerProviderDelegate: false
        )
        var received: [VoiceSystemCallAction] = []
        bridge.onAction = { action in
            received.append(action)
        }

        let activeUUID = UUID()
        let staleUUID = UUID()
        try await bridge.startOutgoingCall(callUUID: activeUUID, channelId: voiceChannelId, channelName: "office-hours")

        let dummyProvider = CXProvider(configuration: CXProviderConfiguration())
        defer { dummyProvider.invalidate() }

        // Stale UUID actions must be ignored (never forwarded to VoiceCallSession).
        bridge.provider(dummyProvider, perform: CXSetMutedCallAction(call: staleUUID, muted: true))
        bridge.provider(dummyProvider, perform: CXSetHeldCallAction(call: staleUUID, onHold: true))
        bridge.provider(dummyProvider, perform: CXEndCallAction(call: staleUUID))
        XCTAssertTrue(received.isEmpty)

        // Matching UUID system actions are forwarded cleanly.
        bridge.provider(dummyProvider, perform: CXSetMutedCallAction(call: activeUUID, muted: true))
        bridge.provider(dummyProvider, perform: CXSetHeldCallAction(call: activeUUID, onHold: true))

        // Rapid app-initiated unmute -> mute produces two distinct CXSetMutedCallAction UUIDs;
        // stale echo for the earlier unmute AND echo for the later mute are BOTH suppressed,
        // while a genuine system action (new UUID) with the same value still forwards!
        submittedTransactions.removeAll()
        bridge.reportMuted(callUUID: activeUUID, muted: false)
        bridge.reportMuted(callUUID: activeUUID, muted: true)
        let muteActions = submittedTransactions.flatMap(\.actions).compactMap { $0 as? CXSetMutedCallAction }
        XCTAssertEqual(muteActions.count, 2)
        guard muteActions.count == 2 else { return }
        XCTAssertEqual(muteActions[0].isMuted, false)
        XCTAssertEqual(muteActions[1].isMuted, true)

        bridge.provider(dummyProvider, perform: muteActions[0])
        bridge.provider(dummyProvider, perform: muteActions[1])
        XCTAssertEqual(received, [.setMuted(true), .setHeld(true)])

        // Self-requested hold echo is also suppressed by exact action UUID.
        submittedTransactions.removeAll()
        bridge.reportHeld(callUUID: activeUUID, held: false)
        let holdAction = try XCTUnwrap(submittedTransactions.flatMap(\.actions).compactMap { $0 as? CXSetHeldCallAction }.first)
        bridge.provider(dummyProvider, perform: holdAction)
        XCTAssertEqual(received, [.setMuted(true), .setHeld(true)])

        // A genuine system-originated unmute (fresh action UUID) is forwarded even after self echoes.
        bridge.provider(dummyProvider, perform: CXSetMutedCallAction(call: activeUUID, muted: false))
        XCTAssertEqual(received, [.setMuted(true), .setHeld(true), .setMuted(false)])

        // Locally initiated end keeps UUID recognized so CXEndCallAction fulfills cleanly without re-emitting endCall.
        bridge.reportEnded(callUUID: activeUUID, reason: .localEnded)
        let localEndAction = CXEndCallAction(call: activeUUID)
        bridge.provider(dummyProvider, perform: localEndAction)
        XCTAssertEqual(received, [.setMuted(true), .setHeld(true), .setMuted(false)])

        // Remote-triggered end on an active call forwards .endCall.
        let secondUUID = UUID()
        try await bridge.startOutgoingCall(callUUID: secondUUID, channelId: voiceChannelId, channelName: "office-hours")
        bridge.provider(dummyProvider, perform: CXEndCallAction(call: secondUUID))
        XCTAssertEqual(received, [.setMuted(true), .setHeld(true), .setMuted(false), .endCall])
    }

    func testVoiceCallBarMinimumHeightAndDurationFormatting() {
        XCTAssertGreaterThanOrEqual(VoiceCallBar.minimumHeight, 56)
        XCTAssertEqual(VoiceCallBar.formatDuration(0), "00:00")
        XCTAssertEqual(VoiceCallBar.formatDuration(75), "01:15")
        XCTAssertEqual(VoiceCallBar.formatDuration(3661), "1:01:01")
    }

    // MARK: - Test Harness

    private func makeLoadedSession(
        channels: OrganisationChannelsLoader = OrganisationChannelsLoader(),
        engine: AppTestVoiceMediaEngine,
        bridge: AppTestVoiceSystemBridge,
        grantProvider: @escaping VoiceCallSession.GrantProvider
    ) async throws -> (AppSessionModel, () -> Void) {
        let suite = "io.kodera.tests.voice.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.set(true, forKey: FirstLaunch.markerKey)
        defaults.set(true, forKey: "io.kodera.app.session.vault_installed")

        let memberJSON = """
        {
          "id": "11111111-2222-4333-8444-555555555555",
          "email": "alice@kodera.test",
          "display_name": "Alice",
          "organisations": [
            { "organisation": { "id": "\(orgId)", "slug": "org-1", "name": "Org 1", "realm": "community" }, "role": "org_owner", "state": "active" },
            { "organisation": { "id": "\(secondOrgId)", "slug": "org-2", "name": "Org 2", "realm": "community" }, "role": "member", "state": "active" }
          ]
        }
        """
        VoiceTestMeURLProtocol.setMemberBody(Data(memberJSON.utf8))

        let service = VoiceTestSignInService(
            session: Session(issuer: "https://auth.kodera.io/realms/community", realm: "community")
        )
        let config = AppConfiguration.read(
            { key in
                switch key {
                case "KoderaCoreOrigin": "https://core.kodera.test"
                case "KoderaIssuerOrigins": "https://auth.kodera.io"
                case "KoderaClientID": "kodera-ios"
                default: ""
                }
            },
            loopback: .refuse,
            admitsDevelopmentIssuer: false
        )

        let org1Snapshot = WorkspaceSnapshot(
            organisationId: orgId,
            state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false,
            id: "ws-1",
            categories: [],
            uncategorisedChannels: [textChannel, voiceChannel, confidentialVoiceChannel]
        )
        let org2Id = secondOrgId
        let session = AppSessionModel(
            configuration: config,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: channels,
            requesterFactory: { origin, policy, tokenService in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: tokenService,
                    protocolClass: VoiceTestMeURLProtocol.self,
                    timeout: 5
                )
            },
            fetchWorkspace: { requestedOrg in
                if requestedOrg == org2Id {
                    return .loaded(WorkspaceSnapshot(
                        organisationId: org2Id,
                        state: .initialised,
                        setup: WorkspaceSetup(state: .ready, reason: nil),
                        canInitialise: false,
                        id: "ws-2",
                        categories: [],
                        uncategorisedChannels: []
                    ))
                }
                return .loaded(org1Snapshot)
            },
            voiceMediaEngine: engine,
            voiceCallSystemBridge: bridge,
            voiceGrantProvider: grantProvider
        )
        session.handleScenePhase(.active)
        await session.start()
        try await waitUntil {
            if case .loaded = session.workspace { return true }
            return false
        }
        return (session, {
            VoiceTestMeURLProtocol.setMemberBody(nil)
            defaults.removePersistentDomain(forName: suite)
        })
    }

    private func waitUntil(
        timeoutSeconds: TimeInterval = 2.0,
        condition: @MainActor () async -> Bool
    ) async throws {
        let deadline = Date().addingTimeInterval(timeoutSeconds)
        while !(await condition()) {
            if Date() > deadline {
                XCTFail("Timed out waiting for condition")
                return
            }
            try await Task.sleep(nanoseconds: 10_000_000)
        }
    }
}

// MARK: - Test Doubles

@MainActor
private final class AppTestVoiceMediaEngine: VoiceMediaEngine {
    var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?
    var connectCalls: [(URL, String, Bool, Bool, Bool)] = []
    var disconnectCount = 0

    func connect(url: URL, token: String, listenOnly: Bool, startMuted: Bool, startHeld: Bool) async throws -> UUID {
        connectCalls.append((url, token, listenOnly, startMuted, startHeld))
        let local = VoiceParticipant(id: "@alice:community.kodera.example", displayName: "Alice", isLocal: true, isMuted: startMuted)
        onEvent?(.connected(participants: [local], localMuted: startMuted))
        return UUID()
    }

    func setMicrophoneEnabled(_ enabled: Bool) async throws {
        onEvent?(.localMuteChanged(!enabled))
    }

    func setAudioPaused(_ paused: Bool) async throws {}

    func disconnect(handle: UUID?) async {
        disconnectCount += 1
    }
}

@MainActor
private final class AppTestVoiceSystemBridge: VoiceCallSystemBridge {
    var onAction: (@MainActor (VoiceSystemCallAction) -> Void)?
    var currentRoute: VoiceAudioRoute = .speaker
    var availableRoutes: [VoiceAudioRoute] = [.speaker, .earpiece]
    var outgoingStarts: [(UUID, String, String)] = []

    func startOutgoingCall(callUUID: UUID, channelId: String, channelName: String) async throws {
        outgoingStarts.append((callUUID, channelId, channelName))
    }

    func reportConnecting(callUUID: UUID) {}
    func reportConnected(callUUID: UUID) {}
    func reportMuted(callUUID: UUID, muted: Bool) {}
    func reportHeld(callUUID: UUID, held: Bool) {}
    func reportEnded(callUUID: UUID, reason: VoiceSystemEndReason) {}
    func applyPreferredRoute(_ route: VoiceAudioRoute) { currentRoute = route }
    func applyDefaultVoiceRoute() { currentRoute = .speaker }
}

private final class VoiceTestMeURLProtocol: URLProtocol {
    private final class Registry: @unchecked Sendable {
        let lock = NSLock()
        var memberBody: Data?
    }
    private static let registry = Registry()

    static func setMemberBody(_ data: Data?) {
        registry.lock.withLock { registry.memberBody = data }
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        let body = Self.registry.lock.withLock { Self.registry.memberBody } ?? Data("{}".utf8)
        let response = HTTPURLResponse(
            url: request.url!,
            statusCode: 200,
            httpVersion: "HTTP/1.1",
            headerFields: ["Content-Type": "application/json"]
        )!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: body)
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

private actor VoiceTestSignInService: SignInService {
    private var current: Session?
    private var listeners: [@Sendable (SessionEnded) -> Void] = []

    init(session: Session) {
        self.current = session
    }

    func signIn(issuer: String) async throws(SignInFailure) -> Session {
        try await signIn(issuer: issuer, prompt: nil, attempt: SignInAttempt())
    }
    func signIn(issuer: String, prompt: AuthPrompt?) async throws(SignInFailure) -> Session {
        try await signIn(issuer: issuer, prompt: prompt, attempt: SignInAttempt())
    }
    func signIn(issuer: String, prompt: AuthPrompt?, attempt: SignInAttempt) async throws(SignInFailure) -> Session {
        if let current { return current }
        throw .cancelled
    }
    func cancelSignIn(_ attempt: SignInAttempt) async -> Bool { false }
    func restore() async -> Session? { current }
    func resume() async throws(SessionNotWiped) -> Session? { current }
    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        guard current != nil else { throw .signedOut }
        return AccessToken(value: "test-core-access-token", session: 1)
    }
    func signOut() async throws(SessionNotWiped) {
        current = nil
    }
    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {
        current = nil
    }
    func authenticatedSubject() async -> String? { "u-1" }
    func addSessionEndedListener(_ listener: @escaping @Sendable (SessionEnded) -> Void) async {
        listeners.append(listener)
    }
}
