import Foundation
import XCTest
@testable import KoderaClient

@MainActor
private final class CameraTestMediaEngine: VoiceMediaEngine {
    var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?

    enum Op: Equatable {
        case connect(UUID)
        case mic(Bool)
        case audioPaused(Bool)
        case camera(UUID, Bool, VoiceCameraFacing)
        case flip(UUID)
        case videoSubscriptionsPaused(UUID, Bool)
        case disconnect(UUID?)
    }

    var ops: [Op] = []
    var activeHandle: UUID?
    var cameraOffResult: Bool = true
    var cameraOffError: (any Error)?
    var cameraOnResult: Bool = true
    var cameraOnError: (any Error)?
    var flipError: (any Error)?
    var currentFacing: VoiceCameraFacing = .front
    var onDuringConnect: (@MainActor (CameraTestMediaEngine) -> Void)?
    var cameraStartContinuation: CheckedContinuation<Bool, Never>?
    var suspendCameraStart = false

    @discardableResult
    func connect(url: URL, token: String, listenOnly: Bool, startMuted: Bool, startHeld: Bool) async throws -> UUID {
        let handle = UUID()
        activeHandle = handle
        ops.append(.connect(handle))
        onDuringConnect?(self)
        let local = VoiceParticipant(id: "@me:community.kodera.example", displayName: "Me", isLocal: true, isMuted: startMuted)
        onEvent?(.connected(participants: [local], localMuted: startMuted))
        return handle
    }

    func setMicrophoneEnabled(_ enabled: Bool) async throws {
        ops.append(.mic(enabled))
        onEvent?(.localMuteChanged(!enabled))
    }

    func setAudioPaused(_ paused: Bool) async throws {
        ops.append(.audioPaused(paused))
    }

    @discardableResult
    func setCameraEnabled(_ handle: UUID, enabled: Bool, facing: VoiceCameraFacing) async throws -> Bool {
        ops.append(.camera(handle, enabled, facing))
        if enabled {
            if let cameraOnError { throw cameraOnError }
            if suspendCameraStart {
                let started = await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
                    cameraStartContinuation = continuation
                }
                if started {
                    currentFacing = facing
                }
                return started
            }
            if cameraOnResult {
                currentFacing = facing
                emitLocalCameraFeed(facing: facing)
            }
            return cameraOnResult
        } else {
            if let cameraOffError { throw cameraOffError }
            if cameraOffResult {
                onEvent?(.videoFeedsChanged([]))
            }
            return cameraOffResult
        }
    }

    @discardableResult
    func flipCamera(_ handle: UUID) async throws -> VoiceCameraFacing {
        ops.append(.flip(handle))
        if let flipError { throw flipError }
        currentFacing = currentFacing.toggled
        emitLocalCameraFeed(facing: currentFacing)
        return currentFacing
    }

    func setVideoSubscriptionsPaused(_ handle: UUID, paused: Bool) async {
        ops.append(.videoSubscriptionsPaused(handle, paused))
    }

    func disconnect(handle: UUID?) async {
        if let handle, activeHandle != handle { return }
        activeHandle = nil
        ops.append(.disconnect(handle))
    }

    private func emitLocalCameraFeed(facing: VoiceCameraFacing) {
        onEvent?(.videoFeedsChanged([
            VoiceVideoFeed(
                key: "@me:community.kodera.example:camera:local",
                userId: "@me:community.kodera.example",
                displayName: "Me",
                source: .camera,
                isLocal: true,
                isMirrored: facing == .front
            ),
        ]))
    }
}

@MainActor
private final class CameraTestSystemBridge: VoiceCallSystemBridge {
    var onAction: (@MainActor (VoiceSystemCallAction) -> Void)?
    var currentRoute: VoiceAudioRoute = .speaker
    var availableRoutes: [VoiceAudioRoute] = [.speaker, .earpiece]
    var videoUpdates: [(callId: UUID, active: Bool, cameraActive: Bool)] = []

