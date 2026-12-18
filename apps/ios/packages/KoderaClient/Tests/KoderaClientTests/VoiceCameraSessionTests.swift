import Foundation
import XCTest
@testable import KoderaClient

@MainActor
private final class CameraTestMediaEngine: VoiceMediaEngine {
    var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?

    enum Op: Equatable {
        case connect(UUID, Bool)
        case mic(Bool)
        case audioPaused(Bool)
        case camera(UUID, Bool, VoiceCameraFacing)
        case flip(UUID)
        case videoSubscriptionsPaused(UUID, Bool)
        case disconnect(UUID?)
    }

    var ops: [Op] = []
    var onOp: (@MainActor (Op) -> Void)?
    var activeHandle: UUID?
    var hasPendingMicIntent = false
    var desiredMicEnabled = true
    var cameraOffResult: Bool = true
    var cameraOffError: (any Error)?
    var cameraOnResult: Bool = true
    var cameraOnError: (any Error)?
    var flipError: (any Error)?
    var currentFacing: VoiceCameraFacing = .front
    var onDuringConnect: (@MainActor (CameraTestMediaEngine) -> Void)?
    var suspendConnect = false
    var connectContinuation: CheckedContinuation<Void, Never>?
    var suspendPendingCameraShutdowns = false
    var pendingCameraShutdownsContinuation: CheckedContinuation<Bool, Never>?
    var pendingCameraShutdownsResult: Bool = true
    var suspendCameraOff = false
    var cameraOffContinuation: CheckedContinuation<Bool, Never>?
    var suspendMicOff = false
    var micOffContinuation: CheckedContinuation<Void, Never>?
    var suspendFlip = false
    var flipContinuation: CheckedContinuation<VoiceCameraFacing, any Error>?

    @discardableResult
    func connect(url: URL, token: String, listenOnly: Bool, startMuted: Bool, startHeld: Bool) async throws -> UUID {
        try await connect(
            url: url,
            token: token,
            listenOnly: listenOnly,
            startMuted: startMuted,
            startHeld: startHeld,
            startVideoSubscriptionsPaused: false
        )
    }

