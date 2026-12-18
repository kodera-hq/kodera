import AVFoundation
import Foundation
import KoderaClient
import LiveKit

/// Minimal testable hardware/SDK driver seam backing `CameraLifecycleCoordinator`.
///
/// Production code supplies `LiveKitRoomCameraDriver` (real LiveKit `Room` + `CameraCapturer`);
/// unit tests inject deterministic async continuations to exercise every concurrency interleaving
/// against the exact same production coordinator logic.
@MainActor
internal protocol CameraDriverTrack: AnyObject {
    var trackIdentifier: ObjectIdentifier { get }
    var isCapturerStopped: Bool { get }
    var isCaptureSessionRunning: Bool { get }
    var confirmedFacing: VoiceCameraFacing? { get }
    func stopCaptureOnce() async throws
    func switchCamera(to facing: VoiceCameraFacing, deviceId: String) async throws
}

@MainActor
internal protocol CameraDriverRoom: AnyObject, Sendable {
    var isConnected: Bool { get }
    var isCameraEnabled: Bool { get }
    var currentCameraTrack: (any CameraDriverTrack)? { get }
    func hasPublishedCameraTrack() -> Bool
    func publishCamera(facing: VoiceCameraFacing, deviceId: String) async throws -> (any CameraDriverTrack)?
    func unpublishCameraPublication() async throws
    func disableCameraFlag() async throws
    func suppressAudioNonBlocking()
    func disconnectRoom() async
}

@MainActor
internal protocol CameraDeviceResolver: AnyObject {
    func resolveDeviceId(for facing: VoiceCameraFacing) async throws -> String?
}

/// Connection-scoped camera lifecycle state machine shared by `LiveKitMediaEngine` and `KoderaMediaTests`.
///
/// Enforces:
/// - Monotonic `cameraIntentVersion` incremented synchronously on every intent/boundary transition
///   so cancelled starts/flips resumed after an `await` can NEVER re-enable capture.
/// - Single serial FIFO execution queue for start, stop, flip, and teardown-stop.
/// - Synchronous `isFlipInFlight` guarding against overlapping queued flips.
/// - Handle-bound `retainedTrack` strictly fenced by owning handle; refuses to start a new camera
///   if an unverified retained track from a prior connection is still held.
/// - Track retention BEFORE `unpublish(publication:)` and hardware-verified stop evidence
///   (tolerating signaling-only `unpublish` errors on closed transports when hardware is verified stopped).
/// - Independent detection of unexpected local camera publication OR unmute while disabled.
/// - Immediate `.roomMovedUnexpectedly` revocation before awaiting serialized cleanup.
@MainActor
internal final class CameraLifecycleCoordinator {
    enum Event: Equatable, Sendable {
        case feedsNeedRefresh(UUID)
        case cameraShutdownFailed(handle: UUID)
        case unexpectedLocalCameraActive(handle: UUID)
        case roomMovedUnexpectedly
    }

    var onEvent: (@MainActor (Event) -> Void)?

    private let deviceResolver: any CameraDeviceResolver
    private var activeHandle: UUID?
    private var activeRoom: (any CameraDriverRoom)?
    private var isListenOnly = false
    private var isPausedForHold = false
    private var desiredCameraEnabled = false
    private var isFlipInFlight = false
    private var currentFacing: VoiceCameraFacing = .front
    private var cameraIntentVersion: UInt64 = 0
    /// Retains ALL distinct physical camera tracks per connection handle (keyed by track ObjectIdentifier)
    /// so every published/leaked/replaced track is individually verified stopped before release.
    private var retainedTracksByHandle: [UUID: [ObjectIdentifier: any CameraDriverTrack]] = [:]
    /// Tracks physical camera tracks whose verified stop FAILED — blocks restarting camera on ANY handle
    /// (including the same handle!) until retry cleanup positively verifies every track stopped.
    private var unverifiedTracksByHandle: [UUID: [ObjectIdentifier: any CameraDriverTrack]] = [:]
    /// Single shared handle-bound camera-shutdown verification task created synchronously when a
    /// handle is detached for disconnect / room move / replacement so concurrent `setCameraEnabled(false)`
    /// or `stopForTeardown` calls coalesce onto the retired room driver cleanup instead of seeing `room == nil`.
    private var retiringStopTasksByHandle: [UUID: Task<Bool, Never>] = [:]
    internal private(set) var retiringStopCoalesceCount = 0
    private var operationTail: Task<Void, Never>?

