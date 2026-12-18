import AVFoundation
import Foundation
import KoderaClient
import LiveKit
import Network

/// Production LiveKit media engine for Voice & Video V1.
///
/// Confined to `KoderaMedia` so `KoderaDomain` and `KoderaClient` remain zero-remote-dependency
/// and Linux-testable. Camera always starts OFF and is never carried across rooms or reconnects.
@MainActor
public final class LiveKitMediaEngine: VoiceMediaEngine {
    public var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?
    public var onNetworkConstrainedChanged: (@MainActor (Bool) -> Void)?

    /// Fenced registry of live `VideoTrack` bindings for SwiftUI video tiles and PiP rendering.
    public let videoTrackRegistry = LiveKitVideoTrackRegistry()

    private var room: Room?
    private var delegateProxy: RoomDelegateProxy?
    private var activeHandle: UUID?
    private var retainedCameraTrack: (handle: UUID, track: LocalVideoTrack)?
    private var isPausedForHold = false
    private var isListenOnly = false
    private var desiredMicEnabled = false
    private var hasPendingMicIntent = false
    private var desiredCameraEnabled = false
    private var isFlipInFlight = false
    private var currentCameraFacing: VoiceCameraFacing = .front
    private var videoSubscriptionsPaused = false
    private var isReconcilingSubscriptions = false
    private var needsAnotherSubscriptionReconcile = false
    private var isNetworkConstrained = false
    private var isNetworkExpensive = false
    private var pathMonitor: NWPathMonitor?

    /// Connection-scoped serial FIFO queue ensuring camera start, stop, flip, and teardown-stop
    /// NEVER overlap or corrupt `VideoCapturer.startStopCounter`.
    private var cameraOperationTail: Task<Void, Never>?

    public struct VideoCaptureProfile: Equatable, Sendable {
        public let dimensions: Dimensions
        public let fps: Int

        public init(dimensions: Dimensions, fps: Int) {
            self.dimensions = dimensions
            self.fps = fps
        }
    }

    public init() {
        #if !DEBUG
        // Keep LiveKit SDK logging completely disabled in Release builds.
        LiveKitSDK.setLogger(SilentLiveKitLogger())
        #endif
    }

    /// Adaptive capture quality policy:
    /// - Low Power Mode: 360p @ 24fps
    /// - Cellular / Constrained (Low Data Mode): 540p @ 24fps
    /// - Wi-Fi: 720p @ 30fps
    public nonisolated static func resolveCaptureProfile(
        isLowPowerMode: Bool,
        isConstrained: Bool,
        isExpensive: Bool
    ) -> VideoCaptureProfile {
        if isLowPowerMode {
            return VideoCaptureProfile(dimensions: .h360_169, fps: 24)
        }
        if isConstrained || isExpensive {
            return VideoCaptureProfile(dimensions: .h540_169, fps: 24)
        }
        return VideoCaptureProfile(dimensions: .h720_169, fps: 30)
    }

    /// Explicit `RoomOptions` disabling LiveKit's automatic background video suspend/resume so
    /// Kodera owns 100% of camera lifecycle and the SDK can never silently restart capture on foreground.
    internal nonisolated static func makeRoomOptions(captureOptions: CameraCaptureOptions) -> RoomOptions {
        RoomOptions(
            defaultCameraCaptureOptions: captureOptions,
            defaultVideoPublishOptions: VideoPublishOptions(simulcast: true),
            adaptiveStream: true,
            dynacast: true,
            stopLocalTrackOnUnpublish: true,
            suspendLocalVideoTracksInBackground: false
        )
    }