    func startOutgoingCall(callUUID: UUID, channelId: String, channelName: String) async throws {}
    func reportConnecting(callUUID: UUID) {}
    func reportConnected(callUUID: UUID) {}
    func reportMuted(callUUID: UUID, muted: Bool) {}
    func reportHeld(callUUID: UUID, held: Bool) {}
    func reportEnded(callUUID: UUID, reason: VoiceSystemEndReason) {}
    func applyPreferredRoute(_ route: VoiceAudioRoute) { currentRoute = route }
    func applyDefaultVoiceRoute() {}
    func setVoiceRoomVideoActive(callId: UUID, active: Bool, cameraActive: Bool) {
        videoUpdates.append((callId, active, cameraActive))
    }
}

final class VoiceCameraSessionTests: XCTestCase {
    private let roomA = VoiceCallTarget(
        organisationId: "11111111-1111-4111-8111-111111111111",
        channelId: "22222222-2222-4222-8222-222222222221",
        channelName: "design-room",
        roomId: "!roomA:community.kodera.example",
        isConfidential: false
    )

    private let roomB = VoiceCallTarget(
        organisationId: "11111111-1111-4111-8111-111111111111",
        channelId: "22222222-2222-4222-8222-222222222222",
        channelName: "standup",
        roomId: "!roomB:community.kodera.example",
        isConfidential: false
    )

    func testCanonicalFeedOrderingSpotlightAndRemoteOnlyPiP() {
        let localCam = VoiceVideoFeed(
            key: "local-cam",
            userId: "@me:example",
            displayName: "Me",
            source: .camera,
            isLocal: true,
            isMirrored: true
        )
        let remoteCamB = VoiceVideoFeed(
            key: "remote-cam-b",
            userId: "@zoe:example",
            displayName: "Zoe",
            source: .camera,
            isLocal: false
        )
        let remoteCamA = VoiceVideoFeed(
            key: "remote-cam-a",
            userId: "@alice:example",
            displayName: "Alice",
            source: .camera,
            isLocal: false
        )
        let remoteScreen = VoiceVideoFeed(
            key: "remote-screen",
            userId: "@bob:example",
            displayName: "Bob",
            source: .screenShare,
            isLocal: false
        )

        let sorted = sortVoiceVideoFeeds([localCam, remoteCamB, remoteScreen, remoteCamA])
        XCTAssertEqual(sorted.map(\.key), ["remote-screen", "remote-cam-a", "remote-cam-b", "local-cam"])

        // Spotlight defaults to first screen share when nothing is pinned.
        XCTAssertEqual(VoiceCallSession.resolveSpotlightFeed(from: sorted, pinnedFeedKey: nil)?.key, "remote-screen")
        // Explicit pin overrides screen share.
        XCTAssertEqual(VoiceCallSession.resolveSpotlightFeed(from: sorted, pinnedFeedKey: "remote-cam-b")?.key, "remote-cam-b")
        // Grid (nil) when no screen share and nothing pinned.
        XCTAssertNil(VoiceCallSession.resolveSpotlightFeed(from: [localCam, remoteCamA], pinnedFeedKey: nil))

        // PiP NEVER returns local camera preview even if local camera is pinned or sole feed!
        XCTAssertNil(VoiceCallSession.resolvePiPFeed(from: [localCam], pinnedFeedKey: "local-cam"))
        XCTAssertEqual(VoiceCallSession.resolvePiPFeed(from: sorted, pinnedFeedKey: "local-cam")?.key, "remote-screen")
        XCTAssertEqual(VoiceCallSession.resolvePiPFeed(from: [localCam, remoteCamA], pinnedFeedKey: nil)?.key, "remote-cam-a")
    }