    init(deviceResolver: any CameraDeviceResolver) {
        self.deviceResolver = deviceResolver
    }

    var currentCameraFacing: VoiceCameraFacing { currentFacing }
    var isCameraDesiredOn: Bool { desiredCameraEnabled }
    var hasUnverifiedRetainedTrack: Bool {
        unverifiedTracksByHandle.values.contains { !$0.isEmpty }
            || retainedTracksByHandle.values.contains { !$0.isEmpty }
    }

    private func retainTrack(_ track: any CameraDriverTrack, for handle: UUID) {
        retainedTracksByHandle[handle, default: [:]][track.trackIdentifier] = track
    }

    private func hasAnyUnverifiedTrack() -> Bool {
        unverifiedTracksByHandle.values.contains { !$0.isEmpty }
    }

    private func hasRetainedTracksForOtherHandle(_ handle: UUID) -> Bool {
        retainedTracksByHandle.contains { $0.key != handle && !$0.value.isEmpty }
    }

    func bindConnection(handle: UUID, room: any CameraDriverRoom, listenOnly: Bool, pausedForHold: Bool) {
        activeHandle = handle
        activeRoom = room
        isListenOnly = listenOnly
        isPausedForHold = pausedForHold
        desiredCameraEnabled = false
        isFlipInFlight = false
        currentFacing = .front
        cameraIntentVersion &+= 1
    }

    func updateListenOnly(_ listenOnly: Bool) {
        isListenOnly = listenOnly
        if listenOnly {
            desiredCameraEnabled = false
            cameraIntentVersion &+= 1
        }
    }

    func updatePausedForHold(_ paused: Bool) {
        isPausedForHold = paused
        if paused {
            desiredCameraEnabled = false
            cameraIntentVersion &+= 1
        }
    }

    func beginReplacingConnection(newHandle: UUID) -> (previousHandle: UUID?, previousRoom: (any CameraDriverRoom)?) {
        let previousHandle = activeHandle
        let previousRoom = activeRoom
        activeHandle = newHandle
        activeRoom = nil
        desiredCameraEnabled = false
        isFlipInFlight = false
        currentFacing = .front
        cameraIntentVersion &+= 1
        return (previousHandle, previousRoom)
    }

    func detachActiveConnection(expectedHandle: UUID?) -> (handle: UUID, room: (any CameraDriverRoom)?)? {
        if let expectedHandle, activeHandle != expectedHandle {
            return nil
        }
        guard let handle = activeHandle else { return nil }
        let room = activeRoom
        activeHandle = nil
        activeRoom = nil
        desiredCameraEnabled = false
        isFlipInFlight = false
        currentFacing = .front
        cameraIntentVersion &+= 1
        return (handle, room)
    }

    /// Starts or stops local camera strictly serialized and fenced by `cameraIntentVersion` & `handle`.
    @discardableResult
    func setCameraEnabled(
        handle: UUID,
        enabled: Bool,
        facing: VoiceCameraFacing
    ) async throws -> Bool {
        if !enabled {
            // Synchronously invalidate intent BEFORE queuing so any in-flight start/flip sees it immediately.
            if activeHandle == handle {
                desiredCameraEnabled = false
                cameraIntentVersion &+= 1
            }
            // If this handle is already retiring with an active retired-room stop task, coalesce onto it
            // so callers receive the real retired-room hardware verification result instead of seeing `room == nil`!
            if let retiringTask = retiringStopTasksByHandle[handle] {
                retiringStopCoalesceCount += 1
                return await retiringTask.value
            }
            return await enqueue { [weak self] in
                guard let self else { return false }
                return await self.stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: nil)
            }
        }