    @discardableResult
    public func connect(
        url: URL,
        token: String,
        listenOnly: Bool,
        startMuted: Bool,
        startHeld: Bool
    ) async throws -> UUID {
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
    public func connect(
        url: URL,
        token: String,
        listenOnly: Bool,
        startMuted: Bool,
        startHeld: Bool,
        startVideoSubscriptionsPaused: Bool
    ) async throws -> UUID {
        // Detach any prior Room and stop its retained camera track strictly bound to the prior handle.
        let previousRoom = room
        let previousProxy = delegateProxy
        let previousHandle = activeHandle
        let handle = UUID()
        activeHandle = handle
        room = nil
        delegateProxy = nil
        desiredCameraEnabled = false
        isFlipInFlight = false
        currentCameraFacing = .front
        videoSubscriptionsPaused = startVideoSubscriptionsPaused
        isReconcilingSubscriptions = false
        needsAnotherSubscriptionReconcile = false
        videoTrackRegistry.clear()

        if let previousHandle {
            _ = await runSerializedCameraOp { [weak self] in
                guard let self else { return true }
                return await self.stopOwnedCameraTrackVerified(
                    expectedHandle: previousHandle,
                    explicitRoom: previousRoom
                )
            }
        }
        if let previousRoom, let previousProxy {
            previousRoom.remove(delegate: previousProxy)
        }
        await previousRoom?.disconnect()

        guard activeHandle == handle else {
            throw CancellationError()
        }

        #if !DEBUG
        LiveKitSDK.setLogger(SilentLiveKitLogger())
        #endif

        startPathMonitorIfNeeded()

        isPausedForHold = isPausedForHold || startHeld
        isListenOnly = listenOnly
        if !hasPendingMicIntent {
            desiredMicEnabled = !listenOnly && !startMuted
        }
        hasPendingMicIntent = false
        if listenOnly {
            desiredMicEnabled = false
        }

        #if os(iOS)
        // CallKit owns AVAudioSession activation/deactivation and R7 routing.
        // Keep the audio engine unavailable while held (fail-closed if unavailable cannot be enforced).
        AudioManager.shared.audioSession.isAutomaticConfigurationEnabled = false
        if isPausedForHold {
            try AudioManager.shared.setEngineAvailability(.none)
        } else {
            try? AudioManager.shared.setEngineAvailability(.default)
        }
        #endif

        let connectOptions = ConnectOptions(autoSubscribe: false)
        let options = Self.makeRoomOptions(captureOptions: currentCameraCaptureOptions(facing: .front, device: nil))
        let newRoom = Room(roomOptions: options)
        let proxy = RoomDelegateProxy { [weak self] event in
            Task { @MainActor [weak self] in
                self?.handleProxyEvent(event, for: handle)
            }
        }
        newRoom.add(delegate: proxy)
        self.room = newRoom
        self.delegateProxy = proxy

        do {
            try await newRoom.connect(
                url: url.absoluteString,
                token: token,
                connectOptions: connectOptions
            )
        } catch {
            if activeHandle == handle, self.room === newRoom {
                newRoom.remove(delegate: proxy)
                self.room = nil
                self.delegateProxy = nil
                self.activeHandle = nil
                self.videoTrackRegistry.clear(forHandle: handle)
                self.stopPathMonitor()
            }
            if activeHandle != handle && activeHandle != nil {
                throw CancellationError()
            }
            throw Self.mapConnectError(error)
        }

        // Handle-bound guard: if disconnected or superseded while connecting, tear down this stale Room only.
        guard activeHandle == handle, self.room === newRoom else {
            newRoom.remove(delegate: proxy)
            await newRoom.disconnect()
            throw CancellationError()
        }

        // Subscribe selectively to remote audio + remote video (respecting initial pause policy).
        await reconcileRemoteTrackSubscriptionsSerialized(in: newRoom, expectedHandle: handle)
        guard activeHandle == handle, self.room === newRoom else {
            newRoom.remove(delegate: proxy)
            await newRoom.disconnect()
            throw CancellationError()
        }

        // Camera ALWAYS starts OFF in every call. Reconcile microphone & hold state only.
        if !isListenOnly && desiredMicEnabled && !isPausedForHold {
            do {
                try await newRoom.localParticipant.setMicrophone(enabled: true)
                if !newRoom.localParticipant.isMicrophoneEnabled() {
                    desiredMicEnabled = false
                    onEvent?(.microphoneCaptureFailed)
                }
            } catch {
                desiredMicEnabled = false
                onEvent?(.microphoneCaptureFailed)
            }
        } else {
            do {
                try await newRoom.localParticipant.setMicrophone(enabled: false)
                if newRoom.localParticipant.isMicrophoneEnabled() {
                    throw VoiceCallFailure.microphoneDenied
                }
            } catch {
                await disconnect(handle: handle)
                throw VoiceCallFailure.microphoneDenied
            }
        }

        guard activeHandle == handle, self.room === newRoom else {
            newRoom.remove(delegate: proxy)
            await newRoom.disconnect()
            throw CancellationError()
        }

        if isPausedForHold {
            do {
                #if os(iOS)
                try AudioManager.shared.setEngineAvailability(.none)
                #endif
                try await newRoom.localParticipant.setMicrophone(enabled: false)
                if newRoom.localParticipant.isMicrophoneEnabled() {
                    throw VoiceCallFailure.microphoneDenied
                }
            } catch {
                await disconnect(handle: handle)
                throw VoiceCallFailure.microphoneDenied
            }
        }

        let snapshot = Self.participantsSnapshot(for: newRoom, speakingIds: Self.speakingIds(for: newRoom))
        let localMuted = !newRoom.localParticipant.isMicrophoneEnabled()
        onEvent?(.connected(participants: snapshot, localMuted: localMuted))
        emitVideoFeedsSnapshot(for: newRoom, expectedHandle: handle)
        return handle
    }

    public func setMicrophoneEnabled(_ enabled: Bool) async throws {
        guard !isListenOnly || !enabled else { return }
        desiredMicEnabled = enabled
        guard let room else {
            hasPendingMicIntent = true
            return
        }
        if isPausedForHold && enabled { return }
        do {
            try await room.localParticipant.setMicrophone(enabled: enabled)
            let actualMuted = !room.localParticipant.isMicrophoneEnabled()
            if !enabled && !actualMuted {
                throw VoiceCallFailure.microphoneDenied
            }
            onEvent?(.localMuteChanged(actualMuted))
            if enabled && actualMuted {
                desiredMicEnabled = false
                throw VoiceCallFailure.microphoneDenied
            }
        } catch {
            if enabled {
                desiredMicEnabled = false
                onEvent?(.localMuteChanged(true))
                if let lkError = error as? LiveKitError, lkError.type == .deviceAccessDenied {
                    throw VoiceCallFailure.microphoneDenied
                }
            }
            throw error
        }
    }

    public func setAudioPaused(_ paused: Bool) async throws {
        isPausedForHold = paused
        if paused {
            #if os(iOS)
            try AudioManager.shared.setEngineAvailability(.none)
            #endif
            if let room {
                try await room.localParticipant.setMicrophone(enabled: false)
                if room.localParticipant.isMicrophoneEnabled() {
                    throw VoiceCallFailure.microphoneDenied
                }
            }
        } else {
            #if os(iOS)
            try AudioManager.shared.setEngineAvailability(.default)
            #endif
        }
    }

    @discardableResult
    public func setCameraEnabled(
        _ handle: UUID,
        enabled: Bool,
        facing: VoiceCameraFacing
    ) async throws -> Bool {
        if !enabled {
            // Immediately record intent BEFORE awaiting the serial queue so an in-flight start/flip sees it!
            if activeHandle == handle {
                desiredCameraEnabled = false
            }
            return await runSerializedCameraOp { [weak self] in
                guard let self else { return false }
                return await self.stopOwnedCameraTrackVerified(expectedHandle: handle, explicitRoom: nil)
            }
        }

        return try await runSerializedCameraOpThrowing { [weak self] in
            guard let self else { return false }
            return try await self.startCameraSerialized(handle: handle, facing: facing)
        }
    }

    @discardableResult
    public func flipCamera(_ handle: UUID) async throws -> VoiceCameraFacing {
        guard !isFlipInFlight else {
            throw VoiceCameraFailure.cameraUnavailable
        }
        return try await runSerializedCameraOpThrowing { [weak self] in
            guard let self else { throw VoiceCameraFailure.cameraUnavailable }
            return try await self.flipCameraSerialized(handle: handle)
        }
    }

    public func setVideoSubscriptionsPaused(_ handle: UUID, paused: Bool) async {
        guard activeHandle == handle, let activeRoom = room else { return }
        videoSubscriptionsPaused = paused
        await reconcileRemoteTrackSubscriptionsSerialized(in: activeRoom, expectedHandle: handle)
        guard activeHandle == handle, self.room === activeRoom else { return }
        emitVideoFeedsSnapshot(for: activeRoom, expectedHandle: handle)
    }

    public func disconnect(handle: UUID?) async {
        // Handle-bound teardown: if a specific handle is supplied and no longer matches the active
        // connection, check ONLY whether we still hold a retained track for that stale handle and
        // never disrupt the active replacement connection.
        if let handle, activeHandle != handle {
            if retainedCameraTrack?.handle == handle {
                _ = await runSerializedCameraOp { [weak self] in
                    guard let self else { return true }
                    return await self.stopOwnedCameraTrackVerified(expectedHandle: handle, explicitRoom: nil)
                }
            }
            return
        }

        let currentRoom = room
        let currentProxy = delegateProxy
        let clearingHandle = activeHandle

        activeHandle = nil
        room = nil
        delegateProxy = nil
        isPausedForHold = false
        isListenOnly = false
        desiredMicEnabled = false
        hasPendingMicIntent = false
        desiredCameraEnabled = false
        isFlipInFlight = false
        currentCameraFacing = .front
        videoSubscriptionsPaused = false
        isReconcilingSubscriptions = false
        needsAnotherSubscriptionReconcile = false
        videoTrackRegistry.clear(forHandle: clearingHandle)
        stopPathMonitor()

        if let clearingHandle {
            _ = await runSerializedCameraOp { [weak self] in
                guard let self else { return true }
                return await self.stopOwnedCameraTrackVerified(
                    expectedHandle: clearingHandle,
                    explicitRoom: currentRoom
                )
            }
        }
        if let currentRoom, let currentProxy {
            currentRoom.remove(delegate: currentProxy)
        }
        await currentRoom?.disconnect()
    }

    // MARK: - Serialized Camera Operations

    private func runSerializedCameraOp<T: Sendable>(
        _ work: @escaping @MainActor () async -> T
    ) async -> T {
        let previous = cameraOperationTail
        let task = Task<T, Never> { @MainActor in
            await previous?.value
            return await work()
        }
        cameraOperationTail = Task { @MainActor in
            _ = await task.value
        }
        return await task.value
    }

    private func runSerializedCameraOpThrowing<T: Sendable>(
        _ work: @escaping @MainActor () async throws -> T
    ) async throws -> T {
        let previous = cameraOperationTail
        let task = Task<T, any Error> { @MainActor in
            await previous?.value
            return try await work()
        }
        cameraOperationTail = Task { @MainActor in
            _ = try? await task.value
        }
        return try await task.value
    }

    private func startCameraSerialized(
        handle: UUID,
        facing: VoiceCameraFacing
    ) async throws -> Bool {
        guard activeHandle == handle, let activeRoom = room else {
            return false
        }
        guard !isListenOnly, !isPausedForHold else {
            return false
        }

        let expectedPosition = Self.avPosition(for: facing)
        // Resolve an explicit matching physical AVCaptureDevice BEFORE publishing so LiveKit
        // can never silently fall back to the opposite lens and transmit frames before verification.
        let matchingDevice: AVCaptureDevice
        do {
            let devices = try await CameraCapturer.captureDevices()
            guard let matched = devices.first(where: { $0.position == expectedPosition }) else {
                throw VoiceCameraFailure.facingUnavailable
            }
            matchingDevice = matched
        } catch let failure as VoiceCameraFailure {
            throw failure
        } catch {
            throw Self.mapCameraError(error)
        }

        guard activeHandle == handle, self.room === activeRoom, !isListenOnly, !isPausedForHold else {
            throw CancellationError()
        }

        let captureOptions = currentCameraCaptureOptions(facing: facing, device: matchingDevice)
        let publishOptions = VideoPublishOptions(simulcast: true)
        desiredCameraEnabled = true

        let publication: LocalTrackPublication?
        do {
            publication = try await activeRoom.localParticipant.setCamera(
                enabled: true,
                captureOptions: captureOptions,
                publishOptions: publishOptions
            )
        } catch {
            desiredCameraEnabled = false
            throw Self.mapCameraError(error)
        }

        let localTrack = (publication?.track as? LocalVideoTrack)
            ?? (Self.cameraPublication(for: activeRoom.localParticipant)?.track as? LocalVideoTrack)

        if let localTrack {
            retainedCameraTrack = (handle: handle, track: localTrack)
        }

        // If connection was superseded or camera was disabled during async start, immediately stop & verify.
        guard activeHandle == handle, self.room === activeRoom, desiredCameraEnabled, !isListenOnly, !isPausedForHold else {
            let stopped = await stopOwnedCameraTrackVerified(
                expectedHandle: handle,
                explicitRoom: activeRoom,
                fallbackTrack: localTrack
            )
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw CancellationError()
        }

        guard let localTrack,
              activeRoom.localParticipant.isCameraEnabled(),
              let camCapturer = localTrack.capturer as? CameraCapturer else {
            desiredCameraEnabled = false
            let stopped = await stopOwnedCameraTrackVerified(
                expectedHandle: handle,
                explicitRoom: activeRoom,
                fallbackTrack: localTrack
            )
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw VoiceCameraFailure.cameraUnavailable
        }

        // Confirm actual lens facing position — fail closed if unconfirmed or mismatched.
        let actualPosition = camCapturer.device?.position ?? .unspecified
        if actualPosition != expectedPosition {
            desiredCameraEnabled = false
            let stopped = await stopOwnedCameraTrackVerified(
                expectedHandle: handle,
                explicitRoom: activeRoom,
                fallbackTrack: localTrack
            )
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw VoiceCameraFailure.facingUnavailable
        }

        currentCameraFacing = facing
        emitVideoFeedsSnapshot(for: activeRoom, expectedHandle: handle)
        return true
    }

    private func flipCameraSerialized(handle: UUID) async throws -> VoiceCameraFacing {
        guard !isFlipInFlight,
              activeHandle == handle,
              let activeRoom = room,
              desiredCameraEnabled,
              let owned = retainedCameraTrack,
              owned.handle == handle,
              let camCapturer = owned.track.capturer as? CameraCapturer else {
            throw VoiceCameraFailure.cameraUnavailable
        }

        let targetFacing = currentCameraFacing.toggled
        let expectedPosition = Self.avPosition(for: targetFacing)

        // Pre-verify target physical camera exists before switching.
        let targetDevice: AVCaptureDevice
        do {
            let devices = try await CameraCapturer.captureDevices()
            guard let matched = devices.first(where: { $0.position == expectedPosition }) else {
                // Stop capture cleanly rather than leaving mismatched facing state.
                desiredCameraEnabled = false
                let stopped = await stopOwnedCameraTrackVerified(
                    expectedHandle: handle,
                    explicitRoom: activeRoom,
                    fallbackTrack: owned.track
                )
                if !stopped {
                    throw VoiceCameraFailure.shutdownFailed
                }
                throw VoiceCameraFailure.facingUnavailable
            }
            targetDevice = matched
        } catch let failure as VoiceCameraFailure {
            throw failure
        } catch {
            desiredCameraEnabled = false
            let stopped = await stopOwnedCameraTrackVerified(
                expectedHandle: handle,
                explicitRoom: activeRoom,
                fallbackTrack: owned.track
            )
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw Self.mapCameraError(error)
        }

        isFlipInFlight = true
        defer { isFlipInFlight = false }

        do {
            let nextOptions = currentCameraCaptureOptions(facing: targetFacing, device: targetDevice)
            _ = try await camCapturer.set(options: nextOptions)
        } catch {
            desiredCameraEnabled = false
            let stopped = await stopOwnedCameraTrackVerified(
                expectedHandle: handle,
                explicitRoom: activeRoom,
                fallbackTrack: owned.track
            )
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw Self.mapCameraError(error)
        }

        // Revalidate connection handle, desiredCameraEnabled, and track identity after flip await.
        let stillValid = activeHandle == handle
            && self.room === activeRoom
            && desiredCameraEnabled
            && !isListenOnly
            && !isPausedForHold
            && retainedCameraTrack?.handle == handle
            && retainedCameraTrack?.track === owned.track

        guard stillValid else {
            desiredCameraEnabled = false
            let stopped = await stopOwnedCameraTrackVerified(
                expectedHandle: handle,
                explicitRoom: activeRoom,
                fallbackTrack: owned.track
            )
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw CancellationError()
        }

        // Confirm actual hardware lens position after flip — fail closed if unconfirmed.
        guard camCapturer.device?.position == expectedPosition else {
            desiredCameraEnabled = false
            let stopped = await stopOwnedCameraTrackVerified(
                expectedHandle: handle,
                explicitRoom: activeRoom,
                fallbackTrack: owned.track
            )
            if !stopped {
                throw VoiceCameraFailure.shutdownFailed
            }
            throw VoiceCameraFailure.facingUnavailable
        }

        currentCameraFacing = targetFacing
        emitVideoFeedsSnapshot(for: activeRoom, expectedHandle: handle)
        return targetFacing
    }

    // MARK: - Verified Camera Shutdown & Subscriptions

    /// Unpublishes & stops local camera capture strictly bound to `expectedHandle` without
    /// touching any newer replacement connection's track. Loops `stopCapture()` boundedly
    /// until `captureState == .stopped` so elevated start/stop counters cannot leave capture running.
    private func stopOwnedCameraTrackVerified(
        expectedHandle: UUID,
        explicitRoom: Room?,
        fallbackTrack: LocalVideoTrack? = nil
    ) async -> Bool {
        let isCurrentHandle = (activeHandle == expectedHandle)
        let targetRoom: Room? = explicitRoom ?? (isCurrentHandle ? room : nil)

        // Strictly fence retained track access by owning handle so stale handle A NEVER touches handle B!
        let ownedTrack: LocalVideoTrack?
        if let retained = retainedCameraTrack, retained.handle == expectedHandle {
            ownedTrack = retained.track
        } else {
            ownedTrack = fallbackTrack
        }

        var encounteredError = false

        // Unpublish local camera publication on hard privacy boundaries so SDK reconnects can never republish it.
        if let targetRoom {
            if let localPub = Self.cameraPublication(for: targetRoom.localParticipant) as? LocalTrackPublication {
                do {
                    try await targetRoom.localParticipant.unpublish(publication: localPub)
                } catch {
                    encounteredError = true
                }
            }
            do {
                try await targetRoom.localParticipant.setCamera(enabled: false)
            } catch {
                encounteredError = true
            }
        }

        let currentTrack: LocalVideoTrack? = ownedTrack
            ?? targetRoom.flatMap { Self.cameraPublication(for: $0.localParticipant)?.track as? LocalVideoTrack }

        if let currentTrack {
            // Bounded stop loop drains startStopCounter > 1 cleanly.
            var remainingStops = 8
            while currentTrack.capturer.captureState != .stopped && remainingStops > 0 {
                remainingStops -= 1
                do {
                    _ = try await currentTrack.capturer.stopCapture()
                } catch {
                    encounteredError = true
                    break
                }
            }
        }

        let roomStillEnabled = targetRoom?.localParticipant.isCameraEnabled() ?? false
        let capturerStillStarted: Bool = currentTrack.map { $0.capturer.captureState != .stopped } ?? false
        let sessionStillRunning: Bool = (currentTrack?.capturer as? CameraCapturer)?.captureSession.isRunning ?? false

        if encounteredError || roomStillEnabled || capturerStillStarted || sessionStillRunning {
            return false
        }

        // Clear retained track ONLY after hardware stop is verified AND ONLY if still owned by `expectedHandle`.
        if retainedCameraTrack?.handle == expectedHandle {
            retainedCameraTrack = nil
        }
        if isCurrentHandle {
            desiredCameraEnabled = false
            if let targetRoom {
                emitVideoFeedsSnapshot(for: targetRoom, expectedHandle: expectedHandle)
            } else {
                videoTrackRegistry.clear(forHandle: expectedHandle)
            }
        }
        return true
    }

    private func reconcileRemoteTrackSubscriptionsSerialized(in room: Room, expectedHandle: UUID) async {
        if isReconcilingSubscriptions {
            needsAnotherSubscriptionReconcile = true
            return
        }
        isReconcilingSubscriptions = true
        defer { isReconcilingSubscriptions = false }

        repeat {
            needsAnotherSubscriptionReconcile = false
            await reconcileRemoteTrackSubscriptionsPass(in: room, expectedHandle: expectedHandle)
        } while needsAnotherSubscriptionReconcile && activeHandle == expectedHandle && self.room === room
    }

    private func reconcileRemoteTrackSubscriptionsPass(in room: Room, expectedHandle: UUID) async {
        for remote in room.remoteParticipants.values {
            for publication in remote.trackPublications.values {
                guard activeHandle == expectedHandle, self.room === room else { return }
                guard let remotePub = publication as? RemoteTrackPublication else { continue }
                switch publication.kind {
                case .audio:
                    if !remotePub.isSubscribed {
                        do {
                            try await remotePub.set(subscribed: true)
                        } catch {
                            continue
                        }
                    }
                case .video:
                    let isSupportedVideoSource = publication.source == .camera || publication.source == .screenShareVideo
                    let shouldSubscribe = isSupportedVideoSource && !videoSubscriptionsPaused
                    if shouldSubscribe {
                        if !remotePub.isSubscribed {
                            do {
                                try await remotePub.set(subscribed: true)
                            } catch {
                                continue
                            }
                        }
                    } else if remotePub.isSubscribed {
                        do {
                            try await remotePub.set(subscribed: false)
                        } catch {
                            continue
                        }
                    }
                default:
                    if remotePub.isSubscribed {
                        do {
                            try await remotePub.set(subscribed: false)
                        } catch {
                            continue
                        }
                    }
                }
            }
        }
    }

    // MARK: - Participant, Video Feed & Error Mapping

    private func handleProxyEvent(_ event: RoomDelegateProxy.Event, for eventHandle: UUID) {
        guard activeHandle == eventHandle, let room else { return }
        switch event {
        case .reconnecting:
            desiredCameraEnabled = false
            onEvent?(.reconnecting)
            // Unpublish & stop local camera immediately at reconnect START (quick or full) so SDK
            // cannot republish unmuted local video tracks during reconnect!
            if retainedCameraTrack?.handle == eventHandle || room.localParticipant.isCameraEnabled() {
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    let stopped = await self.runSerializedCameraOp { [weak self] in
                        guard let self else { return false }
                        return await self.stopOwnedCameraTrackVerified(
                            expectedHandle: eventHandle,
                            explicitRoom: room
                        )
                    }
                    if !stopped, self.activeHandle == eventHandle {
                        self.onEvent?(.cameraShutdownFailed)
                    }
                }
            }
        case .reconnected:
            desiredCameraEnabled = false
            Task { @MainActor [weak self] in
                guard let self, self.activeHandle == eventHandle, let activeRoom = self.room else { return }
                // Prioritize verified camera shutdown FIRST before subscription & mic reconciliation.
                if self.retainedCameraTrack?.handle == eventHandle || activeRoom.localParticipant.isCameraEnabled() {
                    let stopped = await self.runSerializedCameraOp { [weak self] in
                        guard let self else { return false }
                        return await self.stopOwnedCameraTrackVerified(
                            expectedHandle: eventHandle,
                            explicitRoom: activeRoom
                        )
                    }
                    if !stopped {
                        if self.activeHandle == eventHandle {
                            self.onEvent?(.cameraShutdownFailed)
                        }
                        return
                    }
                }
                guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                await self.reconcileRemoteTrackSubscriptionsSerialized(in: activeRoom, expectedHandle: eventHandle)
                guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                if self.isPausedForHold {
                    do {
                        #if os(iOS)
                        try AudioManager.shared.setEngineAvailability(.none)
                        #endif
                        try await activeRoom.localParticipant.setMicrophone(enabled: false)
                        if activeRoom.localParticipant.isMicrophoneEnabled() {
                            throw VoiceCallFailure.microphoneDenied
                        }
                    } catch {
                        self.onEvent?(.audioControlFailed)
                        return
                    }
                } else if !self.isListenOnly && self.desiredMicEnabled {
                    do {
                        try await activeRoom.localParticipant.setMicrophone(enabled: true)
                        if !activeRoom.localParticipant.isMicrophoneEnabled() {
                            self.desiredMicEnabled = false
                            self.onEvent?(.microphoneCaptureFailed)
                        }
                    } catch {
                        self.desiredMicEnabled = false
                        self.onEvent?(.microphoneCaptureFailed)
                    }
                } else {
                    do {
                        try await activeRoom.localParticipant.setMicrophone(enabled: false)
                        if activeRoom.localParticipant.isMicrophoneEnabled() {
                            throw VoiceCallFailure.microphoneDenied
                        }
                    } catch {
                        self.onEvent?(.audioControlFailed)
                        return
                    }
                }
                guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                self.onEvent?(.reconnected)
                let snapshot = Self.participantsSnapshot(for: activeRoom, speakingIds: Self.speakingIds(for: activeRoom))
                self.onEvent?(.participantsChanged(snapshot))
                let localMuted = !activeRoom.localParticipant.isMicrophoneEnabled()
                self.onEvent?(.localMuteChanged(localMuted))
                self.emitVideoFeedsSnapshot(for: activeRoom, expectedHandle: eventHandle)
            }
        case .roomMoved:
            // Hard authorization boundary: never allow tracks to publish into an unauthorized server-moved room.
            desiredCameraEnabled = false
            videoTrackRegistry.clear(forHandle: eventHandle)
            Task { @MainActor [weak self] in
                guard let self else { return }
                _ = await self.runSerializedCameraOp { [weak self] in
                    guard let self else { return true }
                    return await self.stopOwnedCameraTrackVerified(
                        expectedHandle: eventHandle,
                        explicitRoom: room
                    )
                }
                if self.activeHandle == eventHandle {
                    self.onEvent?(.roomMovedUnexpectedly)
                }
            }
        case .localCameraUnmutedUnexpectedly:
            // Fail-closed defense if SDK ever unmutes local camera while Kodera expects camera OFF.
            guard !desiredCameraEnabled else {
                emitVideoFeedsSnapshot(for: room, expectedHandle: eventHandle)
                return
            }
            Task { @MainActor [weak self] in
                guard let self else { return }
                let stopped = await self.runSerializedCameraOp { [weak self] in
                    guard let self else { return false }
                    return await self.stopOwnedCameraTrackVerified(
                        expectedHandle: eventHandle,
                        explicitRoom: room
                    )
                }
                if !stopped, self.activeHandle == eventHandle {
                    self.onEvent?(.unexpectedLocalCameraActive)
                }
            }
        case .remoteTrackPublished:
            Task { @MainActor [weak self] in
                guard let self, self.activeHandle == eventHandle, let activeRoom = self.room else { return }
                await self.reconcileRemoteTrackSubscriptionsSerialized(in: activeRoom, expectedHandle: eventHandle)
                guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                let snapshot = Self.participantsSnapshot(for: activeRoom, speakingIds: Self.speakingIds(for: activeRoom))
                self.onEvent?(.participantsChanged(snapshot))
                self.emitVideoFeedsSnapshot(for: activeRoom, expectedHandle: eventHandle)
            }
        case .videoTracksUpdated:
            emitVideoFeedsSnapshot(for: room, expectedHandle: eventHandle)
        case .participantsUpdated:
            let snapshot = Self.participantsSnapshot(for: room, speakingIds: Self.speakingIds(for: room))
            onEvent?(.participantsChanged(snapshot))
            emitVideoFeedsSnapshot(for: room, expectedHandle: eventHandle)
        case let .speakersUpdated(speakerIdentities):
            let ids = Set(speakerIdentities.map { Self.participantId(from: $0) })
            onEvent?(.activeSpeakersChanged(ids))
        case let .localMuteUpdated(muted):
            onEvent?(.localMuteChanged(muted))
        case let .localPermissionsUpdated(canPublish):
            isListenOnly = !canPublish
            if !canPublish {
                desiredMicEnabled = false
                desiredCameraEnabled = false
            }
            onEvent?(.publishPermissionChanged(canPublish: canPublish))
        case let .disconnected(errorType):
            desiredCameraEnabled = false
            videoTrackRegistry.clear(forHandle: eventHandle)
            if retainedCameraTrack?.handle == eventHandle {
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    _ = await self.runSerializedCameraOp { [weak self] in
                        guard let self else { return true }
                        return await self.stopOwnedCameraTrackVerified(
                            expectedHandle: eventHandle,
                            explicitRoom: room
                        )
                    }
                }
            }
            onEvent?(.disconnected(Self.mapDisconnectReason(errorType)))
        }
    }

    private func emitVideoFeedsSnapshot(for room: Room, expectedHandle: UUID) {
        guard activeHandle == expectedHandle, self.room === room else { return }

        var feeds: [VoiceVideoFeed] = []
        var tracksByKey: [String: any VideoTrack] = [:]

        if desiredCameraEnabled,
           let localIdentity = room.localParticipant.identity?.stringValue,
           !localIdentity.isEmpty,
           let cameraPub = Self.cameraPublication(for: room.localParticipant),
           !cameraPub.isMuted,
           let videoTrack = cameraPub.track as? VideoTrack {
            let userId = Self.participantId(from: localIdentity)
            let name = Self.displayName(for: localIdentity, liveKitName: room.localParticipant.name)
            let key = Self.feedKey(userId: userId, source: .camera, isLocal: true)
            feeds.append(VoiceVideoFeed(
                key: key,
                userId: userId,
                displayName: name,
                source: .camera,
                isLocal: true,
                isMirrored: currentCameraFacing == .front
            ))
            tracksByKey[key] = videoTrack
        }

        if !videoSubscriptionsPaused {
            for remote in room.remoteParticipants.values {
                guard let identity = remote.identity?.stringValue, !identity.isEmpty else { continue }
                let userId = Self.participantId(from: identity)
                let name = Self.displayName(for: identity, liveKitName: remote.name)

                for publication in remote.trackPublications.values {
                    guard publication.kind == .video,
                          !publication.isMuted,
                          let remotePub = publication as? RemoteTrackPublication,
                          remotePub.isSubscribed,
                          let videoTrack = remotePub.track as? VideoTrack else { continue }

                    let mappedSource: VoiceVideoSource
                    switch publication.source {
                    case .screenShareVideo:
                        mappedSource = .screenShare
                    case .camera:
                        mappedSource = .camera
                    default:
                        continue
                    }

                    let key = Self.feedKey(userId: userId, source: mappedSource, isLocal: false)
                    guard tracksByKey[key] == nil else { continue }
                    feeds.append(VoiceVideoFeed(
                        key: key,
                        userId: userId,
                        displayName: name,
                        source: mappedSource,
                        isLocal: false,
                        isMirrored: false
                    ))
                    tracksByKey[key] = videoTrack
                }
            }
        }

        let sorted = sortVoiceVideoFeeds(feeds)
        videoTrackRegistry.update(handle: expectedHandle, tracks: tracksByKey)
        onEvent?(.videoFeedsChanged(sorted))
    }

    private func currentCameraCaptureOptions(
        facing: VoiceCameraFacing,
        device: AVCaptureDevice?
    ) -> CameraCaptureOptions {
        let profile = Self.resolveCaptureProfile(
            isLowPowerMode: ProcessInfo.processInfo.isLowPowerModeEnabled,
            isConstrained: isNetworkConstrained,
            isExpensive: isNetworkExpensive
        )
        return CameraCaptureOptions(
            device: device,
            position: Self.avPosition(for: facing),
            dimensions: profile.dimensions,
            fps: profile.fps
        )
    }

    private func startPathMonitorIfNeeded() {
        guard pathMonitor == nil else { return }
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in
            let constrained = path.isConstrained
            let expensive = path.isExpensive
            Task { @MainActor [weak self] in
                guard let self else { return }
                let changed = self.isNetworkConstrained != constrained
                self.isNetworkConstrained = constrained
                self.isNetworkExpensive = expensive
                if changed {
                    self.onNetworkConstrainedChanged?(constrained)
                }
            }
        }
        monitor.start(queue: DispatchQueue(label: "io.kodera.media.path", qos: .utility))
        pathMonitor = monitor
    }

    private func stopPathMonitor() {
        pathMonitor?.cancel()
        pathMonitor = nil
    }

    private static func cameraPublication(for participant: Participant) -> TrackPublication? {
        participant.videoTracks.first(where: { $0.source == .camera })
    }

    private static func avPosition(for facing: VoiceCameraFacing) -> AVCaptureDevice.Position {
        switch facing {
        case .front: .front
        case .back: .back
        }
    }

    private static func feedKey(userId: String, source: VoiceVideoSource, isLocal: Bool) -> String {
        "\(userId):\(source.rawValue):\(isLocal ? "local" : "remote")"
    }

    internal static func participantId(from identity: String) -> String {
        VoiceParticipant.matrixUserId(fromIdentity: identity) ?? identity
    }

    internal static func displayName(for identity: String, liveKitName: String?) -> String {
        if let name = liveKitName?.trimmingCharacters(in: .whitespacesAndNewlines), !name.isEmpty {
            return name
        }
        let resolvedId = participantId(from: identity)
        return VoiceParticipant.fallbackDisplayName(forUserId: resolvedId)
    }

    internal static func mapDisconnectReason(_ errorType: LiveKitErrorType?) -> VoiceDisconnectReason {
        switch errorType {
        case nil, .cancelled:
            return .clientInitiated
        case .participantRemoved:
            return .removed
        case .roomDeleted:
            return .roomClosed
        case .duplicateIdentity:
            return .elsewhere
        case .insufficientPermissions:
            return .insufficientPermissions
        default:
            return .connectionLost
        }
    }

    private static func mapConnectError(_ error: any Error) -> VoiceCallFailure {
        guard let lkError = error as? LiveKitError else { return .connectionLost }
        switch lkError.type {
        case .insufficientPermissions:
            return .forbidden
        case .deviceAccessDenied:
            return .microphoneDenied
        case .network, .timedOut, .serverPingTimedOut, .serverShutdown, .webRTC:
            return .connectionLost
        default:
            return .unavailable
        }
    }

    private static func mapCameraError(_ error: any Error) -> VoiceCameraFailure {
        if let failure = error as? VoiceCameraFailure {
            return failure
        }
        if let lkError = error as? LiveKitError {
            switch lkError.type {
            case .deviceAccessDenied:
                return .cameraDenied
            case .deviceNotFound, .captureFormatNotFound:
                return .cameraUnavailable
            default:
                break
            }
        }
        let nsError = error as NSError
        if nsError.domain == AVFoundationErrorDomain {
            if nsError.code == AVError.applicationIsNotAuthorizedToUseDevice.rawValue {
                return .cameraDenied
            }
            if nsError.code == AVError.deviceNotConnected.rawValue
                || nsError.code == AVError.deviceInUseByAnotherApplication.rawValue {
                return .cameraInUse
            }
        }
        return .cameraUnavailable
    }

    private static func speakingIds(for room: Room) -> Set<String> {
        var ids = Set<String>()
        if room.localParticipant.isSpeaking, let identity = room.localParticipant.identity?.stringValue {
            ids.insert(participantId(from: identity))
        }
        for participant in room.remoteParticipants.values where participant.isSpeaking {
            if let identity = participant.identity?.stringValue {
                ids.insert(participantId(from: identity))
            }
        }
        return ids
    }

    private static func participantsSnapshot(for room: Room, speakingIds: Set<String>) -> [VoiceParticipant] {
        var seen = Set<String>()
        var result: [VoiceParticipant] = []

        if let localIdentity = room.localParticipant.identity?.stringValue, !localIdentity.isEmpty {
            let id = participantId(from: localIdentity)
            seen.insert(id)
            result.append(VoiceParticipant(
                id: id,
                displayName: displayName(for: localIdentity, liveKitName: room.localParticipant.name),
                isLocal: true,
                isMuted: !room.localParticipant.isMicrophoneEnabled(),
                isSpeaking: speakingIds.contains(id)
            ))
        }

        let sortedRemotes = room.remoteParticipants.values.sorted { lhs, rhs in
            let lName = displayName(for: lhs.identity?.stringValue ?? "", liveKitName: lhs.name)
            let rName = displayName(for: rhs.identity?.stringValue ?? "", liveKitName: rhs.name)
            return lName.localizedCaseInsensitiveCompare(rName) == .orderedAscending
        }
        for remote in sortedRemotes {
            guard let identity = remote.identity?.stringValue, !identity.isEmpty else { continue }
            let id = participantId(from: identity)
            guard seen.insert(id).inserted else { continue }
            result.append(VoiceParticipant(
                id: id,
                displayName: displayName(for: identity, liveKitName: remote.name),
                isLocal: false,
                isMuted: !remote.isMicrophoneEnabled(),
                isSpeaking: speakingIds.contains(id)
            ))
        }
        return result
    }
}

