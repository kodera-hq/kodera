import AVFAudio
import CallKit
import Foundation
import SwiftUI
import XCTest
@testable import KoderaAuth
import KoderaDomain
@testable import Kodera
@testable import KoderaClient

/// Dedicated test class for Track D Camera V1 app integration, video stage layout,
/// Picture-in-Picture privacy policy, and CallKit video bridge.
/// (Never add methods to `AppSessionModelTests`, which has a closed CI allowlist.)
@MainActor
final class VoiceCameraAppTests: XCTestCase {
    private let orgId = "11111111-1111-4111-8111-111111111111"
    private let voiceChannelId = "22222222-2222-4222-8222-222222222224"

    private var voiceChannel: WorkspaceChannel {
        WorkspaceChannel(
            id: voiceChannelId,
            kind: .audio,
            name: "video-standup",
            templateKey: nil,
            topic: "",
            lifecycle: .active,
            roomState: .ready,
            isConfidential: false
        )
    }

    func testVideoStageLayoutColumnsMirroringAndBoundedScreenShareZoom() {
        // Adaptive grid columns for 1, 2, 4, 6 tiles in portrait & landscape.
        XCTAssertEqual(VideoStageLayout.columns(feedCount: 1, isLandscape: false), 1)
        XCTAssertEqual(VideoStageLayout.columns(feedCount: 1, isLandscape: true), 1)
        XCTAssertEqual(VideoStageLayout.columns(feedCount: 2, isLandscape: false), 1)
        XCTAssertEqual(VideoStageLayout.columns(feedCount: 2, isLandscape: true), 2)
        XCTAssertEqual(VideoStageLayout.columns(feedCount: 4, isLandscape: false), 2)
        XCTAssertEqual(VideoStageLayout.columns(feedCount: 4, isLandscape: true), 2)
        XCTAssertEqual(VideoStageLayout.columns(feedCount: 6, isLandscape: false), 2)
        XCTAssertEqual(VideoStageLayout.columns(feedCount: 6, isLandscape: true), 3)

        // Grid-only mirroring for local front camera; spotlight and remote feeds are NEVER mirrored.
        let localFront = VoiceVideoFeed(
            key: "local-front",
            userId: "@me:example",
            displayName: "Me",
            source: .camera,
            isLocal: true,
            isMirrored: true
        )
        let localBack = VoiceVideoFeed(
            key: "local-back",
            userId: "@me:example",
            displayName: "Me",
            source: .camera,
            isLocal: true,
            isMirrored: false
        )
        let remoteCam = VoiceVideoFeed(
            key: "remote-cam",
            userId: "@alice:example",
            displayName: "Alice",
            source: .camera,
            isLocal: false,
            isMirrored: false
        )
        XCTAssertTrue(VideoStageLayout.shouldMirror(localFront, context: .grid))
        XCTAssertFalse(VideoStageLayout.shouldMirror(localFront, context: .spotlightMain))
        XCTAssertFalse(VideoStageLayout.shouldMirror(localFront, context: .spotlightThumbnail))
        XCTAssertFalse(VideoStageLayout.shouldMirror(localBack, context: .grid))
        XCTAssertFalse(VideoStageLayout.shouldMirror(remoteCam, context: .grid))

        // Bounded & accumulated pinch-to-zoom (1x..4x) and pan offset clamping.
        XCTAssertEqual(VideoStageLayout.clampedZoomScale(0.5), 1.0)
        XCTAssertEqual(VideoStageLayout.clampedZoomScale(2.5), 2.5)
        XCTAssertEqual(VideoStageLayout.clampedZoomScale(9.0), 4.0)
        // Second pinch accumulates from settled scale rather than snapping back to 1x.
        XCTAssertEqual(VideoStageLayout.accumulatedZoomScale(settled: 2.0, gestureValue: 1.5), 3.0)
        XCTAssertEqual(VideoStageLayout.accumulatedZoomScale(settled: 3.0, gestureValue: 2.0), 4.0)
        XCTAssertEqual(VideoStageLayout.accumulatedZoomScale(settled: 2.0, gestureValue: 0.4), 1.0)

        let container = CGSize(width: 320, height: 180)
        XCTAssertEqual(
            VideoStageLayout.clampedPanOffset(CGSize(width: 100, height: 100), scale: 1.0, containerSize: container),
            .zero
        )
        let clamped = VideoStageLayout.clampedPanOffset(
            CGSize(width: 500, height: -500),
            scale: 2.0,
            containerSize: container
        )
        XCTAssertEqual(clamped.width, 160)
        XCTAssertEqual(clamped.height, -90)
    }

