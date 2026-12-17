import Foundation
import KoderaDomain
#if canImport(Combine)
import Combine
public typealias VoiceCallObservable = ObservableObject
public typealias VoiceCallPublished<Value> = Published<Value>
#else
public protocol VoiceCallObservable: AnyObject {}
@propertyWrapper public struct VoiceCallPublished<Value> {
    public var wrappedValue: Value
    public init(wrappedValue: Value) { self.wrappedValue = wrappedValue }
}
#endif

/// Lifecycle state of an app-owned voice call session.
public enum VoiceCallPhase: Equatable, Sendable {
    case idle
    case joining
    case connected
    case reconnecting
    case held
    case ended

    public var isActive: Bool {
        switch self {
        case .joining, .connected, .reconnecting, .held: true
        case .idle, .ended: false
        }
    }
}

/// Active or selectable audio output route for a voice call.
public enum VoiceAudioRoute: Equatable, Hashable, Sendable {
    case speaker
    case earpiece
    case bluetooth(name: String?)
    case wiredHeadset(name: String?)

    public var isExternalDevice: Bool {
        switch self {
        case .bluetooth, .wiredHeadset: true
        case .speaker, .earpiece: false
        }
    }
}

/// Platform-neutral audio port descriptor for deterministic route resolution (testable on Linux and iOS).
public struct VoiceAudioPortDescriptor: Equatable, Sendable {
    public enum Kind: Equatable, Sendable {
        case speaker
        case earpiece
        case bluetoothHFP
        case bluetoothA2DP
        case bluetoothLE
        case headphones
        case headsetMic
        case other
    }

    public let kind: Kind
    public let name: String?

    public init(kind: Kind, name: String? = nil) {
        self.kind = kind
        self.name = name
    }

    public var isBluetooth: Bool {
        switch kind {
        case .bluetoothHFP, .bluetoothA2DP, .bluetoothLE: true
        default: false
        }
    }

    public var isWiredHeadset: Bool {
        switch kind {
        case .headphones, .headsetMic: true
        default: false
        }
    }
}

/// R7 audio routing policy: voice channels default to speakerphone unless a wired headset or
/// Bluetooth audio device is connected.
public enum VoiceAudioRouteResolver {
    public static func defaultRoute(
        outputs: [VoiceAudioPortDescriptor],
        availableInputs: [VoiceAudioPortDescriptor]
    ) -> VoiceAudioRoute {
        if let activeBluetooth = outputs.first(where: \.isBluetooth) {
            return .bluetooth(name: cleanedName(activeBluetooth.name))
        }
        if let activeWired = outputs.first(where: \.isWiredHeadset) {
            return .wiredHeadset(name: cleanedName(activeWired.name))
        }
        if let inputBluetooth = availableInputs.first(where: \.isBluetooth) {
            return .bluetooth(name: cleanedName(inputBluetooth.name))
        }
        if let inputWired = availableInputs.first(where: \.isWiredHeadset) {
            return .wiredHeadset(name: cleanedName(inputWired.name))
        }
        return .speaker
    }

    public static func currentRoute(outputs: [VoiceAudioPortDescriptor]) -> VoiceAudioRoute {
        if let bluetooth = outputs.first(where: \.isBluetooth) {
            return .bluetooth(name: cleanedName(bluetooth.name))
        }
        if let wired = outputs.first(where: \.isWiredHeadset) {
            return .wiredHeadset(name: cleanedName(wired.name))
        }
        if outputs.contains(where: { $0.kind == .speaker }) {
            return .speaker
        }
        return .earpiece
    }

    public static func availableRoutes(
        outputs: [VoiceAudioPortDescriptor],
        availableInputs: [VoiceAudioPortDescriptor]
    ) -> [VoiceAudioRoute] {
        var routes: [VoiceAudioRoute] = [.speaker, .earpiece]
        for port in outputs + availableInputs {
            let route: VoiceAudioRoute?
            if port.isBluetooth {
                route = .bluetooth(name: cleanedName(port.name))
            } else if port.isWiredHeadset {
                route = .wiredHeadset(name: cleanedName(port.name))
            } else {
                route = nil
            }
            if let route, !routes.contains(route) {
                routes.append(route)
            }
        }
        return routes
    }

    private static func cleanedName(_ name: String?) -> String? {
        guard let trimmed = name?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty else {
            return nil
        }
        return trimmed
    }
}

/// A member present in an active voice channel.
public struct VoiceParticipant: Equatable, Identifiable, Sendable {
    public let id: String
    public let displayName: String
    public let isLocal: Bool
    public let isMuted: Bool
    public let isSpeaking: Bool

    public init(
        id: String,
        displayName: String,
        isLocal: Bool,
        isMuted: Bool,
        isSpeaking: Bool = false
    ) {
        self.id = id
        self.displayName = displayName
        self.isLocal = isLocal
        self.isMuted = isMuted
        self.isSpeaking = isSpeaking
    }