/// Sendable `RoomDelegate` bridge forwarding LiveKit events back to `LiveKitMediaEngine` on `@MainActor`.
private final class RoomDelegateProxy: NSObject, RoomDelegate, @unchecked Sendable {
    enum Event: Sendable {
        case reconnecting
        case reconnected
        case roomMoved
        case localCameraUnmutedUnexpectedly
        case remoteTrackPublished
        case videoTracksUpdated
        case participantsUpdated
        case speakersUpdated([String])
        case localMuteUpdated(Bool)
        case localPermissionsUpdated(canPublish: Bool)
        case disconnected(LiveKitErrorType?)
    }

    private let emit: @Sendable (Event) -> Void

    init(emit: @escaping @Sendable (Event) -> Void) {
        self.emit = emit
    }

    // Fires for BOTH `.quick` and `.full` reconnect modes (unlike `roomIsReconnecting`).
    func room(_ room: Room, didStartReconnectWithMode reconnectMode: ReconnectMode) {
        emit(.reconnecting)
    }

    // Fires for BOTH `.quick` and `.full` reconnect modes (unlike `roomDidReconnect`).
    func room(_ room: Room, didCompleteReconnectWithMode reconnectMode: ReconnectMode) {
        emit(.reconnected)
    }

    // Hard authorization boundary: server-directed room move disconnects fail-closed.
    func room(_ room: Room, didMoveToRoomNamed roomName: String) {
        emit(.roomMoved)
    }