    @MainActor
    func testCameraStartsOffAndIsNeverCarriedAcrossRoomSwitchOrReconnect() async throws {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let session = makeSession(engine: engine, bridge: bridge, sleepMs: 5)

        await session.join(roomA)
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertEqual(session.cameraFacing, .front)

        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        await session.flipCamera()
        XCTAssertEqual(session.cameraFacing, .back)
        XCTAssertEqual(bridge.videoUpdates.last?.cameraActive, true)

        // Switching rooms MUST reset camera to .off and facing to .front.
        await session.join(roomB)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertEqual(session.cameraFacing, .front)
        XCTAssertTrue(session.videoFeeds.isEmpty)

        // Turn camera on in roomB, then simulate CONNECTION_LOST automatic rejoin.
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        await session.flipCamera()
        XCTAssertEqual(session.cameraFacing, .back)

        engine.onEvent?(.disconnected(.connectionLost))
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertEqual(session.cameraFacing, .front)

        // Wait for automatic rejoin to complete; camera MUST remain OFF!
        try await Task.sleep(nanoseconds: 60_000_000)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertEqual(session.cameraFacing, .front)
        let roomBConnectHandles = engine.ops.compactMap { op -> UUID? in
            if case let .connect(h) = op { return h }
            return nil
        }
        let latestHandle = try XCTUnwrap(roomBConnectHandles.last)
        XCTAssertFalse(engine.ops.contains { op in
            if case let .camera(h, true, _) = op { return h == latestHandle }
            return false
        })

        await session.leave()
    }

    @MainActor
    func testAsyncCameraPermissionCallbackFencedByCallEpochAndGeneration() async {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        var pendingPermission: CheckedContinuation<Bool, Never>?

        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { _ in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-perm", listenOnly: false)
            },
            cameraPermissionProvider: {
                await withCheckedContinuation { continuation in
                    pendingPermission = continuation
                }
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )

        await session.join(roomA)
        let enableTask = Task { await session.setCameraEnabled(true) }
        while pendingPermission == nil {
            await Task.yield()
        }
        XCTAssertEqual(session.cameraState, .starting)

        // Switch rooms while permission sheet is still open!
        await session.join(roomB)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.cameraState, .off)

        // Now resolve the stale permission callback as granted=true -> MUST NOT turn on camera in roomB!
        pendingPermission?.resume(returning: true)
        await enableTask.value

        XCTAssertEqual(session.cameraState, .off)
        XCTAssertFalse(engine.ops.contains { op in
            if case .camera(_, true, _) = op { return true }
            return false
        })

        // Also test explicit context API fencing across connectionEpoch bump on reconnect.
        let contextBeforeDrop = session.captureCameraPermissionContext()
        XCTAssertNotNil(contextBeforeDrop)
        engine.onEvent?(.reconnected)
        await Task.yield()
        if let staleContext = contextBeforeDrop {
            await session.completeCameraPermissionGrant(true, context: staleContext)
        }
        XCTAssertEqual(session.cameraState, .off)

