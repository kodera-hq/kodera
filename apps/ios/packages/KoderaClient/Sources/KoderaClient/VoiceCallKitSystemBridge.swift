#if os(iOS)
import Foundation
@preconcurrency import CallKit
import AVFAudio

/// iOS CallKit + AVAudioSession system bridge for Voice V1 rooms.
///
/// Enforces:
/// - **F8 Zero Ringing**: reports every voice channel join as an outgoing call (`CXStartCallAction` +
///   `reportOutgoingCall(with:startedConnectingAt:)` -> `connectedAt:`), never `reportNewIncomingCall`.
/// - **GSM Interruption Hold**: enables `supportsHolding = true`, handles `CXSetHeldCallAction` and
///   `AVAudioSession.interruptionNotification` so incoming cellular calls hold instead of dropping.
/// - **R7 Audio Routing**: defaults voice channels to speakerphone unless wired headphones or Bluetooth
///   audio are connected, tracks live route changes, and supports explicit route selection.
/// - **Battery**: installs no 1-second companion polling timer.
@MainActor
public final class VoiceCallKitSystemBridge: NSObject, @preconcurrency CXProviderDelegate, VoiceCallSystemBridge {
    public var onAction: (@MainActor (VoiceSystemCallAction) -> Void)?
    public private(set) var currentRoute: VoiceAudioRoute = .speaker
    public private(set) var availableRoutes: [VoiceAudioRoute] = [.speaker, .earpiece]

    private let provider: CXProvider
    private let callController = CXCallController()
    private let audioSession: AVAudioSession
    private let observerBag: AudioNotificationObserverBag
    private var activeCallUUID: UUID?
    private var endingCallUUIDs: Set<UUID> = []
    private var lastReportedMuted: Bool?
    private var lastReportedHeld: Bool?
    private var lastReportedHasVideo: Bool?
    private var isCameraAudioModeActive = false
    internal private(set) var appliedAudioSessionMode: AVAudioSession.Mode = .voiceChat
    private var pendingSelfActionUUIDs: Set<UUID> = []
    private var userSelectedRoute: VoiceAudioRoute?
    private let requestTransaction: @MainActor (CXTransaction, @escaping @Sendable ((any Error)?) -> Void) -> Void
    private let configureAudioSession: @MainActor (AVAudioSession.Mode) throws -> Void
    private let overrideOutputPort: @MainActor (AVAudioSession.PortOverride) throws -> Void

    public convenience init(
        audioSession: AVAudioSession = .sharedInstance(),
        notificationCenter: NotificationCenter = .default
    ) {
        self.init(
            audioSession: audioSession,
            notificationCenter: notificationCenter,
            requestTransaction: nil
        )
    }

    internal init(
        audioSession: AVAudioSession = .sharedInstance(),
        notificationCenter: NotificationCenter = .default,
        requestTransaction: (@MainActor (CXTransaction, @escaping @Sendable ((any Error)?) -> Void) -> Void)?,
        registerProviderDelegate: Bool = true,
        configureAudioSession: (@MainActor (AVAudioSession.Mode) throws -> Void)? = nil,
        overrideOutputPort: (@MainActor (AVAudioSession.PortOverride) throws -> Void)? = nil
    ) {
        let configuration = CXProviderConfiguration()
        configuration.includesCallsInRecents = false
        configuration.maximumCallsPerCallGroup = 1
        configuration.maximumCallGroups = 1
        configuration.supportedHandleTypes = [.generic]
        configuration.supportsVideo = true
        self.provider = CXProvider(configuration: configuration)
        self.audioSession = audioSession
        self.observerBag = AudioNotificationObserverBag(center: notificationCenter)
        let controller = self.callController
        self.requestTransaction = requestTransaction ?? { transaction, completion in
            controller.request(transaction, completion: completion)
        }
        self.configureAudioSession = configureAudioSession ?? { mode in
            try audioSession.setCategory(
                .playAndRecord,
                mode: mode,
                options: [.allowBluetoothHFP, .allowBluetoothA2DP]
            )
        }
        self.overrideOutputPort = overrideOutputPort ?? { port in
            try audioSession.overrideOutputAudioPort(port)
        }
        super.init()
        if registerProviderDelegate {
            self.provider.setDelegate(self, queue: .main)
        }
        refreshRouteState()
        installAudioSessionObservers(on: notificationCenter)
    }