    func testVoiceCallPiPPolicyEnforcesRemoteOnlyAndNeutralPlaceholder() {
        let localCam = VoiceVideoFeed(
            key: "local-cam",
            userId: "@me:example",
            displayName: "Me",
            source: .camera,
            isLocal: true,
            isMirrored: true
        )
        let remoteCam = VoiceVideoFeed(
            key: "remote-cam",
            userId: "@bob:example",
            displayName: "Bob",
            source: .camera,
            isLocal: false
        )
        let remoteScreen = VoiceVideoFeed(
            key: "remote-screen",
            userId: "@claire:example",
            displayName: "Claire",
            source: .screenShare,
            isLocal: false
        )

        // Inactive call never auto-starts PiP.
        XCTAssertFalse(VoiceCallPiPPolicy.shouldAutoStart(isCallActive: false, feeds: [remoteCam], pinnedFeedKey: nil))

        // Local-only camera NEVER auto-starts PiP.
        XCTAssertFalse(VoiceCallPiPPolicy.shouldAutoStart(isCallActive: true, feeds: [localCam], pinnedFeedKey: "local-cam"))
        XCTAssertNil(VoiceCallPiPPolicy.qualifyingFeed(isCallActive: true, feeds: [localCam], pinnedFeedKey: "local-cam"))

        // Remote screen share takes precedence unless a remote camera is explicitly pinned.
        XCTAssertTrue(VoiceCallPiPPolicy.shouldAutoStart(isCallActive: true, feeds: [localCam, remoteCam, remoteScreen], pinnedFeedKey: nil))
        XCTAssertEqual(
            VoiceCallPiPPolicy.qualifyingFeed(isCallActive: true, feeds: [localCam, remoteCam, remoteScreen], pinnedFeedKey: nil)?.key,
            "remote-screen"
        )
        XCTAssertEqual(
            VoiceCallPiPPolicy.qualifyingFeed(isCallActive: true, feeds: [localCam, remoteCam, remoteScreen], pinnedFeedKey: "remote-cam")?.key,
            "remote-cam"
        )

        // Neutral placeholder key is localized and carries no channel name.
        XCTAssertEqual(VoiceCallPiPPolicy.neutralPlaceholderKey, "voice.pip_placeholder")
        XCTAssertEqual(VoiceCallSheet.videoProblemKey(for: .cameraDenied), "voice.error_camera_denied")
        XCTAssertEqual(VoiceCallSheet.videoProblemKey(for: .cameraUnavailable), "voice.error_camera_unavailable")
        XCTAssertEqual(VoiceCallSheet.videoProblemKey(for: .cameraInUse), "voice.error_camera_in_use")
    }

