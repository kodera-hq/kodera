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

/// Source of a video feed in a voice/video channel.
public enum VoiceVideoSource: String, Equatable, Hashable, Sendable {
    case camera
    case screenShare
}

/// Active video feed (remote screen share, remote camera, or local camera preview).
public struct VoiceVideoFeed: Equatable, Hashable, Identifiable, Sendable {
    public let key: String
    public let userId: String
    public let displayName: String
    public let source: VoiceVideoSource
    public let isLocal: Bool
    public let isMirrored: Bool

    public var id: String { key }

    public init(
        key: String,
        userId: String,
        displayName: String = "",
        source: VoiceVideoSource,
        isLocal: Bool,
        isMirrored: Bool = false
    ) {
        self.key = key
        self.userId = userId
        self.displayName = displayName.isEmpty ? VoiceParticipant.fallbackDisplayName(forUserId: userId) : displayName
        self.source = source
        self.isLocal = isLocal
        self.isMirrored = isMirrored
    }
}

/// Canonical feed ordering matching web contract:
/// shared screens first -> remote cameras -> local camera last.
public func sortVoiceVideoFeeds(_ feeds: [VoiceVideoFeed]) -> [VoiceVideoFeed] {
    feeds.sorted { lhs, rhs in
        let lRank = voiceVideoFeedRank(lhs)
        let rRank = voiceVideoFeedRank(rhs)
        if lRank != rRank { return lRank < rRank }
        let nameCmp = lhs.displayName.localizedCaseInsensitiveCompare(rhs.displayName)
        if nameCmp != .orderedSame { return nameCmp == .orderedAscending }
        return lhs.key < rhs.key
    }
}

private func voiceVideoFeedRank(_ feed: VoiceVideoFeed) -> Int {
    if feed.source == .screenShare {
        return feed.isLocal ? 1 : 0
    }
    return feed.isLocal ? 3 : 2
}

/// Local camera lifecycle state. Always starts `.off` in every call.
public enum VoiceCameraState: Equatable, Sendable {
    case off
    case starting
    case on
}

/// Active camera lens facing direction.
public enum VoiceCameraFacing: Equatable, Sendable {
    case front
    case back

    public var toggled: VoiceCameraFacing {
        self == .front ? .back : .front
    }
}

/// User-facing non-fatal camera problem surfaced as an accessible banner.
public enum VoiceVideoProblem: Error, Equatable, Sendable {
    case cameraDenied
    case cameraUnavailable
    case cameraInUse
}

/// Engine-level camera operation failure thrown by `VoiceMediaEngine`.
public enum VoiceCameraFailure: Error, Equatable, Sendable {
    case cameraDenied
    case cameraUnavailable
    case cameraInUse
    case facingUnavailable
    case shutdownFailed

