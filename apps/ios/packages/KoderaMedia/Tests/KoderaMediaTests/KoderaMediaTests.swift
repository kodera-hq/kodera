import XCTest
import KoderaClient
import LiveKit
@testable import KoderaMedia

final class KoderaMediaTests: XCTestCase {
    func testSdkVersionPinMatchesTrackDF2() {
        XCTAssertEqual(KoderaMediaModule.sdkVersion, "2.21.0")
    }

    @MainActor
    func testParticipantIdAndDisplayNameMapping() {
        XCTAssertEqual(
            LiveKitMediaEngine.participantId(from: "@lea:community.kodera.example|DEVICE99"),
            "@lea:community.kodera.example"
        )
        XCTAssertEqual(
            LiveKitMediaEngine.displayName(for: "@lea:community.kodera.example|DEVICE99", liveKitName: nil),
            "lea"
        )
        XCTAssertEqual(
            LiveKitMediaEngine.displayName(for: "@lea:community.kodera.example|DEVICE99", liveKitName: "Léa Rousseau"),
            "Léa Rousseau"
        )
    }

    @MainActor
    func testDisconnectReasonMapping() {
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(nil), .clientInitiated)
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(.cancelled), .clientInitiated)
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(.participantRemoved), .removed)
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(.roomDeleted), .roomClosed)
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(.duplicateIdentity), .elsewhere)
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(.insufficientPermissions), .insufficientPermissions)
        XCTAssertEqual(LiveKitMediaEngine.mapDisconnectReason(.network), .connectionLost)
    }

    @MainActor
    func testDisconnectWhenIdleIsSafeAndIdempotent() async {
        let engine = LiveKitMediaEngine()
        await engine.disconnect()
        await engine.disconnect()
    }

    func testAdaptiveCaptureProfilePolicy() {
        let lowPower = LiveKitMediaEngine.resolveCaptureProfile(
            isLowPowerMode: true,
            isConstrained: false,
            isExpensive: false
        )
        XCTAssertEqual(lowPower.dimensions, .h360_169)
        XCTAssertEqual(lowPower.fps, 24)

        let cellular = LiveKitMediaEngine.resolveCaptureProfile(
            isLowPowerMode: false,
            isConstrained: false,
            isExpensive: true
        )
        XCTAssertEqual(cellular.dimensions, .h540_169)
        XCTAssertEqual(cellular.fps, 24)

        let constrained = LiveKitMediaEngine.resolveCaptureProfile(
            isLowPowerMode: false,
            isConstrained: true,
            isExpensive: false
        )
        XCTAssertEqual(constrained.dimensions, .h540_169)
        XCTAssertEqual(constrained.fps, 24)

        let wifi = LiveKitMediaEngine.resolveCaptureProfile(
            isLowPowerMode: false,
            isConstrained: false,
            isExpensive: false
        )
        XCTAssertEqual(wifi.dimensions, .h720_169)
        XCTAssertEqual(wifi.fps, 30)
    }

    @MainActor
    func testVideoTrackRegistryFencesByHandleAndMonotonicBindingId() {
        let registry = LiveKitVideoTrackRegistry()
        let handleA = UUID()
        let handleB = UUID()

        XCTAssertEqual(registry.bindingId, 0)
        registry.update(handle: handleA, tracks: [:])
        XCTAssertEqual(registry.bindingId, 1)
        XCTAssertEqual(registry.activeHandle, handleA)
        // Non-nil handle lookup enforces exact match (stale handle returns nil).
        XCTAssertNil(registry.track(forKey: "any", expectedHandle: handleB))

        // Clearing with a stale handle never clobbers the active handle.
        registry.clear(forHandle: handleB)
        XCTAssertEqual(registry.activeHandle, handleA)
        XCTAssertEqual(registry.bindingId, 1)

        registry.clear(forHandle: handleA)
        XCTAssertNil(registry.activeHandle)
        XCTAssertEqual(registry.bindingId, 2)
    }

    func testRoomOptionsDisablesAutomaticBackgroundVideoSuspension() {
        let options = LiveKitMediaEngine.makeRoomOptions(captureOptions: CameraCaptureOptions())
        XCTAssertFalse(options.suspendLocalVideoTracksInBackground, "Kodera must own 100% of camera lifecycle across background/foreground")
        XCTAssertTrue(options.adaptiveStream)
        XCTAssertTrue(options.dynacast)
        XCTAssertTrue(options.stopLocalTrackOnUnpublish)
    }

    // MARK: - Production CameraLifecycleCoordinator Concurrency & Fail-Closed Tests

    @MainActor
    func testCancelledStartSuspendedInDeviceResolutionNeverPublishes() async throws {
        // Case A: start suspended in resolveDeviceId -> explicit OFF arrives -> NEVER publishes.
        let resolverA = FakeCameraDeviceResolver()
        let roomA = FakeCameraDriverRoom()
        let coordinatorA = CameraLifecycleCoordinator(deviceResolver: resolverA)
        let handleA = UUID()
        coordinatorA.bindConnection(handle: handleA, room: roomA, listenOnly: false, pausedForHold: false)

        resolverA.suspendNextResolve = true
        let startTaskA = Task { try await coordinatorA.setCameraEnabled(handle: handleA, enabled: true, facing: .front) }
        await waitUntil { resolverA.resolveContinuation != nil }

        let offTaskA = Task { try await coordinatorA.setCameraEnabled(handle: handleA, enabled: false, facing: .front) }
        // Wait deterministically until OFF intent has synchronously flipped desiredCameraEnabled = false.
        await waitUntil { !coordinatorA.isCameraDesiredOn }

        resolverA.resumeResolve("front-cam")
        do {
            _ = try await startTaskA.value
            XCTFail("Cancelled start must throw CancellationError")
        } catch is CancellationError {
            // Expected
        }
        let stoppedA = try await offTaskA.value
        XCTAssertTrue(stoppedA)
        XCTAssertEqual(roomA.publishCallCount, 0, "Cancelled start must NEVER publish camera track")
        XCTAssertFalse(coordinatorA.isCameraDesiredOn)

        // Case B: start suspended in resolveDeviceId -> reconnect start arrives -> NEVER publishes.
        let resolverB = FakeCameraDeviceResolver()
        let roomB = FakeCameraDriverRoom()
        let coordinatorB = CameraLifecycleCoordinator(deviceResolver: resolverB)
        let handleB = UUID()
        coordinatorB.bindConnection(handle: handleB, room: roomB, listenOnly: false, pausedForHold: false)

        resolverB.suspendNextResolve = true
        let startTaskB = Task { try await coordinatorB.setCameraEnabled(handle: handleB, enabled: true, facing: .front) }
        await waitUntil { resolverB.resolveContinuation != nil }

        coordinatorB.handleReconnectStarted(handle: handleB, room: roomB)
        resolverB.resumeResolve("front-cam")
        do {
            _ = try await startTaskB.value
            XCTFail("Start invalidated by reconnect must throw CancellationError")
        } catch is CancellationError {
            // Expected
        }
        // Drain FIFO queue deterministically via an idempotent stop.
        let stoppedB = try await coordinatorB.setCameraEnabled(handle: handleB, enabled: false, facing: .front)
        XCTAssertTrue(stoppedB)
        XCTAssertEqual(roomB.publishCallCount, 0, "Reconnect-invalidated start must NEVER publish camera track")
        XCTAssertFalse(coordinatorB.isCameraDesiredOn)
    }

    @MainActor
    func testSynchronousFlipInFlightBlocksOverlappingQueuedFlip() async throws {
        let resolver = FakeCameraDeviceResolver()
        let room = FakeCameraDriverRoom()
        let coordinator = CameraLifecycleCoordinator(deviceResolver: resolver)
        let handle = UUID()
        coordinator.bindConnection(handle: handle, room: room, listenOnly: false, pausedForHold: false)

        let started = try await coordinator.setCameraEnabled(handle: handle, enabled: true, facing: .front)
        XCTAssertTrue(started)
        let track = try XCTUnwrap(room.activeTrack)

        track.suspendNextSwitch = true
        let firstFlip = Task { try await coordinator.flipCamera(handle: handle) }
        await waitUntil { track.switchContinuation != nil }

        // Second overlapping flip MUST be rejected immediately before queueing.
        do {
            _ = try await coordinator.flipCamera(handle: handle)
            XCTFail("Second overlapping flip must throw VoiceCameraFailure.cameraUnavailable")
        } catch let failure as VoiceCameraFailure {
            XCTAssertEqual(failure, .cameraUnavailable)
        }

        track.resumeSwitch(resultFacing: .back)
        let finalFacing = try await firstFlip.value
        XCTAssertEqual(finalFacing, .back)
        XCTAssertEqual(track.switchCallCount, 1)
    }

    @MainActor
    func testUnexpectedLocalCameraActivityStopsAndFailsClosedWhenUnverified() async {
        // Case A: hardware stops cleanly via coordinator's own unexpected-activity handler
        // (WITHOUT calling stopForTeardown to do the shutdown!).
        let roomClean = FakeCameraDriverRoom()
        let rogueClean = FakeCameraDriverTrack(facing: .front, stopsCleanly: true)
        roomClean.activeTrack = rogueClean
        roomClean.isCameraEnabled = true

        let coordinatorClean = CameraLifecycleCoordinator(deviceResolver: FakeCameraDeviceResolver())
        var eventsClean: [CameraLifecycleCoordinator.Event] = []
        coordinatorClean.onEvent = { eventsClean.append($0) }
        let handleClean = UUID()
        coordinatorClean.bindConnection(handle: handleClean, room: roomClean, listenOnly: false, pausedForHold: false)

        var stopCont: CheckedContinuation<Void, Never>?
        rogueClean.onStopCapture = {
            stopCont?.resume()
            stopCont = nil
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            stopCont = cont
            coordinatorClean.handleUnexpectedLocalCameraActivity(handle: handleClean, room: roomClean)
        }
        XCTAssertEqual(roomClean.unpublishCallCount, 1)
        XCTAssertTrue(rogueClean.isCapturerStopped, "Unexpected-activity handler itself must stop hardware")
        XCTAssertFalse(eventsClean.contains(.unexpectedLocalCameraActive(handle: handleClean)))

        // Case B: hardware refuses to stop -> emits .unexpectedLocalCameraActive(handle:) fail-closed event!
        let roomStuck = FakeCameraDriverRoom()
        let rogueStuck = FakeCameraDriverTrack(facing: .front, stopsCleanly: false)
        roomStuck.activeTrack = rogueStuck
        roomStuck.isCameraEnabled = true

        let coordinatorStuck = CameraLifecycleCoordinator(deviceResolver: FakeCameraDeviceResolver())
        var eventsStuck: [CameraLifecycleCoordinator.Event] = []
        var failClosedContinuation: CheckedContinuation<Void, Never>?
        let handleStuck = UUID()
        coordinatorStuck.onEvent = { event in
            eventsStuck.append(event)
            if event == .unexpectedLocalCameraActive(handle: handleStuck) {
                failClosedContinuation?.resume()
                failClosedContinuation = nil
            }
        }
        coordinatorStuck.bindConnection(handle: handleStuck, room: roomStuck, listenOnly: false, pausedForHold: false)

        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            failClosedContinuation = cont
            coordinatorStuck.handleUnexpectedLocalCameraActivity(handle: handleStuck, room: roomStuck)
        }
        XCTAssertTrue(eventsStuck.contains(.unexpectedLocalCameraActive(handle: handleStuck)))
        XCTAssertGreaterThan(rogueStuck.stopCaptureCallCount, 0)
    }

    @MainActor
    func testRoomMovedDisconnectsImmediatelyIndependentOfBlockedCameraQueueAndReportsShutdownFailure() async throws {
        // Case A: FIFO camera queue is blocked inside resolveDeviceId ->
        // room move MUST emit .roomMovedUnexpectedly AND disconnect room IMMEDIATELY BEFORE resolve resumes!
        let resolver = FakeCameraDeviceResolver()
        let room = FakeCameraDriverRoom()
        let coordinator = CameraLifecycleCoordinator(deviceResolver: resolver)
        var events: [CameraLifecycleCoordinator.Event] = []
        coordinator.onEvent = { events.append($0) }
        let handle = UUID()
        coordinator.bindConnection(handle: handle, room: room, listenOnly: false, pausedForHold: true)

        // Reset pausedForHold = false so start can enter resolveDeviceId, then enter hold? Simpler: start first, then verify disconnect while blocked!
        coordinator.updatePausedForHold(false)
        resolver.suspendNextResolve = true
        let startTask = Task { try await coordinator.setCameraEnabled(handle: handle, enabled: true, facing: .front) }
        await waitUntil { resolver.resolveContinuation != nil }

        var disconnectCont: CheckedContinuation<Void, Never>?
        room.onDisconnect = {
            disconnectCont?.resume()
            disconnectCont = nil
        }
        var cleanupCompleted = false
        var cleanupCont: CheckedContinuation<Void, Never>?

        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            disconnectCont = cont
            coordinator.handleRoomMoved(handle: handle, room: room) {
                cleanupCompleted = true
                cleanupCont?.resume()
                cleanupCont = nil
            }
            // Synchronous revocation happens BEFORE any await!
            XCTAssertEqual(events, [.roomMovedUnexpectedly])
        }

        // Transport AND non-blocking audio suppression ALREADY ran while resolveDeviceId is STILL blocked!
        XCTAssertEqual(room.suppressAudioCallCount, 1, "Room move must suppress outgoing audio non-blockingly")
        XCTAssertEqual(room.disconnectCallCount, 1, "Room move must disconnect transport immediately independent of blocked camera FIFO")
        XCTAssertFalse(cleanupCompleted, "Cleanup delegate must stay attached until camera stop finishes too")

        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            cleanupCont = cont
            resolver.resumeResolve("front-cam")
        }
        _ = try? await startTask.value
        XCTAssertEqual(room.publishCallCount, 0)
        XCTAssertTrue(cleanupCompleted)

        // Even if activeHandle was already detached, handleRoomMoved MUST still disconnect immediately
        // WITHOUT cutting process-wide audio for a replacement active call!
        let detachedRoom = FakeCameraDriverRoom()
        var detachedDiscCont: CheckedContinuation<Void, Never>?
        detachedRoom.onDisconnect = {
            detachedDiscCont?.resume()
            detachedDiscCont = nil
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            detachedDiscCont = cont
            coordinator.handleRoomMoved(handle: UUID(), room: detachedRoom)
        }
        XCTAssertEqual(detachedRoom.suppressAudioCallCount, 0, "Detached stale room move must not cut a replacement call's audio")
        XCTAssertEqual(detachedRoom.disconnectCallCount, 1)

        // Case B: room move while held + unverified track -> emits .cameraShutdownFailed (NOT discarded!)
        // AND resets pausedForHold state cleanly for next connection.
        let roomB = FakeCameraDriverRoom()
        let stuckTrack = FakeCameraDriverTrack(facing: .front, stopsCleanly: false)
        roomB.activeTrack = stuckTrack
        roomB.isCameraEnabled = true
        let coordinatorB = CameraLifecycleCoordinator(deviceResolver: FakeCameraDeviceResolver())
        var eventsB: [CameraLifecycleCoordinator.Event] = []
        var failCont: CheckedContinuation<Void, Never>?
        let handleB = UUID()
        coordinatorB.onEvent = { event in
            eventsB.append(event)
            if event == .cameraShutdownFailed(handle: handleB) {
                failCont?.resume()
                failCont = nil
            }
        }
        coordinatorB.bindConnection(handle: handleB, room: roomB, listenOnly: false, pausedForHold: true)

        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            failCont = cont
            coordinatorB.handleRoomMoved(handle: handleB, room: roomB)
        }
        XCTAssertTrue(eventsB.contains(.roomMovedUnexpectedly))
        XCTAssertTrue(eventsB.contains(.cameraShutdownFailed(handle: handleB)), "Unverified camera stop on room move must emit .cameraShutdownFailed(handle:)")
        XCTAssertEqual(roomB.disconnectCallCount, 1)
    }

    @MainActor
    func testMultipleDistinctPhysicalTracksAllVerifiedAndFlipDeviceLookupErrorStopsHardware() async throws {
        // Case A: retained track A AND distinct published track B -> BOTH must be individually verified stopped!
        let resolver = FakeCameraDeviceResolver()
        let room = FakeCameraDriverRoom()
        let coordinator = CameraLifecycleCoordinator(deviceResolver: resolver)
        let handleA = UUID()
        coordinator.bindConnection(handle: handleA, room: room, listenOnly: false, pausedForHold: false)

        let started = try await coordinator.setCameraEnabled(handle: handleA, enabled: true, facing: .front)
        XCTAssertTrue(started)
        let trackA = try XCTUnwrap(room.activeTrack)

        // Replace room's active track with a distinct physical track B that initially refuses to stop!
        let trackB = FakeCameraDriverTrack(facing: .front, stopsCleanly: false)
        room.activeTrack = trackB

        let firstStop = try await coordinator.setCameraEnabled(handle: handleA, enabled: false, facing: .front)
        XCTAssertFalse(firstStop, "Stop must return false when second distinct physical track B remains running")
        XCTAssertTrue(trackA.isCapturerStopped, "First retained physical track A must still have been stopped")
        XCTAssertFalse(trackB.isCapturerStopped)
        XCTAssertTrue(coordinator.hasUnverifiedRetainedTrack, "Unverified track B must remain retained for retry")

        // Retry cleanup once track B can stop -> succeeds and clears retained tracks!
        trackB.stopsCleanly = true
        let secondStop = try await coordinator.setCameraEnabled(handle: handleA, enabled: false, facing: .front)
        XCTAssertTrue(secondStop)
        XCTAssertTrue(trackB.isCapturerStopped)
        XCTAssertFalse(coordinator.hasUnverifiedRetainedTrack)

        // Case B: flip device-lookup throws VoiceCameraFailure -> MUST still run verified camera shutdown!
        let resolverF = FakeCameraDeviceResolver()
        let roomF = FakeCameraDriverRoom()
        let coordinatorF = CameraLifecycleCoordinator(deviceResolver: resolverF)
        let handleF = UUID()
        coordinatorF.bindConnection(handle: handleF, room: roomF, listenOnly: false, pausedForHold: false)

        let startedF = try await coordinatorF.setCameraEnabled(handle: handleF, enabled: true, facing: .front)
        XCTAssertTrue(startedF)
        let trackF = try XCTUnwrap(roomF.activeTrack)
        trackF.stopsCleanly = false
        resolverF.nextResolveError = VoiceCameraFailure.cameraInUse

        do {
            _ = try await coordinatorF.flipCamera(handle: handleF)
            XCTFail("Flip device lookup error with unverified shutdown must throw .shutdownFailed")
        } catch let failure as VoiceCameraFailure {
            XCTAssertEqual(failure, .shutdownFailed)
        }
        XCTAssertGreaterThan(trackF.stopCaptureCallCount, 0, "Flip device lookup error must run verified camera shutdown")
    }

    @MainActor
    func testRetiredRoomUnexpectedCameraWithNilActiveHandleStillEmitsCameraShutdownFailed() async throws {
        let room = FakeCameraDriverRoom()
        let stuckTrack = FakeCameraDriverTrack(facing: .front, stopsCleanly: false)
        room.activeTrack = stuckTrack
        room.isCameraEnabled = true

        let coordinator = CameraLifecycleCoordinator(deviceResolver: FakeCameraDeviceResolver())
        let handle = UUID()
        coordinator.bindConnection(handle: handle, room: room, listenOnly: false, pausedForHold: false)
        // Detach active connection so activeHandle == nil (retired room with NO replacement connection).
        _ = coordinator.detachActiveConnection(expectedHandle: handle)

        var events: [CameraLifecycleCoordinator.Event] = []
        var failCont: CheckedContinuation<Void, Never>?
        coordinator.onEvent = { event in
            events.append(event)
            if event == .cameraShutdownFailed(handle: handle) {
                failCont?.resume()
                failCont = nil
            }
        }

        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            failCont = cont
            coordinator.handleUnexpectedLocalCameraActivity(handle: handle, room: room)
        }
        XCTAssertTrue(events.contains(.cameraShutdownFailed(handle: handle)), "Unverified stop on retired room with activeHandle == nil must still emit .cameraShutdownFailed(handle:)")
    }

    @MainActor
    func testUnverifiedTrackBlocksRestartOnSameHandleUntilRetryCleanupSucceeds() async throws {
        let resolver = FakeCameraDeviceResolver()
        let room = FakeCameraDriverRoom()
        let coordinator = CameraLifecycleCoordinator(deviceResolver: resolver)
        let handle = UUID()
        coordinator.bindConnection(handle: handle, room: room, listenOnly: false, pausedForHold: false)

        let started = try await coordinator.setCameraEnabled(handle: handle, enabled: true, facing: .front)
        XCTAssertTrue(started)
        let track = try XCTUnwrap(room.activeTrack)
        track.stopsCleanly = false

        // Failed stop leaves an unverified track on handle -> restarting on the SAME handle MUST throw .shutdownFailed!
        let stopped = try await coordinator.setCameraEnabled(handle: handle, enabled: false, facing: .front)
        XCTAssertFalse(stopped)
        let publishBefore = room.publishCallCount
        do {
            _ = try await coordinator.setCameraEnabled(handle: handle, enabled: true, facing: .front)
            XCTFail("Unverified failed-stop track must block restart even on the SAME handle")
        } catch let failure as VoiceCameraFailure {
            XCTAssertEqual(failure, .shutdownFailed)
        }
        XCTAssertEqual(room.publishCallCount, publishBefore)

        // Retry cleanup once hardware stops -> same-handle restart succeeds cleanly!
        track.stopsCleanly = true
        let retriedStop = try await coordinator.setCameraEnabled(handle: handle, enabled: false, facing: .front)
        XCTAssertTrue(retriedStop)
        let restarted = try await coordinator.setCameraEnabled(handle: handle, enabled: true, facing: .front)
        XCTAssertTrue(restarted)
    }

    @MainActor
    func testSetMicrophoneEnabledWhenDisconnectedNeverLeaksPendingMicIntent() async throws {
        let engine = LiveKitMediaEngine()
        XCTAssertFalse(engine.hasPendingMicIntentForTesting)
        try await engine.setMicrophoneEnabled(false)
        XCTAssertFalse(engine.hasPendingMicIntentForTesting, "setMicrophoneEnabled while disconnected must never poison hasPendingMicIntent for next call")
        await engine.disconnect()
        try await engine.setMicrophoneEnabled(false)
        XCTAssertFalse(engine.hasPendingMicIntentForTesting)
    }

    @MainActor
    func testRetiringAudioSuppressionTokensFenceReentrantTeardown() async throws {
        var appliedAvailability: [Bool] = []
        let engine = LiveKitMediaEngine(applyAudioEngineAvailability: { enabled in
            appliedAvailability.append(enabled)
        })
        XCTAssertEqual(engine.activeRetiringAudioSuppressionCountForTesting, 0)

        let tokenA = engine.beginRetiringAudioSuppressionTokenForTesting()
        let tokenB = engine.beginRetiringAudioSuppressionTokenForTesting()
        XCTAssertEqual(engine.activeRetiringAudioSuppressionCountForTesting, 2)
        XCTAssertEqual(appliedAvailability, [false, false])

        // Reentrant idle disconnect AND `setAudioPaused(false)` MUST NEVER restore `.default` (true)
        // while retiring transport tokens remain active!
        await engine.disconnect()
        try await engine.setAudioPaused(false)
        XCTAssertEqual(engine.activeRetiringAudioSuppressionCountForTesting, 2)
        XCTAssertFalse(appliedAvailability.contains(true), "Audio availability must never flip to .default while retiring disconnects are in flight")

        // Idempotent release of tokenA keeps tokenB fenced (still false).
        engine.endRetiringAudioSuppressionTokenForTesting(tokenA)
        engine.endRetiringAudioSuppressionTokenForTesting(tokenA)
        XCTAssertEqual(engine.activeRetiringAudioSuppressionCountForTesting, 1)
        XCTAssertEqual(appliedAvailability.last, false)

        // Only once the final tokenB finishes does centralized reconciliation restore `.default` (true)!
        engine.endRetiringAudioSuppressionTokenForTesting(tokenB)
        XCTAssertEqual(engine.activeRetiringAudioSuppressionCountForTesting, 0)
        XCTAssertEqual(appliedAvailability.last, true)
    }

    @MainActor
    func testSetCameraDisabledAfterDetachCoalescesOntoRetiredRoomDriverCleanupAndPropagatesFailure() async throws {
        let room = FakeCameraDriverRoom()
        // Unexpected track present ONLY on the retired room driver (never retained via setCameraEnabled(true))!
        let rogueTrack = FakeCameraDriverTrack(facing: .front, stopsCleanly: false)
        room.activeTrack = rogueTrack
        room.isCameraEnabled = true
        room.suspendNextUnpublish = true

        let coordinator = CameraLifecycleCoordinator(deviceResolver: FakeCameraDeviceResolver())
        let handle = UUID()
        coordinator.bindConnection(handle: handle, room: room, listenOnly: false, pausedForHold: false)

        // Simulate disconnect() registering the shared retired-room stop task BEFORE detaching activeHandle!
        let retiringTask = coordinator.beginRetiringStop(handle: handle, explicitRoom: room)
        _ = coordinator.detachActiveConnection(expectedHandle: handle)
        await waitUntil { room.unpublishContinuation != nil }

        // Concurrent `setCameraEnabled(handle, enabled: false)` AFTER detach MUST coalesce onto the
        // retired room driver cleanup rather than seeing `room == nil` and returning `true` prematurely!
        let callerStopTask = Task {
            try await coordinator.setCameraEnabled(handle: handle, enabled: false, facing: .front)
        }
        // Deterministically wait until caller enters the coalescing branch before releasing unpublish!
        await waitUntil { coordinator.retiringStopCoalesceCount == 1 }
        // Release retired room driver's suspended unpublish; rogueTrack refuses to stop -> BOTH return false!
        room.resumeUnpublish()
        let retiringResult = await retiringTask.value
        let callerResult = try await callerStopTask.value
        XCTAssertFalse(retiringResult)
        XCTAssertFalse(callerResult, "Detached setCameraEnabled(false) must await retired-room cleanup and propagate false on unverified stop")
        XCTAssertEqual(rogueTrack.stopCaptureCallCount, 8, "Coalesced stop must share one single 8-attempt verification pass")

        // Once hardware stops cleanly, retry cleanup succeeds!
        rogueTrack.stopsCleanly = true
        let retryResult = try await coordinator.setCameraEnabled(handle: handle, enabled: false, facing: .front)
        XCTAssertTrue(retryResult)
    }

    @MainActor
    func testBeginRetiringStopRetainsTrackSynchronouslyBeforeBlockedFIFOPublicationRemoval() async throws {
        let resolver = FakeCameraDeviceResolver()
        let room = FakeCameraDriverRoom()
        let coordinator = CameraLifecycleCoordinator(deviceResolver: resolver)
        let handle = UUID()
        coordinator.bindConnection(handle: handle, room: room, listenOnly: false, pausedForHold: false)

        // Block the camera FIFO queue inside `resolveDeviceId`.
        resolver.suspendNextResolve = true
        let blockedStart = Task { try await coordinator.setCameraEnabled(handle: handle, enabled: true, facing: .front) }
        await waitUntil { resolver.resolveContinuation != nil }

        // Attach an unexpected live track ONLY on the room driver (never retained by start), then call
        // `beginRetiringStop` while the FIFO is blocked — track MUST be retained SYNCHRONOUSLY!
        let rogueTrack = FakeCameraDriverTrack(facing: .front, stopsCleanly: false)
        room.activeTrack = rogueTrack
        room.isCameraEnabled = true

        let retiringTask = coordinator.beginRetiringStop(handle: handle, explicitRoom: room)
        _ = coordinator.detachActiveConnection(expectedHandle: handle)

        // Simulate `room.disconnect()` removing the publication BEFORE the FIFO unblocks!
        room.activeTrack = nil
        room.isCameraEnabled = false

        let callerStopTask = Task {
            try await coordinator.setCameraEnabled(handle: handle, enabled: false, facing: .front)
        }
        await waitUntil { coordinator.retiringStopCoalesceCount == 1 }

        // Now unblock the FIFO -> synchronously retained rogueTrack MUST still be drained and fail verification!
        resolver.resumeResolve("front-cam")
        _ = try? await blockedStart.value

        let retiringResult = await retiringTask.value
        let callerResult = try await callerStopTask.value
        XCTAssertFalse(retiringResult, "Synchronous track capture before FIFO unblock must detect unverified hardware stop")
        XCTAssertFalse(callerResult, "Coalesced caller must also receive false when synchronously retained track fails stop")
        XCTAssertEqual(rogueTrack.stopCaptureCallCount, 8)
    }

    @MainActor
    func testOrdinaryStopSuspendedInUnpublishPreservesConcurrentlyRetainedTrackBForRetiringStop() async throws {
        let resolver = FakeCameraDeviceResolver()
        let room = FakeCameraDriverRoom()
        let coordinator = CameraLifecycleCoordinator(deviceResolver: resolver)
        let handle = UUID()
        coordinator.bindConnection(handle: handle, room: room, listenOnly: false, pausedForHold: false)

        // Start camera cleanly -> physical track A is retained and published.
        let started = try await coordinator.setCameraEnabled(handle: handle, enabled: true, facing: .front)
        XCTAssertTrue(started)
        let trackA = try XCTUnwrap(room.activeTrack)
        trackA.stopsCleanly = true

        // Suspend ordinary stop inside `unpublishCameraPublication()` after snapshotting track A.
        room.suspendNextUnpublish = true
        let ordinaryStopTask = Task {
            try await coordinator.setCameraEnabled(handle: handle, enabled: false, facing: .front)
        }
        await waitUntil { room.unpublishContinuation != nil }

        // While ordinary stop is suspended in `unpublish`, distinct physical track B appears on room,
        // `beginRetiringStop` synchronously retains B into `retainedTracksByHandle[handle]`,
        // and then the room publication for B disappears BEFORE ordinary stop finishes!
        let trackB = FakeCameraDriverTrack(facing: .front, stopsCleanly: false)
        room.activeTrack = trackB
        room.isCameraEnabled = true

        let retiringTask = coordinator.beginRetiringStop(handle: handle, explicitRoom: room)
        _ = coordinator.detachActiveConnection(expectedHandle: handle)

        room.activeTrack = nil
        room.isCameraEnabled = false

        // Resume ordinary stop -> verifies track A, drains concurrently retained track B (NOT wiping it!),
        // and BOTH ordinary stop and retiring stop fail closed when B refuses to stop!
        room.resumeUnpublish()
        let ordinaryResult = try await ordinaryStopTask.value
        let retiringResult = await retiringTask.value

        XCTAssertFalse(ordinaryResult, "Ordinary stop must also drain newly retained track B and fail closed when B refuses to stop")
        XCTAssertTrue(trackA.isCapturerStopped)
        XCTAssertFalse(retiringResult, "Retiring stop must still observe unverified track B and propagate false")
        XCTAssertGreaterThanOrEqual(trackB.stopCaptureCallCount, 8)
    }

    @MainActor
    func testCoalescedRetiringStopRetainingTrackBWhileFirstRetiringStopSuspendedInUnpublishDrainsAndPropagatesFailure() async throws {
        let resolver = FakeCameraDeviceResolver()
        let room = FakeCameraDriverRoom()
        let coordinator = CameraLifecycleCoordinator(deviceResolver: resolver)
        let handle = UUID()
        coordinator.bindConnection(handle: handle, room: room, listenOnly: false, pausedForHold: false)

        // Start camera -> physical track A is published and stops cleanly.
        let started = try await coordinator.setCameraEnabled(handle: handle, enabled: true, facing: .front)
        XCTAssertTrue(started)
        let trackA = try XCTUnwrap(room.activeTrack)
        trackA.stopsCleanly = true

        // Suspend FIRST retiring stop inside `unpublishCameraPublication()`.
        room.suspendNextUnpublish = true
        let retiringTask1 = coordinator.beginRetiringStop(handle: handle, explicitRoom: room)
        await waitUntil { room.unpublishContinuation != nil }

        // Distinct physical track B appears on room; SECOND retiring stop coalesces onto retiringTask1
        // and synchronously retains track B; then room publication for B disappears before unpublish resumes!
        let trackB = FakeCameraDriverTrack(facing: .front, stopsCleanly: false)
        room.activeTrack = trackB
        room.isCameraEnabled = true

        let retiringTask2 = coordinator.beginRetiringStop(handle: handle, explicitRoom: room)
        XCTAssertEqual(coordinator.retiringStopCoalesceCount, 1)
        _ = coordinator.detachActiveConnection(expectedHandle: handle)

        room.activeTrack = nil
        room.isCameraEnabled = false

        // Resume unpublish -> bounded drain loop must verify track A, then drain newly retained track B,
        // and BOTH coalesced retiring callers must observe `false` with a single 8-attempt pass on B!
        room.resumeUnpublish()
        let result1 = await retiringTask1.value
        let result2 = await retiringTask2.value

        XCTAssertTrue(trackA.isCapturerStopped)
        XCTAssertFalse(result1, "First retiring stop must drain coalesced track B before returning")
        XCTAssertFalse(result2, "Second coalesced retiring stop must also observe false")
        XCTAssertEqual(trackB.stopCaptureCallCount, 8)
    }

    @MainActor
    func testUnexpectedLocalCameraActivitySynchronouslyRetainsTrackWhileFIFOBlockedAndEmitsScopedFailure() async throws {
        let resolver = FakeCameraDeviceResolver()
        let room = FakeCameraDriverRoom()
        let coordinator = CameraLifecycleCoordinator(deviceResolver: resolver)
        let handle = UUID()
        coordinator.bindConnection(handle: handle, room: room, listenOnly: false, pausedForHold: false)

        var events: [CameraLifecycleCoordinator.Event] = []
        var failCont: CheckedContinuation<Void, Never>?
        coordinator.onEvent = { event in
            events.append(event)
            if event == .unexpectedLocalCameraActive(handle: handle) {
                failCont?.resume()
                failCont = nil
            }
        }

        // Block the camera FIFO queue inside `resolveDeviceId`, then disable camera intent (via hold)
        // so `desiredCameraEnabled == false` while the FIFO remains blocked!
        resolver.suspendNextResolve = true
        let blockedStart = Task { try await coordinator.setCameraEnabled(handle: handle, enabled: true, facing: .front) }
        await waitUntil { resolver.resolveContinuation != nil }
        coordinator.updatePausedForHold(true)

        // Inject unexpected local camera activity while FIFO is blocked, then remove room publication
        // BEFORE the FIFO unblocks — synchronously retained track MUST still be stopped & emit scoped failure!
        let rogueTrack = FakeCameraDriverTrack(facing: .front, stopsCleanly: false)
        room.activeTrack = rogueTrack
        room.isCameraEnabled = true
        coordinator.handleUnexpectedLocalCameraActivity(handle: handle, room: room, observedTrack: rogueTrack)

        room.activeTrack = nil
        room.isCameraEnabled = false

        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            failCont = cont
            resolver.resumeResolve("front-cam")
        }
        _ = try? await blockedStart.value

        XCTAssertTrue(events.contains(.unexpectedLocalCameraActive(handle: handle)))
        XCTAssertEqual(rogueTrack.stopCaptureCallCount, 8)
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
    func testReconnectCompleteRequiresConnectedRoomState() async {
        let room = FakeCameraDriverRoom()
        room.isConnected = false
        let coordinator = CameraLifecycleCoordinator(deviceResolver: FakeCameraDeviceResolver())
        let handle = UUID()
        coordinator.bindConnection(handle: handle, room: room, listenOnly: false, pausedForHold: false)

        let accepted = await coordinator.verifyStoppedForReconnectComplete(handle: handle, room: room)
        XCTAssertFalse(accepted, "didCompleteReconnectWithMode must be rejected when room is not .connected")

        room.isConnected = true
        let acceptedWhenConnected = await coordinator.verifyStoppedForReconnectComplete(handle: handle, room: room)
        XCTAssertTrue(acceptedWhenConnected)
    }

    @MainActor
    func testTrackRetainedBeforeUnpublishToleratesClosedTransportSignalingErrorAndFlipPreconditionFailsClosed() async throws {
        // Case A: unpublish throws signaling error AND removes room.currentCameraTrack,
        // yet pre-unpublish retained track positively stops hardware -> stop returns true!
        let room = FakeCameraDriverRoom()
        let track = FakeCameraDriverTrack(facing: .front, stopsCleanly: true)
        room.activeTrack = track
        room.isCameraEnabled = false
        room.unpublishError = URLError(.networkConnectionLost)
        room.clearTrackOnUnpublish = true

        let coordinator = CameraLifecycleCoordinator(deviceResolver: FakeCameraDeviceResolver())
        let handle = UUID()
        coordinator.bindConnection(handle: handle, room: room, listenOnly: false, pausedForHold: false)

        let stopped = try await coordinator.setCameraEnabled(handle: handle, enabled: false, facing: .front)
        XCTAssertTrue(stopped, "Positively verified hardware stop must tolerate signaling-only unpublish error on closed transport")
        XCTAssertTrue(track.isCapturerStopped)
        XCTAssertGreaterThanOrEqual(track.stopCaptureCallCount, 1)

        // Case B: flip precondition failure (confirmedFacing == nil) runs verified shutdown;
        // if hardware refuses to stop -> throws .shutdownFailed so session fails closed!
        let roomB = FakeCameraDriverRoom()
        let coordinatorB = CameraLifecycleCoordinator(deviceResolver: FakeCameraDeviceResolver())
        let handleB = UUID()
        coordinatorB.bindConnection(handle: handleB, room: roomB, listenOnly: false, pausedForHold: false)

        let startedB = try await coordinatorB.setCameraEnabled(handle: handleB, enabled: true, facing: .front)
        XCTAssertTrue(startedB)
        let activeTrackB = try XCTUnwrap(roomB.activeTrack)
        activeTrackB.confirmedFacing = nil
        activeTrackB.stopsCleanly = false

        do {
            _ = try await coordinatorB.flipCamera(handle: handleB)
            XCTFail("Unverified flip precondition failure must throw .shutdownFailed")
        } catch let failure as VoiceCameraFailure {
            XCTAssertEqual(failure, .shutdownFailed)
        }
        XCTAssertGreaterThan(activeTrackB.stopCaptureCallCount, 0)
    }

    @MainActor
    func testStaleHandleCleanupNeverTouchesNewHandleAndUnverifiedStaleTrackBlocksNewStart() async throws {
        let resolver = FakeCameraDeviceResolver()
        let roomA = FakeCameraDriverRoom()
        let roomB = FakeCameraDriverRoom()
        let coordinator = CameraLifecycleCoordinator(deviceResolver: resolver)
        var events: [CameraLifecycleCoordinator.Event] = []
        coordinator.onEvent = { events.append($0) }

        let handleA = UUID()
        coordinator.bindConnection(handle: handleA, room: roomA, listenOnly: false, pausedForHold: false)
        let startedA = try await coordinator.setCameraEnabled(handle: handleA, enabled: true, facing: .front)
        XCTAssertTrue(startedA)
        let trackA = try XCTUnwrap(roomA.activeTrack)

        // Simulate handle A's hardware refusing to stop on disconnect -> emits .cameraShutdownFailed(handle: handleA) AND keeps retained track!
        trackA.stopsCleanly = false
        var shutdownFailCont: CheckedContinuation<Void, Never>?
        coordinator.onEvent = { event in
            events.append(event)
            if event == .cameraShutdownFailed(handle: handleA) {
                shutdownFailCont?.resume()
                shutdownFailCont = nil
            }
        }
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            shutdownFailCont = cont
            coordinator.handleDisconnected(handle: handleA, room: roomA)
        }
        XCTAssertTrue(events.contains(.cameraShutdownFailed(handle: handleA)))
        XCTAssertTrue(coordinator.hasUnverifiedRetainedTrack)

        // Bind new connection handle B -> attempting to start camera MUST fail closed with .shutdownFailed
        // while stale handle A's unverified track is still retained!
        let handleB = UUID()
        coordinator.bindConnection(handle: handleB, room: roomB, listenOnly: false, pausedForHold: false)
        do {
            _ = try await coordinator.setCameraEnabled(handle: handleB, enabled: true, facing: .front)
            XCTFail("Unverified stale retained track from handle A must block handle B start")
        } catch let failure as VoiceCameraFailure {
            XCTAssertEqual(failure, .shutdownFailed)
        }
        XCTAssertEqual(roomB.publishCallCount, 0)

        // Now allow handle A's track to stop cleanly and clean up handle A -> handle B starts cleanly,
        // and a subsequent stale stop for handle A NEVER touches handle B's track!
        trackA.stopsCleanly = true
        let cleanedA = await coordinator.stopForTeardown(handle: handleA, explicitRoom: roomA)
        XCTAssertTrue(cleanedA)

        let startedB = try await coordinator.setCameraEnabled(handle: handleB, enabled: true, facing: .front)
        XCTAssertTrue(startedB)
        let trackB = try XCTUnwrap(roomB.activeTrack)
        XCTAssertFalse(trackB.isCapturerStopped)

        _ = try await coordinator.setCameraEnabled(handle: handleA, enabled: false, facing: .front)
        XCTAssertFalse(trackB.isCapturerStopped, "Stale handle A disable must NEVER stop handle B's active camera")
        XCTAssertEqual(trackB.stopCaptureCallCount, 0)
    }

    @MainActor
    func testDisconnectVerifiedReturnsFalseWhenAudioEngineAvailabilityThrows() async {
        // Codex P1-04: Production LiveKitMediaEngine.disconnectVerified(handle:) must surface audio
        // availability errors rather than silently swallowing them with `try?` and returning `true`!
        struct AudioError: Error {}
        final class FailBox { var shouldFail = true }
        let box = FailBox()
        let engine = LiveKitMediaEngine(applyAudioEngineAvailability: { _ in
            if box.shouldFail { throw AudioError() }
        })

        let failedResult = await engine.disconnectVerified(handle: nil)
        XCTAssertFalse(failedResult, "disconnectVerified must fail closed when audio engine availability throws")

        box.shouldFail = false
        let cleanResult = await engine.disconnectVerified(handle: nil)
        XCTAssertTrue(cleanResult, "disconnectVerified must return true once audio teardown verifies cleanly")
    }

    @MainActor
    func testDisconnectVerifiedAwaitsRetiredHandleTeardownAndPropagatesThrownMicShutdownError() async {
        // Codex P1-04:
        // 1. A handle retired by `.roomMoved` must have its complete teardown task awaited by
        //    `disconnectVerified(handle:)` so a failing transport/audio/mic stop returns `false`
        //    even after `activeHandle` was cleared.
        let engine = LiveKitMediaEngine(applyAudioEngineAvailability: { _ in })
        let retiredHandle = UUID()
        let gate = AsyncStream<Bool>.makeStream()
        let retiredTask = Task<Bool, Never> { @MainActor in
            for await result in gate.stream { return result }
            return false
        }
        engine.registerRetiredHandleTeardown(handle: retiredHandle, task: retiredTask)

        let verifyTask = Task<Bool, Never> { @MainActor in
            await engine.disconnectVerified(handle: retiredHandle)
        }
        gate.continuation.yield(false)
        gate.continuation.finish()
        let retiredVerified = await verifyTask.value
        XCTAssertFalse(retiredVerified, "disconnectVerified(handle:) must propagate retired handle teardown failure")

        // 2. Thrown microphone shutdown error MUST return `false` even when `isMicrophoneEnabled()` reads `false`!
        struct MicError: Error {}
        let micOk = await LiveKitMediaEngine.verifyMicrophoneShutdown(
            { throw MicError() },
            isMicrophoneEnabled: { false }
        )
        XCTAssertFalse(micOk, "Thrown microphone shutdown error must NEVER be converted into true")
    }
}

