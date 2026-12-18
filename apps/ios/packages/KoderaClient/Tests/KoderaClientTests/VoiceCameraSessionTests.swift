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
    var cameraOffResult: Bool = true
    var cameraOffError: (any Error)?
    var cameraOnResult: Bool = true
    var cameraOnError: (any Error)?
    var flipError: (any Error)?
    var currentFacing: VoiceCameraFacing = .front
    var onDuringConnect: (@MainActor (CameraTestMediaEngine) -> Void)?
    var suspendCameraOff = false
    var cameraOffContinuation: CheckedContinuation<Bool, Never>?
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
        ops.append(.connect(handle, startVideoSubscriptionsPaused))
        onOp?(.connect(handle, startVideoSubscriptionsPaused))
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
    }

    func resumeCameraOff(_ stopped: Bool) {
        let cont = cameraOffContinuation
        cameraOffContinuation = nil
        cont?.resume(returning: stopped)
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
        try await Task.sleep(nanoseconds: 60_000_000)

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
        while pendingPermissions.count < 1 { await Task.yield() }
        XCTAssertEqual(session.cameraState, .starting)

        let secondEnable = Task { await session.setCameraEnabled(true) }
        while pendingPermissions.count < 2 { await Task.yield() }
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
        engine.onEvent?(.unexpectedLocalCameraActive)
        try await Task.sleep(nanoseconds: 30_000_000)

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
        engine.onEvent?(.reconnecting)
        try await Task.sleep(nanoseconds: 30_000_000)

        XCTAssertEqual(session.phase, .reconnecting)
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertTrue(engine.ops.contains { op in
            if case .camera(_, false, _) = op { return true }
            return false
        })

        // Reconnect completes -> camera stays OFF and stale pre-reconnect permission context is rejected!
        engine.onEvent?(.reconnected)
        try await Task.sleep(nanoseconds: 30_000_000)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.cameraState, .off)
        if let preReconnectContext {
            await session.completeCameraPermissionGrant(true, context: preReconnectContext)
        }
        XCTAssertEqual(session.cameraState, .off)

        // 2. Camera shutdown failure during reconnect emits .cameraShutdownFailed -> fail-closed
        // with .unavailable / .cameraUnavailable (NEVER .microphoneDenied!).
        engine.onEvent?(.cameraShutdownFailed)
        try await Task.sleep(nanoseconds: 30_000_000)
        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)
        XCTAssertNotEqual(session.errorBanner, .microphoneDenied)

        // 3. Server-directed room move -> hard authorization boundary: fail-closed disconnect with .forbidden!
        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        engine.onEvent?(.roomMovedUnexpectedly)
        try await Task.sleep(nanoseconds: 30_000_000)

        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertEqual(session.errorBanner, .forbidden)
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
        while engine.flipContinuation == nil { await Task.yield() }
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
        while engine.flipContinuation == nil { await Task.yield() }
        bridge.onAction?(.setHeld(true))
        try await Task.sleep(nanoseconds: 20_000_000)
        engine.resumeFlip(.back)
        await flipHoldTask.value
        XCTAssertEqual(session.phase, .held)
        XCTAssertEqual(session.cameraState, .off)

        bridge.onAction?(.setHeld(false))
        try await Task.sleep(nanoseconds: 20_000_000)

        // Case C: flip -> background -> compensating shutdown keeps camera OFF.
        await session.setCameraEnabled(true)
        engine.suspendFlip = true
        let flipBgTask = Task { await session.flipCamera() }
        while engine.flipContinuation == nil { await Task.yield() }
        await session.handleAppDidEnterBackground()
        engine.resumeFlip(.back)
        await flipBgTask.value
        XCTAssertEqual(session.cameraState, .off)
        await session.handleAppWillEnterForeground()

        // Case D: flip -> leave / account teardown -> never re-enables camera after leave.
        await session.setCameraEnabled(true)
        engine.suspendFlip = true
        let flipLeaveTask = Task { await session.flipCamera() }
        while engine.flipContinuation == nil { await Task.yield() }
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
        while engine.cameraOffContinuation == nil { await Task.yield() }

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
        while engine.cameraOffContinuation == nil { await Task.yield() }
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
        while session.cameraState != .off { await Task.yield() }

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
                }
                try await Task.sleep(nanoseconds: 1_000_000_000)
            },
            randomUnit: { 1.0 }
        )

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        sleepGate.resetRecorded()
        let connectCountBeforeLeave = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count

        // Suspend leave() inside camera shutdown, then inject a late `.disconnected(.connectionLost)`.
        engine.suspendCameraOff = true
        let leaveTask = Task { await session.leave() }
        while engine.cameraOffContinuation == nil { await Task.yield() }

        engine.onEvent?(.disconnected(.connectionLost))
        await Task.yield()

        engine.resumeCameraOff(true)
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
                }
                try await Task.sleep(nanoseconds: 1_000_000_000)
            },
            randomUnit: { 1.0 }
        )

        await session.join(roomA)
        await session.setCameraEnabled(true)
        XCTAssertEqual(session.cameraState, .on)
        sleepGate.resetRecorded()
        let connectCountBefore = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count

        // Simulate hardware stop failing on CONNECTION_LOST reconnect -> must fail closed and NOT reconnect!
        engine.cameraOffResult = false
        var disconnectCont: CheckedContinuation<Void, Never>?
        engine.onOp = { op in
            if case .disconnect = op {
                disconnectCont?.resume()
                disconnectCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            disconnectCont = cont
            engine.onEvent?(.disconnected(.connectionLost))
        }
        engine.onOp = nil
        while session.phase != .ended { await Task.yield() }

        XCTAssertEqual(session.phase, .ended)
        XCTAssertEqual(session.cameraState, .off)
        XCTAssertEqual(session.videoProblem, .cameraUnavailable)
        XCTAssertFalse(sleepGate.invoked)
        let connectCountAfter = engine.ops.filter {
            if case .connect = $0 { return true }
            return false
        }.count
        XCTAssertEqual(connectCountAfter, connectCountBefore)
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
        while !sleepGate.isSuspended { await Task.yield() }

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
        let session = makeSession(engine: engine, bridge: bridge, sleepMs: 15)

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

        // Stale callId callback MUST be ignored.
        await session.setPiPActive(false, forCallId: UUID())
        XCTAssertFalse(session.isVideoSubscriptionsPaused)

        // Matching callId PiP stop while backgrounded pauses remote video.
        await session.setPiPActive(false, forCallId: callAId)
        XCTAssertTrue(session.isVideoSubscriptionsPaused)
        await session.handleAppWillEnterForeground()
        XCTAssertFalse(session.isVideoSubscriptionsPaused)

        // Order B: `.background` fires slightly BEFORE `willStart` while auto-start is ready ->
        // remote video does NOT pause when `willStart` arrives within the grace window.
        session.setPiPAutoStartReady(true, forCallId: callAId)
        await session.handleAppDidEnterBackground()
        XCTAssertFalse(session.isVideoSubscriptionsPaused)
        session.setPiPActiveSync(true, forCallId: callAId)
        try await Task.sleep(nanoseconds: 35_000_000)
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

        bridge.onAction?(.setHeld(false))
        try await Task.sleep(nanoseconds: 30_000_000)
        XCTAssertEqual(session.phase, .connected)
        XCTAssertEqual(session.cameraState, .off)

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
