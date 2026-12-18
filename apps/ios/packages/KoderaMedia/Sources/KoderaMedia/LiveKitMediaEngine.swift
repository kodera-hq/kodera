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

    private let cameraCoordinator: CameraLifecycleCoordinator
    private let deviceResolver = LiveKitCameraDeviceResolver()
    private let applyAudioEngineAvailability: @MainActor (Bool) throws -> Void
    private var room: Room?
    private var roomDriver: LiveKitRoomCameraDriver?
    private var delegateProxy: RoomDelegateProxy?
    private var activeHandle: UUID?
    private var isPausedForHold = false
    private var isListenOnly = false
    private var desiredMicEnabled = false
    private var hasPendingMicIntent = false
    private var videoSubscriptionsPaused = false
    private var isReconcilingSubscriptions = false
    private var needsAnotherSubscriptionReconcile = false
    /// Tracks every in-flight retiring room disconnect so process-wide `AudioManager.shared`
    /// `.default` availability is NEVER restored while another disconnect is still suspended!
    private var retiringAudioSuppressionTokens: Set<UUID> = []
    /// Retired per-handle teardown tasks (e.g. `.roomMoved`) awaited by `disconnectVerified(handle:)`
    /// so complete camera + transport + audio/mic teardown verification is never bypassed.
    private var retiredHandleTeardowns: [UUID: Task<Bool, Never>] = [:]

    internal var activeRetiringAudioSuppressionCountForTesting: Int {
        retiringAudioSuppressionTokens.count
    }

    internal func beginRetiringAudioSuppressionTokenForTesting() -> UUID {
        let token = UUID()
        retiringAudioSuppressionTokens.insert(token)
        try? reconcileAudioEngineAvailability(throwing: false)
        return token
    }

    internal func endRetiringAudioSuppressionTokenForTesting(_ token: UUID) {
        endRetiringAudioSuppression(token)
    }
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

    public convenience init() {
        self.init(applyAudioEngineAvailability: { enabled in
            #if os(iOS)
            try AudioManager.shared.setEngineAvailability(enabled ? .default : .none)
            #else
            _ = enabled
            #endif
        })
    }

    internal init(applyAudioEngineAvailability: @escaping @MainActor (Bool) throws -> Void) {
        #if !DEBUG
        // Keep LiveKit SDK logging completely disabled in Release builds.
        LiveKitSDK.setLogger(SilentLiveKitLogger())
        #endif
        self.applyAudioEngineAvailability = applyAudioEngineAvailability
        let resolver = deviceResolver
        self.cameraCoordinator = CameraLifecycleCoordinator(deviceResolver: resolver)
        self.cameraCoordinator.onEvent = { [weak self] event in
            self?.handleCoordinatorEvent(event)
        }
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
        let previousRoom = room
        let previousProxy = delegateProxy
        let priorHandle = activeHandle
        let priorDriver = roomDriver
        // Synchronously capture any live track on the retiring room & register the single shared
        // retiring stop task BEFORE replacing `activeHandle` or disconnecting!
        let stopCameraTask: Task<Bool, Never>? = priorHandle.map { prevHandle in
            cameraCoordinator.beginRetiringStop(handle: prevHandle, explicitRoom: priorDriver)
        }
        let handle = UUID()
        let (previousHandle, previousDriver) = cameraCoordinator.beginReplacingConnection(newHandle: handle)

        activeHandle = handle
        room = nil
        roomDriver = nil
        delegateProxy = nil
        videoSubscriptionsPaused = startVideoSubscriptionsPaused
        isReconcilingSubscriptions = false
        needsAnotherSubscriptionReconcile = false
        videoTrackRegistry.clear()

        if let previousRoom {
            if let previousProxy {
                previousRoom.remove(delegate: previousProxy)
            }
            let cleanupProxy: RoomDelegateProxy? = if let prevHandle = previousHandle, let prevDriver = previousDriver as? LiveKitRoomCameraDriver {
                installCleanupDelegate(on: previousRoom, handle: prevHandle, driver: prevDriver)
            } else {
                nil
            }
            let audioToken = beginRetiringAudioSuppression(for: previousRoom)
            await previousRoom.disconnect()
            endRetiringAudioSuppression(audioToken)
            if let stopCameraTask {
                let stopped = await stopCameraTask.value
                if let cleanupProxy {
                    previousRoom.remove(delegate: cleanupProxy)
                }
                if !stopped {
                    onEvent?(.cameraShutdownFailed(handle: priorHandle))
                }
            } else if let cleanupProxy {
                previousRoom.remove(delegate: cleanupProxy)
            }
        } else if let stopCameraTask {
            let stopped = await stopCameraTask.value
            if !stopped {
                onEvent?(.cameraShutdownFailed(handle: priorHandle))
            }
        }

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
        AudioManager.shared.audioSession.isAutomaticConfigurationEnabled = false
        #endif
        try reconcileAudioEngineAvailability(throwing: isPausedForHold)

        let connectOptions = ConnectOptions(autoSubscribe: false)
        let options = Self.makeRoomOptions(captureOptions: currentCameraCaptureOptions(facing: .front, device: nil))
        let newRoom = Room(roomOptions: options)
        let newDriver = LiveKitRoomCameraDriver(
            room: newRoom,
            optionsBuilder: { [weak self] facing, deviceId in
                let device = self?.deviceResolver.cachedDevice(forId: deviceId)
                return self?.currentCameraCaptureOptions(facing: facing, device: device)
                    ?? CameraCaptureOptions(device: device, position: Self.avPosition(for: facing))
            },
            onSuppressAudioNonBlocking: { [weak self] retiredRoom in
                if let self {
                    try? self.reconcileAudioEngineAvailability(throwing: false)
                }
                Task { @MainActor in
                    _ = try? await retiredRoom.localParticipant.setMicrophone(enabled: false)
                }
            }
        )
        let proxy = RoomDelegateProxy { [weak self] event in
            Task { @MainActor [weak self] in
                self?.handleProxyEvent(event, for: handle)
            }
        }
        newRoom.add(delegate: proxy)
        self.room = newRoom
        self.roomDriver = newDriver
        self.delegateProxy = proxy
        cameraCoordinator.bindConnection(
            handle: handle,
            room: newDriver,
            listenOnly: listenOnly,
            pausedForHold: isPausedForHold
        )

        do {
            try await newRoom.connect(
                url: url.absoluteString,
                token: token,
                connectOptions: connectOptions
            )
        } catch {
            if activeHandle == handle, self.room === newRoom {
                _ = cameraCoordinator.beginRetiringStop(handle: handle, explicitRoom: newDriver)
                newRoom.remove(delegate: proxy)
                self.room = nil
                self.roomDriver = nil
                self.delegateProxy = nil
                self.activeHandle = nil
                _ = cameraCoordinator.detachActiveConnection(expectedHandle: handle)
                self.videoTrackRegistry.clear(forHandle: handle)
                self.stopPathMonitor()
            }
            if activeHandle != handle && activeHandle != nil {
                throw CancellationError()
            }
            throw Self.mapConnectError(error)
        }

        guard activeHandle == handle, self.room === newRoom else {
            newRoom.remove(delegate: proxy)
            await newRoom.disconnect()
            throw CancellationError()
        }

        await reconcileRemoteTrackSubscriptionsSerialized(in: newRoom, expectedHandle: handle)
        guard activeHandle == handle, self.room === newRoom else {
            newRoom.remove(delegate: proxy)
            await newRoom.disconnect()
            throw CancellationError()
        }

        if !isListenOnly && desiredMicEnabled && !isPausedForHold {
            do {
                try await newRoom.localParticipant.setMicrophone(enabled: true)
                guard activeHandle == handle, self.room === newRoom else {
                    newRoom.remove(delegate: proxy)
                    await newRoom.disconnect()
                    throw CancellationError()
                }
                if !newRoom.localParticipant.isMicrophoneEnabled() {
                    desiredMicEnabled = false
                    onEvent?(.microphoneCaptureFailed)
                }
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                guard activeHandle == handle, self.room === newRoom else {
                    newRoom.remove(delegate: proxy)
                    await newRoom.disconnect()
                    throw CancellationError()
                }
                desiredMicEnabled = false
                onEvent?(.microphoneCaptureFailed)
            }
        } else {
            do {
                try await newRoom.localParticipant.setMicrophone(enabled: false)
                guard activeHandle == handle, self.room === newRoom else {
                    newRoom.remove(delegate: proxy)
                    await newRoom.disconnect()
                    throw CancellationError()
                }
                if newRoom.localParticipant.isMicrophoneEnabled() {
                    throw VoiceCallFailure.microphoneDenied
                }
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                guard activeHandle == handle, self.room === newRoom else {
                    newRoom.remove(delegate: proxy)
                    await newRoom.disconnect()
                    throw CancellationError()
                }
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
                try reconcileAudioEngineAvailability(throwing: true)
                try await newRoom.localParticipant.setMicrophone(enabled: false)
                guard activeHandle == handle, self.room === newRoom else {
                    newRoom.remove(delegate: proxy)
                    await newRoom.disconnect()
                    throw CancellationError()
                }
                if newRoom.localParticipant.isMicrophoneEnabled() {
                    throw VoiceCallFailure.microphoneDenied
                }
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                guard activeHandle == handle, self.room === newRoom else {
                    newRoom.remove(delegate: proxy)
                    await newRoom.disconnect()
                    throw CancellationError()
                }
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

    internal var hasPendingMicIntentForTesting: Bool { hasPendingMicIntent }

    public func setMicrophoneEnabled(_ enabled: Bool) async throws {
        guard !isListenOnly || !enabled else { return }
        // Only record/apply mic intent when an active connection handle exists; NEVER leak
        // `hasPendingMicIntent = true` when idle/disconnected (e.g. post-room-move or teardown)!
        guard let capturedHandle = activeHandle else { return }
        desiredMicEnabled = enabled
        guard let capturedRoom = room else {
            hasPendingMicIntent = true
            return
        }
        if isPausedForHold && enabled { return }
        do {
            try await capturedRoom.localParticipant.setMicrophone(enabled: enabled)
            // Revalidate originating (handle, room) AFTER await so a delayed completion from
            // connection A can NEVER mutate desiredMicEnabled or emit .localMuteChanged on B!
            guard activeHandle == capturedHandle, room === capturedRoom else { return }
            let actualMuted = !capturedRoom.localParticipant.isMicrophoneEnabled()
            if !enabled && !actualMuted {
                throw VoiceCallFailure.microphoneDenied
            }
            onEvent?(.localMuteChanged(actualMuted))
            if enabled && actualMuted {
                desiredMicEnabled = false
                throw VoiceCallFailure.microphoneDenied
            }
        } catch {
            guard activeHandle == capturedHandle, room === capturedRoom else { return }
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
        cameraCoordinator.updatePausedForHold(paused)
        // Always route through centralized reconciliation so `.default` is NEVER restored
        // while any retiring transport disconnect still holds an audio-suppression token!
        try reconcileAudioEngineAvailability(throwing: true)
        if paused, let capturedHandle = activeHandle, let capturedRoom = room {
            try await capturedRoom.localParticipant.setMicrophone(enabled: false)
            guard activeHandle == capturedHandle, room === capturedRoom else { return }
            if capturedRoom.localParticipant.isMicrophoneEnabled() {
                throw VoiceCallFailure.microphoneDenied
            }
        }
    }

    @discardableResult
    public func setCameraEnabled(
        _ handle: UUID,
        enabled: Bool,
        facing: VoiceCameraFacing
    ) async throws -> Bool {
        do {
            return try await cameraCoordinator.setCameraEnabled(handle: handle, enabled: enabled, facing: facing)
        } catch let failure as VoiceCameraFailure {
            throw failure
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            throw Self.mapCameraError(error)
        }
    }

    @discardableResult
    public func flipCamera(_ handle: UUID) async throws -> VoiceCameraFacing {
        do {
            return try await cameraCoordinator.flipCamera(handle: handle)
        } catch let failure as VoiceCameraFailure {
            throw failure
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            throw Self.mapCameraError(error)
        }
    }

    public func setVideoSubscriptionsPaused(_ handle: UUID, paused: Bool) async {
        guard activeHandle == handle, let activeRoom = room else { return }
        videoSubscriptionsPaused = paused
        await reconcileRemoteTrackSubscriptionsSerialized(in: activeRoom, expectedHandle: handle)
        guard activeHandle == handle, self.room === activeRoom else { return }
        emitVideoFeedsSnapshot(for: activeRoom, expectedHandle: handle)
    }

    public func awaitPendingCameraShutdowns() async -> Bool {
        await cameraCoordinator.awaitPendingCameraShutdowns()
    }

    public func disconnect(handle: UUID?) async {
        if let handle, activeHandle != handle {
            // Stop ONLY any retained track owned by this stale handle; surface unverified stop failure!
            let stopped = await cameraCoordinator.stopForTeardown(handle: handle, explicitRoom: nil)
            if !stopped {
                onEvent?(.cameraShutdownFailed(handle: handle))
            }
            return
        }

        let currentRoom = room
        let currentDriver = roomDriver
        let currentProxy = delegateProxy
        let clearingHandle = activeHandle

        // Synchronously register the single shared retired-room stop task BEFORE detaching activeHandle
        // and BEFORE awaiting `currentRoom.disconnect()` so concurrent `setCameraEnabled(handle, false)`
        // coalesces onto this exact retired-driver verification task!
        let stopCameraTask: Task<Bool, Never>? = clearingHandle.map { handle in
            cameraCoordinator.beginRetiringStop(handle: handle, explicitRoom: currentDriver)
        }

        // Acquire retiring audio-suppression token BEFORE resetCallStateForTermination so overlapping
        // disconnects NEVER flash process-wide AudioManager `.default` while a disconnect is in flight!
        let audioToken: UUID? = currentRoom.map { beginRetiringAudioSuppression(for: $0) }
        resetCallStateForTermination(clearingHandle: clearingHandle)
        _ = cameraCoordinator.detachActiveConnection(expectedHandle: clearingHandle)

        // Immediately disconnect transport independent of ANY blocked camera or `setMicrophone` operation!
        if let currentRoom {
            if let currentProxy {
                currentRoom.remove(delegate: currentProxy)
            }
            let cleanupProxy: RoomDelegateProxy? = if let clearingHandle, let currentDriver {
                installCleanupDelegate(on: currentRoom, handle: clearingHandle, driver: currentDriver)
            } else {
                nil
            }

            let disconnectTask = Task { @MainActor [weak self] in
                await currentRoom.disconnect()
                if let audioToken {
                    self?.endRetiringAudioSuppression(audioToken)
                }
            }

            if let stopCameraTask {
                Task { @MainActor [weak self] in
                    let stopped = await stopCameraTask.value
                    await disconnectTask.value
                    if let cleanupProxy {
                        currentRoom.remove(delegate: cleanupProxy)
                    }
                    if !stopped {
                        self?.onEvent?(.cameraShutdownFailed(handle: clearingHandle))
                    }
                }
            } else {
                await disconnectTask.value
                if let cleanupProxy {
                    currentRoom.remove(delegate: cleanupProxy)
                }
                return
            }

            await disconnectTask.value
        } else if let stopCameraTask {
            let stopped = await stopCameraTask.value
            if !stopped {
                onEvent?(.cameraShutdownFailed(handle: clearingHandle))
            }
        }
    }

    internal func registerRetiredHandleTeardown(handle: UUID, task: Task<Bool, Never>) {
        retiredHandleTeardowns[handle] = task
    }

    internal static func verifyMicrophoneShutdown(
        _ shutdown: () async throws -> Void,
        isMicrophoneEnabled: () -> Bool
    ) async -> Bool {
        do {
            try await shutdown()
            return !isMicrophoneEnabled()
        } catch {
            // Never convert a thrown microphone shutdown error into `true`, even if `isMicrophoneEnabled()` reads `false`.
            return false
        }
    }

    /// Codex P1-04: Real verified teardown for `LeaveCallGuard` and account boundaries.
    /// Awaits LiveKit room disconnect, local microphone shutdown, audio engine availability
    /// reconciliation, and camera cleanup (including handles retired by `.roomMoved`),
    /// returning `false` if any component fails or throws.
    public func disconnectVerified(handle: UUID?) async -> Bool {
        if let handle, activeHandle != handle {
            var verified = true
            if let retiredTask = retiredHandleTeardowns.removeValue(forKey: handle) {
                let retiredOk = await retiredTask.value
                verified = verified && retiredOk
            }
            let stopped = await cameraCoordinator.stopForTeardown(handle: handle, explicitRoom: nil)
            if !stopped {
                onEvent?(.cameraShutdownFailed(handle: handle))
                verified = false
            }
            return verified
        }

        var verified = true
        if handle == nil, !retiredHandleTeardowns.isEmpty {
            let pendingRetired = retiredHandleTeardowns
            retiredHandleTeardowns.removeAll()
            for (_, retiredTask) in pendingRetired {
                let retiredOk = await retiredTask.value
                verified = verified && retiredOk
            }
        }
        let currentRoom = room
        let currentDriver = roomDriver
        let currentProxy = delegateProxy
        let clearingHandle = activeHandle

        let stopCameraTask: Task<Bool, Never>? = clearingHandle.map { handle in
            cameraCoordinator.beginRetiringStop(handle: handle, explicitRoom: currentDriver)
        }

        let audioToken: UUID?
        let micStopTask: Task<Bool, Never>?
        if let currentRoom {
            let token = UUID()
            retiringAudioSuppressionTokens.insert(token)
            audioToken = token
            do {
                try reconcileAudioEngineAvailability(throwing: true)
            } catch {
                verified = false
            }
            micStopTask = Task<Bool, Never> { @MainActor in
                await Self.verifyMicrophoneShutdown(
                    { _ = try await currentRoom.localParticipant.setMicrophone(enabled: false) },
                    isMicrophoneEnabled: { currentRoom.localParticipant.isMicrophoneEnabled() }
                )
            }
        } else {
            audioToken = nil
            micStopTask = nil
        }

        resetCallStateForTermination(clearingHandle: clearingHandle)
        do {
            try reconcileAudioEngineAvailability(throwing: true)
        } catch {
            verified = false
        }
        _ = cameraCoordinator.detachActiveConnection(expectedHandle: clearingHandle)

        if let currentRoom {
            if let currentProxy {
                currentRoom.remove(delegate: currentProxy)
            }
            let cleanupProxy: RoomDelegateProxy? = if let clearingHandle, let currentDriver {
                installCleanupDelegate(on: currentRoom, handle: clearingHandle, driver: currentDriver)
            } else {
                nil
            }

            await currentRoom.disconnect()
            if currentRoom.connectionState != .disconnected {
                verified = false
            }
            if let micStopTask {
                let micStopped = await micStopTask.value
                if !micStopped || currentRoom.localParticipant.isMicrophoneEnabled() {
                    verified = false
                }
            }
            if let audioToken {
                retiringAudioSuppressionTokens.remove(audioToken)
                do {
                    try reconcileAudioEngineAvailability(throwing: true)
                } catch {
                    verified = false
                }
            }
            if let stopCameraTask {
                let stopped = await stopCameraTask.value
                if let cleanupProxy {
                    currentRoom.remove(delegate: cleanupProxy)
                }
                if !stopped {
                    onEvent?(.cameraShutdownFailed(handle: clearingHandle))
                    verified = false
                }
            } else if let cleanupProxy {
                currentRoom.remove(delegate: cleanupProxy)
            }
        } else if let stopCameraTask {
            let stopped = await stopCameraTask.value
            if !stopped {
                onEvent?(.cameraShutdownFailed(handle: clearingHandle))
                verified = false
            }
        }

        return verified
    }

    /// Single centralized source of truth for process-wide audio engine availability:
    /// enables `.default` ONLY when ALL retiring transport disconnects have completed AND the call is not held.
    private func reconcileAudioEngineAvailability(throwing: Bool) throws {
        let shouldEnable = retiringAudioSuppressionTokens.isEmpty && !isPausedForHold
        if throwing {
            try applyAudioEngineAvailability(shouldEnable)
        } else {
            try? applyAudioEngineAvailability(shouldEnable)
        }
    }

    private func beginRetiringAudioSuppression(for retiredRoom: Room) -> UUID {
        let token = UUID()
        retiringAudioSuppressionTokens.insert(token)
        try? reconcileAudioEngineAvailability(throwing: false)
        // Fire-and-forget mic unpublish/mute on the retired room ONLY; never awaited before `room.disconnect()`.
        Task { @MainActor in
            _ = try? await retiredRoom.localParticipant.setMicrophone(enabled: false)
        }
        return token
    }

    private func endRetiringAudioSuppression(_ token: UUID) {
        guard retiringAudioSuppressionTokens.remove(token) != nil else { return }
        try? reconcileAudioEngineAvailability(throwing: false)
    }

    private func resetCallStateForTermination(clearingHandle: UUID?) {
        activeHandle = nil
        room = nil
        roomDriver = nil
        delegateProxy = nil
        isPausedForHold = false
        isListenOnly = false
        desiredMicEnabled = false
        hasPendingMicIntent = false
        videoSubscriptionsPaused = false
        isReconcilingSubscriptions = false
        needsAnotherSubscriptionReconcile = false
        videoTrackRegistry.clear(forHandle: clearingHandle)
        stopPathMonitor()
        try? reconcileAudioEngineAvailability(throwing: false)
    }

    private func installCleanupDelegate(
        on retiredRoom: Room,
        handle: UUID,
        driver: LiveKitRoomCameraDriver
    ) -> RoomDelegateProxy {
        let cleanupProxy = RoomDelegateProxy { [weak self] event in
            guard case let .localCameraPublishedOrUnmuted(trackBox) = event else { return }
            Task { @MainActor [weak self] in
                let observedTrack = trackBox.track.map { driver.wrapTrack($0) }
                self?.cameraCoordinator.handleUnexpectedLocalCameraActivity(
                    handle: handle,
                    room: driver,
                    observedTrack: observedTrack
                )
            }
        }
        retiredRoom.add(delegate: cleanupProxy)
        return cleanupProxy
    }

    // MARK: - Subscription Reconciliation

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
                    } else {
                        // Explicitly record subscribed=false even if currently unsubscribed so LiveKit
                        // sets isDesired=false and quick reconnect never auto-subscribes paused video!
                        do {
                            try await remotePub.set(subscribed: false)
                        } catch {
                            continue
                        }
                    }
                default:
                    do {
                        try await remotePub.set(subscribed: false)
                    } catch {
                        continue
                    }
                }
            }
        }
    }

    // MARK: - Event Handling

    private func handleCoordinatorEvent(_ event: CameraLifecycleCoordinator.Event) {
        switch event {
        case let .feedsNeedRefresh(handle):
            guard activeHandle == handle, let room else { return }
            emitVideoFeedsSnapshot(for: room, expectedHandle: handle)
        case let .cameraShutdownFailed(handle):
            onEvent?(.cameraShutdownFailed(handle: handle))
        case let .unexpectedLocalCameraActive(handle):
            onEvent?(.unexpectedLocalCameraActive(handle: handle))
        case .roomMovedUnexpectedly:
            onEvent?(.roomMovedUnexpectedly)
        }
    }

    private func handleProxyEvent(_ event: RoomDelegateProxy.Event, for eventHandle: UUID) {
        guard activeHandle == eventHandle, let room, let driver = roomDriver else { return }
        switch event {
        case .reconnecting:
            onEvent?(.reconnecting)
            cameraCoordinator.handleReconnectStarted(handle: eventHandle, room: driver)
        case .reconnected:
            // Require room.connectionState == .connected before accepting didCompleteReconnectWithMode!
            guard room.connectionState == .connected else { return }
            Task { @MainActor [weak self] in
                guard let self, self.activeHandle == eventHandle,
                      let activeRoom = self.room, let activeDriver = self.roomDriver,
                      activeRoom.connectionState == .connected else { return }

                let cameraVerifiedStopped = await self.cameraCoordinator.verifyStoppedForReconnectComplete(
                    handle: eventHandle,
                    room: activeDriver
                )
                guard cameraVerifiedStopped,
                      self.activeHandle == eventHandle,
                      self.room === activeRoom,
                      activeRoom.connectionState == .connected else { return }

                await self.reconcileRemoteTrackSubscriptionsSerialized(in: activeRoom, expectedHandle: eventHandle)
                guard self.activeHandle == eventHandle,
                      self.room === activeRoom,
                      activeRoom.connectionState == .connected else { return }

                if self.isPausedForHold {
                    do {
                        try self.reconcileAudioEngineAvailability(throwing: true)
                        try await activeRoom.localParticipant.setMicrophone(enabled: false)
                        guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                        if activeRoom.localParticipant.isMicrophoneEnabled() {
                            throw VoiceCallFailure.microphoneDenied
                        }
                    } catch {
                        guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                        self.onEvent?(.audioControlFailed)
                        return
                    }
                } else if !self.isListenOnly && self.desiredMicEnabled {
                    do {
                        try await activeRoom.localParticipant.setMicrophone(enabled: true)
                        guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                        if !activeRoom.localParticipant.isMicrophoneEnabled() {
                            self.desiredMicEnabled = false
                            self.onEvent?(.microphoneCaptureFailed)
                        }
                    } catch {
                        guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                        self.desiredMicEnabled = false
                        self.onEvent?(.microphoneCaptureFailed)
                    }
                } else {
                    do {
                        try await activeRoom.localParticipant.setMicrophone(enabled: false)
                        guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                        if activeRoom.localParticipant.isMicrophoneEnabled() {
                            throw VoiceCallFailure.microphoneDenied
                        }
                    } catch {
                        guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                        self.onEvent?(.audioControlFailed)
                        return
                    }
                }

                guard self.activeHandle == eventHandle,
                      self.room === activeRoom,
                      activeRoom.connectionState == .connected else { return }
                self.onEvent?(.reconnected)
                let snapshot = Self.participantsSnapshot(for: activeRoom, speakingIds: Self.speakingIds(for: activeRoom))
                self.onEvent?(.participantsChanged(snapshot))
                let localMuted = !activeRoom.localParticipant.isMicrophoneEnabled()
                self.onEvent?(.localMuteChanged(localMuted))
                self.emitVideoFeedsSnapshot(for: activeRoom, expectedHandle: eventHandle)
            }
        case .roomMoved:
            // Hard authorization boundary: acquire retiring audio-suppression token BEFORE resetting
            // call state so `.default` is never restored early, swap to a lightweight cleanup-only
            // delegate for late camera republication, disconnect transport independently of the
            // serialized camera queue, and retain the complete teardown task under `retiredHandleTeardowns`
            // so `disconnectVerified(handle:)` awaits full camera + transport + audio/mic verification!
            let movedProxy = delegateProxy
            let audioToken = UUID()
            retiringAudioSuppressionTokens.insert(audioToken)
            var audioSuppressOk = true
            do {
                try reconcileAudioEngineAvailability(throwing: true)
            } catch {
                audioSuppressOk = false
            }
            let micStopTask = Task<Bool, Never> { @MainActor in
                await Self.verifyMicrophoneShutdown(
                    { _ = try await room.localParticipant.setMicrophone(enabled: false) },
                    isMicrophoneEnabled: { room.localParticipant.isMicrophoneEnabled() }
                )
            }
            resetCallStateForTermination(clearingHandle: eventHandle)
            if let movedProxy {
                room.remove(delegate: movedProxy)
            }
            let cleanupProxy = installCleanupDelegate(on: room, handle: eventHandle, driver: driver)
            let coordinatorTask = cameraCoordinator.handleRoomMoved(handle: eventHandle, room: driver) {
                room.remove(delegate: cleanupProxy)
            }
            let retiredTask = Task<Bool, Never> { @MainActor [weak self] in
                let camAndDisconnectOk = await coordinatorTask.value
                let micOk = await micStopTask.value
                let roomDisconnected = (room.connectionState == .disconnected)
                var audioRestoreOk = true
                if let self {
                    self.retiringAudioSuppressionTokens.remove(audioToken)
                    do {
                        try self.reconcileAudioEngineAvailability(throwing: true)
                    } catch {
                        audioRestoreOk = false
                    }
                }
                return audioSuppressOk && camAndDisconnectOk && micOk && roomDisconnected && audioRestoreOk
            }
            retiredHandleTeardowns[eventHandle] = retiredTask
        case let .localCameraPublishedOrUnmuted(trackBox):
            let observedTrack = trackBox.track.map { driver.wrapTrack($0) }
            cameraCoordinator.handleUnexpectedLocalCameraActivity(
                handle: eventHandle,
                room: driver,
                observedTrack: observedTrack
            )
        case .remoteTrackPublished:
            Task { @MainActor [weak self] in
                guard let self, self.activeHandle == eventHandle, let activeRoom = self.room else { return }
                await self.reconcileRemoteTrackSubscriptionsSerialized(in: activeRoom, expectedHandle: eventHandle)
                guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                let snapshot = Self.participantsSnapshot(for: activeRoom, speakingIds: Self.speakingIds(for: activeRoom))
                self.onEvent?(.participantsChanged(snapshot))
                self.emitVideoFeedsSnapshot(for: activeRoom, expectedHandle: eventHandle)
            }
        case .remoteVideoSubscribed:
            if videoSubscriptionsPaused {
                // Late subscription callback arrived while paused: immediately reconcile back to unsubscribed!
                Task { @MainActor [weak self] in
                    guard let self, self.activeHandle == eventHandle, let activeRoom = self.room else { return }
                    await self.reconcileRemoteTrackSubscriptionsSerialized(in: activeRoom, expectedHandle: eventHandle)
                    guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                    self.emitVideoFeedsSnapshot(for: activeRoom, expectedHandle: eventHandle)
                }
            } else {
                emitVideoFeedsSnapshot(for: room, expectedHandle: eventHandle)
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
            if !canPublish { desiredMicEnabled = false }
            cameraCoordinator.updateListenOnly(!canPublish)
            onEvent?(.publishPermissionChanged(canPublish: canPublish))
        case let .disconnected(errorType):
            videoTrackRegistry.clear(forHandle: eventHandle)
            cameraCoordinator.handleDisconnected(handle: eventHandle, room: driver)
            onEvent?(.disconnected(Self.mapDisconnectReason(errorType)))
        }
    }

    private func emitVideoFeedsSnapshot(for room: Room, expectedHandle: UUID) {
        guard activeHandle == expectedHandle, self.room === room else { return }

        // Independent defense: if snapshot ever observes an active local camera track while desired OFF,
        // immediately trigger unexpected-camera stop!
        if !cameraCoordinator.isCameraDesiredOn,
           let cameraPub = Self.cameraPublication(for: room.localParticipant),
           !cameraPub.isMuted,
           let driver = roomDriver {
            let observedTrack = (cameraPub.track as? LocalVideoTrack).map { driver.wrapTrack($0) }
            cameraCoordinator.handleUnexpectedLocalCameraActivity(
                handle: expectedHandle,
                room: driver,
                observedTrack: observedTrack
            )
        }

        var feeds: [VoiceVideoFeed] = []
        var tracksByKey: [String: any VideoTrack] = [:]

        if cameraCoordinator.isCameraDesiredOn,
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
                isMirrored: cameraCoordinator.currentCameraFacing == .front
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

    internal static func cameraPublication(for participant: Participant) -> TrackPublication? {
        participant.videoTracks.first(where: { $0.source == .camera })
    }

    internal static func avPosition(for facing: VoiceCameraFacing) -> AVCaptureDevice.Position {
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

// MARK: - Production LiveKit Camera Driver Adapters

@MainActor
private final class LiveKitCameraDeviceResolver: CameraDeviceResolver {
    private var devicesById: [String: AVCaptureDevice] = [:]

    func resolveDeviceId(for facing: VoiceCameraFacing) async throws -> String? {
        let expected = LiveKitMediaEngine.avPosition(for: facing)
        let devices = try await CameraCapturer.captureDevices()
        for device in devices {
            devicesById[device.uniqueID] = device
        }
        return devices.first(where: { $0.position == expected })?.uniqueID
    }

    func cachedDevice(forId uniqueId: String) -> AVCaptureDevice? {
        devicesById[uniqueId]
    }
}

@MainActor
private final class LiveKitCameraDriverTrack: CameraDriverTrack {
    let localTrack: LocalVideoTrack
    private let optionsBuilder: @MainActor (VoiceCameraFacing, String) -> CameraCaptureOptions

    init(
        localTrack: LocalVideoTrack,
        optionsBuilder: @escaping @MainActor (VoiceCameraFacing, String) -> CameraCaptureOptions
    ) {
        self.localTrack = localTrack
        self.optionsBuilder = optionsBuilder
    }

    var trackIdentifier: ObjectIdentifier { ObjectIdentifier(localTrack) }

    var isCapturerStopped: Bool {
        localTrack.capturer.captureState == .stopped
    }

    var isCaptureSessionRunning: Bool {
        (localTrack.capturer as? CameraCapturer)?.captureSession.isRunning ?? false
    }

    var confirmedFacing: VoiceCameraFacing? {
        guard let camCapturer = localTrack.capturer as? CameraCapturer,
              let pos = camCapturer.device?.position else {
            return nil
        }
        switch pos {
        case .front: return .front
        case .back: return .back
        default: return nil
        }
    }

    func stopCaptureOnce() async throws {
        _ = try await localTrack.capturer.stopCapture()
    }

    func switchCamera(to facing: VoiceCameraFacing, deviceId: String) async throws {
        guard let camCapturer = localTrack.capturer as? CameraCapturer else {
            throw VoiceCameraFailure.cameraUnavailable
        }
        let options = optionsBuilder(facing, deviceId)
        _ = try await camCapturer.set(options: options)
    }
}

@MainActor
private final class LiveKitRoomCameraDriver: CameraDriverRoom {
    private let room: Room
    private let optionsBuilder: @MainActor (VoiceCameraFacing, String) -> CameraCaptureOptions
    private let onSuppressAudioNonBlocking: @MainActor (Room) -> Void

    init(
        room: Room,
        optionsBuilder: @escaping @MainActor (VoiceCameraFacing, String) -> CameraCaptureOptions,
        onSuppressAudioNonBlocking: @escaping @MainActor (Room) -> Void
    ) {
        self.room = room
        self.optionsBuilder = optionsBuilder
        self.onSuppressAudioNonBlocking = onSuppressAudioNonBlocking
    }

    var isConnected: Bool { room.connectionState == .connected }
    var isCameraEnabled: Bool { room.localParticipant.isCameraEnabled() }

    func wrapTrack(_ localTrack: LocalVideoTrack) -> any CameraDriverTrack {
        LiveKitCameraDriverTrack(localTrack: localTrack, optionsBuilder: optionsBuilder)
    }

    var currentCameraTrack: (any CameraDriverTrack)? {
        guard let localTrack = LiveKitMediaEngine.cameraPublication(for: room.localParticipant)?.track as? LocalVideoTrack else {
            return nil
        }
        return LiveKitCameraDriverTrack(localTrack: localTrack, optionsBuilder: optionsBuilder)
    }

    func hasPublishedCameraTrack() -> Bool {
        LiveKitMediaEngine.cameraPublication(for: room.localParticipant) is LocalTrackPublication
    }

    func publishCamera(facing: VoiceCameraFacing, deviceId: String) async throws -> (any CameraDriverTrack)? {
        let captureOptions = optionsBuilder(facing, deviceId)
        let publishOptions = VideoPublishOptions(simulcast: true)
        let pub = try await room.localParticipant.setCamera(
            enabled: true,
            captureOptions: captureOptions,
            publishOptions: publishOptions
        )
        guard let localTrack = (pub?.track as? LocalVideoTrack)
            ?? (LiveKitMediaEngine.cameraPublication(for: room.localParticipant)?.track as? LocalVideoTrack) else {
            return nil
        }
        return LiveKitCameraDriverTrack(localTrack: localTrack, optionsBuilder: optionsBuilder)
    }

    func unpublishCameraPublication() async throws {
        if let localPub = LiveKitMediaEngine.cameraPublication(for: room.localParticipant) as? LocalTrackPublication {
            try await room.localParticipant.unpublish(publication: localPub)
        }
    }

    func disableCameraFlag() async throws {
        try await room.localParticipant.setCamera(enabled: false)
    }

    func suppressAudioNonBlocking() {
        onSuppressAudioNonBlocking(room)
    }

    func disconnectRoom() async {
        await room.disconnect()
    }
}

private struct UncheckedLocalVideoTrackBox: @unchecked Sendable {
    let track: LocalVideoTrack?
}

/// Sendable `RoomDelegate` bridge forwarding LiveKit events back to `LiveKitMediaEngine` on `@MainActor`.
private final class RoomDelegateProxy: NSObject, RoomDelegate, @unchecked Sendable {
    enum Event: Sendable {
        case reconnecting
        case reconnected
        case roomMoved
        case localCameraPublishedOrUnmuted(UncheckedLocalVideoTrackBox)
        case remoteTrackPublished
        case remoteVideoSubscribed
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

    func room(_ room: Room, didStartReconnectWithMode reconnectMode: ReconnectMode) {
        emit(.reconnecting)
    }

    func room(_ room: Room, didCompleteReconnectWithMode reconnectMode: ReconnectMode) {
        emit(.reconnected)
    }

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
            emit(.remoteVideoSubscribed)
        }
    }

    func room(_ room: Room, participant: RemoteParticipant, didUnsubscribeTrack publication: RemoteTrackPublication) {
        if publication.kind == .video {
            emit(.videoTracksUpdated)
        }
    }

    func room(_ room: Room, participant: LocalParticipant, didPublishTrack publication: LocalTrackPublication) {
        if publication.source == .camera {
            // Detached SDK republication emits didPublishTrack without didUpdateIsMuted — guard both!
            emit(.localCameraPublishedOrUnmuted(UncheckedLocalVideoTrackBox(track: publication.track as? LocalVideoTrack)))
        } else if publication.kind == .video {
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
                emit(.localCameraPublishedOrUnmuted(UncheckedLocalVideoTrackBox(track: trackPublication.track as? LocalVideoTrack)))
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