    /// Parses `{matrix_user_id}|{device_id}` participant identities emitted by `room_access`.
    public static func matrixUserId(fromIdentity identity: String) -> String? {
        let userId: String
        if let bar = identity.firstIndex(of: "|") {
            userId = String(identity[..<bar])
        } else {
            userId = identity
        }
        guard userId.hasPrefix("@"),
              let colon = userId.firstIndex(of: ":"),
              colon > userId.index(after: userId.startIndex),
              userId.index(after: colon) < userId.endIndex else {
            return nil
        }
        return userId
    }

    /// Human-readable member label without exposing raw Matrix identifiers.
    public static func fallbackDisplayName(forUserId userId: String) -> String {
        let trimmed = userId.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.hasPrefix("@"), let colon = trimmed.firstIndex(of: ":") {
            let localpart = String(trimmed[trimmed.index(after: trimmed.startIndex)..<colon])
            if !localpart.isEmpty { return localpart }
        }
        return trimmed
    }
}

/// Channel descriptor passed when joining a voice channel.
public struct VoiceCallTarget: Equatable, Sendable {
    public let organisationId: String
    public let channelId: String
    public let channelName: String
    public let roomId: String?
    public let isConfidential: Bool

    public init(
        organisationId: String,
        channelId: String,
        channelName: String,
        roomId: String? = nil,
        isConfidential: Bool = false
    ) {
        self.organisationId = organisationId
        self.channelId = channelId
        self.channelName = channelName
        self.roomId = roomId
        self.isConfidential = isConfidential
    }
}

/// Disconnect reason reported by the underlying media engine.
public enum VoiceDisconnectReason: Equatable, Sendable {
    case clientInitiated
    case removed
    case roomClosed
    case elsewhere
    case connectionLost
    case insufficientPermissions
}

/// Typed user-facing voice call failure mapped from room-access or media engine events.
public enum VoiceCallFailure: Error, Equatable, Sendable {
    case confidentialVoiceUnavailable
    case unauthenticated
    case forbidden
    case rateLimited(retryAfterSeconds: Int?)
    case unavailable
    case network
    case malformed
    case removed
    case roomClosed
    case elsewhere
    case connectionLost
    case microphoneDenied

    public init(problem: RoomAccessProblem) {
        switch problem {
        case .confidentialVoiceUnavailable: self = .confidentialVoiceUnavailable
        case .unauthenticated: self = .unauthenticated
        case .forbidden: self = .forbidden
        case let .rateLimited(seconds): self = .rateLimited(retryAfterSeconds: seconds)
        case .unavailable: self = .unavailable
        case .network: self = .network
        case .malformed: self = .malformed
        }
    }

    /// Transient errors eligible for bounded automatic rejoin with a fresh token (`rejoin.ts` parity).
    public var isRetryableByReconnect: Bool {
        switch self {
        case .connectionLost, .network, .unavailable: true
        case .confidentialVoiceUnavailable, .unauthenticated, .forbidden, .rateLimited,
             .malformed, .removed, .roomClosed, .elsewhere, .microphoneDenied:
            false
        }
    }
}

/// Events emitted by a `VoiceMediaEngine` implementation.
public enum VoiceMediaEngineEvent: Equatable, Sendable {
    case connected(participants: [VoiceParticipant], localMuted: Bool)
    case reconnecting
    case reconnected
    case participantsChanged([VoiceParticipant])
    case activeSpeakersChanged(Set<String>)
    case localMuteChanged(Bool)
    case microphoneCaptureFailed
    case audioControlFailed
    case publishPermissionChanged(canPublish: Bool)
    case disconnected(VoiceDisconnectReason)
}

/// Media engine abstraction implemented by `KoderaMedia.LiveKitMediaEngine` and test doubles.
@MainActor
public protocol VoiceMediaEngine: AnyObject {
    var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)? { get set }

    /// Connects audio-only with validated `wss://` URL and short-lived JWT (never persisted).
    /// Returns an opaque handle bound to this connection; throws `CancellationError` if superseded.
    @discardableResult
    func connect(
        url: URL,
        token: String,
        listenOnly: Bool,
        startMuted: Bool,
        startHeld: Bool
    ) async throws -> UUID

    /// Enables or disables local microphone capture/publishing (also records intent while joining/reconnecting).
    func setMicrophoneEnabled(_ enabled: Bool) async throws

    /// Pauses or resumes audio I/O for GSM interruptions/CallKit hold without disconnecting.
    /// Throws if pausing/muting audio fails so callers can fail closed.
    func setAudioPaused(_ paused: Bool) async throws

    /// Cleanly disconnects from the media server and releases local capture.
    /// When `handle` is non-nil, tears down ONLY if that handle is still the active connection.
    func disconnect(handle: UUID?) async
}

public extension VoiceMediaEngine {
    func disconnect() async {
        await disconnect(handle: nil)
    }
}

/// System-level call and audio-session actions forwarded from CallKit / AVAudioSession.
public enum VoiceSystemCallAction: Equatable, Sendable {
    case setMuted(Bool)
    case setHeld(Bool)
    case endCall
    case audioSessionActivated
    case audioSessionDeactivated
    case audioInterruptionBegan
    case audioInterruptionEnded(shouldResume: Bool)
    case routeChanged(current: VoiceAudioRoute, available: [VoiceAudioRoute])
}

/// End reason reported back to CallKit.
public enum VoiceSystemEndReason: Equatable, Sendable {
    case localEnded
    case remoteEnded
    case failed
}