    func room(_ room: Room, participantDidConnect participant: RemoteParticipant) {
        emit(.participantsUpdated)
    }

    func room(_ room: Room, participantDidDisconnect participant: RemoteParticipant) {
        emit(.participantsUpdated)
    }

    func room(_ room: Room, participant: RemoteParticipant, didPublishTrack publication: RemoteTrackPublication) {
        emit(.remoteTrackPublished)
    }

    func room(_ room: Room, participant: RemoteParticipant, didUnpublishTrack publication: RemoteTrackPublication) {
        if publication.kind == .video {
            emit(.videoTracksUpdated)
        }
    }

    func room(_ room: Room, participant: RemoteParticipant, didSubscribeTrack publication: RemoteTrackPublication) {
        if publication.kind == .video {
            emit(.videoTracksUpdated)
        }
    }

    func room(_ room: Room, participant: RemoteParticipant, didUnsubscribeTrack publication: RemoteTrackPublication) {
        if publication.kind == .video {
            emit(.videoTracksUpdated)
        }
    }

    func room(_ room: Room, participant: LocalParticipant, didPublishTrack publication: LocalTrackPublication) {
        if publication.kind == .video {
            emit(.videoTracksUpdated)
        }
    }

    func room(_ room: Room, participant: LocalParticipant, didUnpublishTrack publication: LocalTrackPublication) {
        if publication.kind == .video {
            emit(.videoTracksUpdated)
        }
    }