    public var problem: VoiceVideoProblem {
        switch self {
        case .cameraDenied: .cameraDenied
        case .cameraInUse: .cameraInUse
        case .cameraUnavailable, .facingUnavailable, .shutdownFailed: .cameraUnavailable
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
    case cameraShutdownFailed(handle: UUID?)
    case unexpectedLocalCameraActive(handle: UUID?)
    case roomMovedUnexpectedly
    case publishPermissionChanged(canPublish: Bool)
    case videoFeedsChanged([VoiceVideoFeed])
    case disconnected(VoiceDisconnectReason)
}

/// Media engine abstraction implemented by `KoderaMedia.LiveKitMediaEngine` and test doubles.
@MainActor
public protocol VoiceMediaEngine: AnyObject {
    var onEvent: (@MainActor (VoiceMediaEngineEvent) -> Void)? { get set }

    /// Connects with validated `wss://` URL and short-lived JWT (never persisted). Camera always starts OFF.
    /// Returns an opaque handle bound to this connection; throws `CancellationError` if superseded.
    @discardableResult
    func connect(
        url: URL,
        token: String,
        listenOnly: Bool,
        startMuted: Bool,
        startHeld: Bool
    ) async throws -> UUID

    /// Connects with explicit initial remote video subscription pause policy (e.g. Low Data Mode / background rejoin).
    @discardableResult
    func connect(
        url: URL,
        token: String,
        listenOnly: Bool,
        startMuted: Bool,
        startHeld: Bool,
        startVideoSubscriptionsPaused: Bool
    ) async throws -> UUID

    /// Enables or disables local microphone capture/publishing (also records intent while joining/reconnecting).
    func setMicrophoneEnabled(_ enabled: Bool) async throws

    /// Pauses or resumes audio I/O for GSM interruptions/CallKit hold without disconnecting.
    /// Throws if pausing/muting audio fails so callers can fail closed.
    func setAudioPaused(_ paused: Bool) async throws

    /// Enables or disables local camera capture for the given active connection handle.
    /// Returns `true` when hardware state is verified in the requested state, or `false` if shutdown/start
    /// could not be confirmed (callers MUST fail closed when disabling returns `false` or throws).
    @discardableResult
    func setCameraEnabled(_ handle: UUID, enabled: Bool, facing: VoiceCameraFacing) async throws -> Bool

    /// Flips between front and back camera lenses for the active handle, returning the confirmed lens facing.
    @discardableResult
    func flipCamera(_ handle: UUID) async throws -> VoiceCameraFacing

    /// Pauses or resumes remote video track subscriptions (e.g. background without PiP, Low Data Mode).
    func setVideoSubscriptionsPaused(_ handle: UUID, paused: Bool) async

    /// Cleanly disconnects from the media server and releases local capture.
    /// When `handle` is non-nil, tears down ONLY if that handle is still the active connection.
    func disconnect(handle: UUID?) async

    /// Cleanly disconnects from the media server, stops local audio/mic capture, and returns `true`
    /// only when transport + audio teardown positively verified cleanly.
    func disconnectVerified(handle: UUID?) async -> Bool

    /// Awaits any in-flight engine-owned retiring camera shutdowns (for example, a connection detached
    /// before `connect(...)` returned a handle to the session) and returns `true` ONLY when all pending
    /// engine camera shutdowns positively verified stopped and no unverified hardware tracks remain.
    func awaitPendingCameraShutdowns() async -> Bool
}

public extension VoiceMediaEngine {
    @discardableResult
    func connect(
        url: URL,
        token: String,
        listenOnly: Bool,
        startMuted: Bool,
        startHeld: Bool,
        startVideoSubscriptionsPaused: Bool
    ) async throws -> UUID {
        try await connect(
            url: url,
            token: token,
            listenOnly: listenOnly,
            startMuted: startMuted,
            startHeld: startHeld
        )
    }

    func disconnect() async {
        await disconnect(handle: nil)
    }

    func disconnectVerified(handle: UUID?) async -> Bool {
        await disconnect(handle: handle)
        return true
    }

    @discardableResult
    func setCameraEnabled(_ handle: UUID, enabled: Bool, facing: VoiceCameraFacing) async throws -> Bool {
        true
    }

    @discardableResult
    func flipCamera(_ handle: UUID) async throws -> VoiceCameraFacing {
        .back
    }

    func setVideoSubscriptionsPaused(_ handle: UUID, paused: Bool) async {}

    func awaitPendingCameraShutdowns() async -> Bool {
        true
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
    func reportEndedVerified(callUUID: UUID, reason: VoiceSystemEndReason) async -> Bool
    func applyPreferredRoute(_ route: VoiceAudioRoute)
    func applyDefaultVoiceRoute()
    func setVoiceRoomVideoActive(callId: UUID, active: Bool, cameraActive: Bool)
}

public extension VoiceCallSystemBridge {
    func setVoiceRoomVideoActive(callId: UUID, active: Bool, cameraActive: Bool) {}

    func reportEndedVerified(callUUID: UUID, reason: VoiceSystemEndReason) async -> Bool {
        reportEnded(callUUID: callUUID, reason: reason)
        return true
    }

    func setVoiceRoomVideoActive(callId: UUID, active: Bool) {
        setVoiceRoomVideoActive(callId: callId, active: active, cameraActive: active)
    }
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
    public func setVoiceRoomVideoActive(callId: UUID, active: Bool, cameraActive: Bool) {}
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

    /// Single-use atomic snapshot binding an async camera permission callback to a specific call epoch & op.
    public struct CameraPermissionContext: Equatable, Sendable {
        public let callId: UUID?
        public let generation: UInt64
        public let connectionEpoch: UInt64
        public let cameraOpVersion: UInt64

        public init(callId: UUID?, generation: UInt64, connectionEpoch: UInt64, cameraOpVersion: UInt64) {
            self.callId = callId
            self.generation = generation
            self.connectionEpoch = connectionEpoch
            self.cameraOpVersion = cameraOpVersion
        }
    }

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
    @VoiceCallPublished public private(set) var cameraState: VoiceCameraState = .off
    @VoiceCallPublished public private(set) var cameraFacing: VoiceCameraFacing = .front
    @VoiceCallPublished public private(set) var isFlippingCamera = false
    @VoiceCallPublished public private(set) var videoFeeds: [VoiceVideoFeed] = []
    @VoiceCallPublished public private(set) var pinnedFeedKey: String?
    @VoiceCallPublished public private(set) var videoProblem: VoiceVideoProblem?
    @VoiceCallPublished public private(set) var isVideoSubscriptionsPaused = false

    private let engine: any VoiceMediaEngine
    private let systemBridge: any VoiceCallSystemBridge
    private let grantProvider: GrantProvider
    private let sleepMilliseconds: SleepClosure
    private let randomUnit: @Sendable () -> Double
    private let now: @Sendable () -> Date
    private let cameraPermissionProvider: (@MainActor () async -> Bool)?

    private var generation: UInt64 = 0
    private var connectionEpoch: UInt64 = 0
    private var micOpVersion: UInt64 = 0
    private var holdOpVersion: UInt64 = 0
    private var cameraOpVersion: UInt64 = 0
    private var activeCallUUID: UUID?
    private var activeEngineHandle: UUID?
    private var preferredMuted = false
    private var authoritativeListenOnly = false
    private var desiredCameraOn = false
    private var lastAppliedCameraOn = false
    private var isInBackground = false
    private var isPiPActive = false
    private var isPiPAutoStartReady = false
    private var pipBackgroundGraceTask: Task<Void, Never>?
    private var isLowDataMode = false
    private var isHeld = false
    private var isAudioSessionDeactivated = false
    private var phaseBeforeHold: VoiceCallPhase?
    private var reconnectTask: Task<Void, Never>?
    private var elapsedTask: Task<Void, Never>?
    private var intentionalDisconnect = false
    private var isTearingDown = false
    /// Monotonic sequence incremented on EVERY recorded camera shutdown failure so overlapping
    /// teardowns can never reset/mask an observed failure or mistakenly clear an unverified handle!
    private var cameraShutdownFailureSeq: UInt64 = 0
    /// Retained across overlapping teardown ownership transfers so a superseding call (`A -> B -> C`)
    /// awaits A's real camera stop instead of defaulting to verified `true` when `activeEngineHandle == nil`.
    private var pendingCameraShutdownTask: Task<Bool, Never>?
    private var pendingCameraShutdownId: UInt64 = 0
    /// Handle-scoped set of connections whose camera hardware stop failed or is unverified;
    /// cleared for a specific handle ONLY once its teardown positively verifies hardware stop!
    private var unresolvedCameraShutdownHandles: Set<UUID> = []
    /// Set ONLY if an unverified camera shutdown failure occurred with no identifiable handle.
    private var hasUnscopedUnresolvedCameraShutdown = false
    private var hasUnresolvedCameraShutdown: Bool {
        !unresolvedCameraShutdownHandles.isEmpty || hasUnscopedUnresolvedCameraShutdown
    }
    /// Set when media disconnect, audio/mic stop, or CallKit end-transaction failed verification;
    /// cleared only by a subsequent verified clean teardown.
    private var hasUnresolvedNonCameraTeardownFailure = false
    /// Retained set of CallKit UUIDs whose `reportEndedVerified(callUUID:reason:)` returned `false`
    /// so a failed CallKit end on channel A can never be overwritten by channel B and every unresolved
    /// UUID is retried until the system bridge explicitly confirms it ended.
    private var unresolvedCallKitUUIDs: Set<UUID> = []
    /// True when any prior camera, audio/mic, media disconnect, or CallKit teardown failed verification.
    public var hasUnresolvedTeardownFailure: Bool {
        hasUnresolvedCameraShutdown || hasUnresolvedNonCameraTeardownFailure || !unresolvedCallKitUUIDs.isEmpty
    }
    /// Called synchronously when any call teardown begins (explicit leave, CallKit end, account
    /// boundary, or confidential cut-off), handing the caller a task that resolves to `true` only
    /// once mic+camera+LiveKit+CallKit teardown is positively verified.
    public var onTeardownStarted: (@MainActor (_ verifiedTask: Task<Bool, Never>) -> Void)?
    /// Observable counter incremented whenever a detached-handle `shutdownCameraVerified` call
    /// coalesces onto an in-flight teardown shutdown task (used for deterministic test barriers).
    internal private(set) var coalescedCameraOffCount = 0

    private func recordUnresolvedCameraShutdown(for handle: UUID?) {
        cameraShutdownFailureSeq &+= 1
        if let handle {
            unresolvedCameraShutdownHandles.insert(handle)
        } else {
            hasUnscopedUnresolvedCameraShutdown = true
        }
    }

    public init(
        engine: any VoiceMediaEngine,
        systemBridge: any VoiceCallSystemBridge = NoOpVoiceCallSystemBridge(),
        grantProvider: @escaping GrantProvider,
        cameraPermissionProvider: (@MainActor () async -> Bool)? = nil,
        sleepMilliseconds: @escaping SleepClosure = { ms in
            try await Task.sleep(nanoseconds: ms * 1_000_000)
        },
        randomUnit: @escaping @Sendable () -> Double = { Double.random(in: 0...1) },
        now: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.engine = engine
        self.systemBridge = systemBridge
        self.grantProvider = grantProvider
        self.cameraPermissionProvider = cameraPermissionProvider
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

    public var activeConnectionHandle: UUID? { activeEngineHandle }

    public var activeCallId: UUID? { activeCallUUID }

    public var activeSpeakerNames: [String] {
        participants
            .filter { activeSpeakerIds.contains($0.id) || $0.isSpeaking }
            .map(\.displayName)
    }

    /// Spotlight feed resolution: pinned feed if active, else first shared screen, else grid (`nil`).
    public var spotlightFeed: VoiceVideoFeed? {
        Self.resolveSpotlightFeed(from: videoFeeds, pinnedFeedKey: pinnedFeedKey)
    }

    /// Qualifying remote feed for Picture-in-Picture (NEVER returns local self-preview).
    public var pipQualifyingFeed: VoiceVideoFeed? {
        Self.resolvePiPFeed(from: videoFeeds, pinnedFeedKey: pinnedFeedKey)
    }

    public var hasRemoteVideo: Bool {
        videoFeeds.contains(where: { !$0.isLocal })
    }

    public var hasAnyVideo: Bool {
        !videoFeeds.isEmpty || cameraState != .off
    }

    public nonisolated static func resolveSpotlightFeed(
        from feeds: [VoiceVideoFeed],
        pinnedFeedKey: String?
    ) -> VoiceVideoFeed? {
        let sorted = sortVoiceVideoFeeds(feeds)
        if let pinnedFeedKey, let pinned = sorted.first(where: { $0.key == pinnedFeedKey }) {
            return pinned
        }
        return sorted.first(where: { $0.source == .screenShare })
    }

    public nonisolated static func resolvePiPFeed(
        from feeds: [VoiceVideoFeed],
        pinnedFeedKey: String?
    ) -> VoiceVideoFeed? {
        let remoteFeeds = sortVoiceVideoFeeds(feeds).filter { !$0.isLocal }
        if let pinnedFeedKey, let pinnedRemote = remoteFeeds.first(where: { $0.key == pinnedFeedKey }) {
            return pinnedRemote
        }
        if let screen = remoteFeeds.first(where: { $0.source == .screenShare }) {
            return screen
        }
        return remoteFeeds.first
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
            let outcome = await teardownCall(
                endReason: .localEnded,
                preserveMutedChoice: true,
                finalPhase: .idle,
                error: nil
            )
            // If another teardown (e.g. Leave or account boundary) superseded this room switch,
            // do NOT advance generation or resurrect a connection to the new target!
            guard outcome.owned, !Task.isCancelled else { return }
            // Codex P1-05: Require complete verified teardown (camera + media + CallKit) before
            // allowing a replacement join to a new voice channel!
            guard outcome.allVerified && !hasUnresolvedTeardownFailure else {
                phase = .ended
                if !outcome.cameraStopVerified || hasUnresolvedCameraShutdown {
                    videoProblem = .cameraUnavailable
                } else {
                    errorBanner = .unavailable
                }
                return
            }
        } else {
            // Even when starting from an inactive state, await any in-flight camera shutdown and
            // refuse to connect if ANY prior camera/media/CallKit teardown remains unverified!
            if !(await ensureNoUnresolvedCameraShutdown()) {
                phase = .ended
                videoProblem = .cameraUnavailable
                return
            }
            if hasUnresolvedTeardownFailure {
                phase = .ended
                errorBanner = .unavailable
                return
            }
        }

        generation &+= 1
        connectionEpoch &+= 1
        micOpVersion &+= 1
        holdOpVersion &+= 1
        let owner = generation
        intentionalDisconnect = false
        isTearingDown = false
        cancelReconnect()
        cancelPiPGrace()
        stopElapsedClock()

        target = newTarget
        errorBanner = nil
        reconnectAttempt = 0
        participants = []
        activeSpeakerIds = []
        authoritativeListenOnly = false
        isListenOnly = false
        isHeld = false
        isAudioSessionDeactivated = false
        isPiPActive = false
        isPiPAutoStartReady = false
        phaseBeforeHold = nil
        isMuted = preferredMuted
        connectedAt = nil
        elapsedSeconds = 0
        resetCameraStateForNewConnection(clearFacing: true)
        phase = .joining

        await performConnect(target: newTarget, owner: owner, isReconnect: false)
    }

    /// Explicitly leaves the current voice call and resets to idle/ended.
    public func leave() async {
        _ = await leaveVerified()
    }

    /// Explicitly leaves the current voice call and returns `true` only when mic, camera, LiveKit,
    /// and CallKit teardown all positively verified cleanly.
    public func leaveVerified() async -> Bool {
        preferredMuted = false
        let outcome = await teardownCall(endReason: .localEnded, preserveMutedChoice: false, finalPhase: .ended, error: nil)
        return outcome.allVerified && !hasUnresolvedTeardownFailure
    }

    /// Cleanly disconnects when the member signs out, switches workspace/organisation, or session ends.
    public func disconnectForAccountBoundary() async {
        _ = await disconnectForAccountBoundaryVerified()
    }

    /// Cleanly disconnects for an account/workspace boundary and returns `true` only when mic,
    /// camera, LiveKit, and CallKit teardown all positively verified cleanly.
    public func disconnectForAccountBoundaryVerified() async -> Bool {
        preferredMuted = false
        let outcome = await teardownCall(endReason: .localEnded, preserveMutedChoice: false, finalPhase: .idle, error: nil)
        // Handle-bound: only clear target/error if no newer call superseded this boundary teardown.
        if outcome.owned {
            target = nil
            errorBanner = nil
        }
        return outcome.allVerified && !hasUnresolvedTeardownFailure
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
        // Ignore mute toggle while held or listen-only.
        guard phase != .held, !isHeld, !isListenOnly, !authoritativeListenOnly else { return }
        await setMuted(!isMuted, fromSystem: false)
    }

    public func setMuted(_ muted: Bool) async {
        await setMuted(muted, fromSystem: false)
    }

    private func setMuted(_ muted: Bool, fromSystem: Bool) async {
        if !fromSystem && (isHeld || phase == .held) {
            return
        }
        if (isListenOnly || authoritativeListenOnly) && !muted {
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

    // MARK: - Camera & Video Controls

    /// Captures a single-use `(callId, generation, connectionEpoch, cameraOpVersion)` tuple
    /// to fence async camera permission callbacks.
    public func captureCameraPermissionContext() -> CameraPermissionContext? {
        guard phase == .connected,
              !isHeld,
              !isAudioSessionDeactivated,
              !isListenOnly,
              !authoritativeListenOnly,
              !isInBackground,
              activeEngineHandle != nil else {
            return nil
        }
        cameraOpVersion &+= 1
        return CameraPermissionContext(
            callId: activeCallUUID,
            generation: generation,
            connectionEpoch: connectionEpoch,
            cameraOpVersion: cameraOpVersion
        )
    }

    /// Atomically validates a previously captured single-use permission context and enables camera if still valid.
    public func completeCameraPermissionGrant(_ granted: Bool, context: CameraPermissionContext) async {
        guard context.callId == activeCallUUID,
              context.generation == generation,
              context.connectionEpoch == connectionEpoch,
              context.cameraOpVersion == cameraOpVersion,
              phase == .connected,
              !isHeld,
              !isAudioSessionDeactivated,
              !isListenOnly,
              !authoritativeListenOnly,
              !isInBackground,
              activeEngineHandle != nil else {
            return
        }
        // Single-use consumption: advance cameraOpVersion immediately so replays of `context` are rejected.
        cameraOpVersion &+= 1
        let consumedOpVersion = cameraOpVersion
        if !granted {
            desiredCameraOn = false
            if !lastAppliedCameraOn {
                cameraState = .off
            }
            videoProblem = .cameraDenied
            return
        }
        await startCameraAfterPermissionCheck(
            owner: context.generation,
            epoch: context.connectionEpoch,
            existingOpVersion: consumedOpVersion
        )
    }

    public func toggleCamera() async {
        let shouldEnable = (cameraState == .off && !desiredCameraOn)
        await setCameraEnabled(shouldEnable)
    }

    public func setCameraEnabled(_ enabled: Bool) async {
        if !enabled {
            cameraOpVersion &+= 1
            let opVersion = cameraOpVersion
            desiredCameraOn = false
            isFlippingCamera = false
            if !isTearingDown && !hasUnresolvedCameraShutdown {
                videoProblem = nil
            }
            await shutdownCameraVerified(
                owner: generation,
                epoch: connectionEpoch,
                opVersion: opVersion
            )
            return
        }

        guard let context = captureCameraPermissionContext() else {
            return
        }
        let opVersion = context.cameraOpVersion
        videoProblem = nil

        if let provider = cameraPermissionProvider {
            cameraState = .starting
            let granted = await provider()
            // Atomically validate (callId, generation, connectionEpoch, opVersion, call state)
            // before mutating desiredCameraOn or starting hardware capture. Never clear a newer `.starting` state!
            guard context.callId == activeCallUUID,
                  context.generation == generation,
                  context.connectionEpoch == connectionEpoch,
                  cameraOpVersion == opVersion else {
                return
            }
            guard phase == .connected,
                  !isHeld,
                  !isAudioSessionDeactivated,
                  !isListenOnly,
                  !authoritativeListenOnly,
                  !isInBackground,
                  activeEngineHandle != nil else {
                if cameraState == .starting && !lastAppliedCameraOn {
                    cameraState = .off
                }
                return
            }
            if !granted {
                desiredCameraOn = false
                if !lastAppliedCameraOn {
                    cameraState = .off
                }
                videoProblem = .cameraDenied
                return
            }
        }

        await startCameraAfterPermissionCheck(
            owner: context.generation,
            epoch: context.connectionEpoch,
            existingOpVersion: opVersion
        )
    }

    private func startCameraAfterPermissionCheck(
        owner: UInt64,
        epoch: UInt64,
        existingOpVersion: UInt64? = nil
    ) async {
        let opVersion: UInt64
        if let existingOpVersion {
            opVersion = existingOpVersion
        } else {
            cameraOpVersion &+= 1
            opVersion = cameraOpVersion
        }

        // Revalidate every invariant immediately before starting hardware capture.
        guard generation == owner,
              connectionEpoch == epoch,
              cameraOpVersion == opVersion else {
            return
        }
        guard let handle = activeEngineHandle,
              phase == .connected,
              !isHeld,
              !isAudioSessionDeactivated,
              !isListenOnly,
              !authoritativeListenOnly,
              !isInBackground else {
            if !lastAppliedCameraOn {
                cameraState = .off
            }
            return
        }

        let targetFacing = cameraFacing
        desiredCameraOn = true
        cameraState = .starting
        videoProblem = nil

        do {
            let started = try await engine.setCameraEnabled(handle, enabled: true, facing: targetFacing)
            // Revalidate immediately after async hardware start: if call state changed, room switched,
            // hold/background/listen-only kicked in, or user turned camera off while starting, stop immediately.
            let stillPermitted = generation == owner
                && connectionEpoch == epoch
                && cameraOpVersion == opVersion
                && activeEngineHandle == handle
                && phase == .connected
                && !isHeld
                && !isAudioSessionDeactivated
                && !isListenOnly
                && !authoritativeListenOnly
                && !isInBackground
                && desiredCameraOn

            guard stillPermitted else {
                if started {
                    let stopped = (try? await engine.setCameraEnabled(handle, enabled: false, facing: targetFacing)) ?? false
                    if !stopped {
                        await failClosedCameraShutdown(handle: handle, owner: owner)
                        return
                    }
                }
                if generation == owner, connectionEpoch == epoch, cameraOpVersion == opVersion, !lastAppliedCameraOn {
                    cameraState = .off
                }
                return
            }

            if started {
                lastAppliedCameraOn = true
                cameraState = .on
                syncCallKitVideoState()
            } else {
                desiredCameraOn = false
                if !lastAppliedCameraOn {
                    cameraState = .off
                }
                videoProblem = .cameraUnavailable
                syncCallKitVideoState()
            }
        } catch let failure as VoiceCameraFailure where failure == .shutdownFailed {
            // Hardware cleanup after mismatch/failure could not be verified: fail closed by disconnecting!
            await failClosedCameraShutdown(handle: handle, owner: owner)
        } catch {
            guard generation == owner, connectionEpoch == epoch, cameraOpVersion == opVersion else { return }
            desiredCameraOn = false
            if !lastAppliedCameraOn {
                cameraState = .off
            }
            videoProblem = Self.mapCameraError(error)
            syncCallKitVideoState()
        }
    }

    public func flipCamera() async {
        guard !isFlippingCamera,
              phase == .connected,
              cameraState == .on,
              lastAppliedCameraOn,
              desiredCameraOn,
              !isHeld,
              !isAudioSessionDeactivated,
              !isListenOnly,
              !authoritativeListenOnly,
              !isInBackground,
              let handle = activeEngineHandle else {
            return
        }

        let owner = generation
        let epoch = connectionEpoch
        cameraOpVersion &+= 1
        let opVersion = cameraOpVersion
        isFlippingCamera = true
        videoProblem = nil

        defer {
            if generation == owner && connectionEpoch == epoch && cameraOpVersion == opVersion {
                isFlippingCamera = false
            }
        }

        do {
            let confirmedFacing = try await engine.flipCamera(handle)
            let stillPermitted = generation == owner
                && connectionEpoch == epoch
                && cameraOpVersion == opVersion
                && activeEngineHandle == handle
                && desiredCameraOn
                && lastAppliedCameraOn
                && phase == .connected
                && !isHeld
                && !isAudioSessionDeactivated
                && !isListenOnly
                && !authoritativeListenOnly
                && !isInBackground

            guard stillPermitted else {
                // Superseded by off/hold/background/leave/reconnect during flip: enforce compensating shutdown!
                let stopped = (try? await engine.setCameraEnabled(handle, enabled: false, facing: confirmedFacing)) ?? false
                if !stopped {
                    await failClosedCameraShutdown(handle: handle, owner: owner)
                    return
                }
                if generation == owner, connectionEpoch == epoch, !desiredCameraOn {
                    lastAppliedCameraOn = false
                    cameraState = .off
                    isFlippingCamera = false
                    removeLocalCameraFeed()
                    syncCallKitVideoState()
                }
                return
            }

            cameraFacing = confirmedFacing
            videoFeeds = sortVoiceVideoFeeds(videoFeeds.map { feed in
                guard feed.isLocal && feed.source == .camera else { return feed }
                return VoiceVideoFeed(
                    key: feed.key,
                    userId: feed.userId,
                    displayName: feed.displayName,
                    source: feed.source,
                    isLocal: true,
                    isMirrored: confirmedFacing == .front
                )
            })
        } catch let failure as VoiceCameraFailure where failure == .shutdownFailed {
            // Engine could not verify hardware shutdown after failed/superseded flip: fail closed!
            await failClosedCameraShutdown(handle: handle, owner: owner)
        } catch {
            guard generation == owner, connectionEpoch == epoch else { return }
            // On failed or unconfirmed flip, engine stopped capture cleanly — never claim camera `.on`
            // with mismatched facing/mirroring.
            desiredCameraOn = false
            lastAppliedCameraOn = false
            cameraState = .off
            isFlippingCamera = false
            removeLocalCameraFeed()
            videoProblem = Self.mapCameraError(error)
            syncCallKitVideoState()
        }
    }

    public func pinFeed(_ key: String?) {
        guard let key else {
            pinnedFeedKey = nil
            return
        }
        if videoFeeds.contains(where: { $0.key == key }) {
            pinnedFeedKey = key
        }
    }

    public func togglePin(for key: String) {
        if pinnedFeedKey == key {
            pinnedFeedKey = nil
        } else {
            pinFeed(key)
        }
    }

    public func dismissVideoProblem() {
        videoProblem = nil
    }

    /// Stops local camera cleanly on background (no multitasking camera entitlement) and pauses
    /// remote video subscriptions unless Picture-in-Picture is active or auto-starting.
    public func handleAppDidEnterBackground() async {
        isInBackground = true
        cameraOpVersion &+= 1
        let opVersion = cameraOpVersion
        desiredCameraOn = false
        isFlippingCamera = false
        // If terminal teardown (e.g. room switch or leave) is already shutting down the call,
        // do NOT launch a duplicate shutdownCameraVerified on the detached handle!
        guard !isTearingDown else { return }

        // Prioritize verified camera shutdown BEFORE subscription reconciliation.
        if lastAppliedCameraOn || cameraState != .off {
            let stopped = await shutdownCameraVerified(
                owner: generation,
                epoch: connectionEpoch,
                opVersion: opVersion
            )
            guard stopped else { return }
        }

        // If PiP is already active, keep remote video live. If PiP auto-start is armed and eligible,
        // hold off briefly so `willStartPictureInPicture` can transition seamlessly without flashing a placeholder.
        if !isPiPActive && isPiPAutoStartReady && pipQualifyingFeed != nil && !isLowDataMode {
            schedulePiPBackgroundGraceCheck(owner: generation, epoch: connectionEpoch)
            return
        }
        await reconcileVideoSubscriptions()
    }

    public func handleAppWillEnterForeground() async {
        isInBackground = false
        cancelPiPGrace()
        await reconcileVideoSubscriptions()
    }

    /// Synchronously marks PiP active/inactive (called from `willStart` / `stopIfActive`) fenced by call ID.
    /// Requires a non-nil matching `callId` in BOTH directions so stale or unbound callbacks can never
    /// mutate another call's PiP state; reconciles remote subscriptions when effective policy diverges.
    public func setPiPActiveSync(_ active: Bool, forCallId callId: UUID? = nil) {
        guard let callId, callId == activeCallUUID else { return }
        if active {
            cancelPiPGrace()
        }
        let stateChanged = (isPiPActive != active)
        isPiPActive = active
        if stateChanged || shouldPauseVideoSubscriptions != isVideoSubscriptionsPaused {
            let owner = generation
            Task { @MainActor [weak self] in
                guard let self, self.generation == owner else { return }
                await self.reconcileVideoSubscriptions()
            }
        }
    }

    public func setPiPActive(_ active: Bool, forCallId callId: UUID? = nil) async {
        guard let callId, callId == activeCallUUID else { return }
        if active {
            cancelPiPGrace()
        }
        let stateChanged = (isPiPActive != active)
        isPiPActive = active
        // Always reconcile when effective pause policy differs from applied pause policy
        // (including late PiP activation after the grace window already paused remote video!).
        if stateChanged || shouldPauseVideoSubscriptions != isVideoSubscriptionsPaused {
            await reconcileVideoSubscriptions()
        }
    }

    public func setPiPAutoStartReady(_ ready: Bool, forCallId callId: UUID? = nil) {
        guard let callId, callId == activeCallUUID else { return }
        isPiPAutoStartReady = ready
    }

    public func setLowDataMode(_ constrained: Bool) async {
        guard isLowDataMode != constrained else { return }
        isLowDataMode = constrained
        await reconcileVideoSubscriptions()
    }

    private var shouldPauseVideoSubscriptions: Bool {
        (isInBackground && !isPiPActive) || isLowDataMode
    }

    private func reconcileVideoSubscriptions() async {
        let shouldPause = shouldPauseVideoSubscriptions
        isVideoSubscriptionsPaused = shouldPause
        guard phase.isActive, let handle = activeEngineHandle else { return }
        await engine.setVideoSubscriptionsPaused(handle, paused: shouldPause)
    }

    private func schedulePiPBackgroundGraceCheck(owner: UInt64, epoch: UInt64) {
        cancelPiPGrace()
        pipBackgroundGraceTask = Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                try await self.sleepMilliseconds(400)
            } catch {
                return
            }
            guard !Task.isCancelled,
                  self.generation == owner,
                  self.connectionEpoch == epoch,
                  self.isInBackground,
                  !self.isPiPActive else { return }
            await self.reconcileVideoSubscriptions()
        }
    }

    private func cancelPiPGrace() {
        pipBackgroundGraceTask?.cancel()
        pipBackgroundGraceTask = nil
    }

    @discardableResult
    private func shutdownCameraVerified(
        owner: UInt64,
        epoch: UInt64,
        opVersion: UInt64?
    ) async -> Bool {
        if !lastAppliedCameraOn && cameraState == .off {
            syncCallKitVideoState()
            return true
        }
        guard let handle = activeEngineHandle else {
            // If teardown intentionally detached the handle and already owns a pending camera
            // shutdown task, coalesce onto that task instead of calling failClosedCameraShutdown
            // (which would falsely latch `hasUnresolvedCameraShutdown = true`!).
            if let pendingTask = pendingCameraShutdownTask {
                coalescedCameraOffCount += 1
                return await pendingTask.value
            }
            if isTearingDown {
                coalescedCameraOffCount += 1
                return true
            }
            if lastAppliedCameraOn {
                await failClosedCameraShutdown(handle: nil, owner: owner)
                return false
            }
            if generation == owner, connectionEpoch == epoch {
                cameraState = .off
                isFlippingCamera = false
                syncCallKitVideoState()
            }
            return true
        }

        // Preserve `lastAppliedCameraOn` until hardware shutdown is explicitly verified.
        do {
            let stopped = try await engine.setCameraEnabled(handle, enabled: false, facing: cameraFacing)
            guard stopped else {
                await failClosedCameraShutdown(handle: handle, owner: owner)
                return false
            }
        } catch {
            await failClosedCameraShutdown(handle: handle, owner: owner)
            return false
        }

        guard generation == owner, connectionEpoch == epoch else { return true }
        if let opVersion, cameraOpVersion != opVersion, desiredCameraOn {
            return true
        }
        lastAppliedCameraOn = false
        cameraState = .off
        isFlippingCamera = false
        removeLocalCameraFeed()
        syncCallKitVideoState()
        return true
    }

    private func failClosedCameraShutdown(handle: UUID?, owner: UInt64) async {
        // Never leave camera hardware capturing while UI reports `.off`: record handle-scoped
        // unresolved state (never attributing a nil/retired handle to a replacement handle!),
        // disconnect & release handle. If the subsequent teardown positively verifies hardware
        // stop for this exact handle, recovery clears it; otherwise join/retry fail closed.
        recordUnresolvedCameraShutdown(for: handle)
        if generation == owner {
            let completed = await teardownCall(
                endReason: .failed,
                preserveMutedChoice: true,
                finalPhase: .ended,
                error: .unavailable
            )
            if completed.owned {
                videoProblem = .cameraUnavailable
            }
        } else if let handle {
            await engine.disconnect(handle: handle)
        }
    }

    private func resetCameraStateForNewConnection(clearFacing: Bool) {
        cameraOpVersion &+= 1
        desiredCameraOn = false
        lastAppliedCameraOn = false
        cameraState = .off
        isFlippingCamera = false
        if clearFacing {
            cameraFacing = .front
        }
        videoFeeds = []
        pinnedFeedKey = nil
        videoProblem = nil
        syncCallKitVideoState()
    }

    private func removeLocalCameraFeed() {
        let filtered = videoFeeds.filter { !($0.isLocal && $0.source == .camera) }
        if filtered != videoFeeds {
            videoFeeds = filtered
            if let pinned = pinnedFeedKey, !filtered.contains(where: { $0.key == pinned }) {
                pinnedFeedKey = nil
            }
        }
    }

    private func syncCallKitVideoState() {
        guard let callUUID = activeCallUUID else { return }
        let cameraActive = (cameraState == .on && lastAppliedCameraOn)
        let anyVideo = cameraActive || hasRemoteVideo
        systemBridge.setVoiceRoomVideoActive(callId: callUUID, active: anyVideo, cameraActive: cameraActive)
    }

    private static func mapCameraError(_ error: any Error) -> VoiceVideoProblem {
        if let problem = error as? VoiceVideoProblem {
            return problem
        }
        if let failure = error as? VoiceCameraFailure {
            return failure.problem
        }
        return .cameraUnavailable
    }

    public func retry() async {
        guard let existing = target, !existing.isConfidential else { return }
        if phase.isActive { return }
        // Refuse to retry while any prior camera/media/CallKit teardown is pending/unverified!
        if !(await ensureNoUnresolvedCameraShutdown()) {
            phase = .ended
            videoProblem = .cameraUnavailable
            return
        }
        if hasUnresolvedTeardownFailure {
            phase = .ended
            errorBanner = .unavailable
            return
        }
        guard !phase.isActive else { return }
        generation &+= 1
        connectionEpoch &+= 1
        let owner = generation
        intentionalDisconnect = false
        isTearingDown = false
        cancelReconnect()
        errorBanner = nil
        reconnectAttempt = 0
        authoritativeListenOnly = false
        isListenOnly = false
        resetCameraStateForNewConnection(clearFacing: true)
        phase = .joining
        await performConnect(target: existing, owner: owner, isReconnect: false)
    }

    private func ensureNoUnresolvedCameraShutdown() async -> Bool {
        if let pendingTask = pendingCameraShutdownTask {
            let pendingId = pendingCameraShutdownId
            let verified = await pendingTask.value
            if pendingCameraShutdownId == pendingId {
                pendingCameraShutdownTask = nil
            }
            if !verified {
                hasUnscopedUnresolvedCameraShutdown = true
                lastAppliedCameraOn = true
                return false
            }
        }
        return !hasUnresolvedCameraShutdown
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

        // Initialize authoritativeListenOnly from grant BEFORE connect() so live SDK
        // publishPermissionChanged revocations during connect() supersede the initial grant.
        authoritativeListenOnly = grant.listenOnly
        isListenOnly = authoritativeListenOnly
        let startMuted = authoritativeListenOnly || preferredMuted || isHeld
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
        let startVideoPaused = shouldPauseVideoSubscriptions
        isVideoSubscriptionsPaused = startVideoPaused
        let connectedHandle: UUID
        do {
            connectedHandle = try await engine.connect(
                url: grant.url,
                token: grant.token,
                listenOnly: grant.listenOnly,
                startMuted: grant.listenOnly || preferredMuted || isHeld,
                startHeld: startHeld,
                startVideoSubscriptionsPaused: startVideoPaused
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
        // Preserve authoritative listen-only state if SDK revoked publish permissions during connect().
        isListenOnly = authoritativeListenOnly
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
        await reconcileVideoSubscriptions()
        guard !Task.isCancelled, generation == owner, activeEngineHandle == connectedHandle else {
            return
        }
        syncCallKitVideoState()
        startElapsedClock(owner: owner)
    }

    private func scheduleReconnect(target: VoiceCallTarget, owner: UInt64, lastError: VoiceCallFailure) {
        guard generation == owner, !intentionalDisconnect, !isTearingDown else { return }
        // Camera is never carried across disconnects or automatic CONNECTION_LOST rejoins.
        // Preserve conservative state until any prior connection handle's camera stop is verified.
        connectionEpoch &+= 1
        let reconnectEpoch = connectionEpoch
        cameraOpVersion &+= 1
        desiredCameraOn = false
        isFlippingCamera = false
        let previousHandle = activeEngineHandle
        let hadCamera = lastAppliedCameraOn || cameraState != .off
        let previousFacing = cameraFacing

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
        errorBanner = nil
        let delayMs = Self.reconnectDelayMilliseconds(attempt: attemptIndex, randomUnit: randomUnit())

        cancelReconnect()
        if hadCamera, let previousHandle {
            // Do NOT enter `.reconnecting`, clear conservative camera state, or schedule reconnect sleep
            // until hardware shutdown is positively verified; if stop fails, fail closed immediately!
            reconnectTask = Task { @MainActor [weak self] in
                guard let self else { return }
                let stopped = (try? await self.engine.setCameraEnabled(previousHandle, enabled: false, facing: previousFacing)) ?? false
                guard !Task.isCancelled,
                      self.generation == owner,
                      self.connectionEpoch == reconnectEpoch,
                      !self.intentionalDisconnect,
                      !self.isTearingDown else {
                    if !stopped {
                        await self.engine.disconnect(handle: previousHandle)
                    }
                    return
                }
                guard stopped else {
                    await self.failClosedCameraShutdown(handle: previousHandle, owner: owner)
                    return
                }
                self.lastAppliedCameraOn = false
                self.cameraState = .off
                self.cameraFacing = .front
                self.videoFeeds = []
                self.pinnedFeedKey = nil
                self.syncCallKitVideoState()

                if self.isHeld {
                    self.phaseBeforeHold = .reconnecting
                    self.phase = .held
                } else {
                    self.phase = .reconnecting
                }

                do {
                    try await self.sleepMilliseconds(delayMs)
                } catch {
                    return
                }
                guard !Task.isCancelled,
                      self.generation == owner,
                      self.connectionEpoch == reconnectEpoch,
                      !self.intentionalDisconnect,
                      !self.isTearingDown,
                      self.phase == .reconnecting || (self.phase == .held && self.phaseBeforeHold == .reconnecting) else {
                    return
                }
                await self.performConnect(target: target, owner: owner, isReconnect: true)
            }
        } else {
            if isHeld {
                phaseBeforeHold = .reconnecting
                phase = .held
            } else {
                phase = .reconnecting
            }
            resetCameraStateForNewConnection(clearFacing: true)
            reconnectTask = Task { @MainActor [weak self] in
                guard let self else { return }
                do {
                    try await self.sleepMilliseconds(delayMs)
                } catch {
                    return
                }
                guard !Task.isCancelled,
                      self.generation == owner,
                      self.connectionEpoch == reconnectEpoch,
                      !self.intentionalDisconnect,
                      !self.isTearingDown,
                      self.phase == .reconnecting || (self.phase == .held && self.phaseBeforeHold == .reconnecting) else {
                    return
                }
                await self.performConnect(target: target, owner: owner, isReconnect: true)
            }
        }
    }

    private struct TeardownOutcome {
        let owned: Bool
        let cameraStopVerified: Bool
        let allVerified: Bool
    }

    @discardableResult
    private func teardownCall(
        endReason: VoiceSystemEndReason,
        preserveMutedChoice: Bool,
        finalPhase: VoiceCallPhase,
        error: VoiceCallFailure?
    ) async -> TeardownOutcome {
        // Establish terminal generation-bound teardown state SYNCHRONOUSLY BEFORE the first await
        // so late `.disconnected(.connectionLost)` or engine events during teardown can NEVER schedule a reconnect!
        generation &+= 1
        connectionEpoch &+= 1
        micOpVersion &+= 1
        holdOpVersion &+= 1
        cameraOpVersion &+= 1
        let teardownOwner = generation
        intentionalDisconnect = true
        isTearingDown = true
        // Snapshot the monotonic failure sequence BEFORE awaiting disconnect/stop so overlapping
        // teardowns can never reset or miss a concurrent `.cameraShutdownFailed` event!
        let failureSeqBeforeTeardown = cameraShutdownFailureSeq
        let teardownBarrier = VoiceTeardownBarrier()
        if let onTeardownStarted {
            let barrierTask = Task<Bool, Never> { @MainActor in
                await teardownBarrier.wait()
            }
            onTeardownStarted(barrierTask)
        }
        var verifiedForBarrier = false
        defer { teardownBarrier.resolve(verifiedForBarrier) }
        cancelReconnect()
        cancelPiPGrace()
        stopElapsedClock()
        isHeld = false
        isAudioSessionDeactivated = false
        isPiPActive = false
        isPiPAutoStartReady = false
        phaseBeforeHold = nil
        desiredCameraOn = false
        isFlippingCamera = false
        let previousFacing = cameraFacing

        var callUUIDsToEnd = unresolvedCallKitUUIDs
        if let activeCallUUID {
            callUUIDsToEnd.insert(activeCallUUID)
        }
        activeCallUUID = nil
        let handleToDisconnect = activeEngineHandle
        activeEngineHandle = nil

        // Always include engine-owned camera shutdown verification in `pendingCameraShutdownTask`:
        // - When `handleToDisconnect != nil`, chain `setCameraEnabled(handle, false)` + `awaitPendingCameraShutdowns()`
        //   concurrently so transport disconnect is never blocked behind camera cleanup.
        // - When `handleToDisconnect == nil` (e.g. a `connect(...)` interrupted before returning a handle
        //   to the session), disconnect transport immediately and chain `awaitPendingCameraShutdowns()`
        //   so replacement joins MUST await positive verification of any engine-owned camera cleanup!
        let priorStopTask = pendingCameraShutdownTask
        pendingCameraShutdownId &+= 1
        let awaitedStopId = pendingCameraShutdownId
        let stopTaskForThisTeardown: Task<Bool, Never>
        let mediaDisconnectVerified: Bool
        if let handle = handleToDisconnect {
            let task = Task<Bool, Never> { @MainActor [engine] in
                let priorOk = await priorStopTask?.value ?? true
                let currentOk = (try? await engine.setCameraEnabled(handle, enabled: false, facing: previousFacing)) ?? false
                let pendingOk = await engine.awaitPendingCameraShutdowns()
                return priorOk && currentOk && pendingOk
            }
            pendingCameraShutdownTask = task
            stopTaskForThisTeardown = task
            // Disconnect transport IMMEDIATELY without awaiting `setMicrophone(enabled: false)` (which shares
            // LiveKit's `_publishSerialRunner` with `setCamera` and would block behind a suspended camera op);
            // `engine.disconnectVerified(handle:)` suppresses outgoing audio and verifies transport/audio stop!
            mediaDisconnectVerified = await engine.disconnectVerified(handle: handle)
        } else {
            let disconnectTask = Task<Bool, Never> { @MainActor [engine] in
                await engine.disconnectVerified(handle: nil)
            }
            let task = Task<Bool, Never> { @MainActor [engine] in
                let priorOk = await priorStopTask?.value ?? true
                _ = await disconnectTask.value
                let pendingOk = await engine.awaitPendingCameraShutdowns()
                return priorOk && pendingOk
            }
            pendingCameraShutdownTask = task
            stopTaskForThisTeardown = task
            mediaDisconnectVerified = await disconnectTask.value
        }

        var allCallKitEnded = true
        for callUUID in callUUIDsToEnd.sorted(by: { $0.uuidString < $1.uuidString }) {
            systemBridge.setVoiceRoomVideoActive(callId: callUUID, active: false, cameraActive: false)
            let endedOk = await systemBridge.reportEndedVerified(callUUID: callUUID, reason: endReason)
            if endedOk {
                unresolvedCallKitUUIDs.remove(callUUID)
            } else {
                unresolvedCallKitUUIDs.insert(callUUID)
                allCallKitEnded = false
            }
        }
        let callKitEndVerified = allCallKitEnded && unresolvedCallKitUUIDs.isEmpty

        // Now wait for camera hardware stop verification and preserve any unverified shutdown failure!
        let cameraStoppedVerified = await stopTaskForThisTeardown.value
        if pendingCameraShutdownId == awaitedStopId {
            pendingCameraShutdownTask = nil
        }

        let failureObservedDuringTeardown = (cameraShutdownFailureSeq != failureSeqBeforeTeardown)
        if !cameraStoppedVerified {
            recordUnresolvedCameraShutdown(for: handleToDisconnect)
        } else if !failureObservedDuringTeardown, let verifiedHandle = handleToDisconnect {
            // Positively verified hardware stop for this handle with no concurrent failure event:
            // clear this handle's unresolved flag so subsequent join/retry can recover cleanly!
            unresolvedCameraShutdownHandles.remove(verifiedHandle)
        }
        hasUnresolvedNonCameraTeardownFailure = !(mediaDisconnectVerified && callKitEndVerified)

        if generation == teardownOwner {
            intentionalDisconnect = false
            isTearingDown = false
        }

        // Handle-bound teardown: if a newer call started while disconnecting, never clobber its state.
        let cameraClean = cameraStoppedVerified && !failureObservedDuringTeardown && !hasUnresolvedCameraShutdown
        let allClean = cameraClean && mediaDisconnectVerified && callKitEndVerified
        guard generation == teardownOwner else {
            verifiedForBarrier = allClean
            return TeardownOutcome(
                owned: false,
                cameraStopVerified: cameraClean,
                allVerified: allClean
            )
        }

        let cameraShutdownUnverified = !cameraClean
        verifiedForBarrier = allClean
        if cameraShutdownUnverified {
            // Preserve conservative camera state and surface the failure instead of reporting clean `.off`!
            lastAppliedCameraOn = true
            cameraState = .off
            videoProblem = .cameraUnavailable
        } else {
            lastAppliedCameraOn = false
            cameraState = .off
            videoProblem = nil
        }
        cameraFacing = .front
        videoFeeds = []
        pinnedFeedKey = nil
        participants = []
        activeSpeakerIds = []
        connectedAt = nil
        elapsedSeconds = 0
        reconnectAttempt = 0
        authoritativeListenOnly = false
        isListenOnly = false
        isVideoSubscriptionsPaused = false
        if !preserveMutedChoice {
            isMuted = false
        }
        errorBanner = error
        phase = finalPhase
        return TeardownOutcome(owned: true, cameraStopVerified: !cameraShutdownUnverified, allVerified: allClean)
    }

    private func handleEngineEvent(_ event: VoiceMediaEngineEvent) {
        // While terminal teardown is in flight, reject all engine transitions EXCEPT hardware
        // camera shutdown failures — record them directly into handle-scoped unresolved state
        // (and advance `cameraShutdownFailureSeq`) so overlapping teardowns never mask them!
        if isTearingDown {
            switch event {
            case let .cameraShutdownFailed(eventHandle), let .unexpectedLocalCameraActive(eventHandle):
                recordUnresolvedCameraShutdown(for: eventHandle)
            default:
                break
            }
            return
        }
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
            // Invalidate camera permission epoch and shut down/unpublish local camera immediately at reconnect start
            // (fires for both quick and full reconnects).
            connectionEpoch &+= 1
            let owner = generation
            let epoch = connectionEpoch
            let needsCameraShutdown = lastAppliedCameraOn || cameraState != .off
            desiredCameraOn = false
            isFlippingCamera = false
            cameraOpVersion &+= 1
            let camOpVersion = cameraOpVersion
            if isHeld {
                phaseBeforeHold = .reconnecting
                phase = .held
            } else {
                phase = .reconnecting
            }
            if needsCameraShutdown {
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner else { return }
                    await self.shutdownCameraVerified(
                        owner: owner,
                        epoch: epoch,
                        opVersion: camOpVersion
                    )
                }
            }
        case .reconnected:
            guard phase.isActive else { return }
            reconnectAttempt = 0
            if errorBanner != .microphoneDenied {
                errorBanner = nil
            }
            connectionEpoch &+= 1
            let owner = generation
            let epoch = connectionEpoch
            let opVersion = micOpVersion
            // Camera never resumes automatically after reconnect; prioritize camera shutdown FIRST.
            let needsCameraShutdown = lastAppliedCameraOn || cameraState != .off
            desiredCameraOn = false
            cameraOpVersion &+= 1
            let camOpVersion = cameraOpVersion
            if isHeld || isAudioSessionDeactivated {
                if isHeld {
                    phaseBeforeHold = .connected
                    phase = .held
                } else {
                    phase = .connected
                }
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner else { return }
                    if needsCameraShutdown {
                        let stopped = await self.shutdownCameraVerified(
                            owner: owner,
                            epoch: epoch,
                            opVersion: camOpVersion
                        )
                        guard stopped, self.generation == owner else { return }
                    }
                    await self.reconcileVideoSubscriptions()
                    guard self.generation == owner,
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
                    guard let self, self.generation == owner else { return }
                    if needsCameraShutdown {
                        let stopped = await self.shutdownCameraVerified(
                            owner: owner,
                            epoch: epoch,
                            opVersion: camOpVersion
                        )
                        guard stopped, self.generation == owner else { return }
                    }
                    await self.reconcileVideoSubscriptions()
                    guard self.generation == owner, self.micOpVersion == opVersion,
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
        case let .cameraShutdownFailed(eventHandle), let .unexpectedLocalCameraActive(eventHandle):
            // Strictly attribute the failure to the event's originating handle (or unscoped when nil),
            // NEVER attributing a retired handle A's failure to the currently active handle B!
            recordUnresolvedCameraShutdown(for: eventHandle)
            guard phase.isActive else {
                // Late hardware shutdown failure from a retired room after teardown completed:
                // surface failure cleanly without re-running teardown!
                lastAppliedCameraOn = true
                videoProblem = .cameraUnavailable
                return
            }
            let owner = generation
            Task { @MainActor [weak self] in
                guard let self, self.generation == owner else { return }
                await self.failClosedCameraShutdown(handle: eventHandle, owner: owner)
            }
        case .roomMovedUnexpectedly:
            // Server-directed room move is a hard authorization boundary: fail closed immediately.
            connectionEpoch &+= 1
            cameraOpVersion &+= 1
            desiredCameraOn = false
            isFlippingCamera = false
            let owner = generation
            Task { @MainActor [weak self] in
                guard let self, self.generation == owner else { return }
                _ = await self.teardownCall(
                    endReason: .failed,
                    preserveMutedChoice: false,
                    finalPhase: .ended,
                    error: .forbidden
                )
            }
        case let .publishPermissionChanged(canPublish):
            authoritativeListenOnly = !canPublish
            isListenOnly = authoritativeListenOnly
            if !canPublish {
                isMuted = true
                if let callUUID = activeCallUUID {
                    systemBridge.reportMuted(callUUID: callUUID, muted: true)
                }
                let needsCameraShutdown = lastAppliedCameraOn || cameraState != .off
                desiredCameraOn = false
                cameraOpVersion &+= 1
                let opVersion = cameraOpVersion
                if needsCameraShutdown {
                    let owner = generation
                    let epoch = connectionEpoch
                    Task { @MainActor [weak self] in
                        guard let self, self.generation == owner else { return }
                        await self.shutdownCameraVerified(
                            owner: owner,
                            epoch: epoch,
                            opVersion: opVersion
                        )
                    }
                }
            }
        case let .videoFeedsChanged(feeds):
            guard phase.isActive else { return }
            let allowLocalCamera = desiredCameraOn || lastAppliedCameraOn || cameraState != .off
            let filtered = feeds.filter { feed in
                if feed.isLocal && feed.source == .camera && !allowLocalCamera {
                    return false
                }
                return true
            }
            videoFeeds = sortVoiceVideoFeeds(filtered)
            if let pinned = pinnedFeedKey, !videoFeeds.contains(where: { $0.key == pinned }) {
                pinnedFeedKey = nil
            }
            syncCallKitVideoState()
        case let .disconnected(reason):
            guard !intentionalDisconnect else { return }
            guard phase.isActive else { return }
            connectionEpoch &+= 1
            desiredCameraOn = false
            isFlippingCamera = false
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
        // Fence CallKit audio/hold callbacks while terminal teardown is in flight so a CallKit
        // deactivation during room-switch teardown can never run failClosedCameraShutdown on a
        // detached handle or abort a replacement connection. Still allow `.endCall` (to cancel an
        // in-flight room switch!) and `.setMuted` (recording durable mute preference only).
        if isTearingDown {
            switch action {
            case let .routeChanged(current, available):
                audioRoute = current
                availableRoutes = available
            case .endCall:
                Task { @MainActor [weak self] in
                    await self?.leave()
                }
            case let .setMuted(muted):
                if !(isListenOnly || authoritativeListenOnly) || muted {
                    preferredMuted = muted
                    isMuted = muted
                }
            case .setHeld, .audioSessionActivated, .audioSessionDeactivated,
                 .audioInterruptionBegan, .audioInterruptionEnded:
                break
            }
            return
        }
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
            holdOpVersion &+= 1
            guard phase.isActive else { return }
            if !isHeld {
                // Resume using member's durable preferredMuted (never temporary suspension isMuted).
                isMuted = isListenOnly || preferredMuted
            }
            scheduleAudioHoldPolicyReconciliation(
                owner: generation,
                opVersion: micOpVersion,
                holdVersion: holdOpVersion,
                fromSystem: true
            )
        case .audioSessionDeactivated:
            isAudioSessionDeactivated = true
            holdOpVersion &+= 1
            let currentHoldVersion = holdOpVersion
            if phase.isActive {
                let needsCameraShutdown = lastAppliedCameraOn || cameraState != .off
                desiredCameraOn = false
                isFlippingCamera = false
                cameraOpVersion &+= 1
                let camOpVersion = cameraOpVersion
                let owner = generation
                let epoch = connectionEpoch
                // Initiate camera shutdown AND immediately suppress outgoing audio independently
                // so a slow camera stop/flip/unpublish never delays microphone suppression!
                if needsCameraShutdown {
                    Task { @MainActor [weak self] in
                        guard let self, self.generation == owner else { return }
                        await self.shutdownCameraVerified(
                            owner: owner,
                            epoch: epoch,
                            opVersion: camOpVersion
                        )
                    }
                }
                scheduleAudioHoldPolicyReconciliation(
                    owner: owner,
                    opVersion: micOpVersion,
                    holdVersion: currentHoldVersion,
                    fromSystem: true
                )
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
            holdOpVersion &+= 1
            let currentHoldVersion = holdOpVersion
            let needsCameraShutdown = lastAppliedCameraOn || cameraState != .off
            desiredCameraOn = false
            isFlippingCamera = false
            cameraOpVersion &+= 1
            let camOpVersion = cameraOpVersion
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
            let epoch = connectionEpoch
            // Initiate camera shutdown first AND independently suppress microphone audio immediately
            // so a slow camera stop/flip/unpublish never blocks outgoing mic suppression!
            if needsCameraShutdown {
                Task { @MainActor [weak self] in
                    guard let self, self.generation == owner else { return }
                    await self.shutdownCameraVerified(
                        owner: owner,
                        epoch: epoch,
                        opVersion: camOpVersion
                    )
                }
            }
            scheduleAudioHoldPolicyReconciliation(
                owner: owner,
                opVersion: micOpVersion,
                holdVersion: currentHoldVersion,
                fromSystem: fromSystem
            )
        } else {
            guard isHeld else { return }
            micOpVersion &+= 1
            holdOpVersion &+= 1
            let opVersion = micOpVersion
            let currentHoldVersion = holdOpVersion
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
            scheduleAudioHoldPolicyReconciliation(
                owner: generation,
                opVersion: opVersion,
                holdVersion: currentHoldVersion,
                fromSystem: fromSystem
            )
        }
    }

    /// Reconciles the latest effective audio pause policy (`isHeld || isAudioSessionDeactivated`)
    /// after EVERY hold/unhold/deactivation/activation transition so interleaved sequences such as
    /// `hold -> deactivate -> unhold` ALWAYS enforce required audio suppression.
    private func scheduleAudioHoldPolicyReconciliation(
        owner: UInt64,
        opVersion: UInt64,
        holdVersion: UInt64,
        fromSystem: Bool
    ) {
        Task { @MainActor [weak self] in
            guard let self, self.generation == owner, self.holdOpVersion == holdVersion else { return }
            if self.isHeld || self.isAudioSessionDeactivated {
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
                return
            }

            try? await self.engine.setAudioPaused(false)
            guard self.generation == owner,
                  self.micOpVersion == opVersion,
                  self.holdOpVersion == holdVersion,
                  self.phase == .connected,
                  !self.isHeld,
                  !self.isAudioSessionDeactivated else { return }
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

    private func startElapsedClock(owner: UInt64) {
        // Validate generation/owner BEFORE cancelling any existing elapsed clock task!
        guard generation == owner, phase.isActive else { return }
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

/// MainActor-isolated one-shot barrier resolved when a voice call teardown finishes verifying hardware cleanup.
@MainActor
private final class VoiceTeardownBarrier {
    private var result: Bool?
    private var waiters: [CheckedContinuation<Bool, Never>] = []

    func wait() async -> Bool {
        if let result { return result }
        return await withCheckedContinuation { continuation in
            if let result {
                continuation.resume(returning: result)
            } else {
                waiters.append(continuation)
            }
        }
    }

    func resolve(_ value: Bool) {
        guard result == nil else { return }
        result = value
        let pending = waiters
        waiters.removeAll()
        for waiter in pending {
            waiter.resume(returning: value)
        }
    }
}