/// System call integration boundary (CallKit F8 outgoing call + GSM hold + AVAudioSession routing).
@MainActor
public protocol VoiceCallSystemBridge: AnyObject {
    var onAction: (@MainActor (VoiceSystemCallAction) -> Void)? { get set }
    var currentRoute: VoiceAudioRoute { get }
    var availableRoutes: [VoiceAudioRoute] { get }

    func startOutgoingCall(callUUID: UUID, channelId: String, channelName: String) async throws
    func reportConnecting(callUUID: UUID)
    func reportConnected(callUUID: UUID)
    func reportMuted(callUUID: UUID, muted: Bool)
    func reportHeld(callUUID: UUID, held: Bool)
    func reportEnded(callUUID: UUID, reason: VoiceSystemEndReason)
    func applyPreferredRoute(_ route: VoiceAudioRoute)
    func applyDefaultVoiceRoute()
}

/// No-op system bridge for non-iOS platforms and unit tests that focus on state transitions.
@MainActor
public final class NoOpVoiceCallSystemBridge: VoiceCallSystemBridge {
    public var onAction: (@MainActor (VoiceSystemCallAction) -> Void)?
    public var currentRoute: VoiceAudioRoute = .speaker
    public var availableRoutes: [VoiceAudioRoute] = [.speaker, .earpiece]

    public init() {}
    public func startOutgoingCall(callUUID: UUID, channelId: String, channelName: String) async throws {}
    public func reportConnecting(callUUID: UUID) {}
    public func reportConnected(callUUID: UUID) {}
    public func reportMuted(callUUID: UUID, muted: Bool) {}
    public func reportHeld(callUUID: UUID, held: Bool) {}
    public func reportEnded(callUUID: UUID, reason: VoiceSystemEndReason) {}
    public func applyPreferredRoute(_ route: VoiceAudioRoute) { currentRoute = route }
    public func applyDefaultVoiceRoute() { currentRoute = .speaker }
}