// MARK: - Deterministic Camera Driver Fakes

@MainActor
private final class FakeCameraDeviceResolver: CameraDeviceResolver {
    var availableFacings: Set<VoiceCameraFacing> = [.front, .back]
    var suspendNextResolve = false
    var nextResolveError: (any Error)?
    var resolveContinuation: CheckedContinuation<String?, any Error>?

    func resolveDeviceId(for facing: VoiceCameraFacing) async throws -> String? {
        if let err = nextResolveError {
            nextResolveError = nil
            throw err
        }
        if suspendNextResolve {
            suspendNextResolve = false
            return try await withCheckedThrowingContinuation { cont in
                resolveContinuation = cont
            }
        }
        return availableFacings.contains(facing) ? (facing == .front ? "front-device" : "back-device") : nil
    }

    func resumeResolve(_ deviceId: String?) {
        let cont = resolveContinuation
        resolveContinuation = nil
        cont?.resume(returning: deviceId)
    }
}

@MainActor
private final class FakeCameraDriverTrack: CameraDriverTrack {
    var isCapturerStopped: Bool = false
    var isCaptureSessionRunning: Bool = true
    var confirmedFacing: VoiceCameraFacing?
    var stopsCleanly: Bool
    var stopCaptureCallCount = 0
    var switchCallCount = 0
    var suspendNextSwitch = false
    var switchContinuation: CheckedContinuation<VoiceCameraFacing, any Error>?
    var onStopCapture: (@MainActor () -> Void)?