        // Synchronously record start intent & monotonic version BEFORE entering FIFO queue.
        guard activeHandle == handle, activeRoom != nil, !isListenOnly, !isPausedForHold else {
            return false
        }
        // Refuse to start a new camera if an unverified retained track from a prior connection is still held!
        if hasAnyUnverifiedTrack() || hasRetainedTracksForOtherHandle(handle) {
            throw VoiceCameraFailure.shutdownFailed
        }
        cameraIntentVersion &+= 1
        let expectedVersion = cameraIntentVersion
        desiredCameraEnabled = true

        return try await enqueueThrowing { [weak self] in
            guard let self else { return false }
            return try await self.startCameraQueued(
                handle: handle,
                facing: facing,
                expectedVersion: expectedVersion
            )
        }
    }

    /// Flips front/back camera lens strictly serialized; sets `isFlipInFlight` SYNCHRONOUSLY before queueing.
    @discardableResult
    func flipCamera(handle: UUID) async throws -> VoiceCameraFacing {
        guard !isFlipInFlight,
              activeHandle == handle,
              activeRoom != nil,
              desiredCameraEnabled,
              !isListenOnly,
              !isPausedForHold else {
            throw VoiceCameraFailure.cameraUnavailable
        }
        isFlipInFlight = true
        cameraIntentVersion &+= 1
        let expectedVersion = cameraIntentVersion

        return try await enqueueThrowing { [weak self] in
            guard let self else { throw VoiceCameraFailure.cameraUnavailable }
            defer { self.isFlipInFlight = false }
            return try await self.flipCameraQueued(handle: handle, expectedVersion: expectedVersion)
        }
    }

    /// Unconditionally invalidates camera intent and queues verified stop at reconnect start (quick or full)
    /// — even if no track is retained yet (e.g. while `captureDevices()` is suspended).
    func handleReconnectStarted(handle: UUID, room: any CameraDriverRoom) {
        guard activeHandle == handle else { return }
        desiredCameraEnabled = false
        cameraIntentVersion &+= 1
        Task { @MainActor [weak self] in
            guard let self else { return }
            let stopped = await self.enqueue { [weak self] in
                guard let self else { return false }
                return await self.stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room)
            }
            if !stopped, self.activeHandle == handle {
                self.onEvent?(.cameraShutdownFailed(handle: handle))
            }
        }
    }

    /// Unconditionally verifies camera shutdown on reconnect completion, requiring `room.isConnected`.
    /// Returns `true` only when room is still connected and camera is verified stopped.
    func verifyStoppedForReconnectComplete(handle: UUID, room: any CameraDriverRoom) async -> Bool {
        guard activeHandle == handle, activeRoom === room, room.isConnected else {
            return false
        }
        desiredCameraEnabled = false
        cameraIntentVersion &+= 1
        let stopped = await enqueue { [weak self] in
            guard let self else { return false }
            return await self.stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room)
        }
        if !stopped {
            if activeHandle == handle {
                onEvent?(.cameraShutdownFailed(handle: handle))
            }
            return false
        }
        return activeHandle == handle && activeRoom === room && room.isConnected
    }

    /// Hard authorization boundary: initiates `room.suppressAudioNonBlocking()` + `room.disconnectRoom()`
    /// IMMEDIATELY (even before checking activeHandle so disconnect can never be skipped!) and
    /// independently of the serialized camera FIFO queue, revokes active handle & emits `.roomMovedUnexpectedly`,
    /// runs serialized camera shutdown (emitting `.cameraShutdownFailed` if unverified), and invokes
    /// `onCleanupComplete` only once BOTH disconnect and camera cleanup finish.
    @discardableResult
    func handleRoomMoved(
        handle: UUID,
        room: any CameraDriverRoom,
        onCleanupComplete: (@MainActor () -> Void)? = nil
    ) -> Task<Bool, Never> {
        let wasActive = (activeHandle == handle)
        // Synchronously capture any live camera track on `room` and register the single shared
        // retiring stop task BEFORE clearing activeHandle or starting `room.disconnectRoom()`!
        let stopTask = beginRetiringStop(handle: handle, explicitRoom: room)
        if wasActive {
            // Only cut process-wide audio capture for the active call; stale/detached room moves
            // still disconnect immediately without cutting a replacement call's live audio!
            room.suppressAudioNonBlocking()
            desiredCameraEnabled = false
            isFlipInFlight = false
            isPausedForHold = false
            isListenOnly = false
            cameraIntentVersion &+= 1
            activeHandle = nil
            activeRoom = nil
            // Emit immediately so session revokes authorization before any await!
            onEvent?(.roomMovedUnexpectedly)
        }

        // Disconnect transport IMMEDIATELY before any camera queue op (even for detached handles)!
        let disconnectTask = Task { @MainActor in
            await room.disconnectRoom()
        }

        // Independently observe both stop verification and disconnect completion.
        return Task<Bool, Never> { @MainActor [weak self] in
            let stopped = await stopTask.value
            await disconnectTask.value
            onCleanupComplete?()
            if !stopped {
                self?.onEvent?(.cameraShutdownFailed(handle: handle))
            }
            return stopped
        }
    }

    /// Independent unexpected-camera defense: triggered by EITHER `didPublishTrack` (local camera)
    /// OR `didUpdateIsMuted(false)` OR snapshot observation whenever `!desiredCameraEnabled` or handle retired.
    func handleUnexpectedLocalCameraActivity(
        handle: UUID,
        room: any CameraDriverRoom,
        observedTrack: (any CameraDriverTrack)? = nil
    ) {
        let isAuthorized = (activeHandle == handle && activeRoom === room && desiredCameraEnabled && !isListenOnly && !isPausedForHold)
        guard !isAuthorized else {
            onEvent?(.feedsNeedRefresh(handle))
            return
        }
        if activeHandle == handle {
            desiredCameraEnabled = false
            cameraIntentVersion &+= 1
        }
        // SYNCHRONOUSLY retain the observed physical track (or live room camera track) BEFORE
        // scheduling async cleanup so removing the publication while the FIFO is blocked NEVER loses it!
        if let track = observedTrack ?? room.currentCameraTrack {
            retainTrack(track, for: handle)
        }
        Task { @MainActor [weak self] in
            guard let self else { return }
            let stopped = await self.enqueue { [weak self] in
                guard let self else { return false }
                return await self.stopOwnedTrackVerified(
                    expectedHandle: handle,
                    explicitRoom: room,
                    fallbackTrack: observedTrack
                )
            }
            if !stopped {
                if self.activeHandle == handle {
                    self.onEvent?(.unexpectedLocalCameraActive(handle: handle))
                } else {
                    // ALWAYS surface unverified hardware stop failure, even when activeHandle == nil
                    // during retired-room cleanup with no replacement connection!
                    self.onEvent?(.cameraShutdownFailed(handle: handle))
                }
            }
        }
    }

    /// Verifies stop on terminal disconnection; emits `.cameraShutdownFailed` if hardware cannot be verified stopped.
    func handleDisconnected(handle: UUID, room: any CameraDriverRoom) {
        let stopTask = beginRetiringStop(handle: handle, explicitRoom: room)
        Task { @MainActor [weak self] in
            let stopped = await stopTask.value
            if !stopped {
                self?.onEvent?(.cameraShutdownFailed(handle: handle))
            }
        }
    }

    /// Synchronously creates (or returns an existing) shared handle-bound shutdown verification task
    /// for a retiring connection handle BEFORE `room.disconnect()` awaits, so concurrent
    /// `setCameraEnabled(handle, enabled: false)` or `stopForTeardown` calls coalesce onto the
    /// retired room driver cleanup and receive its real verified result.
    @discardableResult
    func beginRetiringStop(
        handle: UUID,
        explicitRoom: (any CameraDriverRoom)?
    ) -> Task<Bool, Never> {
        if activeHandle == handle {
            desiredCameraEnabled = false
            isFlipInFlight = false
            cameraIntentVersion &+= 1
        }
        // SYNCHRONOUSLY capture & retain any live camera track on `explicitRoom` BEFORE launching
        // the queued cleanup task or awaiting `room.disconnect()`, so clearing/removing the
        // publication while the camera FIFO is blocked can NEVER lose the physical track reference!
        if let liveTrack = explicitRoom?.currentCameraTrack {
            retainTrack(liveTrack, for: handle)
        }
        if let existing = retiringStopTasksByHandle[handle] {
            retiringStopCoalesceCount += 1
            return existing
        }
        let task = Task<Bool, Never> { @MainActor [weak self] in
            guard let self else { return false }
            let stopped = await self.enqueue { [weak self] in
                guard let self else { return false }
                return await self.stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: explicitRoom)
            }
            self.retiringStopTasksByHandle.removeValue(forKey: handle)
            return stopped
        }
        retiringStopTasksByHandle[handle] = task
        return task
    }

    /// Stops any retained track owned by `handle` during connection replacement or explicit disconnect.
    @discardableResult
    func stopForTeardown(handle: UUID, explicitRoom: (any CameraDriverRoom)?) async -> Bool {
        await beginRetiringStop(handle: handle, explicitRoom: explicitRoom).value
    }

    /// Awaits ALL active retiring camera-shutdown verification tasks and queued FIFO cleanups,
    /// returning `true` ONLY when every pending cleanup positively verified stopped and no
    /// unverified hardware tracks remain.
    func awaitPendingCameraShutdowns() async -> Bool {
        var allVerified = true
        while !retiringStopTasksByHandle.isEmpty {
            let tasks = Array(retiringStopTasksByHandle.values)
            for task in tasks {
                let ok = await task.value
                if !ok {
                    allVerified = false
                }
            }
        }
        if let tail = operationTail {
            await tail.value
        }
        return allVerified && !hasAnyUnverifiedTrack()
    }

    // MARK: - Private Serialized Workers

    private func enqueue<T: Sendable>(_ work: @escaping @MainActor () async -> T) async -> T {
        let previous = operationTail
        let task = Task<T, Never> { @MainActor in
            await previous?.value
            return await work()
        }
        operationTail = Task { @MainActor in
            _ = await task.value
        }
        return await task.value
    }

    private func enqueueThrowing<T: Sendable>(_ work: @escaping @MainActor () async throws -> T) async throws -> T {
        let previous = operationTail
        let task = Task<T, any Error> { @MainActor in
            await previous?.value
            return try await work()
        }
        operationTail = Task { @MainActor in
            _ = try? await task.value
        }
        return try await task.value
    }

    private func isStartIntentStillValid(
        handle: UUID,
        room: any CameraDriverRoom,
        expectedVersion: UInt64
    ) -> Bool {
        activeHandle == handle
            && activeRoom === room
            && cameraIntentVersion == expectedVersion
            && desiredCameraEnabled
            && !isListenOnly
            && !isPausedForHold
    }

    private func startCameraQueued(
        handle: UUID,
        facing: VoiceCameraFacing,
        expectedVersion: UInt64
    ) async throws -> Bool {
        guard let room = activeRoom,
              isStartIntentStillValid(handle: handle, room: room, expectedVersion: expectedVersion) else {
            return false
        }
        if hasAnyUnverifiedTrack() || hasRetainedTracksForOtherHandle(handle) {
            throw VoiceCameraFailure.shutdownFailed
        }

        // Resolve physical device BEFORE publishing; never touch desiredCameraEnabled = true after await!
        let deviceId: String
        do {
            guard let matched = try await deviceResolver.resolveDeviceId(for: facing) else {
                if activeHandle == handle && cameraIntentVersion == expectedVersion {
                    desiredCameraEnabled = false
                }
                throw VoiceCameraFailure.facingUnavailable
            }
            deviceId = matched
        } catch let failure as VoiceCameraFailure {
            if activeHandle == handle && cameraIntentVersion == expectedVersion {
                desiredCameraEnabled = false
            }
            throw failure
        } catch {
            if activeHandle == handle && cameraIntentVersion == expectedVersion {
                desiredCameraEnabled = false
            }
            throw error
        }

        // Revalidate intent AFTER captureDevices() await — if cancelled/off/reconnecting, abort BEFORE publish!
        guard isStartIntentStillValid(handle: handle, room: room, expectedVersion: expectedVersion) else {
            throw CancellationError()
        }

        let publishedTrack: (any CameraDriverTrack)?
        do {
            publishedTrack = try await room.publishCamera(facing: facing, deviceId: deviceId)
        } catch {
            if activeHandle == handle && cameraIntentVersion == expectedVersion {
                desiredCameraEnabled = false
            }
            // If a track somehow started before throwing, retain and verify cleanup!
            if let leaked = room.currentCameraTrack {
                retainTrack(leaked, for: handle)
                let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room)
                if !stopped {
                    throw VoiceCameraFailure.shutdownFailed
                }
            }
            throw error
        }

        let localTrack = publishedTrack ?? room.currentCameraTrack
        if let localTrack {
            retainTrack(localTrack, for: handle)
        }

        // Revalidate AFTER async publish — if superseded during publish, run compensating verified stop!
        guard isStartIntentStillValid(handle: handle, room: room, expectedVersion: expectedVersion) else {
            let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room, fallbackTrack: localTrack)
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw CancellationError()
        }

        guard let localTrack, room.isCameraEnabled, let actualFacing = localTrack.confirmedFacing else {
            desiredCameraEnabled = false
            let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room, fallbackTrack: localTrack)
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw VoiceCameraFailure.cameraUnavailable
        }

        guard actualFacing == facing else {
            desiredCameraEnabled = false
            let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room, fallbackTrack: localTrack)
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw VoiceCameraFailure.facingUnavailable
        }

        currentFacing = facing
        onEvent?(.feedsNeedRefresh(handle))
        return true
    }

    private func flipCameraQueued(
        handle: UUID,
        expectedVersion: UInt64
    ) async throws -> VoiceCameraFacing {
        guard let room = activeRoom,
              isStartIntentStillValid(handle: handle, room: room, expectedVersion: expectedVersion) else {
            throw CancellationError()
        }

        // Route current-handle flip precondition failures through verified shutdown so hardware is never orphaned!
        let liveTrack = room.currentCameraTrack
        if let liveTrack {
            retainTrack(liveTrack, for: handle)
        }
        let ownedTrack: (any CameraDriverTrack)? = liveTrack ?? retainedTracksByHandle[handle]?.values.first
        guard let ownedTrack,
              ownedTrack.confirmedFacing != nil else {
            desiredCameraEnabled = false
            let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room)
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw VoiceCameraFailure.cameraUnavailable
        }

        let targetFacing = currentFacing.toggled
        let matchedDeviceId: String?
        do {
            matchedDeviceId = try await deviceResolver.resolveDeviceId(for: targetFacing)
        } catch {
            // Always run verified camera shutdown on ANY device-lookup error (including VoiceCameraFailure).
            desiredCameraEnabled = false
            let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room, fallbackTrack: ownedTrack)
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw error
        }
        guard let targetDeviceId = matchedDeviceId else {
            desiredCameraEnabled = false
            let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room, fallbackTrack: ownedTrack)
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw VoiceCameraFailure.facingUnavailable
        }

        // Revalidate after captureDevices() await before touching hardware!
        guard isStartIntentStillValid(handle: handle, room: room, expectedVersion: expectedVersion),
              retainedTracksByHandle[handle]?[ownedTrack.trackIdentifier] != nil else {
            let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room, fallbackTrack: ownedTrack)
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw CancellationError()
        }

        do {
            try await ownedTrack.switchCamera(to: targetFacing, deviceId: targetDeviceId)
        } catch {
            desiredCameraEnabled = false
            let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room, fallbackTrack: ownedTrack)
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw error
        }

        // Revalidate after flip await!
        guard isStartIntentStillValid(handle: handle, room: room, expectedVersion: expectedVersion),
              retainedTracksByHandle[handle]?[ownedTrack.trackIdentifier] != nil else {
            desiredCameraEnabled = false
            let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room, fallbackTrack: ownedTrack)
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw CancellationError()
        }

        guard ownedTrack.confirmedFacing == targetFacing else {
            desiredCameraEnabled = false
            let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room, fallbackTrack: ownedTrack)
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw VoiceCameraFailure.facingUnavailable
        }

        currentFacing = targetFacing
        onEvent?(.feedsNeedRefresh(handle))
        return targetFacing
    }

    /// Captures and retains ALL distinct physical tracks for `expectedHandle` (retained + fallback +
    /// pre-unpublish room track + post-unpublish room track), drains `stopCapture()` boundedly on every
    /// distinct track, preserves any unverified track for retry cleanup, and verifies stop from positive
    /// hardware state (tolerating signaling-only `unpublish` errors on closed transports when every track's
    /// hardware capture is positively verified stopped).
    private func stopOwnedTrackVerified(
        expectedHandle: UUID,
        explicitRoom: (any CameraDriverRoom)?,
        fallbackTrack: (any CameraDriverTrack)? = nil
    ) async -> Bool {
        let isCurrentHandle = (activeHandle == expectedHandle)
        let targetRoom: (any CameraDriverRoom)? = explicitRoom ?? (isCurrentHandle ? activeRoom : nil)

        var overallHardwareStopError = false
        var overallUnpublishSignalingError = false
        var everHadTrackEvidence = false
        var remainingDrainPasses = 4

        // Bounded drain loop: if a coalesced retiring stop or unexpected-camera callback retains a
        // distinct physical track B while `unpublishCameraPublication()` is suspended, drain and
        // verify B before returning (and fail closed if any track remains retained/unverified).
        while remainingDrainPasses > 0 {
            remainingDrainPasses -= 1

            // Strictly fence retained track lookup by owning handle so stale handle A NEVER touches handle B!
            var distinctTracks: [ObjectIdentifier: any CameraDriverTrack] = retainedTracksByHandle[expectedHandle] ?? [:]
            if let fallbackTrack {
                distinctTracks[fallbackTrack.trackIdentifier] = fallbackTrack
            }
            // Capture & retain publication's physical track BEFORE calling unpublish(publication:)!
            if let preUnpublishRoomTrack = targetRoom?.currentCameraTrack {
                distinctTracks[preUnpublishRoomTrack.trackIdentifier] = preUnpublishRoomTrack
            }
            for (trackId, track) in distinctTracks {
                retainedTracksByHandle[expectedHandle, default: [:]][trackId] = track
            }

            var unpublishSignalingError = false
            var hardwareStopError = false

            if let targetRoom {
                if targetRoom.hasPublishedCameraTrack() {
                    do {
                        try await targetRoom.unpublishCameraPublication()
                    } catch {
                        unpublishSignalingError = true
                    }
                }
                do {
                    try await targetRoom.disableCameraFlag()
                } catch {
                    unpublishSignalingError = true
                }
            }

            // Also capture any late/replaced post-unpublish room track!
            if let postTrack = targetRoom?.currentCameraTrack {
                distinctTracks[postTrack.trackIdentifier] = postTrack
                retainTrack(postTrack, for: expectedHandle)
            }

            if !distinctTracks.isEmpty {
                everHadTrackEvidence = true
            }

            var unverifiedTracks: [ObjectIdentifier: any CameraDriverTrack] = [:]
            for (trackId, track) in distinctTracks {
                var trackStopErrored = false
                var remainingStops = 8
                while !track.isCapturerStopped && remainingStops > 0 {
                    remainingStops -= 1
                    do {
                        try await track.stopCaptureOnce()
                    } catch {
                        trackStopErrored = true
                        hardwareStopError = true
                        break
                    }
                }
                if trackStopErrored || !track.isCapturerStopped || track.isCaptureSessionRunning {
                    unverifiedTracks[trackId] = track
                }
            }

            // Remove ONLY the exact physical tracks individually verified stopped in this pass so any
            // distinct physical track retained concurrently (e.g. by `beginRetiringStop` while
            // `unpublishCameraPublication()` was suspended) is NEVER wiped out!
            for trackId in distinctTracks.keys where unverifiedTracks[trackId] == nil {
                retainedTracksByHandle[expectedHandle]?.removeValue(forKey: trackId)
                unverifiedTracksByHandle[expectedHandle]?.removeValue(forKey: trackId)
            }
            for (trackId, track) in unverifiedTracks {
                retainedTracksByHandle[expectedHandle, default: [:]][trackId] = track
                unverifiedTracksByHandle[expectedHandle, default: [:]][trackId] = track
            }
            if retainedTracksByHandle[expectedHandle]?.isEmpty == true {
                retainedTracksByHandle.removeValue(forKey: expectedHandle)
            }
            if unverifiedTracksByHandle[expectedHandle]?.isEmpty == true {
                unverifiedTracksByHandle.removeValue(forKey: expectedHandle)
            }

            overallHardwareStopError = overallHardwareStopError || hardwareStopError
            overallUnpublishSignalingError = overallUnpublishSignalingError || unpublishSignalingError

            // Continue draining ONLY if newly retained or newly published tracks appeared that have
            // not already been evaluated as unverified in a prior pass!
            let remainingRetained = retainedTracksByHandle[expectedHandle] ?? [:]
            let unverifiedForHandle = unverifiedTracksByHandle[expectedHandle] ?? [:]
            let hasNewlyRetainedPendingTracks = remainingRetained.keys.contains { unverifiedForHandle[$0] == nil }
            let hasNewLiveTrack = targetRoom?.currentCameraTrack.map { unverifiedForHandle[$0.trackIdentifier] == nil } ?? false
            if !hasNewlyRetainedPendingTracks && !hasNewLiveTrack {
                break
            }
        }

        // Decide stop verification on positive hardware evidence across EVERY distinct physical track!
        let hasRemainingRetained = !(retainedTracksByHandle[expectedHandle]?.isEmpty ?? true)
        let hasRemainingUnverified = !(unverifiedTracksByHandle[expectedHandle]?.isEmpty ?? true)
        let roomStillEnabled = targetRoom?.isCameraEnabled ?? false
        let hadNoTrackEvidenceAndSignalingFailed = !everHadTrackEvidence
            && overallUnpublishSignalingError
            && (targetRoom?.hasPublishedCameraTrack() ?? false)

        if overallHardwareStopError
            || hasRemainingRetained
            || hasRemainingUnverified
            || roomStillEnabled
            || hadNoTrackEvidenceAndSignalingFailed {
            return false
        }

        if isCurrentHandle {
            desiredCameraEnabled = false
            onEvent?(.feedsNeedRefresh(expectedHandle))
        }
        return true
    }
}