    func room(_ room: Room, didUpdateSpeakingParticipants participants: [Participant]) {
        let identities = participants.compactMap { $0.identity?.stringValue }
        emit(.speakersUpdated(identities))
    }

    func room(_ room: Room, participant: Participant, trackPublication: TrackPublication, didUpdateIsMuted isMuted: Bool) {
        if trackPublication.source == .microphone {
            if participant is LocalParticipant {
                emit(.localMuteUpdated(isMuted))
            }
            emit(.participantsUpdated)
        } else if trackPublication.kind == .video {
            if participant is LocalParticipant && trackPublication.source == .camera && !isMuted {
                emit(.localCameraUnmutedUnexpectedly)
            } else {
                emit(.videoTracksUpdated)
            }
        }
    }

    func room(_ room: Room, participant: Participant, didUpdatePermissions permissions: ParticipantPermissions) {
        if participant is LocalParticipant {
            emit(.localPermissionsUpdated(canPublish: permissions.canPublish))
        }
    }

    func room(_ room: Room, didDisconnectWithError error: LiveKitError?) {
        emit(.disconnected(error?.type))
    }
}

/// No-op LiveKit logger used in Release builds so SDK internals never emit logs.
private struct SilentLiveKitLogger: LiveKit.Logger {
    func log(
        _: @autoclosure () -> any CustomStringConvertible,
        _: LogLevel,
        source _: @autoclosure () -> String?,
        file _: StaticString,
        type _: Any.Type,
        function _: StaticString,
        line _: UInt,
        metaData _: ScopedMetadataContainer
    ) {}
}
