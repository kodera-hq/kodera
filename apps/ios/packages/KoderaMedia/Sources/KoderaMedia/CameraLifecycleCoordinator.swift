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
internal protocol CameraDriverRoom: AnyObject {
    var isConnected: Bool { get }
    var isCameraEnabled: Bool { get }
    var currentCameraTrack: (any CameraDriverTrack)? { get }
    func hasPublishedCameraTrack() -> Bool
    func publishCamera(facing: VoiceCameraFacing, deviceId: String) async throws -> (any CameraDriverTrack)?
    func unpublishCameraPublication() async throws
    func disableCameraFlag() async throws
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
        case cameraShutdownFailed
        case unexpectedLocalCameraActive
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
    private var retainedTracksByHandle: [UUID: any CameraDriverTrack] = [:]
    private var operationTail: Task<Void, Never>?

    init(deviceResolver: any CameraDeviceResolver) {
        self.deviceResolver = deviceResolver
    }

    var currentCameraFacing: VoiceCameraFacing { currentFacing }
    var isCameraDesiredOn: Bool { desiredCameraEnabled }
    var hasUnverifiedRetainedTrack: Bool { !retainedTracksByHandle.isEmpty }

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
        if retainedTracksByHandle.keys.contains(where: { $0 != handle }) {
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
                self.onEvent?(.cameraShutdownFailed)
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
                onEvent?(.cameraShutdownFailed)
            }
            return false
        }
        return activeHandle == handle && activeRoom === room && room.isConnected
    }

    /// Hard authorization boundary: immediately revokes active handle & emits `.roomMovedUnexpectedly`
    /// BEFORE waiting for serialized camera cleanup, then stops/disconnects any live/late publication.
    func handleRoomMoved(handle: UUID, room: any CameraDriverRoom) {
        guard activeHandle == handle else { return }
        desiredCameraEnabled = false
        isFlipInFlight = false
        cameraIntentVersion &+= 1
        activeHandle = nil
        activeRoom = nil
        // Emit immediately so session revokes authorization before serialized cleanup awaits!
        onEvent?(.roomMovedUnexpectedly)

        Task { @MainActor [weak self] in
            guard let self else { return }
            _ = await self.enqueue { [weak self] in
                guard let self else { return true }
                let stopped = await self.stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room)
                await room.disconnectRoom()
                return stopped
            }
        }
    }

    /// Independent unexpected-camera defense: triggered by EITHER `didPublishTrack` (local camera)
    /// OR `didUpdateIsMuted(false)` OR snapshot observation whenever `!desiredCameraEnabled` or handle retired.
    func handleUnexpectedLocalCameraActivity(handle: UUID, room: any CameraDriverRoom) {
        let isAuthorized = (activeHandle == handle && activeRoom === room && desiredCameraEnabled && !isListenOnly && !isPausedForHold)
        guard !isAuthorized else {
            onEvent?(.feedsNeedRefresh(handle))
            return
        }
        if activeHandle == handle {
            desiredCameraEnabled = false
            cameraIntentVersion &+= 1
        }
        Task { @MainActor [weak self] in
            guard let self else { return }
            let stopped = await self.enqueue { [weak self] in
                guard let self else { return false }
                return await self.stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room)
            }
            if !stopped {
                if self.activeHandle == handle {
                    self.onEvent?(.unexpectedLocalCameraActive)
                } else if self.activeHandle != nil {
                    self.onEvent?(.cameraShutdownFailed)
                }
            }
        }
    }

    /// Verifies stop on terminal disconnection; emits `.cameraShutdownFailed` if hardware cannot be verified stopped.
    func handleDisconnected(handle: UUID, room: any CameraDriverRoom) {
        if activeHandle == handle {
            desiredCameraEnabled = false
            isFlipInFlight = false
            cameraIntentVersion &+= 1
        }
        Task { @MainActor [weak self] in
            guard let self else { return }
            let stopped = await self.enqueue { [weak self] in
                guard let self else { return false }
                return await self.stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room)
            }
            if !stopped {
                self.onEvent?(.cameraShutdownFailed)
            }
        }
    }

    /// Stops any retained track owned by `handle` during connection replacement or explicit disconnect.
    @discardableResult
    func stopForTeardown(handle: UUID, explicitRoom: (any CameraDriverRoom)?) async -> Bool {
        if activeHandle == handle {
            desiredCameraEnabled = false
            isFlipInFlight = false
            cameraIntentVersion &+= 1
        }
        return await enqueue { [weak self] in
            guard let self else { return false }
            return await self.stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: explicitRoom)
        }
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
        if retainedTracksByHandle.keys.contains(where: { $0 != handle }) {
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
                retainedTracksByHandle[handle] = leaked
                let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room)
                if !stopped {
                    throw VoiceCameraFailure.shutdownFailed
                }
            }
            throw error
        }

        let localTrack = publishedTrack ?? room.currentCameraTrack
        if let localTrack {
            retainedTracksByHandle[handle] = localTrack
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
        guard let ownedTrack = retainedTracksByHandle[handle],
              ownedTrack.confirmedFacing != nil else {
            desiredCameraEnabled = false
            let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room)
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw VoiceCameraFailure.cameraUnavailable
        }

        let targetFacing = currentFacing.toggled
        let targetDeviceId: String
        do {
            guard let matched = try await deviceResolver.resolveDeviceId(for: targetFacing) else {
                desiredCameraEnabled = false
                let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room, fallbackTrack: ownedTrack)
                if !stopped {
                    throw VoiceCameraFailure.shutdownFailed
                }
                throw VoiceCameraFailure.facingUnavailable
            }
            targetDeviceId = matched
        } catch let failure as VoiceCameraFailure {
            throw failure
        } catch {
            desiredCameraEnabled = false
            let stopped = await stopOwnedTrackVerified(expectedHandle: handle, explicitRoom: room, fallbackTrack: ownedTrack)
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw error
        }

        // Revalidate after captureDevices() await before touching hardware!
        guard isStartIntentStillValid(handle: handle, room: room, expectedVersion: expectedVersion),
              retainedTracksByHandle[handle]?.trackIdentifier == ownedTrack.trackIdentifier else {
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
              retainedTracksByHandle[handle]?.trackIdentifier == ownedTrack.trackIdentifier else {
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

    /// Retains the physical track reference BEFORE `unpublish(publication:)`, drains `stopCapture()` boundedly,
    /// and verifies stop from confirmed hardware state (tolerating signaling-only `unpublish` errors on a closed
    /// transport when hardware capture is positively verified stopped).
    private func stopOwnedTrackVerified(
        expectedHandle: UUID,
        explicitRoom: (any CameraDriverRoom)?,
        fallbackTrack: (any CameraDriverTrack)? = nil
    ) async -> Bool {
        let isCurrentHandle = (activeHandle == expectedHandle)
        let targetRoom: (any CameraDriverRoom)? = explicitRoom ?? (isCurrentHandle ? activeRoom : nil)

        // Strictly fence retained track lookup by owning handle so stale handle A NEVER touches handle B!
        let retainedForHandle = retainedTracksByHandle[expectedHandle]

        // Capture & retain publication's physical track BEFORE calling unpublish(publication:)!
        let preUnpublishRoomTrack = targetRoom?.currentCameraTrack
        let physicalTrack: (any CameraDriverTrack)? = retainedForHandle ?? fallbackTrack ?? preUnpublishRoomTrack
        if let physicalTrack {
            retainedTracksByHandle[expectedHandle] = physicalTrack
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

        // Also inspect post-unpublish room track if a late track appeared.
        let postTrack = targetRoom?.currentCameraTrack
        var tracksToDrain: [any CameraDriverTrack] = []
        if let physicalTrack {
            tracksToDrain.append(physicalTrack)
        }
        if let postTrack, postTrack.trackIdentifier != physicalTrack?.trackIdentifier {
            tracksToDrain.append(postTrack)
        }

        for track in tracksToDrain {
            var remainingStops = 8
            while !track.isCapturerStopped && remainingStops > 0 {
                remainingStops -= 1
                do {
                    try await track.stopCaptureOnce()
                } catch {
                    hardwareStopError = true
                    break
                }
            }
        }

        // Decide stop verification on positive hardware evidence!
        let roomStillEnabled = targetRoom?.isCameraEnabled ?? false
        let anyCapturerStillStarted = tracksToDrain.contains(where: { !$0.isCapturerStopped })
        let anySessionStillRunning = tracksToDrain.contains(where: { $0.isCaptureSessionRunning })
        let hadNoTrackEvidenceAndSignalingFailed = tracksToDrain.isEmpty && unpublishSignalingError && (targetRoom?.hasPublishedCameraTrack() ?? false)

        if hardwareStopError || roomStillEnabled || anyCapturerStillStarted || anySessionStillRunning || hadNoTrackEvidenceAndSignalingFailed {
            return false
        }

        retainedTracksByHandle.removeValue(forKey: expectedHandle)
        if isCurrentHandle {
            desiredCameraEnabled = false
            onEvent?(.feedsNeedRefresh(expectedHandle))
        }
        return true
    }
}