        await session.leave()
    }

    @MainActor
    func testCameraPermissionDeniedSurfacesProblemAndStaysOff() async {
        let engine = CameraTestMediaEngine()
        let session = VoiceCallSession(
            engine: engine,
            grantProvider: { _ in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-denied", listenOnly: false)
            },
            cameraPermissionProvider: { false },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )

        await session.join(roomA)
        await session.setCameraEnabled(true)

        XCTAssertEqual(session.cameraState, .off)
        XCTAssertEqual(session.videoProblem, .cameraDenied)
        XCTAssertEqual(session.phase, .connected)
        await session.leave()
    }

    @MainActor
    func testCameraOffFailureFailsClosedByDisconnectingCall() async {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let session = makeSession(engine: engine, bridge: bridge)

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)

        // Simulate unverified hardware shutdown (returns false).
        engine.cameraOffResult = false
        await session.setCameraEnabled(false)

        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)
        XCTAssertTrue(engine.ops.contains { op in
            if case .disconnect = op { return true }
            return false
        })
    }

    @MainActor
    func testCameraShutdownPrioritizedBeforeAudioPauseOnHoldAndListenOnlyRevocation() async throws {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let session = makeSession(engine: engine, bridge: bridge)

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        engine.ops.removeAll()

        // Enter GSM hold -> camera shutdown MUST execute BEFORE audioPaused(true)!
        bridge.onAction?(.setHeld(true))
        try await Task.sleep(nanoseconds: 30_000_000)

        XCTAssertEqual(session.phase, .held)
        XCTAssertEqual(session.cameraState, .off)
        let cameraOffIdx = engine.ops.firstIndex { op in
            if case .camera(_, false, _) = op { return true }
            return false
        }
        let audioPauseIdx = engine.ops.firstIndex { op in
            if case .audioPaused(true) = op { return true }
            return false
        }
        XCTAssertNotNil(cameraOffIdx)
        XCTAssertNotNil(audioPauseIdx)
        if let c = cameraOffIdx, let a = audioPauseIdx {
            XCTAssertLessThan(c, a, "Camera shutdown must run BEFORE audio pause reconciliation")
        }

        // Mute toggle MUST be ignored while held.
        let opsBeforeMuteToggle = engine.ops.count
        await session.toggleMute()
        XCTAssertEqual(engine.ops.count, opsBeforeMuteToggle)
        XCTAssertTrue(session.isMuted)

        // Unhold and verify camera stays OFF until explicitly re-enabled.
        bridge.onAction?(.setHeld(false))
        try await Task.sleep(nanoseconds: 30_000_000)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.cameraState, .off)

        // Re-enable camera, then revoke publish permissions live -> camera shuts down immediately.
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        engine.onEvent?(.publishPermissionChanged(canPublish: false))
        try await Task.sleep(nanoseconds: 30_000_000)

        XCTAssertTrue(session.isListenOnly)
        XCTAssertEqual(session.cameraState, .off)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .off)

        await session.leave()
    }

    @MainActor
    func testLiveListenOnlyRevocationDuringConnectSupersedesInitialGrant() async {
        let engine = CameraTestMediaEngine()
        engine.onDuringConnect = { eng in
            eng.onEvent?(.publishPermissionChanged(canPublish: false))
        }
        let session = makeSession(engine: engine, bridge: CameraTestSystemBridge())

        await session.join(roomA)
        XCTAssertTrue(session.isListenOnly)
        XCTAssertTrue(session.isMuted)

        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .off)
        await session.toggleMute()
        XCTAssertTrue(session.isMuted)
        await session.leave()
    }

    @MainActor
    func testBackgroundStopsCameraAndPausesRemoteVideoUnlessPiPActiveAndLowDataModePauses() async {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let session = makeSession(engine: engine, bridge: bridge)

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        engine.ops.removeAll()

        // Background without PiP -> camera stops FIRST, then remote video subscriptions pause.
        await session.handleAppDidEnterBackground()
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertTrue(session.isVideoSubscriptionsPaused)

        let camOffIdx = engine.ops.firstIndex { op in
            if case .camera(_, false, _) = op { return true }
            return false
        }
        let subPauseIdx = engine.ops.firstIndex { op in
            if case .videoSubscriptionsPaused(_, true) = op { return true }
            return false
        }
        XCTAssertNotNil(camOffIdx)
        XCTAssertNotNil(subPauseIdx)
        if let c = camOffIdx, let s = subPauseIdx {
            XCTAssertLessThan(c, s, "Camera shutdown must run BEFORE remote video subscription pause")
        }

        // Entering PiP while backgrounded resumes remote video subscriptions (camera stays OFF!).
        await session.setPiPActive(true)
        XCTAssertFalse(session.isVideoSubscriptionsPaused)
        XCTAssertEqual(session.cameraState, .off)

        // Stopping PiP while still backgrounded pauses remote video subscriptions again.
        await session.setPiPActive(false)
        XCTAssertTrue(session.isVideoSubscriptionsPaused)

        // Foreground resumes remote video subscriptions (camera still stays OFF!).
        await session.handleAppWillEnterForeground()
        XCTAssertFalse(session.isVideoSubscriptionsPaused)
        XCTAssertEqual(session.cameraState, .off)

        // Low Data Mode pauses remote video subscriptions even in foreground.
        await session.setLowDataMode(true)
        XCTAssertTrue(session.isVideoSubscriptionsPaused)
        await session.setLowDataMode(false)
        XCTAssertFalse(session.isVideoSubscriptionsPaused)

        await session.leave()
    }

    @MainActor
    private func makeSession(
        engine: CameraTestMediaEngine,
        bridge: CameraTestSystemBridge,
        sleepMs: UInt64 = 1_000
    ) -> VoiceCallSession {
        VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { _ in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-cam", listenOnly: false)
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: sleepMs * 1_000_000) }
        )
    }
}