    init(facing: VoiceCameraFacing?, stopsCleanly: Bool = true) {
        self.confirmedFacing = facing
        self.stopsCleanly = stopsCleanly
    }

    var trackIdentifier: ObjectIdentifier { ObjectIdentifier(self) }

    func stopCaptureOnce() async throws {
        stopCaptureCallCount += 1
        if stopsCleanly {
            isCapturerStopped = true
            isCaptureSessionRunning = false
        }
        onStopCapture?()
    }

    func switchCamera(to facing: VoiceCameraFacing, deviceId: String) async throws {
        switchCallCount += 1
        if suspendNextSwitch {
            suspendNextSwitch = false
            let resolved = try await withCheckedThrowingContinuation { cont in
                switchContinuation = cont
            }
            confirmedFacing = resolved
            return
        }
        confirmedFacing = facing
    }

    func resumeSwitch(resultFacing: VoiceCameraFacing) {
        let cont = switchContinuation
        switchContinuation = nil
        cont?.resume(returning: resultFacing)
    }
}

@MainActor
private final class FakeCameraDriverRoom: CameraDriverRoom {
    var isConnected: Bool = true
    var isCameraEnabled: Bool = false
    var activeTrack: FakeCameraDriverTrack?
    var publishCallCount = 0
    var unpublishCallCount = 0
    var suppressAudioCallCount = 0
    var disconnectCallCount = 0
    var unpublishError: (any Error)?
    var clearTrackOnUnpublish = false
    var suspendNextUnpublish = false
    var unpublishContinuation: CheckedContinuation<Void, Never>?
    var onDisconnect: (@MainActor () -> Void)?

    var currentCameraTrack: (any CameraDriverTrack)? { activeTrack }

    func hasPublishedCameraTrack() -> Bool {
        activeTrack != nil
    }

    func publishCamera(facing: VoiceCameraFacing, deviceId: String) async throws -> (any CameraDriverTrack)? {
        publishCallCount += 1
        let track = FakeCameraDriverTrack(facing: facing, stopsCleanly: true)
        activeTrack = track
        isCameraEnabled = true
        return track
    }

    func unpublishCameraPublication() async throws {
        unpublishCallCount += 1
        if suspendNextUnpublish {
            suspendNextUnpublish = false
            await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                unpublishContinuation = cont
            }
        }
        if clearTrackOnUnpublish {
            activeTrack = nil
        }
        if let unpublishError {
            throw unpublishError
        }
        activeTrack = nil
    }

    func resumeUnpublish() {
        let cont = unpublishContinuation
        unpublishContinuation = nil
        cont?.resume()
    }

    func disableCameraFlag() async throws {
        isCameraEnabled = false
    }

    func suppressAudioNonBlocking() {
        suppressAudioCallCount += 1
    }

    func disconnectRoom() async {
        disconnectCallCount += 1
        isConnected = false
        onDisconnect?()
    }
}