    func testCallKitBridgePreservesEarpieceAcrossCameraModeTransitionsAndDoesNotCacheOnError() async throws {
        var appliedModes: [AVAudioSession.Mode] = []
        var appliedOverrides: [AVAudioSession.PortOverride] = []
        var failModeConfig = false

        let bridge = VoiceCallKitSystemBridge(
            requestTransaction: { _, completion in completion(nil) },
            registerProviderDelegate: false,
            configureAudioSession: { mode in
                if failModeConfig {
                    throw NSError(domain: NSOSStatusErrorDomain, code: -1)
                }
                appliedModes.append(mode)
            },
            overrideOutputPort: { port in
                appliedOverrides.append(port)
            }
        )
        let activeUUID = UUID()
        let staleUUID = UUID()
        try await bridge.startOutgoingCall(callUUID: activeUUID, channelId: voiceChannelId, channelName: "video-standup")

        // Stale UUID video updates are ignored.
        appliedModes.removeAll()
        appliedOverrides.removeAll()
        bridge.setVoiceRoomVideoActive(callId: staleUUID, active: true, cameraActive: true)
        XCTAssertTrue(appliedModes.isEmpty)

        // Default speaker + camera ON -> switches to .videoChat + speaker override.
        bridge.applyPreferredRoute(.speaker)
        bridge.setVoiceRoomVideoActive(callId: activeUUID, active: true, cameraActive: true)
        XCTAssertEqual(bridge.appliedAudioSessionMode, .videoChat)
        XCTAssertEqual(appliedModes.last, .videoChat)
        XCTAssertEqual(appliedOverrides.last, .speaker)

        // User explicitly selects earpiece while camera is ON -> MUST stay in .voiceChat + .none (never blast speaker!).
        bridge.applyPreferredRoute(.earpiece)
        XCTAssertEqual(bridge.appliedAudioSessionMode, .voiceChat)
        XCTAssertEqual(appliedModes.last, .voiceChat)
        XCTAssertEqual(appliedOverrides.last, AVAudioSession.PortOverride.none)

        // Toggling camera OFF then ON while earpiece is selected MUST keep .voiceChat!
        bridge.setVoiceRoomVideoActive(callId: activeUUID, active: false, cameraActive: false)
        bridge.setVoiceRoomVideoActive(callId: activeUUID, active: true, cameraActive: true)
        XCTAssertEqual(bridge.appliedAudioSessionMode, .voiceChat)
        XCTAssertEqual(appliedModes.last, .voiceChat)

        // Switching back to speaker while camera is ON transitions cleanly to .videoChat.
        bridge.applyPreferredRoute(.speaker)
        XCTAssertEqual(bridge.appliedAudioSessionMode, .videoChat)
        XCTAssertEqual(appliedModes.last, .videoChat)

        // If AVAudioSession configuration throws on camera OFF, do NOT falsely cache .voiceChat.
        failModeConfig = true
        bridge.setVoiceRoomVideoActive(callId: activeUUID, active: false, cameraActive: false)
        XCTAssertEqual(bridge.appliedAudioSessionMode, .videoChat)

        // Once configuration succeeds again, transitions cleanly.
        failModeConfig = false
        bridge.setVoiceRoomVideoActive(callId: activeUUID, active: false, cameraActive: false)
        XCTAssertEqual(bridge.appliedAudioSessionMode, .voiceChat)

        bridge.reportEnded(callUUID: activeUUID, reason: .localEnded)
    }

    func testAppSessionSceneBackgroundStopsCameraAndPausesRemoteVideoAndForegroundResumesWithoutCamera() async throws {
        let engine = AppCameraTestMediaEngine()
        let bridge = AppCameraTestSystemBridge()
        var allowCameraPermission = false

        let (session, cleanup) = try await makeLoadedSession(
            engine: engine,
            bridge: bridge,
            cameraPermissionProvider: { allowCameraPermission }
        )
        defer { cleanup() }

        session.enterVoiceChannel(voiceChannel, organisationId: orgId)
        try await waitUntil { session.voiceCallSession.phase == .connected }

        // Denied permission keeps camera OFF and reports cameraDenied cleanly.
        await session.voiceCallSession.toggleCamera()
        XCTAssertEqual(session.voiceCallSession.cameraState, .off)
        XCTAssertEqual(session.voiceCallSession.videoProblem, .cameraDenied)

        // Granted permission turns camera ON.
        allowCameraPermission = true
        await session.voiceCallSession.toggleCamera()
        XCTAssertEqual(session.voiceCallSession.cameraState, .on)
        XCTAssertNil(session.voiceCallSession.videoProblem)

        // Backgrounding stops local camera and pauses remote video subscriptions while keeping voice call active!
        session.handleScenePhase(.background)
        try await waitUntil {
            session.voiceCallSession.cameraState == .off
                && session.voiceCallSession.isVideoSubscriptionsPaused
        }
        XCTAssertEqual(session.voiceCallSession.phase, .connected)
        XCTAssertEqual(engine.videoSubscriptionPauseCalls.last, true)

        // Returning to foreground resumes remote video subscriptions while keeping camera OFF.
        session.handleScenePhase(.active)
        try await waitUntil { !session.voiceCallSession.isVideoSubscriptionsPaused }
        XCTAssertEqual(session.voiceCallSession.cameraState, .off)
        XCTAssertEqual(engine.videoSubscriptionPauseCalls.last, false)

        await session.stopForTeardown()
    }

    // MARK: - Test Harness