    @discardableResult
    func connect(
        url: URL,
        token: String,
        listenOnly: Bool,
        startMuted: Bool,
        startHeld: Bool,
        startVideoSubscriptionsPaused: Bool
    ) async throws -> UUID {
        let handle = UUID()
        activeHandle = handle
        let effectiveMuted: Bool
        if hasPendingMicIntent {
            effectiveMuted = listenOnly || !desiredMicEnabled
            hasPendingMicIntent = false
        } else {
            effectiveMuted = listenOnly || startMuted
            desiredMicEnabled = !effectiveMuted
        }
        ops.append(.connect(handle, startVideoSubscriptionsPaused))
        onOp?(.connect(handle, startVideoSubscriptionsPaused))
        onDuringConnect?(self)
        if suspendConnect {
            suspendConnect = false
            await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                connectContinuation = cont
            }
            guard activeHandle == handle else {
                throw CancellationError()
            }
        }
        let local = VoiceParticipant(id: "@me:community.kodera.example", displayName: "Me", isLocal: true, isMuted: effectiveMuted)
        onEvent?(.connected(participants: [local], localMuted: effectiveMuted))
        return handle
    }

    func setMicrophoneEnabled(_ enabled: Bool) async throws {
        // Mirror LiveKitMediaEngine: capture (handle, room) before await and revalidate after!
        guard let capturedHandle = activeHandle else { return }
        desiredMicEnabled = enabled
        let op = Op.mic(enabled)
        ops.append(op)
        onOp?(op)
        if !enabled && suspendMicOff {
            suspendMicOff = false
            await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                micOffContinuation = cont
            }
        }
        guard activeHandle == capturedHandle else { return }
        onEvent?(.localMuteChanged(!enabled))
    }

    func setAudioPaused(_ paused: Bool) async throws {
        ops.append(.audioPaused(paused))
        onOp?(.audioPaused(paused))
    }

    @discardableResult
    func setCameraEnabled(_ handle: UUID, enabled: Bool, facing: VoiceCameraFacing) async throws -> Bool {
        let op = Op.camera(handle, enabled, facing)
        ops.append(op)
        onOp?(op)
        if enabled {
            if let cameraOnError { throw cameraOnError }
            if cameraOnResult {
                currentFacing = facing
                emitLocalCameraFeed(facing: facing)
            }
            return cameraOnResult
        } else {
            if suspendCameraOff {
                suspendCameraOff = false
                let stopped = await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
                    cameraOffContinuation = continuation
                }
                if stopped {
                    onEvent?(.videoFeedsChanged([]))
                }
                return stopped
            }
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
        if suspendFlip {
            suspendFlip = false
            let confirmed = try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<VoiceCameraFacing, any Error>) in
                flipContinuation = continuation
            }
            currentFacing = confirmed
            emitLocalCameraFeed(facing: confirmed)
            return confirmed
        }
        if let flipError { throw flipError }
        currentFacing = currentFacing.toggled
        emitLocalCameraFeed(facing: currentFacing)
        return currentFacing
    }

    func setVideoSubscriptionsPaused(_ handle: UUID, paused: Bool) async {
        let op = Op.videoSubscriptionsPaused(handle, paused)
        ops.append(op)
        onOp?(op)
    }

    func disconnect(handle: UUID?) async {
        if let handle, activeHandle != handle { return }
        activeHandle = nil
        ops.append(.disconnect(handle))
        onOp?(.disconnect(handle))
        // If connect(...) was suspended while this disconnect ran, unblock connect so it throws CancellationError!
        let pendingConnect = connectContinuation
        connectContinuation = nil
        pendingConnect?.resume()
    }

    func awaitPendingCameraShutdowns() async -> Bool {
        if suspendPendingCameraShutdowns {
            suspendPendingCameraShutdowns = false
            return await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
                pendingCameraShutdownsContinuation = cont
            }
        }
        return pendingCameraShutdownsResult
    }

    func resumePendingCameraShutdowns(_ verified: Bool) {
        let cont = pendingCameraShutdownsContinuation
        pendingCameraShutdownsContinuation = nil
        cont?.resume(returning: verified)
    }

    func resumeCameraOff(_ stopped: Bool) {
        let cont = cameraOffContinuation
        cameraOffContinuation = nil
        cont?.resume(returning: stopped)
    }

    func resumeMicOff() {
        let cont = micOffContinuation
        micOffContinuation = nil
        cont?.resume()
    }

    func resumeFlip(_ facing: VoiceCameraFacing) {
        let cont = flipContinuation
        flipContinuation = nil
        cont?.resume(returning: facing)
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

    private let roomC = VoiceCallTarget(
        organisationId: "11111111-1111-4111-8111-111111111111",
        channelId: "22222222-2222-4222-8222-222222222223",
        channelName: "ops-room",
        roomId: "!roomC:community.kodera.example",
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

        XCTAssertEqual(VoiceCallSession.resolveSpotlightFeed(from: sorted, pinnedFeedKey: nil)?.key, "remote-screen")
        XCTAssertEqual(VoiceCallSession.resolveSpotlightFeed(from: sorted, pinnedFeedKey: "remote-cam-b")?.key, "remote-cam-b")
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
        let session = makeSession(engine: engine, bridge: bridge)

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

        var reconnectCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if case .connect = op {
                reconnectCont?.resume()
                reconnectCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            reconnectCont = cont
            engine.onEvent?(.disconnected(.connectionLost))
        }
        engine.onOp = nil
        await waitUntil { session.phase == .connected }

        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertEqual(session.cameraFacing, .front)
        let roomBConnectHandles = engine.ops.compactMap { op -> UUID? in
            if case let .connect(h, _) = op { return h }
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
    func testSingleUseCameraPermissionContextFencesOpVersionEpochAndNeverClearsNewerStarting() async {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        var pendingPermissions: [CheckedContinuation<Bool, Never>] = []

        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { _ in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-perm", listenOnly: false)
            },
            cameraPermissionProvider: {
                await withCheckedContinuation { continuation in
                    pendingPermissions.append(continuation)
                }
            },
            sleepMilliseconds: { _ in try await Task.sleep(nanoseconds: 1_000_000_000) }
        )

        await session.join(roomA)

        // First permission request starts, then user cancels & starts a second request;
        // stale first denial MUST NOT clear the newer `.starting` state!
        let firstEnable = Task { await session.setCameraEnabled(true) }
        await waitUntil { pendingPermissions.count >= 1 }
        XCTAssertEqual(session.cameraState, .starting)

        let secondEnable = Task { await session.setCameraEnabled(true) }
        await waitUntil { pendingPermissions.count >= 2 }
        XCTAssertEqual(session.cameraState, .starting)

        pendingPermissions[0].resume(returning: false)
        await firstEnable.value
        XCTAssertEqual(session.cameraState, .starting, "Stale permission completion must never clobber newer .starting")
        XCTAssertNil(session.videoProblem)

        pendingPermissions[1].resume(returning: true)
        await secondEnable.value
        XCTAssertEqual(session.cameraState, .on)

        await session.setCameraEnabled(false)
        XCTAssertEqual(session.cameraState, .off)

        // True single-use context replay WITHOUT an intervening OFF:
        // consuming the context on a denial must immediately invalidate it so a second grant replay stays `.off`.
        let denialContext = session.captureCameraPermissionContext()
        XCTAssertNotNil(denialContext)
        if let denialContext {
            await session.completeCameraPermissionGrant(false, context: denialContext)
            XCTAssertEqual(session.cameraState, .off)
            XCTAssertEqual(session.videoProblem, .cameraDenied)
            await session.completeCameraPermissionGrant(true, context: denialContext)
            XCTAssertEqual(session.cameraState, .off, "Replayed single-use context without intervening OFF must be ignored")
        }

        // Single-use context: second replay after grant + OFF MUST also be ignored.
        let context = session.captureCameraPermissionContext()
        XCTAssertNotNil(context)
        if let context {
            await session.completeCameraPermissionGrant(true, context: context)
            XCTAssertEqual(session.cameraState, .on)
            await session.setCameraEnabled(false)
            XCTAssertEqual(session.cameraState, .off)
            await session.completeCameraPermissionGrant(true, context: context)
            XCTAssertEqual(session.cameraState, .off, "Replayed single-use context must be ignored")
        }

        await session.leave()
    }

    @MainActor
    func testBackgroundForegroundAndUnexpectedLocalCameraUnmuteFailClosed() async throws {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let session = makeSession(engine: engine, bridge: bridge)

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)

        // Order 1: background -> camera stops, foreground -> camera stays OFF.
        await session.handleAppDidEnterBackground()
        XCTAssertEqual(session.cameraState, .off)
        await session.handleAppWillEnterForeground()
        XCTAssertEqual(session.cameraState, .off)

        // Order 2: SDK unexpectedly reports unmuted local camera while Kodera expects `.off`
        // (e.g. if background suspension tried to resume capture) -> session fails closed by disconnecting!
        var disconnectCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if case .disconnect = op {
                disconnectCont?.resume()
                disconnectCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            disconnectCont = cont
            engine.onEvent?(.unexpectedLocalCameraActive(handle: engine.activeHandle))
        }
        engine.onOp = nil
        await waitUntil { session.phase == .ended }

        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)
        XCTAssertNotEqual(session.errorBanner, .microphoneDenied)
        XCTAssertTrue(engine.ops.contains { op in
            if case .disconnect = op { return true }
            return false
        })
    }

    @MainActor
    func testQuickAndFullReconnectAndRoomMoveWithActiveCamera() async throws {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let session = makeSession(engine: engine, bridge: bridge)

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)

        let preReconnectContext = session.captureCameraPermissionContext()
        XCTAssertNotNil(preReconnectContext)

        // 1. Reconnect start (.reconnecting fires for BOTH quick & full reconnects):
        // immediately invalidates permission epoch and shuts down camera BEFORE reconnect completes.
        engine.ops.removeAll()
        var camOffCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if case .camera(_, false, _) = op {
                camOffCont?.resume()
                camOffCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            camOffCont = cont
            engine.onEvent?(.reconnecting)
        }
        engine.onOp = nil
        await waitUntil { session.cameraState == .off }

        XCTAssertEqual(session.phase, .reconnecting)
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertTrue(engine.ops.contains { op in
            if case .camera(_, false, _) = op { return true }
            return false
        })

        // Reconnect completes -> camera stays OFF and stale pre-reconnect permission context is rejected!
        var micSyncCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if case .mic = op {
                micSyncCont?.resume()
                micSyncCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            micSyncCont = cont
            engine.onEvent?(.reconnected)
        }
        engine.onOp = nil
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.cameraState, .off)
        if let preReconnectContext {
            await session.completeCameraPermissionGrant(true, context: preReconnectContext)
        }
        XCTAssertEqual(session.cameraState, .off)

        // 2. Camera shutdown failure during reconnect with hardware refusing to stop emits
        // .cameraShutdownFailed -> fail-closed with .unavailable / .cameraUnavailable (NEVER .microphoneDenied!),
        // and retry() stays fail-closed while hardware remains unverified!
        engine.cameraOffResult = false
        let connectsBeforeFail = engine.ops.filter { if case .connect = $0 { return true }; return false }.count
        var failDisconnectCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if case .disconnect = op {
                failDisconnectCont?.resume()
                failDisconnectCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            failDisconnectCont = cont
            engine.onEvent?(.cameraShutdownFailed(handle: engine.activeHandle))
        }
        engine.onOp = nil
        await waitUntil { session.phase == .ended }
        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)
        XCTAssertNotEqual(session.errorBanner, .microphoneDenied)

        await session.retry()
        XCTAssertEqual(session.phase, .ended, "retry() must fail closed while camera shutdown remains unresolved")
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)
        let connectsAfterRetry = engine.ops.filter { if case .connect = $0 { return true }; return false }.count
        XCTAssertEqual(connectsAfterRetry, connectsBeforeFail)

        // 3. Server-directed room move while held -> hard authorization boundary: fail-closed disconnect with .forbidden,
        // and rejoining afterwards MUST NOT inherit held/muted state!
        let moveEngine = CameraTestMediaEngine()
        let moveBridge = CameraTestSystemBridge()
        let moveSession = makeSession(engine: moveEngine, bridge: moveBridge)
        await moveSession.join(roomA)
        await moveSession.setCameraEnabled(true)
        XCTAssertEqual(moveSession.cameraState, .on)
        moveBridge.onAction?(.setHeld(true))
        await waitUntil { moveSession.phase == .held }

        var moveDisconnectCont: CheckedContinuation<Void, Never>?
        moveEngine.onOp = { op in
            if case .disconnect = op {
                moveDisconnectCont?.resume()
                moveDisconnectCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            moveDisconnectCont = cont
            moveEngine.onEvent?(.roomMovedUnexpectedly)
        }
        moveEngine.onOp = nil
        await waitUntil { moveSession.phase == .ended }

        XCTAssertEqual(moveSession.phase, .ended)
        XCTAssertEqual(moveSession.cameraState, .off)
        XCTAssertEqual(moveSession.errorBanner, .forbidden)

        // Rejoin after held room-move -> must connect unheld with microphone active!
        await moveSession.join(roomA)
        XCTAssertEqual(moveSession.phase, .connected)
        XCTAssertFalse(moveSession.isMuted)
        await moveSession.leave()
    }

    @MainActor
    func testSuspendedFlipInterleavedWithOffHoldBackgroundLeaveAndSecondFlip() async throws {
        // Case A: flip -> overlapping second flip rejected, flip -> off triggers compensating shutdown.
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let session = makeSession(engine: engine, bridge: bridge)

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)

        engine.suspendFlip = true
        let flipTask = Task { await session.flipCamera() }
        await waitUntil { engine.flipContinuation != nil }
        XCTAssertTrue(session.isFlippingCamera)

        // Second overlapping flip MUST be rejected without issuing another engine flip.
        let flipOpsBefore = engine.ops.filter { if case .flip = $0 { return true }; return false }.count
        await session.flipCamera()
        let flipOpsAfter = engine.ops.filter { if case .flip = $0 { return true }; return false }.count
        XCTAssertEqual(flipOpsBefore, flipOpsAfter)

        // User turns camera OFF while flip is suspended.
        await session.setCameraEnabled(false)
        XCTAssertEqual(session.cameraState, .off)

        // Suspended flip now completes -> compensating shutdown runs so hardware cannot stay active!
        engine.ops.removeAll()
        engine.resumeFlip(.back)
        await flipTask.value
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertFalse(session.isFlippingCamera)
        XCTAssertTrue(engine.ops.contains { op in
            if case .camera(_, false, .back) = op { return true }
            return false
        })

        // Case B: flip -> hold -> compensating shutdown keeps camera OFF.
        await session.setCameraEnabled(true)
        engine.suspendFlip = true
        let flipHoldTask = Task { await session.flipCamera() }
        await waitUntil { engine.flipContinuation != nil }
        var holdPausedCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if op == .audioPaused(true) {
                holdPausedCont?.resume()
                holdPausedCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            holdPausedCont = cont
            bridge.onAction?(.setHeld(true))
        }
        engine.onOp = nil
        engine.resumeFlip(.back)
        await flipHoldTask.value
        XCTAssertEqual(session.phase, .held)
        XCTAssertEqual(session.cameraState, .off)

        var unholdResumedCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if op == .audioPaused(false) {
                unholdResumedCont?.resume()
                unholdResumedCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            unholdResumedCont = cont
            bridge.onAction?(.setHeld(false))
        }
        engine.onOp = nil

        // Case C: flip -> background -> compensating shutdown keeps camera OFF.
        await session.setCameraEnabled(true)
        engine.suspendFlip = true
        let flipBgTask = Task { await session.flipCamera() }
        await waitUntil { engine.flipContinuation != nil }
        await session.handleAppDidEnterBackground()
        engine.resumeFlip(.back)
        await flipBgTask.value
        XCTAssertEqual(session.cameraState, .off)
        await session.handleAppWillEnterForeground()

        // Case D: flip -> leave / account teardown -> never re-enables camera after leave.
        await session.setCameraEnabled(true)
        engine.suspendFlip = true
        let flipLeaveTask = Task { await session.flipCamera() }
        await waitUntil { engine.flipContinuation != nil }
        await session.disconnectForAccountBoundary()
        engine.resumeFlip(.back)
        await flipLeaveTask.value
        XCTAssertEqual(session.phase, .idle)
        XCTAssertEqual(session.cameraState, .off)
    }

    @MainActor
    func testLensMismatchAndFailedHardwareShutdownFailClosedByDisconnecting() async {
        // 1. Start camera throws .shutdownFailed (e.g. lens mismatch + failed cleanup) -> MUST disconnect fail-closed!
        let engineA = CameraTestMediaEngine()
        let sessionA = makeSession(engine: engineA, bridge: CameraTestSystemBridge())
        await sessionA.join(roomA)
        engineA.cameraOnError = VoiceCameraFailure.shutdownFailed
        await sessionA.setCameraEnabled(true)

        XCTAssertEqual(sessionA.phase, .ended)
        XCTAssertEqual(sessionA.cameraState, .off)
        XCTAssertEqual(sessionA.videoProblem, .cameraUnavailable)
        XCTAssertTrue(engineA.ops.contains { op in
            if case .disconnect = op { return true }
            return false
        })

        // 2. Flip camera throws .shutdownFailed -> MUST disconnect fail-closed!
        let engineB = CameraTestMediaEngine()
        let sessionB = makeSession(engine: engineB, bridge: CameraTestSystemBridge())
        await sessionB.join(roomA)
        await sessionB.setCameraEnabled(true)
        engineB.flipError = VoiceCameraFailure.shutdownFailed
        await sessionB.flipCamera()

        XCTAssertEqual(sessionB.phase, .ended)
        XCTAssertEqual(sessionB.cameraState, .off)
        XCTAssertEqual(sessionB.videoProblem, .cameraUnavailable)
        XCTAssertTrue(engineB.ops.contains { op in
            if case .disconnect = op { return true }
            return false
        })

        // 3. Verified facingUnavailable on flip stops camera cleanly without mismatched facing while staying connected.
        let engineC = CameraTestMediaEngine()
        let sessionC = makeSession(engine: engineC, bridge: CameraTestSystemBridge())
        await sessionC.join(roomA)
        await sessionC.setCameraEnabled(true)
        engineC.flipError = VoiceCameraFailure.facingUnavailable
        await sessionC.flipCamera()

        XCTAssertEqual(sessionC.phase, .connected)
        XCTAssertEqual(sessionC.cameraState, .off)
        XCTAssertEqual(sessionC.cameraFacing, .front)
        XCTAssertEqual(sessionC.videoProblem, .cameraUnavailable)
        await sessionC.leave()
    }

    @MainActor
    func testStaleConnectionACleanupNeverTouchesConnectionBCamera() async throws {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let session = makeSession(engine: engine, bridge: bridge)

        await session.join(roomA)
        let handleA = try XCTUnwrap(session.activeConnectionHandle)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)

        // Suspend handle A's camera shutdown while switching immediately to room B.
        engine.suspendCameraOff = true
        let switchTask = Task { await session.join(roomB) }
        await waitUntil { engine.cameraOffContinuation != nil }

        // Complete handle A's verified camera shutdown so room B connects with fresh handle B.
        engine.resumeCameraOff(true)
        await switchTask.value

        let handleB = try XCTUnwrap(session.activeConnectionHandle)
        XCTAssertNotEqual(handleA, handleB)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)

        // Ensure every handle-A camera stop targeted handleA ONLY and never handleB.
        let handleBCameraStops = engine.ops.filter { op in
            if case .camera(handleB, false, _) = op { return true }
            return false
        }
        XCTAssertTrue(handleBCameraStops.isEmpty)
        XCTAssertTrue(engine.ops.contains { op in
            if case .camera(handleA, false, _) = op { return true }
            return false
        })

        await session.leave()
    }

    @MainActor
    func testRapidHoldUnholdWhileCameraShutdownSuspendedDoesNotLeaveAudioPaused() async throws {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let session = makeSession(engine: engine, bridge: bridge)

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)

        engine.ops.removeAll()
        engine.suspendCameraOff = true

        // Enter hold -> camera shutdown suspends, yet outgoing audio MUST be suppressed immediately
        // without blocking behind slow camera shutdown!
        var pausedCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if op == .audioPaused(true) {
                pausedCont?.resume()
                pausedCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            pausedCont = cont
            bridge.onAction?(.setHeld(true))
        }
        await waitUntil { engine.cameraOffContinuation != nil }
        XCTAssertEqual(session.phase, .held)
        XCTAssertTrue(engine.ops.contains(.audioPaused(true)), "Hold must immediately suppress outgoing mic without waiting for camera shutdown")

        // Rapid unhold arrives BEFORE camera shutdown finishes!
        var resumedCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if op == .audioPaused(false) {
                resumedCont?.resume()
                resumedCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            resumedCont = cont
            bridge.onAction?(.setHeld(false))
        }
        engine.onOp = nil
        XCTAssertEqual(session.phase, .connected)

        // Now resolve camera shutdown -> stale hold task MUST NOT emit a late setAudioPaused(true)!
        engine.resumeCameraOff(true)
        await waitUntil { session.cameraState == .off }

        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.cameraState, .off)
        let audioPauseOps = engine.ops.compactMap { op -> Bool? in
            if case let .audioPaused(paused) = op { return paused }
            return nil
        }
        XCTAssertEqual(audioPauseOps, [true, false], "Rapid hold->unhold must leave audio resumed with no late pause after camera shutdown")
        await session.leave()
    }

    @MainActor
    func testTeardownSuspendedInCameraStopNeverSchedulesReconnectOnConnectionLost() async {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let sleepGate = CameraTestSleepGate()
        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { _ in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-teardown", listenOnly: false)
            },
            sleepMilliseconds: { ms in
                if ms != 1_000 {
                    await sleepGate.recordSleep(ms: ms)
                    return
                }
                try await Task.sleep(nanoseconds: 1_000_000_000)
            },
            randomUnit: { 0.0 } // First reconnect delay is 500ms, strictly distinct from 1000ms elapsed clock!
        )

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        sleepGate.resetRecorded()
        let connectCountBeforeLeave = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count

        // Actually suspend BOTH a real microphone operation (`setMuted(true)`) AND camera shutdown
        // concurrently (simulating LiveKit's shared `_publishSerialRunner`), then inject late `.connectionLost`!
        engine.suspendMicOff = true
        let micTask = Task { await session.setMuted(true) }
        await waitUntil { engine.micOffContinuation != nil }

        engine.suspendCameraOff = true
        let leaveTask = Task { await session.leave() }
        await waitUntil { engine.cameraOffContinuation != nil }

        // While BOTH microphone AND camera continuations are STILL suspended, transport disconnect
        // MUST ALREADY have fired immediately!
        XCTAssertNotNil(engine.micOffContinuation, "Mic operation is still suspended")
        XCTAssertNotNil(engine.cameraOffContinuation, "Camera shutdown is still suspended")
        XCTAssertTrue(engine.ops.contains { if case .disconnect = $0 { return true }; return false }, "Teardown must disconnect transport immediately while BOTH mic and camera ops are suspended")

        engine.onEvent?(.disconnected(.connectionLost))
        await Task.yield()
        XCTAssertNotEqual(session.phase, .reconnecting, "Late connectionLost during teardown must never enter .reconnecting")

        engine.resumeMicOff()
        engine.resumeCameraOff(true)
        await micTask.value
        await leaveTask.value

        XCTAssertEqual(session.phase, .ended)
        XCTAssertFalse(sleepGate.invoked, "Teardown must never schedule reconnect sleep on late connectionLost")
        let connectCountAfterLeave = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count
        XCTAssertEqual(connectCountAfterLeave, connectCountBeforeLeave, "Teardown must never schedule a new connect")
    }

    @MainActor
    func testRoomSwitchWithUnverifiedCameraStopFailsClosedWithoutConnectingTargetRoom() async {
        let engine = CameraTestMediaEngine()
        let session = makeSession(engine: engine, bridge: CameraTestSystemBridge())

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        let connectCountBefore = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count

        // Room A's camera stop fails during join(roomB) -> MUST fail closed and NOT connect to roomB!
        engine.cameraOffResult = false
        await session.join(roomB)

        XCTAssertEqual(session.phase, .ended, "Unverified camera stop during room switch must fail closed instead of connecting roomB")
        XCTAssertEqual(session.videoProblem, .cameraUnavailable, "Room switch must preserve videoProblem when camera stop is unverified")
        let connectCountAfter = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count
        XCTAssertEqual(connectCountAfter, connectCountBefore)
    }

    @MainActor
    func testOverlappingRoomSwitchABCWithUnverifiedAStopFailsClosedWithoutConnectingC() async {
        let engine = CameraTestMediaEngine()
        let session = makeSession(engine: engine, bridge: CameraTestSystemBridge())

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        let connectCountBefore = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count

        // Suspend A's camera stop during A -> B, then supersede B with join(C) while activeEngineHandle == nil!
        engine.suspendCameraOff = true
        let switchToB = Task { await session.join(roomB) }
        await waitUntil { engine.cameraOffContinuation != nil }

        let switchToC = Task { await session.join(roomC) }
        // Deterministically wait until switchToC enters teardownCall (disconnect(nil)) and awaits A's stop.
        await waitUntil { engine.ops.contains(.disconnect(nil)) }
        XCTAssertEqual(
            engine.ops.filter { if case .connect = $0 { return true }; return false }.count,
            connectCountBefore,
            "No replacement connect may start before roomA's suspended camera stop resolves"
        )

        // A's camera shutdown fails -> BOTH B and C MUST fail closed without connecting!
        engine.resumeCameraOff(false)
        await switchToB.value
        await switchToC.value

        XCTAssertEqual(session.phase, .ended, "Superseding join(C) must await A's pending camera stop and fail closed when it fails")
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)
        let connectCountAfter = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count
        XCTAssertEqual(connectCountAfter, connectCountBefore, "Neither roomB nor roomC may connect after unverified roomA camera stop")

        // Even subsequent join(roomC) or retry() from inactive state MUST fail closed while unresolved!
        await session.join(roomC)
        await session.retry()
        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)
        let connectCountAfterRetry = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count
        XCTAssertEqual(connectCountAfterRetry, connectCountBefore)
    }

    @MainActor
    func testRoomSwitchWithEngineOwnedUnexpectedCameraWhenSessionIsOffFailsClosed() async {
        let engine = CameraTestMediaEngine()
        let session = makeSession(engine: engine, bridge: CameraTestSystemBridge())

        await session.join(roomA)
        // Session believes camera is `.off`, yet engine has an unexpected hardware camera whose shutdown is suspended!
        XCTAssertEqual(session.cameraState, .off)
        let connectCountBefore = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count

        engine.suspendCameraOff = true
        let switchTask = Task { await session.join(roomB) }
        await waitUntil { engine.cameraOffContinuation != nil }

        // Engine-owned hardware stop fails -> replacement join(roomB) MUST fail closed and NOT connect!
        engine.resumeCameraOff(false)
        await switchTask.value

        XCTAssertEqual(session.phase, .ended, "Replacement join must await engine-owned camera verification even when session was .off")
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)
        let connectCountAfter = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count
        XCTAssertEqual(connectCountAfter, connectCountBefore)
    }

    @MainActor
    func testCameraOffTapDuringSuspendedTeardownCoalescesAndAllowsSubsequentJoin() async {
        let engine = CameraTestMediaEngine()
        let session = makeSession(engine: engine, bridge: CameraTestSystemBridge())

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)

        // Suspend leave() teardown inside camera stop; while detached, user taps Camera Off!
        engine.suspendCameraOff = true
        let leaveTask = Task { await session.leave() }
        await waitUntil { engine.cameraOffContinuation != nil }

        let camOffTap = Task { await session.setCameraEnabled(false) }
        // Deterministically wait until the detached Camera Off tap enters the coalescing branch!
        await waitUntil { session.coalescedCameraOffCount == 1 }

        // Pending hardware stop succeeds -> coalesced tap MUST NOT latch unresolved failure!
        engine.resumeCameraOff(true)
        await camOffTap.value
        await leaveTask.value

        XCTAssertEqual(session.phase, .ended)
        XCTAssertNil(session.videoProblem)

        // Subsequent join(roomB) MUST succeed cleanly!
        await session.join(roomB)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.target?.channelId, roomB.channelId)
        await session.leave()
    }

    @MainActor
    func testFailClosedCameraShutdownRecoveryWhenTeardownVerifiesHardwareStop() async {
        let engine = CameraTestMediaEngine()
        let session = makeSession(engine: engine, bridge: CameraTestSystemBridge())

        await session.join(roomA)
        // Trigger failClosedCameraShutdown via `.shutdownFailed`, while teardown's own hardware stop succeeds (`true`).
        engine.cameraOnError = VoiceCameraFailure.shutdownFailed
        engine.cameraOffResult = true
        await session.setCameraEnabled(true)

        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)

        // Because teardown positively verified hardware stop for Room A's handle, subsequent retry() & join(roomB) recover cleanly!
        engine.cameraOnError = nil
        await session.retry()
        XCTAssertEqual(session.phase, .connected, "retry() must recover once handle-scoped teardown verified hardware stop")
        XCTAssertNil(session.errorBanner)

        await session.join(roomB)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.target?.channelId, roomB.channelId)
        await session.leave()
    }

    @MainActor
    func testLateCameraShutdownFailedFromRetiredHandleAWhileBActiveRemainsUnresolvedAfterBTeardown() async throws {
        let engine = CameraTestMediaEngine()
        let session = makeSession(engine: engine, bridge: CameraTestSystemBridge())

        await session.join(roomA)
        let handleA = try XCTUnwrap(engine.activeHandle)

        // Switch cleanly to room B so activeEngineHandle == handleB != handleA.
        await session.join(roomB)
        let handleB = try XCTUnwrap(engine.activeHandle)
        XCTAssertNotEqual(handleA, handleB)

        // Room B's own camera stop succeeds cleanly (`true`), yet late `.cameraShutdownFailed(handle: handleA)`
        // arrives from retired handle A -> failure MUST be attributed to handleA (NOT handleB!),
        // so teardown of handleB cannot clear handleA and subsequent retry() / join() MUST fail closed!
        engine.cameraOffResult = true
        let connectsBefore = engine.ops.filter { if case .connect = $0 { return true }; return false }.count
        engine.onEvent?(.cameraShutdownFailed(handle: handleA))
        await waitUntil { session.phase == .ended }

        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)

        await session.retry()
        XCTAssertEqual(session.phase, .ended, "Retired handle A failure must stay unresolved after B teardown")
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)

        await session.join(roomA)
        XCTAssertEqual(session.phase, .ended, "Subsequent join must fail closed while retired handle A remains unresolved")
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)

        let connectsAfter = engine.ops.filter { if case .connect = $0 { return true }; return false }.count
        XCTAssertEqual(connectsAfter, connectsBefore)
    }

    @MainActor
    func testOverlappingRoomSwitchABCWithShutdownFailedEventDuringTeardownFailsClosedEvenIfStopReturnsTrue() async throws {
        let engine = CameraTestMediaEngine()
        let session = makeSession(engine: engine, bridge: CameraTestSystemBridge())
        let roomC = VoiceCallTarget(
            organisationId: "org-1",
            channelId: "!voice-c:community.kodera.example",
            channelName: "Stage",
            isConfidential: false
        )

        await session.join(roomA)
        let handleA = try XCTUnwrap(engine.activeHandle)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)

        // Suspend A -> B switch inside A's camera shutdown.
        engine.suspendCameraOff = true
        let switchToB = Task { await session.join(roomB) }
        await waitUntil { engine.cameraOffContinuation != nil }

        // Fire `.cameraShutdownFailed(handle: handleA)` during suspended teardown, then overlap switch to C!
        engine.onEvent?(.cameraShutdownFailed(handle: handleA))
        let switchToC = Task { await session.join(roomC) }
        await waitUntil { engine.ops.contains(.disconnect(nil)) }

        let connectsBeforeResume = engine.ops.filter { if case .connect = $0 { return true }; return false }.count
        XCTAssertEqual(connectsBeforeResume, 1, "Neither B nor C may connect while A's shutdown is pending")

        // Even when the shared camera stop resumes with `true`, C MUST still observe handleA's failure
        // and fail closed without connecting!
        engine.resumeCameraOff(true)
        await switchToB.value
        await switchToC.value

        XCTAssertEqual(session.phase, .ended, "Overlapping switch to C must fail closed when .cameraShutdownFailed arrived during A teardown")
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)
        let connectsAfterResume = engine.ops.filter { if case .connect = $0 { return true }; return false }.count
        XCTAssertEqual(connectsAfterResume, 1, "C must never connect after cameraShutdownFailed during A teardown")
    }

    @MainActor
    func testInterruptedConnectWithSuspendedEngineCameraShutdownBlocksReplacementUntilVerified() async {
        // Case A: initial connect(roomA) suspends AFTER engine ownership starts (before VoiceCallSession
        // receives a handle!), unexpected engine camera shutdown is suspended, replacement join(roomB)
        // interrupts -> transport disconnects immediately, roomB CANNOT connect while engine shutdown is
        // pending, and unverified shutdown (`false`) fails closed without connecting roomB!
        let engineA = CameraTestMediaEngine()
        let sessionA = makeSession(engine: engineA, bridge: CameraTestSystemBridge())
        engineA.suspendConnect = true

        let joinA = Task { await sessionA.join(roomA) }
        await waitUntil { engineA.connectContinuation != nil }
        XCTAssertEqual(sessionA.phase, .joining)

        engineA.suspendPendingCameraShutdowns = true
        let switchToB = Task { await sessionA.join(roomB) }
        await waitUntil { engineA.pendingCameraShutdownsContinuation != nil }

        // Transport disconnect already fired immediately; roomB MUST NOT connect yet!
        XCTAssertTrue(engineA.ops.contains(.disconnect(nil)), "Transport disconnect must fire immediately even with nil session handle")
        let connectsBeforeResumeA = engineA.ops.filter { if case .connect = $0 { return true }; return false }.count
        XCTAssertEqual(connectsBeforeResumeA, 1, "Replacement roomB must wait for engine pending camera shutdown")

        engineA.resumePendingCameraShutdowns(false)
        await joinA.value
        await switchToB.value

        XCTAssertEqual(sessionA.phase, .ended, "Unverified engine camera shutdown during interrupted connect must fail closed")
        XCTAssertEqual(sessionA.videoProblem, .cameraUnavailable)
        let connectsAfterFailA = engineA.ops.filter { if case .connect = $0 { return true }; return false }.count
        XCTAssertEqual(connectsAfterFailA, 1, "RoomB must never connect when interrupted connect's camera shutdown fails")

        // Case B: same interrupted connect -> engine pending camera shutdown positively verifies `true` ->
        // replacement roomB connects cleanly ONLY AFTER verification completes!
        let engineB = CameraTestMediaEngine()
        let sessionB = makeSession(engine: engineB, bridge: CameraTestSystemBridge())
        engineB.suspendConnect = true

        let joinA2 = Task { await sessionB.join(roomA) }
        await waitUntil { engineB.connectContinuation != nil }

        engineB.suspendPendingCameraShutdowns = true
        let switchToB2 = Task { await sessionB.join(roomB) }
        await waitUntil { engineB.pendingCameraShutdownsContinuation != nil }

        let connectsBeforeResumeB = engineB.ops.filter { if case .connect = $0 { return true }; return false }.count
        XCTAssertEqual(connectsBeforeResumeB, 1, "RoomB must not connect before engine camera shutdown verifies")

        engineB.resumePendingCameraShutdowns(true)
        await joinA2.value
        await switchToB2.value

        XCTAssertEqual(sessionB.phase, .connected, "RoomB must connect cleanly once engine pending camera shutdown verifies true")
        XCTAssertEqual(sessionB.target?.channelId, roomB.channelId)
        await sessionB.leave()
    }

    @MainActor
    func testDelayedMicrophoneCompletionFromRoomANeverClobbersRoomB() async {
        let engine = CameraTestMediaEngine()
        let session = makeSession(engine: engine, bridge: CameraTestSystemBridge())

        await session.join(roomA)
        XCTAssertFalse(session.isMuted)

        // Start a mute operation on Room A and suspend it before completion.
        engine.suspendMicOff = true
        let roomAMicTask = Task { await session.setMuted(true) }
        await waitUntil { engine.micOffContinuation != nil }

        // Reset preference to unmuted and switch cleanly to Room B!
        await session.leave()
        await session.join(roomB)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertFalse(session.isMuted)

        // Now complete Room A's delayed mic operation -> MUST NOT mute Room B!
        engine.resumeMicOff()
        await roomAMicTask.value

        XCTAssertEqual(session.phase, .connected)
        XCTAssertFalse(session.isMuted, "Delayed mic completion from Room A must never mute Room B")
        await session.leave()
    }

    @MainActor
    func testBackgroundAndCallKitEndCallDuringRoomSwitchTeardown() async {
        // Case A: handleAppDidEnterBackground() during suspended room-switch teardown MUST NOT abort Room B!
        let engineA = CameraTestMediaEngine()
        let sessionA = makeSession(engine: engineA, bridge: CameraTestSystemBridge())
        await sessionA.join(roomA)
        await sessionA.setCameraEnabled(true)
        engineA.suspendCameraOff = true
        let switchTaskA = Task { await sessionA.join(roomB) }
        await waitUntil { engineA.cameraOffContinuation != nil }

        await sessionA.handleAppDidEnterBackground()
        engineA.resumeCameraOff(true)
        await switchTaskA.value

        XCTAssertEqual(sessionA.phase, .connected, "Backgrounding during room-switch teardown must not abort target room B")
        XCTAssertEqual(sessionA.target?.channelId, roomB.channelId)
        XCTAssertTrue(sessionA.isVideoSubscriptionsPaused, "Room B must honor recorded background state")
        await sessionA.leave()

        // Case B: CallKit `.endCall` during suspended room-switch teardown MUST cancel the switch!
        let engineB = CameraTestMediaEngine()
        let bridgeB = CameraTestSystemBridge()
        let sessionB = makeSession(engine: engineB, bridge: bridgeB)
        await sessionB.join(roomA)
        await sessionB.setCameraEnabled(true)
        let connectCountBefore = engineB.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count
        engineB.suspendCameraOff = true
        let switchTaskB = Task { await sessionB.join(roomB) }
        await waitUntil { engineB.cameraOffContinuation != nil }

        bridgeB.onAction?(.endCall)
        await Task.yield()
        engineB.resumeCameraOff(true)
        await switchTaskB.value
        await waitUntil { sessionB.phase == .ended }

        XCTAssertEqual(sessionB.phase, .ended, "CallKit endCall during room-switch teardown must cancel room switch")
        let connectCountAfter = engineB.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count
        XCTAssertEqual(connectCountAfter, connectCountBefore)
    }

    @MainActor
    func testTeardownPreservesUnverifiedCameraStopFailureAndVideoProblem() async {
        // Case A: camera stop returns false during leave() -> videoProblem == .cameraUnavailable preserved!
        let engineA = CameraTestMediaEngine()
        let sessionA = makeSession(engine: engineA, bridge: CameraTestSystemBridge())
        await sessionA.join(roomA)
        await sessionA.setCameraEnabled(true)
        engineA.cameraOffResult = false
        await sessionA.leave()

        XCTAssertEqual(sessionA.phase, .ended)
        XCTAssertEqual(sessionA.videoProblem, .cameraUnavailable, "Unverified camera stop during teardown must preserve videoProblem")

        // Case B: .cameraShutdownFailed emitted while teardown is suspended -> videoProblem == .cameraUnavailable preserved!
        let engineB = CameraTestMediaEngine()
        let sessionB = makeSession(engine: engineB, bridge: CameraTestSystemBridge())
        await sessionB.join(roomA)
        let handleB = engineB.activeHandle
        await sessionB.setCameraEnabled(true)
        engineB.suspendCameraOff = true
        let leaveTask = Task { await sessionB.leave() }
        await waitUntil { engineB.cameraOffContinuation != nil }
        engineB.onEvent?(.cameraShutdownFailed(handle: handleB))
        engineB.resumeCameraOff(true)
        await leaveTask.value

        XCTAssertEqual(sessionB.phase, .ended)
        XCTAssertEqual(sessionB.videoProblem, .cameraUnavailable, "Camera shutdown failure event observed during teardown must not be dropped")
    }

    @MainActor
    func testCallKitAudioSessionDeactivatedDuringRoomSwitchTeardownDoesNotAbortTargetRoom() async {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let session = makeSession(engine: engine, bridge: bridge)

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)

        // Suspend roomA teardown inside camera shutdown, then fire CallKit audioSessionDeactivated!
        engine.suspendCameraOff = true
        let switchTask = Task { await session.join(roomB) }
        await waitUntil { engine.cameraOffContinuation != nil }

        bridge.onAction?(.audioSessionDeactivated)
        await Task.yield()

        engine.resumeCameraOff(true)
        await switchTask.value

        XCTAssertEqual(session.phase, .connected, "CallKit audio deactivation during room-switch teardown must not abort target room B")
        XCTAssertEqual(session.target?.channelId, roomB.channelId)
        XCTAssertNil(session.errorBanner)
        await session.leave()
    }

    @MainActor
    func testReconnectWithUnverifiedCameraStopFailsClosedWithoutReconnecting() async {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let sleepGate = CameraTestSleepGate()
        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { _ in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-failclosed", listenOnly: false)
            },
            sleepMilliseconds: { ms in
                if ms != 1_000 {
                    await sleepGate.recordSleep(ms: ms)
                    return
                }
                try await Task.sleep(nanoseconds: 1_000_000_000)
            },
            randomUnit: { 0.0 } // First reconnect delay is 500ms, strictly distinct from 1000ms elapsed clock!
        )

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        sleepGate.resetRecorded()
        let connectCountBefore = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count

        // Suspend camera shutdown on CONNECTION_LOST reconnect so we can verify intermediate phase != .reconnecting!
        engine.suspendCameraOff = true
        engine.onEvent?(.disconnected(.connectionLost))
        await waitUntil { engine.cameraOffContinuation != nil }
        XCTAssertNotEqual(session.phase, .reconnecting, "Must NOT enter .reconnecting before camera shutdown is verified")
        XCTAssertFalse(sleepGate.invoked)

        // Now resolve camera stop as unverified (false) -> must fail closed directly to .ended and NOT reconnect!
        var disconnectCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if case .disconnect = op {
                disconnectCont?.resume()
                disconnectCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            disconnectCont = cont
            engine.resumeCameraOff(false)
        }
        engine.onOp = nil
        await waitUntil { session.phase == .ended }

        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)
        XCTAssertFalse(sleepGate.invoked, "Unverified camera stop must fail closed BEFORE scheduling reconnect delay")
        let connectCountAfter = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count
        XCTAssertEqual(connectCountAfter, connectCountBefore)
    }

    @MainActor
    func testSupersededRoomSwitchInterruptedByLeaveNeverConnectsTargetRoom() async {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let session = makeSession(engine: engine, bridge: bridge)

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        let connectCountBefore = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count

        // Start switching from roomA -> roomB, suspended inside roomA's camera teardown.
        engine.suspendCameraOff = true
        let switchTask = Task { await session.join(roomB) }
        await waitUntil { engine.cameraOffContinuation != nil }

        // User taps Leave while room switch teardown is suspended -> Leave supersedes room switch
        // and awaits the pending camera shutdown before transitioning to `.ended`!
        let leaveTask = Task { await session.leave() }
        await Task.yield()

        // Release suspended roomA camera teardown -> Leave finishes cleanly & superseded switchTask aborts!
        engine.resumeCameraOff(true)
        await leaveTask.value
        await switchTask.value

        XCTAssertEqual(session.phase, .ended)
        XCTAssertNotEqual(session.target?.channelId, roomB.channelId)
        let connectCountAfter = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count
        XCTAssertEqual(connectCountAfter, connectCountBefore, "Superseded room switch interrupted by leave must never connect target room")
    }

    @MainActor
    func testHoldDeactivateUnholdKeepsAudioPausedUntilAudioSessionActivates() async {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let session = makeSession(engine: engine, bridge: bridge)

        await session.join(roomA)
        engine.ops.removeAll()

        // Fire hold -> audioSessionDeactivated -> unhold synchronously before any spawned task executes!
        var pausedCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if op == .audioPaused(true) {
                pausedCont?.resume()
                pausedCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            pausedCont = cont
            bridge.onAction?(.setHeld(true))
            bridge.onAction?(.audioSessionDeactivated)
            bridge.onAction?(.setHeld(false))
        }
        engine.onOp = nil

        let pauseOpsAfterUnhold = engine.ops.compactMap { op -> Bool? in
            if case let .audioPaused(paused) = op { return paused }
            return nil
        }
        XCTAssertEqual(pauseOpsAfterUnhold.last, true, "Unhold while audio session remains deactivated must enforce setAudioPaused(true)")
        XCTAssertFalse(engine.ops.contains(.mic(true)), "Mic must not resume while audio session is deactivated")

        // Now audio session activates -> audio unpauses and mic resumes cleanly!
        var micResumedCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if op == .mic(true) {
                micResumedCont?.resume()
                micResumedCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            micResumedCont = cont
            bridge.onAction?(.audioSessionActivated)
        }
        engine.onOp = nil
        XCTAssertEqual(engine.ops.last, .mic(true))
        await session.leave()
    }

    @MainActor
    func testLatePiPActivationAfterGraceWindowResumesSubscriptionsAndRejectsNilCallId() async throws {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let sleepGate = CameraTestSleepGate()
        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { _ in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-pip", listenOnly: false)
            },
            sleepMilliseconds: { ms in
                if ms == 400 {
                    try await sleepGate.suspendUntilResumed()
                } else {
                    try await Task.sleep(nanoseconds: 1_000_000_000)
                }
            }
        )

        await session.join(roomA)
        let callId = try XCTUnwrap(session.activeCallId)
        let remoteFeed = VoiceVideoFeed(
            key: "@bob:example:camera:remote",
            userId: "@bob:example",
            displayName: "Bob",
            source: .camera,
            isLocal: false
        )
        engine.onEvent?(.videoFeedsChanged([remoteFeed]))

        // Nil and mismatched callIds MUST be rejected when trying to activate PiP.
        session.setPiPActiveSync(true, forCallId: nil)
        await session.setPiPActive(true, forCallId: nil)
        session.setPiPActiveSync(true, forCallId: UUID())
        await session.setPiPActive(true, forCallId: UUID())

        // Background with PiP auto-start ready -> grace window starts, then expires BEFORE willStart arrives!
        session.setPiPAutoStartReady(true, forCallId: callId)
        await session.handleAppDidEnterBackground()
        XCTAssertFalse(session.isVideoSubscriptionsPaused)
        await waitUntil { sleepGate.isSuspended }

        var pausedCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if case .videoSubscriptionsPaused(_, true) = op {
                pausedCont?.resume()
                pausedCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            pausedCont = cont
            sleepGate.resume()
        }
        engine.onOp = nil
        XCTAssertTrue(session.isVideoSubscriptionsPaused, "Expired grace window must pause remote video while backgrounded")

        // Late PiP willStart + didStart arrive AFTER grace window already paused subscriptions ->
        // even though setPiPActiveSync already flipped isPiPActive = true, setPiPActive MUST reconcile & resume!
        session.setPiPActiveSync(true, forCallId: callId)
        await session.setPiPActive(true, forCallId: callId)
        XCTAssertFalse(session.isVideoSubscriptionsPaused, "Late PiP activation after grace expiry must resume remote video subscriptions")
        XCTAssertTrue(engine.ops.contains { op in
            if case .videoSubscriptionsPaused(_, false) = op { return true }
            return false
        })

        await session.leave()
    }

    @MainActor
    func testPiPTeardownResetWillStartOrderingCallIDFencingAndInitialLowDataPause() async throws {
        let engine = CameraTestMediaEngine()
        let bridge = CameraTestSystemBridge()
        let graceGate = CameraTestSleepGate()
        let session = VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { _ in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-pip-order", listenOnly: false)
            },
            sleepMilliseconds: { ms in
                if ms == 400 {
                    try await graceGate.suspendUntilResumed()
                } else {
                    try await Task.sleep(nanoseconds: 1_000_000_000)
                }
            }
        )

        // Pre-set Low Data Mode BEFORE join -> connect(...) receives startVideoSubscriptionsPaused: true directly!
        await session.setLowDataMode(true)
        await session.join(roomA)
        XCTAssertTrue(session.isVideoSubscriptionsPaused)
        XCTAssertTrue(engine.ops.contains { op in
            if case .connect(_, true) = op { return true }
            return false
        })
        await session.setLowDataMode(false)
        XCTAssertFalse(session.isVideoSubscriptionsPaused)

        // Inject a qualifying remote video feed.
        let remoteFeed = VoiceVideoFeed(
            key: "@bob:example:camera:remote",
            userId: "@bob:example",
            displayName: "Bob",
            source: .camera,
            isLocal: false
        )
        engine.onEvent?(.videoFeedsChanged([remoteFeed]))
        let callAId = try XCTUnwrap(session.activeCallId)

        // Order A: `willStartPictureInPicture` fires BEFORE `.background` -> remote video stays live!
        session.setPiPActiveSync(true, forCallId: callAId)
        await session.handleAppDidEnterBackground()
        XCTAssertFalse(session.isVideoSubscriptionsPaused)

        // Nil and mismatched callId deactivation callbacks MUST be ignored in BOTH sync and async paths!
        session.setPiPActiveSync(false, forCallId: nil)
        await session.setPiPActive(false, forCallId: nil)
        session.setPiPActiveSync(false, forCallId: UUID())
        await session.setPiPActive(false, forCallId: UUID())
        XCTAssertFalse(session.isVideoSubscriptionsPaused, "Nil/mismatched callId deactivation must be ignored")

        // Synchronous deactivation with matching callId while backgrounded MUST reconcile & pause remote video!
        var syncPauseCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if case .videoSubscriptionsPaused(_, true) = op {
                syncPauseCont?.resume()
                syncPauseCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            syncPauseCont = cont
            session.setPiPActiveSync(false, forCallId: callAId)
        }
        engine.onOp = nil
        XCTAssertTrue(session.isVideoSubscriptionsPaused)
        await session.handleAppWillEnterForeground()
        XCTAssertFalse(session.isVideoSubscriptionsPaused)

        // Order B: `.background` fires slightly BEFORE `willStart` while auto-start is ready ->
        // remote video does NOT pause when `willStart` cancels the grace window!
        session.setPiPAutoStartReady(true, forCallId: callAId)
        await session.handleAppDidEnterBackground()
        XCTAssertFalse(session.isVideoSubscriptionsPaused)
        await waitUntil { graceGate.isSuspended }
        session.setPiPActiveSync(true, forCallId: callAId)
        graceGate.resume()
        await Task.yield()
        XCTAssertFalse(session.isVideoSubscriptionsPaused)

        // Teardown synchronously resets PiP state so a subsequent call in roomB does NOT inherit PiP active!
        await session.leave()
        await session.handleAppWillEnterForeground()
        await session.join(roomB)
        await session.handleAppDidEnterBackground()
        XCTAssertTrue(session.isVideoSubscriptionsPaused, "New call must not inherit PiP active from torn-down call")

        await session.leave()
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

        var holdPauseCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if op == .audioPaused(true) {
                holdPauseCont?.resume()
                holdPauseCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            holdPauseCont = cont
            bridge.onAction?(.setHeld(true))
        }
        engine.onOp = nil
        await waitUntil { session.cameraState == .off }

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

        var unholdCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if op == .audioPaused(false) {
                unholdCont?.resume()
                unholdCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            unholdCont = cont
            bridge.onAction?(.setHeld(false))
        }
        engine.onOp = nil
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.cameraState, .off)

        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        var listenOnlyCamOffCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if case .camera(_, false, _) = op {
                listenOnlyCamOffCont?.resume()
                listenOnlyCamOffCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            listenOnlyCamOffCont = cont
            engine.onEvent?(.publishPermissionChanged(canPublish: false))
        }
        engine.onOp = nil
        await waitUntil { session.cameraState == .off }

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
    private func waitUntil(
        timeoutSeconds: TimeInterval = 2.0,
        file: StaticString = #filePath,
        line: UInt = #line,
        _ condition: () -> Bool
    ) async {
        let deadline = Date().addingTimeInterval(timeoutSeconds)
        while !condition() {
            if Date() >= deadline {
                XCTFail("waitUntil timed out after \(timeoutSeconds)s", file: file, line: line)
                return
            }
            await Task.yield()
        }
    }

    @MainActor
    private func makeSession(
        engine: CameraTestMediaEngine,
        bridge: CameraTestSystemBridge
    ) -> VoiceCallSession {
        VoiceCallSession(
            engine: engine,
            systemBridge: bridge,
            grantProvider: { _ in
                RoomGrant(url: URL(string: "wss://community.kodera.example/")!, token: "jwt-cam", listenOnly: false)
            },
            sleepMilliseconds: { ms in
                // Elapsed clock ticks every 1_000 ms; reconnect delays (randomUnit=0.0 -> 500ms) resolve immediately.
                if ms == 1_000 {
                    try await Task.sleep(nanoseconds: 1_000_000_000)
                }
            },
            randomUnit: { 0.0 }
        )
    }
}

@MainActor
private final class CameraTestSleepGate {
    var invoked = false
    private var continuation: CheckedContinuation<Void, any Error>?

    var isSuspended: Bool { continuation != nil }

    func resetRecorded() {
        invoked = false
    }

    func recordSleep(ms: UInt64) {
        invoked = true
    }

    func suspendUntilResumed() async throws {
        invoked = true
        try await withCheckedThrowingContinuation { cont in
            continuation = cont
        }
    }

    func resume() {
        let cont = continuation
        continuation = nil
        cont?.resume()
    }
}