    /// Route-aware AVAudioSession mode selection: `.videoChat` implicitly forces speaker output on
    /// Apple platforms, so whenever the member explicitly chose earpiece/receiver we stay in `.voiceChat`
    /// so enabling camera never blasts private call audio onto the loudspeaker.
    public static func preferredAudioSessionMode(
        isCameraActive: Bool,
        effectiveRoute: VoiceAudioRoute
    ) -> AVAudioSession.Mode {
        if effectiveRoute == .earpiece {
            return .voiceChat
        }
        return isCameraActive ? .videoChat : .voiceChat
    }

    deinit {
        provider.invalidate()
    }

    // MARK: - VoiceCallSystemBridge (F8 Outgoing Call — Zero Ringing)

    public func startOutgoingCall(callUUID: UUID, channelId: String, channelName: String) async throws {
        activeCallUUID = callUUID
        endingCallUUIDs.remove(callUUID)
        lastReportedMuted = nil
        lastReportedHeld = nil
        lastReportedHasVideo = false
        isCameraAudioModeActive = false
        appliedAudioSessionMode = .voiceChat
        pendingSelfActionUUIDs.removeAll()
        userSelectedRoute = nil
        let handle = CXHandle(type: .generic, value: channelId)
        let startAction = CXStartCallAction(call: callUUID, handle: handle)
        startAction.isVideo = false
        startAction.contactIdentifier = channelName

        let transaction = CXTransaction(action: startAction)
        do {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
                requestTransaction(transaction) { error in
                    if let error {
                        continuation.resume(throwing: error)
                    } else {
                        continuation.resume()
                    }
                }
            }
        } catch {
            #if targetEnvironment(simulator)
            // In iOS Simulator environments where CallKit transactions may be restricted,
            // keep audio session configured so voice playback/capture still operates cleanly.
            configureAudioSessionForVoice()
            #else
            activeCallUUID = nil
            throw error
            #endif
        }

