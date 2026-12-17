import Foundation
import KoderaClient
import LiveKit

/// Production LiveKit media engine for Voice V1 (audio-only).
///
/// Confined to `KoderaMedia` so `KoderaDomain` and `KoderaClient` remain zero-remote-dependency
/// and Linux-testable. Never enables or publishes camera video in Voice V1.
@MainActor
public final class LiveKitMediaEngine: VoiceMediaEngine {
    public var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)?

    private var room: Room?
    private var delegateProxy: RoomDelegateProxy?
    private var activeHandle: UUID?
    private var isPausedForHold = false
    private var isListenOnly = false
    private var desiredMicEnabled = false
    private var hasPendingMicIntent = false

    public init() {
        #if !DEBUG
        // Keep LiveKit SDK logging completely disabled in Release builds.
        LiveKitSDK.setLogger(SilentLiveKitLogger())
        #endif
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
        let handle = UUID()
        activeHandle = handle
        room = nil
        delegateProxy = nil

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
            adaptiveStream: false,
            dynacast: false,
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

        // Voice V1 audio-only: subscribe strictly to remote audio publications and explicitly
        // unsubscribe non-audio publications so quick reconnect never pulls video/screen-share.
        await reconcileRemoteTrackSubscriptions(in: newRoom, expectedHandle: handle)
        guard activeHandle == handle, self.room === newRoom else {
            newRoom.remove(delegate: proxy)
            await newRoom.disconnect()
            throw CancellationError()
        }

        // Audio-only V1: never publish or enable camera. Reconcile latest desiredMicEnabled & hold state.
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
        // Report actual hardware microphone state rather than masking capture state with desiredMicEnabled.
        let localMuted = !newRoom.localParticipant.isMicrophoneEnabled()
        onEvent?(.connected(participants: snapshot, localMuted: localMuted))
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

    public func disconnect(handle: UUID?) async {
        // Handle-bound teardown: if a specific handle is supplied and no longer matches the active
        // connection, do nothing so a delayed teardown from call A never disrupts call B.
        if let handle, activeHandle != handle {
            return
        }
        let currentRoom = room
        let currentProxy = delegateProxy
        activeHandle = nil
        room = nil
        delegateProxy = nil
        isPausedForHold = false
        isListenOnly = false
        desiredMicEnabled = false
        hasPendingMicIntent = false

        if let currentRoom, let currentProxy {
            currentRoom.remove(delegate: currentProxy)
        }
        await currentRoom?.disconnect()
    }

    private func reconcileRemoteTrackSubscriptions(in room: Room, expectedHandle: UUID) async {
        for remote in room.remoteParticipants.values {
            for publication in remote.trackPublications.values {
                guard activeHandle == expectedHandle, self.room === room else { return }
                guard let remotePub = publication as? RemoteTrackPublication else { continue }
                if publication.kind == .audio {
                    if !remotePub.isSubscribed {
                        try? await remotePub.set(subscribed: true)
                    }
                } else {
                    // Explicitly record subscribed=false on non-audio tracks so LiveKit 2.21.0
                    // quick reconnect never auto-subscribes video or screen-share publications.
                    try? await remotePub.set(subscribed: false)
                }
            }
        }
    }

    // MARK: - Participant & Error Mapping

    private func handleProxyEvent(_ event: RoomDelegateProxy.Event, for eventHandle: UUID) {
        guard activeHandle == eventHandle, let room else { return }
        switch event {
        case .reconnecting:
            onEvent?(.reconnecting)
        case .reconnected:
            Task { @MainActor [weak self] in
                guard let self, self.activeHandle == eventHandle, let activeRoom = self.room else { return }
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
            }
        case .remoteTrackPublished:
            Task { @MainActor [weak self] in
                guard let self, self.activeHandle == eventHandle, let activeRoom = self.room else { return }
                await self.reconcileRemoteTrackSubscriptions(in: activeRoom, expectedHandle: eventHandle)
                guard self.activeHandle == eventHandle, self.room === activeRoom else { return }
                let snapshot = Self.participantsSnapshot(for: activeRoom, speakingIds: Self.speakingIds(for: activeRoom))
                self.onEvent?(.participantsChanged(snapshot))
            }
        case .participantsUpdated:
            let snapshot = Self.participantsSnapshot(for: room, speakingIds: Self.speakingIds(for: room))
            onEvent?(.participantsChanged(snapshot))
        case let .speakersUpdated(speakerIdentities):
            let ids = Set(speakerIdentities.map { Self.participantId(from: $0) })
            onEvent?(.activeSpeakersChanged(ids))
        case let .localMuteUpdated(muted):
            onEvent?(.localMuteChanged(muted))
        case let .localPermissionsUpdated(canPublish):
            isListenOnly = !canPublish
            if !canPublish { desiredMicEnabled = false }
            onEvent?(.publishPermissionChanged(canPublish: canPublish))
        case let .disconnected(errorType):
            onEvent?(.disconnected(Self.mapDisconnectReason(errorType)))
        }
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
        // Voice V1 audio-only: reconcile both audio (subscribe) and non-audio (explicitly unsubscribe).
        emit(.remoteTrackPublished)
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