    private func makeLoadedSession(
        engine: AppCameraTestMediaEngine,
        bridge: AppCameraTestSystemBridge,
        cameraPermissionProvider: @escaping @MainActor () async -> Bool
    ) async throws -> (AppSessionModel, () -> Void) {
        let suite = "io.kodera.tests.camera.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defaults.set(true, forKey: FirstLaunch.markerKey)
        defaults.set(true, forKey: "io.kodera.app.session.vault_installed")

        let memberJSON = """
        {
          "id": "11111111-2222-4333-8444-555555555555",
          "email": "alice@kodera.test",
          "display_name": "Alice",
          "organisations": [
            { "organisation": { "id": "\(orgId)", "slug": "org-1", "name": "Org 1", "realm": "community" }, "role": "org_owner", "state": "active" }
          ]
        }
        """
        CameraTestMeURLProtocol.setMemberBody(Data(memberJSON.utf8))

        let service = CameraTestSignInService(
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

        let snapshot = WorkspaceSnapshot(
            organisationId: orgId,
            state: .initialised,
            setup: WorkspaceSetup(state: .ready, reason: nil),
            canInitialise: false,
            id: "ws-1",
            categories: [],
            uncategorisedChannels: [voiceChannel]
        )
        let session = AppSessionModel(
            configuration: config,
            service: service,
            store: InMemoryTokenStore(),
            defaults: defaults,
            channels: OrganisationChannelsLoader(),
            requesterFactory: { origin, policy, tokenService in
                try CoreRequester(
                    coreApiOrigin: origin,
                    loopback: policy,
                    tokens: tokenService,
                    protocolClass: CameraTestMeURLProtocol.self,
                    timeout: 5
                )
            },
            fetchWorkspace: { _ in .loaded(snapshot) },
            voiceMediaEngine: engine,
            voiceCallSystemBridge: bridge,
            voiceGrantProvider: { _ in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-cam-app", listenOnly: false)
            },
            voiceCameraPermissionProvider: cameraPermissionProvider
        )
        session.handleScenePhase(.active)
        await session.start()
        try await waitUntil {
            if case .loaded = session.workspace { return true }
            return false
        }
        return (session, {
            CameraTestMeURLProtocol.setMemberBody(nil)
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

@MainActor
private final class AppCameraTestMediaEngine: VoiceMediaEngine {
    var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?
    var cameraCalls: [(Bool, VoiceCameraFacing)] = []
    var videoSubscriptionPauseCalls: [Bool] = []

    func connect(url: URL, token: String, listenOnly: Bool, startMuted: Bool, startHeld: Bool) async throws -> UUID {
        let local = VoiceParticipant(id: "@alice:community.kodera.example", displayName: "Alice", isLocal: true, isMuted: startMuted)
        onEvent?(.connected(participants: [local], localMuted: startMuted))
        return UUID()
    }

    func setMicrophoneEnabled(_ enabled: Bool) async throws {
        onEvent?(.localMuteChanged(!enabled))
    }

    func setAudioPaused(_ paused: Bool) async throws {}

    @discardableResult
    func setCameraEnabled(_ handle: UUID, enabled: Bool, facing: VoiceCameraFacing) async throws -> Bool {
        cameraCalls.append((enabled, facing))
        return true
    }

    func setVideoSubscriptionsPaused(_ handle: UUID, paused: Bool) async {
        videoSubscriptionPauseCalls.append(paused)
    }

    func disconnect(handle: UUID?) async {}
}

@MainActor
private final class AppCameraTestSystemBridge: VoiceCallSystemBridge {
    var onAction: (@MainActor (VoiceSystemCallAction) -> Void)?
    var currentRoute: VoiceAudioRoute = .speaker
    var availableRoutes: [VoiceAudioRoute] = [.speaker, .earpiece]

    func startOutgoingCall(callUUID: UUID, channelId: String, channelName: String) async throws {}
    func reportConnecting(callUUID: UUID) {}
    func reportConnected(callUUID: UUID) {}
    func reportMuted(callUUID: UUID, muted: Bool) {}
    func reportHeld(callUUID: UUID, held: Bool) {}
    func reportEnded(callUUID: UUID, reason: VoiceSystemEndReason) {}
    func applyPreferredRoute(_ route: VoiceAudioRoute) { currentRoute = route }
    func applyDefaultVoiceRoute() { currentRoute = .speaker }
    func setVoiceRoomVideoActive(callId: UUID, active: Bool, cameraActive: Bool) {}
}

private final class CameraTestMeURLProtocol: URLProtocol {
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

private actor CameraTestSignInService: SignInService {
    private var current: Session?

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
    func signOut() async throws(SessionNotWiped) { current = nil }
    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) { current = nil }
    func authenticatedSubject() async -> String? { "u-1" }
    func addSessionEndedListener(_ listener: @escaping @Sendable (SessionEnded) -> Void) async {}
}