/// App-owned voice call session coordinator (`AppSessionModel` root level).
///
/// Survives channel switches, tab switches, and app backgrounding. Disconnects cleanly on
/// explicit leave, sign-out, workspace/organisation switch, session end, or channel confidentiality
/// upgrade (`D-G5`/`R2`). Never persists or logs media JWTs.
@MainActor
public final class VoiceCallSession: VoiceCallObservable {
    public typealias GrantProvider = @MainActor (VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant
    public typealias SleepClosure = @Sendable (UInt64) async throws -> Void

    public nonisolated static let maxReconnectAttempts = 5
    public nonisolated static let reconnectBaseMilliseconds: UInt64 = 1_000
    public nonisolated static let reconnectMaxMilliseconds: UInt64 = 30_000

    @VoiceCallPublished public private(set) var phase: VoiceCallPhase = .idle
    @VoiceCallPublished public private(set) var target: VoiceCallTarget?
    @VoiceCallPublished public private(set) var participants: [VoiceParticipant] = []
    @VoiceCallPublished public private(set) var activeSpeakerIds: Set<String> = []
    @VoiceCallPublished public private(set) var isMuted = false
    @VoiceCallPublished public private(set) var isListenOnly = false
    @VoiceCallPublished public private(set) var audioRoute: VoiceAudioRoute = .speaker
    @VoiceCallPublished public private(set) var availableRoutes: [VoiceAudioRoute] = [.speaker, .earpiece]
    @VoiceCallPublished public private(set) var connectedAt: Date?
    @VoiceCallPublished public private(set) var elapsedSeconds: Int = 0
    @VoiceCallPublished public private(set) var errorBanner: VoiceCallFailure?
    @VoiceCallPublished public private(set) var reconnectAttempt: Int = 0

    private let engine: any VoiceMediaEngine
    private let systemBridge: any VoiceCallSystemBridge
    private let grantProvider: GrantProvider
    private let sleepMilliseconds: SleepClosure
    private let randomUnit: @Sendable () -> Double
    private let now: @Sendable () -> Date

    private var generation: UInt64 = 0
    private var micOpVersion: UInt64 = 0
    private var activeCallUUID: UUID?
    private var activeEngineHandle: UUID?
    private var preferredMuted = false
    private var isHeld = false
    private var isAudioSessionDeactivated = false
    private var phaseBeforeHold: VoiceCallPhase?
    private var reconnectTask: Task<Void, Never>?
    private var elapsedTask: Task<Void, Never>?
    private var intentionalDisconnect = false

    public init(
        engine: any VoiceMediaEngine,
        systemBridge: any VoiceCallSystemBridge = NoOpVoiceCallSystemBridge(),
        grantProvider: @escaping GrantProvider,
        sleepMilliseconds: @escaping SleepClosure = { ms in
            try await Task.sleep(nanoseconds: ms * 1_000_000)
        },
        randomUnit: @escaping @Sendable () -> Double = { Double.random(in: 0...1) },
        now: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.engine = engine
        self.systemBridge = systemBridge
        self.grantProvider = grantProvider
        self.sleepMilliseconds = sleepMilliseconds
        self.randomUnit = randomUnit
        self.now = now
        self.audioRoute = systemBridge.currentRoute
        self.availableRoutes = systemBridge.availableRoutes

        self.engine.onEvent = { [weak self] event in
            self?.handleEngineEvent(event)
        }
        self.systemBridge.onAction = { [weak self] action in
            self?.handleSystemAction(action)
        }
    }

    /// Exponential backoff with jitter matching `apps/web/src/features/espace/audio/rejoin.ts`.
    public nonisolated static func reconnectDelayMilliseconds(attempt: Int, randomUnit: Double) -> UInt64 {
        let clampedAttempt = max(0, min(attempt, 10))
        let scaled = reconnectBaseMilliseconds &* (UInt64(1) << UInt64(clampedAttempt))
        let ceiling = min(reconnectMaxMilliseconds, scaled)
        let jitter = min(1.0, max(0.0, randomUnit))
        return UInt64((Double(ceiling) * (0.5 + jitter / 2.0)).rounded())
    }

    public var isActive: Bool { phase.isActive }

    public var activeSpeakerNames: [String] {
        participants
            .filter { activeSpeakerIds.contains($0.id) || $0.isSpeaking }
            .map(\.displayName)
    }

    /// Joins an ordinary voice channel. Refuses confidential channels fail-closed (D-G5 / R2).
    public func join(_ newTarget: VoiceCallTarget) async {
        // Mandatory D-G5 / R2 fail-closed guard before any token request or CallKit action.
        guard !newTarget.isConfidential else {
            errorBanner = .confidentialVoiceUnavailable
            return
        }

        if let current = target,
           current.organisationId == newTarget.organisationId,
           current.channelId == newTarget.channelId,
           phase.isActive {
            return
        }

        if phase.isActive {
            await teardownCall(endReason: .localEnded, preserveMutedChoice: true, finalPhase: .idle, error: nil)
        }

        generation &+= 1
        micOpVersion &+= 1
        let owner = generation
        cancelReconnect()
        stopElapsedClock()

        target = newTarget
        errorBanner = nil
        reconnectAttempt = 0
        participants = []
        activeSpeakerIds = []
        isListenOnly = false
        isHeld = false
        isAudioSessionDeactivated = false
        phaseBeforeHold = nil
        isMuted = preferredMuted
        connectedAt = nil
        elapsedSeconds = 0
        phase = .joining

        await performConnect(target: newTarget, owner: owner, isReconnect: false)
    }

    /// Explicitly leaves the current voice call and resets to idle/ended.
    public func leave() async {
        preferredMuted = false
        _ = await teardownCall(endReason: .localEnded, preserveMutedChoice: false, finalPhase: .ended, error: nil)
    }

    /// Cleanly disconnects when the member signs out, switches workspace/organisation, or session ends.
    public func disconnectForAccountBoundary() async {
        preferredMuted = false
        let completed = await teardownCall(endReason: .localEnded, preserveMutedChoice: false, finalPhase: .idle, error: nil)
        // Handle-bound: only clear target/error if no newer call superseded this boundary teardown.
        guard completed else { return }
        target = nil
        errorBanner = nil
    }

    /// If the active voice channel is observed to be confidential or quarantined, terminate fail-closed.
    public func handleChannelSecurityChanged(
        organisationId: String,
        channelId: String,
        roomId: String? = nil,
        isConfidential: Bool
    ) async {
        guard isConfidential,
              let current = target,
              phase.isActive else { return }
        let matchesChannel = current.organisationId == organisationId && current.channelId == channelId
        let matchesRoom = roomId != nil && current.roomId != nil && current.roomId == roomId
        guard matchesChannel || matchesRoom else { return }
        _ = await teardownCall(
            endReason: .failed,
            preserveMutedChoice: false,
            finalPhase: .ended,
            error: .confidentialVoiceUnavailable
        )
    }

    public func toggleMute() async {
        await setMuted(!isMuted, fromSystem: false)
    }

    public func setMuted(_ muted: Bool) async {
        await setMuted(muted, fromSystem: false)
    }

    private func setMuted(_ muted: Bool, fromSystem: Bool) async {
        if isListenOnly && !muted {
            return
        }
        micOpVersion &+= 1
        let opVersion = micOpVersion
        let previousMuted = isMuted
        preferredMuted = muted
        isMuted = isHeld ? true : muted
        if !fromSystem, !isAudioSessionDeactivated, let callUUID = activeCallUUID, previousMuted != isMuted {
            systemBridge.reportMuted(callUUID: callUUID, muted: isMuted)
        }

        // Always forward mute intent during joining/reconnecting/connected so the engine
        // reconciles desiredMicEnabled and never falsely unmutes after connect/reconnect.
        guard phase.isActive else { return }
        if (isHeld || isAudioSessionDeactivated) && !muted {
            // Preserve preferredMuted = false for unhold/reactivation while keeping hardware mic off.
            return
        }

        let owner = generation
        do {
            try await engine.setMicrophoneEnabled(!muted)
        } catch {
            guard generation == owner, micOpVersion == opVersion else { return }
            if muted {
                // Fail-closed privacy guard: disabling capture failed; retry once, then disconnect
                // rather than falsely displaying "Muted" while hardware capture may still be live.
                do {
                    try await engine.setMicrophoneEnabled(false)
                } catch {
                    guard generation == owner else { return }
                    _ = await teardownCall(
                        endReason: .failed,
                        preserveMutedChoice: true,
                        finalPhase: .ended,
                        error: .microphoneDenied
                    )
                }
            } else {
                preferredMuted = true
                isMuted = true
                if !fromSystem, !isAudioSessionDeactivated, let callUUID = activeCallUUID {
                    systemBridge.reportMuted(callUUID: callUUID, muted: true)
                }
                errorBanner = .microphoneDenied
            }
        }
    }

    public func selectAudioRoute(_ route: VoiceAudioRoute) {
        systemBridge.applyPreferredRoute(route)
        audioRoute = systemBridge.currentRoute
        availableRoutes = systemBridge.availableRoutes
    }

    public func retry() async {
        guard let existing = target, !existing.isConfidential else { return }
        if phase.isActive { return }
        generation &+= 1
        let owner = generation
        cancelReconnect()
        errorBanner = nil
        reconnectAttempt = 0
        phase = .joining
        await performConnect(target: existing, owner: owner, isReconnect: false)
    }

    public func dismissError() {
        errorBanner = nil
    }

    // MARK: - Internal Connection & Reconnect Flow

    private func performConnect(target: VoiceCallTarget, owner: UInt64, isReconnect: Bool) async {
        guard !Task.isCancelled, generation == owner else { return }
        let grant: RoomGrant
        do throws(RoomAccessProblem) {
            grant = try await grantProvider(target)
        } catch {
            guard !Task.isCancelled, generation == owner else { return }
            let mapped = VoiceCallFailure(problem: error)
            if mapped == .confidentialVoiceUnavailable {
                await teardownCall(
                    endReason: .failed,
                    preserveMutedChoice: false,
                    finalPhase: .ended,
                    error: .confidentialVoiceUnavailable
                )
                return
            }
            if isReconnect && mapped.isRetryableByReconnect {
                scheduleReconnect(target: target, owner: owner, lastError: mapped)
                return
            }
            await teardownCall(
                endReason: .failed,
                preserveMutedChoice: true,
                finalPhase: .ended,
                error: mapped
            )
            return
        }

        guard !Task.isCancelled, generation == owner else { return }
        // Defense-in-depth D-G5 / R2 check even if a custom grant provider returned e2eeRequired == true.
        if grant.e2eeRequired {
            await teardownCall(
                endReason: .failed,
                preserveMutedChoice: false,
                finalPhase: .ended,
                error: .confidentialVoiceUnavailable
            )
            return
        }

        // Persist resolved Matrix roomId onto target so live Matrix encryption cutoffs match by roomId too.
        let resolvedTarget: VoiceCallTarget
        if let resolvedRoomId = grant.roomId, target.roomId == nil {
            resolvedTarget = VoiceCallTarget(
                organisationId: target.organisationId,
                channelId: target.channelId,
                channelName: target.channelName,
                roomId: resolvedRoomId,
                isConfidential: target.isConfidential
            )
            self.target = resolvedTarget
        } else {
            resolvedTarget = target
        }

        isListenOnly = grant.listenOnly
        let startMuted = grant.listenOnly || preferredMuted || isHeld
        isMuted = startMuted

        let callUUID: UUID
        if let existingUUID = activeCallUUID {
            callUUID = existingUUID
        } else {
            let freshUUID = UUID()
            activeCallUUID = freshUUID
            do {
                try await systemBridge.startOutgoingCall(
                    callUUID: freshUUID,
                    channelId: resolvedTarget.channelId,
                    channelName: resolvedTarget.channelName
                )
            } catch {
                guard generation == owner else { return }
                activeCallUUID = nil
                await teardownCall(
                    endReason: .failed,
                    preserveMutedChoice: true,
                    finalPhase: .ended,
                    error: .unavailable
                )
                return
            }
            guard !Task.isCancelled, generation == owner else {
                systemBridge.reportEnded(callUUID: freshUUID, reason: .localEnded)
                return
            }
            callUUID = freshUUID
        }

        systemBridge.reportConnecting(callUUID: callUUID)

        // Clear any prior handle before launching connect/reconnect so a concurrent teardownCall
        // during in-flight connect passes handle: nil and immediately disconnects the in-flight room.
        activeEngineHandle = nil

        let startHeld = isHeld || isAudioSessionDeactivated
        let connectedHandle: UUID
        do {
            connectedHandle = try await engine.connect(
                url: grant.url,
                token: grant.token,
                listenOnly: grant.listenOnly,
                startMuted: grant.listenOnly || preferredMuted || isHeld,
                startHeld: startHeld
            )
        } catch is CancellationError {
            return
        } catch {
            guard !Task.isCancelled, generation == owner else {
                return
            }
            let mappedError: VoiceCallFailure = (error as? VoiceCallFailure) ?? .connectionLost
            if isReconnect && mappedError.isRetryableByReconnect {
                scheduleReconnect(target: resolvedTarget, owner: owner, lastError: mappedError)
                return
            }
            _ = await teardownCall(
                endReason: .failed,
                preserveMutedChoice: true,
                finalPhase: .ended,
                error: mappedError
            )
            return
        }

        guard !Task.isCancelled, generation == owner else {
            await engine.disconnect(handle: connectedHandle)
            return
        }
        activeEngineHandle = connectedHandle

        reconnectAttempt = 0
        if errorBanner != .microphoneDenied {
            errorBanner = nil
        }
        if connectedAt == nil {
            connectedAt = now()
        }
        // Reconcile latest mute intent in case the member toggled mute while connect() was in flight.
        if isListenOnly || isHeld || preferredMuted {
            isMuted = true
        }
        if isHeld {
            phaseBeforeHold = .connected
            phase = .held
            do {
                try await engine.setAudioPaused(true)
            } catch {
                guard generation == owner else { return }
                _ = await teardownCall(
                    endReason: .failed,
                    preserveMutedChoice: true,
                    finalPhase: .ended,
                    error: .microphoneDenied
                )
                return
            }
            systemBridge.reportConnected(callUUID: callUUID)
            systemBridge.reportMuted(callUUID: callUUID, muted: true)
        } else {
            phase = .connected
            if isAudioSessionDeactivated {
                do {
                    try await engine.setAudioPaused(true)
                } catch {
                    guard generation == owner else { return }
                    _ = await teardownCall(
                        endReason: .failed,
                        preserveMutedChoice: true,
                        finalPhase: .ended,
                        error: .microphoneDenied
                    )
                    return
                }
            } else {
                systemBridge.applyDefaultVoiceRoute()
                audioRoute = systemBridge.currentRoute
                availableRoutes = systemBridge.availableRoutes
            }
            systemBridge.reportConnected(callUUID: callUUID)
            if !isAudioSessionDeactivated {
                systemBridge.reportMuted(callUUID: callUUID, muted: isMuted)
            }
        }
        startElapsedClock(owner: owner)
    }

    private func scheduleReconnect(target: VoiceCallTarget, owner: UInt64, lastError: VoiceCallFailure) {
        guard generation == owner else { return }
        guard reconnectAttempt < Self.maxReconnectAttempts else {
            Task { @MainActor [weak self] in
                guard let self, self.generation == owner else { return }
                await self.teardownCall(
                    endReason: .failed,
                    preserveMutedChoice: true,
                    finalPhase: .ended,
                    error: lastError
                )
            }
            return
        }

        let attemptIndex = reconnectAttempt
        reconnectAttempt += 1
        if isHeld {
            phaseBeforeHold = .reconnecting
            phase = .held
        } else {
            phase = .reconnecting
        }
        errorBanner = nil
        let delayMs = Self.reconnectDelayMilliseconds(attempt: attemptIndex, randomUnit: randomUnit())

        cancelReconnect()
        reconnectTask = Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                try await self.sleepMilliseconds(delayMs)
            } catch {
                return
            }
            guard !Task.isCancelled, self.generation == owner else { return }
            await self.performConnect(target: target, owner: owner, isReconnect: true)
        }
    }

    @discardableResult
    private func teardownCall(
        endReason: VoiceSystemEndReason,
        preserveMutedChoice: Bool,
        finalPhase: VoiceCallPhase,
        error: VoiceCallFailure?
    ) async -> Bool {
        generation &+= 1
        micOpVersion &+= 1
        let teardownOwner = generation
        cancelReconnect()
        stopElapsedClock()
        isHeld = false
        isAudioSessionDeactivated = false
        phaseBeforeHold = nil

        let callUUID = activeCallUUID
        activeCallUUID = nil
        let handleToDisconnect = activeEngineHandle
        activeEngineHandle = nil

        intentionalDisconnect = true
        await engine.disconnect(handle: handleToDisconnect)
        if generation == teardownOwner {
            intentionalDisconnect = false
        }

        if let callUUID {
            systemBridge.reportEnded(callUUID: callUUID, reason: endReason)
        }

        // Handle-bound teardown: if a newer call started while disconnecting, never clobber its state.
        guard generation == teardownOwner else { return false }

        participants = []
        activeSpeakerIds = []
        connectedAt = nil
        elapsedSeconds = 0
        reconnectAttempt = 0
        isListenOnly = false
        if !preserveMutedChoice {
            isMuted = false
        }
        errorBanner = error
        phase = finalPhase
        return true
    }

    private func handleEngineEvent(_ event: VoiceMediaEngineEvent) {
        switch event {
        case let .connected(list, localMuted):
            guard phase.isActive else { return }
            participants = list
            // Never let an unmuted initial snapshot overwrite an explicit mute/hold/listen-only choice.
            let effectiveMuted = isListenOnly || isHeld || preferredMuted || localMuted
            isMuted = effectiveMuted
            if effectiveMuted && !localMuted {
                let owner = generation
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner else { return }
                    do {
                        try await self.engine.setMicrophoneEnabled(false)
                    } catch {
                        guard self.generation == owner else { return }
                        _ = await self.teardownCall(
                            endReason: .failed,
                            preserveMutedChoice: true,
                            finalPhase: .ended,
                            error: .microphoneDenied
                        )
                    }
                }
            }
            if isHeld {
                phaseBeforeHold = .connected
                phase = .held
            } else {
                phase = .connected
            }
        case .reconnecting:
            guard phase.isActive else { return }
            if isHeld {
                phaseBeforeHold = .reconnecting
                phase = .held
            } else {
                phase = .reconnecting
            }
        case .reconnected:
            guard phase.isActive else { return }
            reconnectAttempt = 0
            if errorBanner != .microphoneDenied {
                errorBanner = nil
            }
            let owner = generation
            let opVersion = micOpVersion
            if isHeld || isAudioSessionDeactivated {
                if isHeld {
                    phaseBeforeHold = .connected
                    phase = .held
                } else {
                    phase = .connected
                }
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner,
                          self.isHeld || self.isAudioSessionDeactivated else { return }
                    do {
                        try await self.engine.setAudioPaused(true)
                    } catch {
                        guard self.generation == owner else { return }
                        _ = await self.teardownCall(
                            endReason: .failed,
                            preserveMutedChoice: true,
                            finalPhase: .ended,
                            error: .microphoneDenied
                        )
                    }
                }
            } else {
                phase = .connected
                let desiredMic = !isListenOnly && !preferredMuted
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner, self.micOpVersion == opVersion,
                          self.phase == .connected, !self.isHeld, !self.isAudioSessionDeactivated else { return }
                    do {
                        try await self.engine.setMicrophoneEnabled(desiredMic)
                    } catch {
                        guard self.generation == owner, self.micOpVersion == opVersion else { return }
                        if !desiredMic {
                            _ = await self.teardownCall(
                                endReason: .failed,
                                preserveMutedChoice: true,
                                finalPhase: .ended,
                                error: .microphoneDenied
                            )
                        } else {
                            self.preferredMuted = true
                            self.isMuted = true
                            if let callUUID = self.activeCallUUID {
                                self.systemBridge.reportMuted(callUUID: callUUID, muted: true)
                            }
                            self.errorBanner = .microphoneDenied
                        }
                    }
                }
            }
        case let .participantsChanged(list):
            participants = list
        case let .activeSpeakersChanged(ids):
            activeSpeakerIds = ids
            participants = participants.map { p in
                VoiceParticipant(
                    id: p.id,
                    displayName: p.displayName,
                    isLocal: p.isLocal,
                    isMuted: p.isMuted,
                    isSpeaking: ids.contains(p.id)
                )
            }
        case let .localMuteChanged(muted):
            isMuted = isListenOnly || isHeld || preferredMuted || muted
            // Never push temporary audio-session-suspension mute changes to CallKit.
            if !isAudioSessionDeactivated, let callUUID = activeCallUUID {
                systemBridge.reportMuted(callUUID: callUUID, muted: isMuted)
            }
        case .microphoneCaptureFailed:
            preferredMuted = true
            isMuted = true
            errorBanner = .microphoneDenied
            if !isAudioSessionDeactivated, let callUUID = activeCallUUID {
                systemBridge.reportMuted(callUUID: callUUID, muted: true)
            }
        case .audioControlFailed:
            let owner = generation
            Task { @MainActor [weak self] in
                guard let self, self.generation == owner else { return }
                _ = await self.teardownCall(
                    endReason: .failed,
                    preserveMutedChoice: true,
                    finalPhase: .ended,
                    error: .microphoneDenied
                )
            }
        case let .publishPermissionChanged(canPublish):
            isListenOnly = !canPublish
            if !canPublish {
                isMuted = true
                if let callUUID = activeCallUUID {
                    systemBridge.reportMuted(callUUID: callUUID, muted: true)
                }
            }
        case let .disconnected(reason):
            guard !intentionalDisconnect else { return }
            guard phase.isActive else { return }
            let owner = generation
            switch reason {
            case .clientInitiated:
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner else { return }
                    await self.teardownCall(endReason: .localEnded, preserveMutedChoice: false, finalPhase: .ended, error: nil)
                }
            case .removed:
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner else { return }
                    await self.teardownCall(endReason: .remoteEnded, preserveMutedChoice: false, finalPhase: .ended, error: .removed)
                }
            case .roomClosed:
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner else { return }
                    await self.teardownCall(endReason: .remoteEnded, preserveMutedChoice: false, finalPhase: .ended, error: .roomClosed)
                }
            case .elsewhere:
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner else { return }
                    await self.teardownCall(endReason: .remoteEnded, preserveMutedChoice: false, finalPhase: .ended, error: .elsewhere)
                }
            case .insufficientPermissions:
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner else { return }
                    await self.teardownCall(endReason: .failed, preserveMutedChoice: false, finalPhase: .ended, error: .forbidden)
                }
            case .connectionLost:
                if let current = target {
                    scheduleReconnect(target: current, owner: owner, lastError: .connectionLost)
                } else {
                    Task { @MainActor [weak self] in
                        guard let self, self.generation == owner else { return }
                        await self.teardownCall(endReason: .failed, preserveMutedChoice: true, finalPhase: .ended, error: .connectionLost)
                    }
                }
            }
        }
    }

    private func handleSystemAction(_ action: VoiceSystemCallAction) {
        switch action {
        case let .setMuted(muted):
            Task { @MainActor [weak self] in
                await self?.setMuted(muted, fromSystem: true)
            }
        case let .setHeld(held):
            applyHoldState(held, fromSystem: true)
        case .endCall:
            Task { @MainActor [weak self] in
                await self?.leave()
            }
        case .audioSessionActivated:
            isAudioSessionDeactivated = false
            guard phase.isActive else { return }
            let owner = generation
            let opVersion = micOpVersion
            if isHeld {
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner, self.isHeld else { return }
                    do {
                        try await self.engine.setAudioPaused(true)
                    } catch {
                        guard self.generation == owner else { return }
                        _ = await self.teardownCall(
                            endReason: .failed,
                            preserveMutedChoice: true,
                            finalPhase: .ended,
                            error: .microphoneDenied
                        )
                    }
                }
            } else {
                // Resume using member's durable preferredMuted (never temporary suspension isMuted).
                isMuted = isListenOnly || preferredMuted
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner,
                          !self.isHeld, !self.isAudioSessionDeactivated else { return }
                    try? await self.engine.setAudioPaused(false)
                    guard self.generation == owner, self.micOpVersion == opVersion,
                          self.phase == .connected, !self.isHeld, !self.isAudioSessionDeactivated else { return }
                    if !self.preferredMuted && !self.isListenOnly {
                        do {
                            try await self.engine.setMicrophoneEnabled(true)
                        } catch {
                            guard self.generation == owner, self.micOpVersion == opVersion else { return }
                            self.preferredMuted = true
                            self.isMuted = true
                            self.errorBanner = .microphoneDenied
                        }
                    }
                }
            }
        case .audioSessionDeactivated:
            isAudioSessionDeactivated = true
            if phase.isActive {
                let owner = generation
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner else { return }
                    do {
                        try await self.engine.setAudioPaused(true)
                    } catch {
                        guard self.generation == owner else { return }
                        _ = await self.teardownCall(
                            endReason: .failed,
                            preserveMutedChoice: true,
                            finalPhase: .ended,
                            error: .microphoneDenied
                        )
                    }
                }
            }
        case .audioInterruptionBegan:
            applyHoldState(true, fromSystem: false)
        case let .audioInterruptionEnded(shouldResume):
            if shouldResume {
                applyHoldState(false, fromSystem: false)
            }
        case let .routeChanged(current, available):
            audioRoute = current
            availableRoutes = available
        }
    }

    private func applyHoldState(_ held: Bool, fromSystem: Bool) {
        if held {
            guard phase.isActive else { return }
            micOpVersion &+= 1
            let wasHeld = isHeld
            if !isHeld {
                isHeld = true
                phaseBeforeHold = (phase == .held) ? (phaseBeforeHold ?? .connected) : phase
            }
            phase = .held
            isMuted = true
            if !fromSystem, !wasHeld, let callUUID = activeCallUUID {
                systemBridge.reportHeld(callUUID: callUUID, held: true)
            }
            let owner = generation
            Task { @MainActor [weak self] in
                guard let self, self.generation == owner else { return }
                do {
                    try await self.engine.setAudioPaused(true)
                } catch {
                    guard self.generation == owner else { return }
                    _ = await self.teardownCall(
                        endReason: .failed,
                        preserveMutedChoice: true,
                        finalPhase: .ended,
                        error: .microphoneDenied
                    )
                }
            }
        } else {
            guard isHeld else { return }
            micOpVersion &+= 1
            let opVersion = micOpVersion
            isHeld = false
            let restored = phaseBeforeHold ?? .connected
            phaseBeforeHold = nil
            if phase == .held {
                phase = restored
            }
            isMuted = isListenOnly || preferredMuted
            if !fromSystem, let callUUID = activeCallUUID {
                systemBridge.reportHeld(callUUID: callUUID, held: false)
            }
            let owner = generation
            Task { @MainActor [weak self] in
                guard let self, self.generation == owner,
                      !self.isHeld, !self.isAudioSessionDeactivated else { return }
                try? await self.engine.setAudioPaused(false)
                guard self.generation == owner, self.micOpVersion == opVersion,
                      self.phase == .connected, !self.isHeld, !self.isAudioSessionDeactivated else { return }
                if !self.preferredMuted && !self.isListenOnly {
                    do {
                        try await self.engine.setMicrophoneEnabled(true)
                    } catch {
                        guard self.generation == owner, self.micOpVersion == opVersion else { return }
                        self.preferredMuted = true
                        self.isMuted = true
                        if !fromSystem, let callUUID = self.activeCallUUID {
                            self.systemBridge.reportMuted(callUUID: callUUID, muted: true)
                        }
                        self.errorBanner = .microphoneDenied
                    }
                }
            }
        }
    }

    private func startElapsedClock(owner: UInt64) {
        stopElapsedClock()
        elapsedTask = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                guard let self, self.generation == owner, self.phase.isActive else { return }
                if let started = self.connectedAt {
                    self.elapsedSeconds = max(0, Int(self.now().timeIntervalSince(started)))
                }
                do {
                    try await self.sleepMilliseconds(1_000)
                } catch {
                    return
                }
            }
        }
    }

    private func stopElapsedClock() {
        elapsedTask?.cancel()
        elapsedTask = nil
    }

    private func cancelReconnect() {
        reconnectTask?.cancel()
        reconnectTask = nil
    }
}
