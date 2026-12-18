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
    private var activeLocalCameraTrack: LocalVideoTrack?
    private var isPausedForHold = false
    private var isListenOnly = false
    private var desiredMicEnabled = false
    private var hasPendingMicIntent = false
    private var desiredCameraEnabled = false
    private var currentCameraFacing: VoiceCameraFacing = .front
    private var videoSubscriptionsPaused = false
    private var isNetworkConstrained = false
    private var isNetworkExpensive = false
    private var pathMonitor: NWPathMonitor?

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

    @discardableResult
    public func connect(
        url: URL,
        token: String,
        listenOnly: Bool,
        startMuted: Bool,
        startHeld: Bool
    ) async throws -> UUID {
        // Detach any prior Room without wiping caller-specified hold/mute intent for this connection.
        let previousRoom = room
        let previousProxy = delegateProxy
        let previousCameraTrack = activeLocalCameraTrack
        let handle = UUID()
        activeHandle = handle
        room = nil
        delegateProxy = nil
        activeLocalCameraTrack = nil
        desiredCameraEnabled = false
        currentCameraFacing = .front
        videoTrackRegistry.clear()

        if let previousCameraTrack {
            _ = try? await previousCameraTrack.capturer.stopCapture()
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
        let options = RoomOptions(
            defaultCameraCaptureOptions: currentCameraCaptureOptions(facing: .front),
            defaultVideoPublishOptions: VideoPublishOptions(simulcast: true),
            adaptiveStream: true,
            dynacast: true,
            stopLocalTrackOnUnpublish: true
        )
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

        // Subscribe selectively to remote audio + remote video (camera & screen share) unless paused.
        await reconcileRemoteTrackSubscriptions(in: newRoom, expectedHandle: handle)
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
                // Reflect actual mic failure (never false-report unmuted) while keeping call connected to listen.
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
            // Preserve user's mute/unmute intent made while joining or reconnecting.
            hasPendingMicIntent = true
            return
        }
        if isPausedForHold && enabled { return }
        do {
            try await room.localParticipant.setMicrophone(enabled: enabled)
            let actualMuted = !room.localParticipant.isMicrophoneEnabled()
            if !enabled && !actualMuted {
                // Fail-closed: requested mute but hardware capture remained active.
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
            // When disabling capture fails, never emit localMuteChanged(true) — rethrow so session fails closed.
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
            return await stopLocalCameraVerified(expectedHandle: handle)
        }

        guard activeHandle == handle, let activeRoom = room else {
            return false
        }
        guard !isListenOnly, !isPausedForHold else {
            return false
        }

        let captureOptions = currentCameraCaptureOptions(facing: facing)
        let publishOptions = VideoPublishOptions(simulcast: true)
        let publication: LocalTrackPublication?
        do {
            publication = try await activeRoom.localParticipant.setCamera(
                enabled: true,
                captureOptions: captureOptions,
                publishOptions: publishOptions
            )
        } catch {
            throw Self.mapCameraError(error)
        }

        let localTrack = (publication?.track as? LocalVideoTrack)
            ?? (Self.cameraPublication(for: activeRoom.localParticipant)?.track as? LocalVideoTrack)

        // If connection was superseded during async start, immediately stop hardware capture.
        guard activeHandle == handle, self.room === activeRoom else {
            if let localTrack {
                _ = try? await localTrack.capturer.stopCapture()
            }
            _ = try? await activeRoom.localParticipant.setCamera(enabled: false)
            throw CancellationError()
        }

        guard let localTrack, activeRoom.localParticipant.isCameraEnabled() else {
            _ = await stopLocalCameraVerified(expectedHandle: handle, fallbackTrack: localTrack)
            throw VoiceCameraFailure.cameraUnavailable
        }

        // Retain explicit reference to the local camera track so shutdown always stops capture even during reconnect.
        activeLocalCameraTrack = localTrack

        // Confirm actual lens facing position — fail closed if requested lens is unavailable or unconfirmed.
        if let camCapturer = localTrack.capturer as? CameraCapturer {
            let expectedPosition = Self.avPosition(for: facing)
            let actualPosition = camCapturer.device?.position ?? .unspecified
            if actualPosition != expectedPosition {
                let stopped = await stopLocalCameraVerified(expectedHandle: handle, fallbackTrack: localTrack)
                if !stopped {
                    throw VoiceCameraFailure.shutdownFailed
                }
                throw VoiceCameraFailure.facingUnavailable
            }
        }

        desiredCameraEnabled = true
        currentCameraFacing = facing
        emitVideoFeedsSnapshot(for: activeRoom, expectedHandle: handle)
        return true
    }

    @discardableResult
    public func flipCamera(_ handle: UUID) async throws -> VoiceCameraFacing {
        guard activeHandle == handle,
              let activeRoom = room,
              desiredCameraEnabled,
              let localTrack = activeLocalCameraTrack
                ?? (Self.cameraPublication(for: activeRoom.localParticipant)?.track as? LocalVideoTrack),
              let camCapturer = localTrack.capturer as? CameraCapturer else {
            throw VoiceCameraFailure.cameraUnavailable
        }

        let targetFacing = currentCameraFacing.toggled
        let expectedPosition = Self.avPosition(for: targetFacing)

        do {
            _ = try await camCapturer.set(cameraPosition: expectedPosition)
        } catch {
            throw Self.mapCameraError(error)
        }

        guard activeHandle == handle, self.room === activeRoom else {
            throw CancellationError()
        }

        // Confirm actual hardware lens position after flip — fail closed if unconfirmed.
        guard camCapturer.device?.position == expectedPosition else {
            throw VoiceCameraFailure.facingUnavailable
        }

        currentCameraFacing = targetFacing
        emitVideoFeedsSnapshot(for: activeRoom, expectedHandle: handle)
        return targetFacing
    }

    public func setVideoSubscriptionsPaused(_ handle: UUID, paused: Bool) async {
        guard activeHandle == handle, let activeRoom = room else { return }
        videoSubscriptionsPaused = paused
        await reconcileRemoteTrackSubscriptions(in: activeRoom, expectedHandle: handle)
        guard activeHandle == handle, self.room === activeRoom else { return }
        emitVideoFeedsSnapshot(for: activeRoom, expectedHandle: handle)
    }

    public func disconnect(handle: UUID?) async {
        // Handle-bound teardown: if a specific handle is supplied and no longer matches the active
        // connection, do nothing so a delayed teardown from call A never disrupts call B.
        if let handle, activeHandle != handle {
            return
        }
        let currentRoom = room
        let currentProxy = delegateProxy
        let trackedCamera = activeLocalCameraTrack
        let clearingHandle = activeHandle

        activeHandle = nil
        room = nil
        delegateProxy = nil
        activeLocalCameraTrack = nil
        isPausedForHold = false
        isListenOnly = false
        desiredMicEnabled = false
        hasPendingMicIntent = false
        desiredCameraEnabled = false
        currentCameraFacing = .front
        videoSubscriptionsPaused = false
        videoTrackRegistry.clear(forHandle: clearingHandle)
        stopPathMonitor()

        if let trackedCamera {
            _ = try? await trackedCamera.capturer.stopCapture()
        }
        if let currentRoom, let currentProxy {
            currentRoom.remove(delegate: currentProxy)
        }
        await currentRoom?.disconnect()
    }

    // MARK: - Verified Camera Shutdown & Subscriptions

    /// Stops local camera capture and verifies hardware capture is stopped without swallowing errors.
    /// Returns `true` only when hardware capture is confirmed stopped.
    private func stopLocalCameraVerified(
        expectedHandle: UUID,
        fallbackTrack: LocalVideoTrack? = nil
    ) async -> Bool {
        let trackedCamera = activeLocalCameraTrack ?? fallbackTrack
        let activeRoom = (activeHandle == expectedHandle) ? room : nil
        var encounteredError = false

        if let activeRoom {
            do {
                try await activeRoom.localParticipant.setCamera(enabled: false)
            } catch {
                encounteredError = true
            }
        }

        let currentTrack: LocalVideoTrack? = trackedCamera
            ?? activeRoom.flatMap { Self.cameraPublication(for: $0.localParticipant)?.track as? LocalVideoTrack }

        if let currentTrack, currentTrack.capturer.captureState != .stopped {
            do {
                _ = try await currentTrack.capturer.stopCapture()
            } catch {
                encounteredError = true
            }
        }

        // Verify hardware shutdown strictly.
        let roomStillEnabled = activeRoom?.localParticipant.isCameraEnabled() ?? false
        let capturerStillStarted: Bool
        if let currentTrack {
            capturerStillStarted = currentTrack.capturer.captureState != .stopped
        } else {
            capturerStillStarted = false
        }
        let sessionStillRunning: Bool
        if let camCapturer = currentTrack?.capturer as? CameraCapturer {
            sessionStillRunning = camCapturer.captureSession.isRunning
        } else {
            sessionStillRunning = false
        }

        if encounteredError || roomStillEnabled || capturerStillStarted || sessionStillRunning {
            return false
        }

        if activeHandle == expectedHandle {
            activeLocalCameraTrack = nil
            desiredCameraEnabled = false
            if let activeRoom {
                emitVideoFeedsSnapshot(for: activeRoom, expectedHandle: expectedHandle)
            } else {
                videoTrackRegistry.clear(forHandle: expectedHandle)
            }
        }
        return true
    }

    private func reconcileRemoteTrackSubscriptions(in room: Room, expectedHandle: UUID) async {
        for remote in room.remoteParticipants.values {
            for publication in remote.trackPublications.values {
                guard activeHandle == expectedHandle, self.room === room else { return }
                guard let remotePub = publication as? RemoteTrackPublication else { continue }
                switch publication.kind {
                case .audio:
                    if !remotePub.isSubscribed {
                        try? await remotePub.set(subscribed: true)
                    }
                case .video:
                    let isSupportedVideoSource = publication.source == .camera || publication.source == .screenShareVideo
                    let shouldSubscribe = isSupportedVideoSource && !videoSubscriptionsPaused
                    if shouldSubscribe {
                        if !remotePub.isSubscribed {
                            try? await remotePub.set(subscribed: true)
                        }
                    } else if remotePub.isSubscribed {
                        try? await remotePub.set(subscribed: false)
                    } else {
                        try? await remotePub.set(subscribed: false)
                    }
                default:
                    try? await remotePub.set(subscribed: false)
                }
            }
        }
    }

    // MARK: - Participant, Video Feed & Error Mapping

    private func handleProxyEvent(_ event: RoomDelegateProxy.Event, for eventHandle: UUID) {
        guard activeHandle == eventHandle, let room else { return }
        switch event {
        case .reconnecting:
            onEvent?(.reconnecting)
        case .reconnected:
            Task { @MainActor [weak self] in
                guard let self, self.activeHandle == eventHandle, let activeRoom = self.room else { return }
                // Prioritize camera shutdown FIRST before subscription & mic reconciliation.
                if self.activeLocalCameraTrack != nil || activeRoom.localParticipant.isCameraEnabled() {
                    let stopped = await self.stopLocalCameraVerified(expectedHandle: eventHandle)
                    if !stopped {
                        self.onEvent?(.audioControlFailed)
                        return
                    }
                }
                guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                await self.reconcileRemoteTrackSubscriptions(in: activeRoom, expectedHandle: eventHandle)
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
        case .remoteTrackPublished:
            Task { @MainActor [weak self] in
                guard let self, self.activeHandle == eventHandle, let activeRoom = self.room else { return }
                await self.reconcileRemoteTrackSubscriptions(in: activeRoom, expectedHandle: eventHandle)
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
            videoTrackRegistry.clear(forHandle: eventHandle)
            onEvent?(.disconnected(Self.mapDisconnectReason(errorType)))
        }
    }

    private func emitVideoFeedsSnapshot(for room: Room, expectedHandle: UUID) {
        // Strictly fence emissions by connection-handle identity.
        guard activeHandle == expectedHandle, self.room === room else { return }

        var feeds: [VoiceVideoFeed] = []
        var tracksByKey: [String: any VideoTrack] = [:]

        // Local camera preview (only if actively publishing and unmuted).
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

        // Remote cameras & screen shares (receive-only in V1).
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

    private func currentCameraCaptureOptions(facing: VoiceCameraFacing) -> CameraCaptureOptions {
        let profile = Self.resolveCaptureProfile(
            isLowPowerMode: ProcessInfo.processInfo.isLowPowerModeEnabled,
            isConstrained: isNetworkConstrained,
            isExpensive: isNetworkExpensive
        )
        return CameraCaptureOptions(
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

    func roomIsReconnecting(_ room: Room) {
        emit(.reconnecting)
    }

    func roomDidReconnect(_ room: Room) {
        emit(.reconnected)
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
            emit(.videoTracksUpdated)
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