        let update = CXCallUpdate()
        update.remoteHandle = handle
        update.localizedCallerName = channelName
        update.hasVideo = false
        update.supportsHolding = true
        update.supportsGrouping = false
        update.supportsUngrouping = false
        update.supportsDTMF = false
        provider.reportCall(with: callUUID, updated: update)
    }

    public func reportConnecting(callUUID: UUID) {
        provider.reportOutgoingCall(with: callUUID, startedConnectingAt: Date())
    }

    public func reportConnected(callUUID: UUID) {
        provider.reportOutgoingCall(with: callUUID, connectedAt: Date())
    }

    public func reportMuted(callUUID: UUID, muted: Bool) {
        guard activeCallUUID == callUUID else { return }
        guard lastReportedMuted != muted else { return }
        lastReportedMuted = muted
        let action = CXSetMutedCallAction(call: callUUID, muted: muted)
        let actionUUID = action.uuid
        pendingSelfActionUUIDs.insert(actionUUID)
        requestTransaction(CXTransaction(action: action)) { [weak self] error in
            if error != nil {
                Task { @MainActor [weak self] in
                    self?.pendingSelfActionUUIDs.remove(actionUUID)
                }
            }
        }
    }

    public func reportHeld(callUUID: UUID, held: Bool) {
        guard activeCallUUID == callUUID else { return }
        guard lastReportedHeld != held else { return }
        lastReportedHeld = held
        let action = CXSetHeldCallAction(call: callUUID, onHold: held)
        let actionUUID = action.uuid
        pendingSelfActionUUIDs.insert(actionUUID)
        requestTransaction(CXTransaction(action: action)) { [weak self] error in
            if error != nil {
                Task { @MainActor [weak self] in
                    self?.pendingSelfActionUUIDs.remove(actionUUID)
                }
            }
        }
    }

    public func reportEnded(callUUID: UUID, reason: VoiceSystemEndReason) {
        if activeCallUUID == callUUID {
            lastReportedMuted = nil
            lastReportedHeld = nil
            lastReportedHasVideo = nil
            isCameraAudioModeActive = false
            appliedAudioSessionMode = .voiceChat
            userSelectedRoute = nil
            if reason != .localEnded {
                activeCallUUID = nil
                pendingSelfActionUUIDs.removeAll()
            }
        }
        switch reason {
        case .localEnded:
            // Keep UUID recognized until CXEndCallAction delegate callback runs so we fulfill it
            // cleanly instead of failing the action.
            endingCallUUIDs.insert(callUUID)
            let endAction = CXEndCallAction(call: callUUID)
            requestTransaction(CXTransaction(action: endAction)) { [weak self] error in
                if error != nil {
                    Task { @MainActor [weak self] in
                        self?.endingCallUUIDs.remove(callUUID)
                        if self?.activeCallUUID == callUUID {
                            self?.activeCallUUID = nil
                            self?.pendingSelfActionUUIDs.removeAll()
                        }
                    }
                }
            }
            provider.reportCall(with: callUUID, endedAt: Date(), reason: .remoteEnded)
        case .remoteEnded:
            endingCallUUIDs.remove(callUUID)
            provider.reportCall(with: callUUID, endedAt: Date(), reason: .remoteEnded)
        case .failed:
            endingCallUUIDs.remove(callUUID)
            provider.reportCall(with: callUUID, endedAt: Date(), reason: .failed)
        }
    }

    public func reportEndedVerified(callUUID: UUID, reason: VoiceSystemEndReason) async -> Bool {
        if activeCallUUID == callUUID {
            lastReportedMuted = nil
            lastReportedHeld = nil
            lastReportedHasVideo = nil
            isCameraAudioModeActive = false
            appliedAudioSessionMode = .voiceChat
            userSelectedRoute = nil
            if reason != .localEnded {
                activeCallUUID = nil
                pendingSelfActionUUIDs.removeAll()
            }
        }
        switch reason {
        case .localEnded:
            endingCallUUIDs.insert(callUUID)
            let endAction = CXEndCallAction(call: callUUID)
            let transactionError: (any Error)? = await withCheckedContinuation { continuation in
                requestTransaction(CXTransaction(action: endAction)) { error in
                    continuation.resume(returning: error)
                }
            }
            if transactionError != nil {
                endingCallUUIDs.remove(callUUID)
                if activeCallUUID == callUUID {
                    activeCallUUID = nil
                    pendingSelfActionUUIDs.removeAll()
                }
                provider.reportCall(with: callUUID, endedAt: Date(), reason: .remoteEnded)
                return false
            }
            provider.reportCall(with: callUUID, endedAt: Date(), reason: .remoteEnded)
            return true
        case .remoteEnded:
            endingCallUUIDs.remove(callUUID)
            provider.reportCall(with: callUUID, endedAt: Date(), reason: .remoteEnded)
            return true
        case .failed:
            endingCallUUIDs.remove(callUUID)
            provider.reportCall(with: callUUID, endedAt: Date(), reason: .failed)
            return true
        }
    }

    public func setVoiceRoomVideoActive(callId: UUID, active: Bool, cameraActive: Bool) {
        guard activeCallUUID == callId else { return }
        if lastReportedHasVideo != active {
            lastReportedHasVideo = active
            let update = CXCallUpdate()
            update.hasVideo = active
            provider.reportCall(with: callId, updated: update)
        }
        let targetRoute = userSelectedRoute ?? currentRoute
        let targetMode = Self.preferredAudioSessionMode(isCameraActive: cameraActive, effectiveRoute: targetRoute)
        isCameraAudioModeActive = cameraActive
        if appliedAudioSessionMode != targetMode {
            // Only apply route override after mode reconfiguration succeeds; never falsely cache on failure.
            if configureAudioSessionForVoice(targetRoute: targetRoute) {
                applyRouteOverrideOnly(targetRoute)
            }
        }
    }

    // MARK: - R7 Audio Routing

    public func applyDefaultVoiceRoute() {
        if let explicitRoute = userSelectedRoute {
            applyRouteInternal(explicitRoute)
            return
        }
        let outputs = portDescriptors(from: audioSession.currentRoute.outputs)
        let inputs = portDescriptors(from: audioSession.availableInputs ?? [])
        let preferred = VoiceAudioRouteResolver.defaultRoute(outputs: outputs, availableInputs: inputs)
        applyRouteInternal(preferred)
    }

    public func applyPreferredRoute(_ route: VoiceAudioRoute) {
        userSelectedRoute = route
        applyRouteInternal(route)
    }

    private func applyRouteInternal(_ route: VoiceAudioRoute) {
        _ = configureAudioSessionForVoice(targetRoute: route)
        applyRouteOverrideOnly(route)
        refreshRouteState(fallbackRoute: route)
    }

    private func applyRouteOverrideOnly(_ route: VoiceAudioRoute) {
        switch route {
        case .speaker:
            try? audioSession.setPreferredInput(nil)
            try? overrideOutputPort(.speaker)
            currentRoute = .speaker
        case .earpiece:
            try? audioSession.setPreferredInput(nil)
            try? overrideOutputPort(.none)
            currentRoute = .earpiece
        case let .bluetooth(preferredName):
            try? overrideOutputPort(.none)
            if let matchingInput = (audioSession.availableInputs ?? []).first(where: { port in
                let kind = Self.portKind(for: port.portType)
                let isBT = kind == .bluetoothHFP || kind == .bluetoothA2DP || kind == .bluetoothLE
                guard isBT else { return false }
                if let preferredName { return port.portName == preferredName }
                return true
            }) {
                try? audioSession.setPreferredInput(matchingInput)
            }
            currentRoute = route
        case let .wiredHeadset(preferredName):
            try? overrideOutputPort(.none)
            if let matchingInput = (audioSession.availableInputs ?? []).first(where: { port in
                let kind = Self.portKind(for: port.portType)
                let isWired = kind == .headphones || kind == .headsetMic
                guard isWired else { return false }
                if let preferredName { return port.portName == preferredName }
                return true
            }) {
                try? audioSession.setPreferredInput(matchingInput)
            }
            currentRoute = route
        }
    }

    // MARK: - CXProviderDelegate

    public func providerDidReset(_ provider: CXProvider) {
        let hadActiveCall = activeCallUUID != nil
        activeCallUUID = nil
        endingCallUUIDs.removeAll()
        lastReportedMuted = nil
        lastReportedHeld = nil
        lastReportedHasVideo = nil
        isCameraAudioModeActive = false
        appliedAudioSessionMode = .voiceChat
        pendingSelfActionUUIDs.removeAll()
        userSelectedRoute = nil
        if hadActiveCall {
            onAction?(.endCall)
        }
    }

    public func provider(_ provider: CXProvider, perform action: CXStartCallAction) {
        guard activeCallUUID == action.callUUID else {
            action.fail()
            return
        }
        configureAudioSessionForVoice()
        action.fulfill()
    }

    public func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        let wasLocallyEnding = endingCallUUIDs.remove(action.callUUID) != nil
        guard wasLocallyEnding || activeCallUUID == action.callUUID else {
            action.fail()
            return
        }
        if activeCallUUID == action.callUUID {
            activeCallUUID = nil
            lastReportedMuted = nil
            lastReportedHeld = nil
            lastReportedHasVideo = nil
            isCameraAudioModeActive = false
            appliedAudioSessionMode = .voiceChat
            pendingSelfActionUUIDs.removeAll()
            userSelectedRoute = nil
        }
        if !wasLocallyEnding {
            onAction?(.endCall)
        }
        action.fulfill()
    }

    public func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        guard activeCallUUID == action.callUUID else {
            action.fail()
            return
        }
        if pendingSelfActionUUIDs.remove(action.uuid) != nil {
            action.fulfill()
            return
        }
        lastReportedMuted = action.isMuted
        onAction?(.setMuted(action.isMuted))
        action.fulfill()
    }

    public func provider(_ provider: CXProvider, perform action: CXSetHeldCallAction) {
        guard activeCallUUID == action.callUUID else {
            action.fail()
            return
        }
        if pendingSelfActionUUIDs.remove(action.uuid) != nil {
            action.fulfill()
            return
        }
        lastReportedHeld = action.isOnHold
        onAction?(.setHeld(action.isOnHold))
        action.fulfill()
    }

    public func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
        configureAudioSessionForVoice()
        applyDefaultVoiceRoute()
        onAction?(.audioSessionActivated)
    }

    public func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
        onAction?(.audioSessionDeactivated)
    }

    // MARK: - AVAudioSession Configuration & Observers

    @discardableResult
    private func configureAudioSessionForVoice(targetRoute: VoiceAudioRoute? = nil) -> Bool {
        // R7: omit `.defaultToSpeaker` so earpiece selection (`overrideOutputAudioPort(.none)`) works
        // reliably; speakerphone default is applied explicitly via `overrideOutputAudioPort(.speaker)`
        // when no headset/Bluetooth accessory is connected and the user has not chosen earpiece.
        // Route-aware mode: keep `.voiceChat` on earpiece so `.videoChat` never overrides to speaker.
        let effectiveRoute = targetRoute ?? userSelectedRoute ?? currentRoute
        let desiredMode = Self.preferredAudioSessionMode(
            isCameraActive: isCameraAudioModeActive,
            effectiveRoute: effectiveRoute
        )
        do {
            try configureAudioSession(desiredMode)
            appliedAudioSessionMode = desiredMode
            return true
        } catch {
            // Never silently cache an intended mode when AVAudioSession configuration throws.
            return false
        }
    }

    private func installAudioSessionObservers(on notificationCenter: NotificationCenter) {
        let interruption = notificationCenter.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: audioSession,
            queue: .main
        ) { [weak self] notification in
            let userInfo = notification.userInfo
            let rawType = userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            let rawOptions = userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt
            Task { @MainActor [weak self] in
                guard let self, let rawType,
                      let type = AVAudioSession.InterruptionType(rawValue: rawType) else { return }
                switch type {
                case .began:
                    self.onAction?(.audioInterruptionBegan)
                case .ended:
                    let options = AVAudioSession.InterruptionOptions(rawValue: rawOptions ?? 0)
                    self.onAction?(.audioInterruptionEnded(shouldResume: options.contains(.shouldResume)))
                @unknown default:
                    break
                }
            }
        }
        observerBag.add(interruption)

        let routeChange = notificationCenter.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: audioSession,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.refreshRouteState()
                self.onAction?(.routeChanged(current: self.currentRoute, available: self.availableRoutes))
            }
        }
        observerBag.add(routeChange)
    }

    private func refreshRouteState(fallbackRoute: VoiceAudioRoute? = nil) {
        let outputs = portDescriptors(from: audioSession.currentRoute.outputs)
        let inputs = portDescriptors(from: audioSession.availableInputs ?? [])
        let resolvedAvailable = VoiceAudioRouteResolver.availableRoutes(outputs: outputs, availableInputs: inputs)
        availableRoutes = resolvedAvailable
        if outputs.isEmpty, let fallbackRoute {
            currentRoute = fallbackRoute
        } else {
            currentRoute = VoiceAudioRouteResolver.currentRoute(outputs: outputs)
        }
    }

    private func portDescriptors(from descriptions: [AVAudioSessionPortDescription]) -> [VoiceAudioPortDescriptor] {
        descriptions.map { port in
            VoiceAudioPortDescriptor(kind: Self.portKind(for: port.portType), name: port.portName)
        }
    }

    private static func portKind(for portType: AVAudioSession.Port) -> VoiceAudioPortDescriptor.Kind {
        switch portType {
        case .builtInSpeaker: return .speaker
        case .builtInReceiver: return .earpiece
        case .bluetoothHFP: return .bluetoothHFP
        case .bluetoothA2DP: return .bluetoothA2DP
        case .bluetoothLE: return .bluetoothLE
        case .headphones: return .headphones
        case .headsetMic: return .headsetMic
        default: return .other
        }
    }
}

private final class AudioNotificationObserverBag: @unchecked Sendable {
    private let lock = NSLock()
    private let center: NotificationCenter
    private var tokens: [any NSObjectProtocol] = []

    init(center: NotificationCenter) {
        self.center = center
    }

    func add(_ token: any NSObjectProtocol) {
        lock.withLock { tokens.append(token) }
    }

    deinit {
        let stored = lock.withLock { tokens }
        for token in stored {
            center.removeObserver(token)
        }
    }
}
#endif
