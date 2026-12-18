import SwiftUI
import UIKit
import KoderaClient
import KoderaDomain

/// Session-fenced view model driving the confidential conversation UI without plaintext fallback.
///
/// In Release builds (`!featureGate.isEnabled`), confidential channels remain unconditionally
/// fail-closed on `.releaseDisabled` with zero plaintext rendering or composer activation.
/// In Debug builds with the feature gate enabled and a `ConfidentialConversationController` seam
/// injected, it drives the full confidential state machine and wipes in-memory decrypted messages
/// immediately on channel switch, close, org switch, `accessEnded`, quarantine, or sign-out.
@MainActor
final class ConfidentialConversationModel: ObservableObject {
    let scope: ChannelConversationScope
    let fence: SessionFence
    let featureGate: ConfidentialRelayFeatureGate

    @Published private(set) var surfaceState: ConfidentialSurfaceState
    @Published private(set) var epoch: UInt64?
    @Published private(set) var roomId: String?
    @Published private(set) var ownDeviceId: String?
    @Published private(set) var items: [ConfidentialTimelineItem] = []
    @Published private(set) var isBusy: Bool = false
    @Published private(set) var isForeground: Bool
    @Published var composerText: String = ""
    @Published private(set) var stagedAttachments: [ConfidentialStagedAttachment] = []
    @Published private(set) var validationErrorKey: String?
    @Published private(set) var unsupportedActionReason: ConfidentialUnsupportedReason?
    @Published private(set) var canManageDevices: Bool = false
    @Published private(set) var trustSnapshot: ConfidentialRoomTrustSnapshot?
    @Published private(set) var hasTrustWarning: Bool = false
    @Published private(set) var isDeviceActionBusy: Bool = false
    @Published private(set) var deviceActionFailure: ConfidentialRoomFailure?

    private var controller: (any ConfidentialConversationController)?
    private let attachmentSealer: any ConfidentialAttachmentSealer
    private var generation: UInt64 = 0
    /// Separate generation counter for mutating device actions, decoupled from message retry/load generation.
    private var deviceActionGeneration: UInt64 = 0
    private var deviceActionGateBusy = false
    private var deviceActionWaiters: [CheckedContinuation<Void, Never>] = []
    private var activeTasks: [UUID: Task<Void, Never>] = [:]
    private var deviceActionTasks: [UUID: Task<Void, Never>] = [:]
    private var hasLoadedOnce = false

    init(
        scope: ChannelConversationScope,
        fence: SessionFence = SessionFence(),
        featureGate: ConfidentialRelayFeatureGate = .current,
        initialBoundary: ConfidentialBoundaryState = .confidentialUnavailable,
        unsupportedReason: ConfidentialUnsupportedReason? = nil,
        controller: (any ConfidentialConversationController)? = nil,
        attachmentSealer: any ConfidentialAttachmentSealer = FailClosedConfidentialAttachmentSealer(),
        initialForeground: Bool = true
    ) {
        self.scope = scope
        self.fence = fence
        self.featureGate = featureGate
        self.attachmentSealer = attachmentSealer
        self.isForeground = initialForeground

        if case let .quarantined(reason) = initialBoundary {
            self.surfaceState = .quarantined(reason: reason)
            self.controller = nil
        } else if let unsupportedReason {
            self.surfaceState = .unsupportedFeature(unsupportedReason)
            self.controller = nil
        } else if scope.kind == .audio {
            self.surfaceState = .unsupportedFeature(.confidentialCalls)
            self.controller = nil
        } else if !featureGate.isEnabled {
            self.surfaceState = featureGate.buildChannel == .release ? .releaseDisabled : .featureDisabled
            self.controller = nil
        } else if let controller {
            self.surfaceState = .resolving
            self.controller = controller
        } else {
            self.surfaceState = .deviceSetupRequired
            self.controller = nil
        }
    }

    var boundaryState: ConfidentialBoundaryState {
        surfaceState.boundaryState
    }

    var permitsPlaintext: Bool {
        false
    }

    var canSend: Bool {
        guard !fence.isInvalidated,
              featureGate.isEnabled,
              isForeground,
              surfaceState.isComposerEnabled,
              !isBusy else {
            return false
        }
        return !composerText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            || !stagedAttachments.isEmpty
    }

    var boundaryBadgeKey: String {
        switch boundaryState {
        case .confidentialVerified:
            return "confidential.boundary_verified"
        case .confidentialUnverified:
            return "confidential.boundary_unverified"
        case .quarantined:
            return "confidential.boundary_quarantined"
        case .confidentialUnavailable, .ordinary, .unknown:
            return "confidential.boundary_unavailable"
        }
    }

    func setForeground(_ active: Bool) {
        isForeground = active
    }

    func startIfNeeded() {
        guard !hasLoadedOnce, !fence.isInvalidated, featureGate.isEnabled, controller != nil else { return }
        hasLoadedOnce = true
        launchFencedTask { [weak self] in
            await self?.load()
        }
    }

    func load() async {
        guard !fence.isInvalidated, featureGate.isEnabled, let controller else { return }
        guard !isLockedTerminalOrQuarantined else { return }
        let capturedGen = beginStateOperation()
        let snapshot = await controller.loadInitialState()
        guard isCurrent(generation: capturedGen) else { return }
        apply(snapshot)
    }

    func retry() async {
        guard !fence.isInvalidated,
              featureGate.isEnabled,
              surfaceState.showsRetryAction,
              !isLockedTerminalOrQuarantined,
              let controller else {
            return
        }
        let capturedGen = beginStateOperation()
        let snapshot = await controller.retry()
        guard isCurrent(generation: capturedGen) else { return }
        apply(snapshot)
    }

    func unlockDevice() async {
        guard !fence.isInvalidated,
              featureGate.isEnabled,
              surfaceState == .deviceLocked,
              !isLockedTerminalOrQuarantined,
              let controller else {
            return
        }
        let capturedGen = beginStateOperation()
        let snapshot = await controller.unlockDevice()
        guard isCurrent(generation: capturedGen) else { return }
        apply(snapshot)
    }

    func createRoom() async {
        guard !fence.isInvalidated,
              featureGate.isEnabled,
              surfaceState.showsCreateRoomAction,
              !isLockedTerminalOrQuarantined,
              let controller else {
            return
        }
        let capturedGen = beginStateOperation()
        let snapshot = await controller.createRoom()
        guard isCurrent(generation: capturedGen) else { return }
        apply(snapshot)
    }

    /// Clean refusal per D-G5: never start an unencrypted call from a confidential channel.
    func requestVoiceOrVideoCall() {
        unsupportedActionReason = .confidentialCalls
    }

    /// Clean refusal per KDE1 / D-G5: never open a plaintext Page from a confidential channel.
    func requestPages() {
        unsupportedActionReason = .confidentialPages
    }

    func dismissUnsupportedAction() {
        unsupportedActionReason = nil
    }

    /// Stages a local file candidate after validating strict plaintext attachment bounds.
    @discardableResult
    func stageAttachment(filename: String, mimeType: String, plaintext: Data) -> Bool {
        guard !fence.isInvalidated, featureGate.isEnabled, surfaceState.isComposerEnabled else {
            return false
        }
        guard stagedAttachments.count < ConfidentialMessageBounds.maxAttachmentsPerMessage else {
            validationErrorKey = "confidential.validation_attachment_limit"
            return false
        }
        do throws(ConfidentialMessageValidationError) {
            let staged = try ConfidentialStagedAttachment(
                filename: filename,
                mimeType: mimeType,
                plaintext: plaintext
            )
            stagedAttachments.append(staged)
            validationErrorKey = nil
            return true
        } catch {
            validationErrorKey = Self.validationMessageKey(for: error)
            return false
        }
    }

    func removeStagedAttachment(at index: Int) {
        guard stagedAttachments.indices.contains(index) else { return }
        stagedAttachments.remove(at: index)
        if stagedAttachments.count <= ConfidentialMessageBounds.maxAttachmentsPerMessage {
            validationErrorKey = nil
        }
    }

    /// Validates plaintext bounds, seals any staged attachments (never falling back to plaintext),
    /// and transmits the encrypted message through the controller seam.
    @discardableResult
    func sendEncryptedMessage() async -> Bool {
        guard !fence.isInvalidated,
              featureGate.isEnabled,
              isForeground,
              surfaceState.isComposerEnabled,
              !isBusy,
              let controller else {
            return false
        }

        let body = composerText
        let attachmentsToSeal = stagedAttachments

        do throws(ConfidentialMessageValidationError) {
            try ConfidentialMessageBounds.validatePlaintext(
                body,
                attachmentsCount: attachmentsToSeal.count
            )
        } catch {
            validationErrorKey = Self.validationMessageKey(for: error)
            return false
        }

        validationErrorKey = nil
        let capturedGen = beginStateOperation()

        var sealedAttachments: [ConfidentialSealedAttachment] = []
        sealedAttachments.reserveCapacity(attachmentsToSeal.count)
        for staged in attachmentsToSeal {
            do throws(ConfidentialAttachmentSealingError) {
                let sealed = try await attachmentSealer.sealAndUpload(
                    organisationId: scope.organisationId,
                    channelId: scope.channelId,
                    roomId: roomId,
                    attachment: staged
                )
                guard isCurrent(generation: capturedGen) else { return false }
                sealedAttachments.append(sealed)
            } catch {
                guard isCurrent(generation: capturedGen) else { return false }
                isBusy = false
                validationErrorKey = Self.sealingErrorMessageKey(for: error)
                return false
            }
        }

        let snapshot = await controller.sendMessage(text: body, attachments: sealedAttachments)
        guard isCurrent(generation: capturedGen) else { return false }
        apply(snapshot)

        if case .ready = snapshot.surfaceState {
            composerText = ""
            stagedAttachments = []
            return true
        }
        return false
    }

    /// Transitions immediately to sticky quarantine, invalidates the fence, wipes all in-memory
    /// decrypted content, and cleanly closes the underlying controller.
    func applyQuarantine(_ reason: ConfidentialQuarantineReason) {
        generation &+= 1
        deviceActionGeneration &+= 1
        fence.invalidate()
        cancelActiveTasks()
        cancelDeviceActionTasks()
        wipeInMemoryDecryptedContent()
        surfaceState = .quarantined(reason: reason)
        let closingController = controller
        controller = nil
        if let closingController {
            Task.detached {
                await closingController.close()
            }
        }
    }

    /// Immediately wipes in-memory decrypted messages on access loss.
    func handleAccessEnded() {
        wipeAndClose()
    }

    /// Immediately wipes all in-memory decrypted messages, drafts, and staged attachments,
    /// invalidates the fence, and closes the underlying controller.
    func wipeAndClose() {
        generation &+= 1
        deviceActionGeneration &+= 1
        fence.invalidate()
        cancelActiveTasks()
        cancelDeviceActionTasks()
        wipeInMemoryDecryptedContent()
        let closingController = controller
        controller = nil
        if let closingController {
            Task.detached {
                await closingController.close()
            }
        }
    }

    // MARK: - Device Management & Verification Actions (G-08 / G-09)

    /// Refreshes room discovery and local Ed25519 trust evaluation, propagating `rekeyRequired`
    /// and peer `.keyChanged` / `.invalid` warnings immediately into `surfaceState`.
    @discardableResult
    func refreshDevices() async -> Result<ConfidentialRoomTrustSnapshot, ConfidentialRoomFailure> {
        guard !fence.isInvalidated,
              featureGate.isEnabled,
              !isLockedTerminalOrQuarantined,
              controller != nil else {
            return .failure(.notReady)
        }
        return await withSerializedDeviceAction(fallback: .failure(.notReady)) { [weak self] activeController, capturedDeviceGen in
            guard let self else { return .failure(.notReady) }
            let result = await activeController.refreshDevices()
            guard self.isCurrentDeviceAction(generation: capturedDeviceGen) else {
                return .failure(.notReady)
            }
            switch result {
            case let .success(trust):
                self.applyTrustSnapshot(trust)
                return .success(trust)
            case let .failure(failure):
                self.deviceActionFailure = failure
                return .failure(failure)
            }
        }
    }

    @discardableResult
    func addDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult {
        let normalized = targetDeviceId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard TrustPolicy.canonicalNonNilUUID(normalized) else {
            deviceActionFailure = .generic
            return .failed(.generic, snapshot: nil)
        }
        return await runDeviceMutation { controller in
            await controller.addDevice(targetDeviceId: normalized)
        }
    }

    @discardableResult
    func removeDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult {
        guard TrustPolicy.canonicalNonNilUUID(targetDeviceId) else {
            deviceActionFailure = .generic
            return .failed(.generic, snapshot: nil)
        }
        return await runDeviceMutation { controller in
            await controller.removeDevice(targetDeviceId: targetDeviceId)
        }
    }

    @discardableResult
    func retireParticipant(targetDeviceId: String) async -> ConfidentialDeviceActionResult {
        guard TrustPolicy.canonicalNonNilUUID(targetDeviceId) else {
            deviceActionFailure = .generic
            return .failed(.generic, snapshot: nil)
        }
        return await runDeviceMutation { controller in
            await controller.retireParticipant(targetDeviceId: targetDeviceId)
        }
    }

    @discardableResult
    func rekeyRoom() async -> ConfidentialDeviceActionResult {
        await runDeviceMutation { controller in
            await controller.rekeyRoom()
        }
    }

    @discardableResult
    func revokeDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult {
        guard TrustPolicy.canonicalNonNilUUID(targetDeviceId) else {
            deviceActionFailure = .generic
            return .failed(.generic, snapshot: nil)
        }
        return await runDeviceMutation { controller in
            await controller.revokeDevice(targetDeviceId: targetDeviceId)
        }
    }

    @discardableResult
    func publishOwnVerificationBundle() async -> ConfidentialDeviceActionResult {
        await runDeviceMutation { controller in
            await controller.publishOwnVerificationBundle()
        }
    }

    @discardableResult
    func pinDevice(
        targetDeviceId: String,
        expectedMasterKeyBase64: String
    ) async -> ConfidentialDeviceActionResult {
        guard TrustPolicy.canonicalNonNilUUID(targetDeviceId),
              ConfidentialDiscoveryVerifier.decodeCanonicalBase64(expectedMasterKeyBase64, exactBytes: 32) != nil else {
            deviceActionFailure = .generic
            return .failed(.generic, snapshot: nil)
        }
        return await runDeviceMutation { controller in
            await controller.pinDevice(
                targetDeviceId: targetDeviceId,
                expectedMasterKeyBase64: expectedMasterKeyBase64
            )
        }
    }

    @discardableResult
    func unpinDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult {
        guard TrustPolicy.canonicalNonNilUUID(targetDeviceId) else {
            deviceActionFailure = .generic
            return .failed(.generic, snapshot: nil)
        }
        return await runDeviceMutation { controller in
            await controller.unpinDevice(targetDeviceId: targetDeviceId)
        }
    }

    func launchDeviceActionTask(_ operation: @escaping @MainActor () async -> Void) {
        guard !fence.isInvalidated, featureGate.isEnabled else { return }
        let id = UUID()
        let task = Task { @MainActor [weak self] in
            defer { self?.deviceActionTasks.removeValue(forKey: id) }
            guard let self, !self.fence.isInvalidated, !Task.isCancelled else { return }
            await operation()
        }
        deviceActionTasks[id] = task
    }

    private func runDeviceMutation(
        _ action: @escaping @Sendable (any ConfidentialConversationController) async -> ConfidentialDeviceActionResult
    ) async -> ConfidentialDeviceActionResult {
        guard !fence.isInvalidated,
              featureGate.isEnabled,
              !isLockedTerminalOrQuarantined,
              controller != nil else {
            return .failed(.notReady, snapshot: nil)
        }
        return await withSerializedDeviceAction(fallback: .failed(.notReady, snapshot: nil)) { [weak self] activeController, capturedDeviceGen in
            guard let self else { return .failed(.notReady, snapshot: nil) }
            let outcome = await action(activeController)
            guard self.isCurrentDeviceAction(generation: capturedDeviceGen) else {
                return .failed(.notReady, snapshot: nil)
            }
            self.applyDeviceActionOutcome(outcome)
            return outcome
        }
    }

    private func withSerializedDeviceAction<T>(
        fallback: T,
        _ operation: @MainActor (any ConfidentialConversationController, UInt64) async -> T
    ) async -> T {
        // Capture generation BEFORE waiting on the FIFO gate so any wipe/quarantine while queued aborts dispatch.
        let capturedDeviceGen = deviceActionGeneration
        if deviceActionGateBusy {
            await withCheckedContinuation { continuation in
                deviceActionWaiters.append(continuation)
            }
        } else {
            deviceActionGateBusy = true
        }
        defer {
            if deviceActionWaiters.isEmpty {
                deviceActionGateBusy = false
                isDeviceActionBusy = false
            } else {
                let next = deviceActionWaiters.removeFirst()
                next.resume()
            }
        }
        guard !fence.isInvalidated,
              !Task.isCancelled,
              deviceActionGeneration == capturedDeviceGen,
              featureGate.isEnabled,
              !isLockedTerminalOrQuarantined,
              let activeController = controller else {
            return fallback
        }
        deviceActionFailure = nil
        isDeviceActionBusy = true
        return await operation(activeController, capturedDeviceGen)
    }

    private func isCurrentDeviceAction(generation capturedDeviceGen: UInt64) -> Bool {
        !fence.isInvalidated && !Task.isCancelled && deviceActionGeneration == capturedDeviceGen
    }

    private func applyDeviceActionOutcome(_ outcome: ConfidentialDeviceActionResult) {
        switch outcome {
        case let .succeeded(snapshot, trust):
            apply(snapshot)
            if let trust {
                applyTrustSnapshot(trust)
            }
        case .selfRevoked:
            wipeAndClose()
            surfaceState = .deviceSetupRequired
        case let .selfRevokedWithWipeFailure(failure):
            wipeAndClose()
            surfaceState = .deviceSetupRequired
            deviceActionFailure = failure
        case let .failed(failure, snapshot):
            if let snapshot {
                apply(snapshot)
            }
            deviceActionFailure = failure
        }
    }

    private func applyTrustSnapshot(_ trust: ConfidentialRoomTrustSnapshot) {
        guard featureGate.isEnabled else { return }
        if case .quarantined = surfaceState { return }
        if case .terminalStop = surfaceState { return }
        trustSnapshot = trust
        hasTrustWarning = trust.hasTrustWarning
        if case let .ready(currentVerification, currentRekeyRequired) = surfaceState {
            // Device refresh may ONLY downgrade `.verified -> .unverified` and latch `rekeyRequired`;
            // NEVER promote `.unverified -> .verified` or clear an active `rekeyRequired` flag.
            let nextVerification: ConfidentialVerificationLevel =
                (currentVerification == .verified && trust.verificationLevel == .verified && !trust.hasTrustWarning)
                    ? .verified
                    : .unverified
            let nextRekeyRequired = currentRekeyRequired || trust.rekeyRequired
            surfaceState = .ready(
                verification: nextVerification,
                rekeyRequired: nextRekeyRequired
            )
        }
        if let currentEpoch = epoch {
            epoch = max(currentEpoch, trust.epoch)
        } else {
            epoch = trust.epoch
        }
    }

    func launchFencedTask(_ operation: @escaping @MainActor () async -> Void) {
        guard !fence.isInvalidated else { return }
        cancelActiveTasks()
        let id = UUID()
        let task = Task { @MainActor [weak self] in
            defer { self?.activeTasks.removeValue(forKey: id) }
            guard let self, !self.fence.isInvalidated, !Task.isCancelled else { return }
            await operation()
        }
        activeTasks[id] = task
    }

    func waitUntilIdle() async {
        while let entry = activeTasks.first {
            await entry.value.value
            activeTasks.removeValue(forKey: entry.key)
        }
        while let entry = deviceActionTasks.first {
            await entry.value.value
            deviceActionTasks.removeValue(forKey: entry.key)
        }
    }

    private var isLockedTerminalOrQuarantined: Bool {
        switch surfaceState {
        case .quarantined, .terminalStop, .releaseDisabled, .featureDisabled, .unsupportedFeature:
            return true
        default:
            return false
        }
    }

    private func isCurrent(generation capturedGen: UInt64) -> Bool {
        !fence.isInvalidated && !Task.isCancelled && generation == capturedGen
    }

    private func cancelActiveTasks() {
        for (_, task) in activeTasks {
            task.cancel()
        }
        activeTasks.removeAll()
    }

    private func cancelDeviceActionTasks() {
        for (_, task) in deviceActionTasks {
            task.cancel()
        }
        deviceActionTasks.removeAll()
    }

    private func wipeInMemoryDecryptedContent() {
        items = []
        composerText = ""
        stagedAttachments = []
        validationErrorKey = nil
        unsupportedActionReason = nil
        epoch = nil
        roomId = nil
        ownDeviceId = nil
        isBusy = false
        canManageDevices = false
        trustSnapshot = nil
        hasTrustWarning = false
        isDeviceActionBusy = false
        deviceActionFailure = nil
    }

    /// Advances the operation generation so any earlier overlapping in-flight load/retry/create
    /// reply is discarded when it finishes.
    private func beginStateOperation() -> UInt64 {
        generation &+= 1
        isBusy = true
        return generation
    }

    private func apply(_ snapshot: ConfidentialConversationSnapshot) {
        // Release/feature gate fail-closed guard: a controller can never override a closed gate.
        guard featureGate.isEnabled else {
            wipeInMemoryDecryptedContent()
            surfaceState = featureGate.buildChannel == .release ? .releaseDisabled : .featureDisabled
            return
        }

        // Sticky quarantine cannot be exited once entered.
        if case .quarantined = surfaceState {
            wipeInMemoryDecryptedContent()
            return
        }

        // Controller-reported quarantine must also invalidate the fence, wipe decrypted items, and close.
        if case let .quarantined(reason) = snapshot.surfaceState {
            applyQuarantine(reason)
            return
        }

        // Terminal stop (0x01 / 0x02) is permanent and monotonic: no subsequent late snapshot can
        // lift it or restore the composer.
        if case .terminalStop = surfaceState {
            composerText = ""
            stagedAttachments = []
            isBusy = false
            return
        }

        surfaceState = snapshot.surfaceState
        epoch = snapshot.epoch
        roomId = snapshot.roomId
        ownDeviceId = snapshot.ownDeviceId
        isBusy = snapshot.isBusy
        canManageDevices = snapshot.canManageDevices
        hasTrustWarning = snapshot.hasTrustWarning
        if let trust = snapshot.trustSnapshot {
            trustSnapshot = trust
            if case let .ready(currentVerification, currentRekeyRequired) = surfaceState {
                let nextVerification: ConfidentialVerificationLevel =
                    (currentVerification == .verified && trust.verificationLevel == .verified && !trust.hasTrustWarning)
                        ? .verified
                        : .unverified
                let nextRekeyRequired = currentRekeyRequired || trust.rekeyRequired
                surfaceState = .ready(
                    verification: nextVerification,
                    rekeyRequired: nextRekeyRequired
                )
            }
        }

        if snapshot.surfaceState.preservesReadOnlyHistory {
            if !snapshot.items.isEmpty || items.isEmpty {
                items = Array(snapshot.items.suffix(ConfidentialMessageBounds.maxHistoryItems))
            }
        } else {
            items = []
            composerText = ""
            stagedAttachments = []
        }

        if !snapshot.surfaceState.isComposerVisible {
            composerText = ""
            stagedAttachments = []
        }

        if case .terminalStop = snapshot.surfaceState {
            // Fence any earlier overlapping tasks once a terminal stop is reached.
            generation &+= 1
            cancelActiveTasks()
            isBusy = false
        }
    }

    static func quarantineMessageKey(for reason: ConfidentialQuarantineReason) -> String {
        switch reason {
        case .markerRemoved:
            return "confidential.quarantined_marker_removed"
        case .channelMismatch:
            return "confidential.quarantined_channel_mismatch"
        case .invalidMarker, .algorithmMismatch:
            return "confidential.quarantined_invalid"
        }
    }

    static func unsupportedCopyKeys(for reason: ConfidentialUnsupportedReason) -> (title: String, message: String) {
        switch reason {
        case .legacyEncryption:
            return ("confidential.unsupported_legacy_title", "confidential.unsupported_legacy_message")
        case .confidentialCalls:
            return ("confidential.unsupported_calls_title", "confidential.unsupported_calls_message")
        case .confidentialPages:
            return ("confidential.unsupported_pages_title", "confidential.unsupported_pages_message")
        }
    }

    static func terminalStopCopyKeys(for stop: ConfidentialRoomTerminalStop) -> (title: String, message: String) {
        switch stop {
        case .reAdmissionRequired:
            return ("confidential.terminal_readmission_title", "confidential.terminal_readmission_message")
        case .catchUpRequired:
            return ("confidential.terminal_catchup_title", "confidential.terminal_catchup_message")
        }
    }

    static func failureMessageKey(for failure: ConfidentialRoomFailure) -> String {
        switch failure {
        case .network: "confidential.failure_network"
        case .conflict: "confidential.failure_conflict"
        case .operationCap: "confidential.failure_operation_cap"
        case .forbidden: "confidential.failure_forbidden"
        case .deviceUnavailable: "confidential.failure_device_unavailable"
        case .notReady: "confidential.failure_not_ready"
        case .rekeyRequired: "confidential.rekey_banner"
        case .restoreRequired: "confidential.failure_restore_required"
        case .ineligible: "confidential.failure_ineligible"
        case .unauthorised: "confidential.failure_unauthorised"
        case .channelMismatch: "confidential.quarantined_channel_mismatch"
        case .storage: "confidential.failure_storage"
        case .generic: "confidential.failure_generic"
        }
    }

    static func validationMessageKey(for error: ConfidentialMessageValidationError) -> String {
        switch error {
        case .textTooLongUTF16, .textTooLongUTF8, .containsLoneSurrogate:
            return "confidential.validation_too_long"
        case .tooManyAttachments:
            return "confidential.validation_attachment_limit"
        case .attachmentTooLarge, .attachmentEmpty, .invalidAttachmentMetadata:
            return "confidential.validation_attachment_too_large"
        case .emptyMessage:
            return "confidential.failure_generic"
        }
    }

    static func sealingErrorMessageKey(for error: ConfidentialAttachmentSealingError) -> String {
        switch error {
        case let .validation(validationError):
            return validationMessageKey(for: validationError)
        case .sealingUnavailable, .plaintextFallbackForbidden, .invalidStorageDescriptor,
             .invalidSecretDescriptor, .uploadFailed:
            return "confidential.validation_attachment_unavailable"
        }
    }
}

/// Complete confidential conversation surface that replaces the ordinary Matrix plaintext timeline
/// and composer whenever a channel is confidential or quarantined.
@MainActor
struct ConfidentialConversationView: View {
    @ObservedObject var model: ConfidentialConversationModel
    let onBack: () -> Void

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.kodera) private var kodera
    @Environment(\.displayScale) private var displayScale
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var copiedToastID: UUID?
#if DEBUG
    @State private var showsDevicesSheet = false
#endif

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    var body: some View {
        VStack(spacing: 0) {
            headerSection
            palette.borderSoft.frame(height: kodera.metrics.hairline(displayScale: displayScale))
            contentSection
            if model.surfaceState.isComposerVisible {
                palette.borderSoft.frame(height: kodera.metrics.hairline(displayScale: displayScale))
                composerSection
            }
        }
        .font(NativeTypography.body)
        .foregroundStyle(palette.ink)
        .background(palette.page.ignoresSafeArea())
        .tint(palette.action)
        .overlay(alignment: .top) {
            if let copiedToastID {
                KToast(message: NSLocalizedString("confidential.device_id_copied", comment: ""), tone: .ok)
                    .padding(KoderaTokens.Space.s4)
                    .allowsHitTesting(false)
                    .id(copiedToastID)
                    .task(id: copiedToastID) {
                        do { try await Task.sleep(for: .seconds(2)) } catch { return }
                        self.copiedToastID = nil
                    }
            }
        }
        .sheet(
            isPresented: Binding(
                get: { model.unsupportedActionReason != nil },
                set: { if !$0 { model.dismissUnsupportedAction() } }
            )
        ) {
            if let reason = model.unsupportedActionReason {
                ConfidentialUnsupportedSheet(reason: reason, channelName: model.scope.channelName)
                    .kSheetChrome()
            }
        }
#if DEBUG
        .sheet(isPresented: $showsDevicesSheet) {
            if model.featureGate.isEnabled {
                ConfidentialDevicesSheet(model: model)
                    .kSheetChrome()
            }
        }
#endif
        .onAppear {
            model.startIfNeeded()
        }
    }

    private var headerSection: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            HStack(spacing: KoderaTokens.Space.s2) {
                KIconButton(.back, accessibilityLabel: Text("conversation.back"), action: onBack)
                HStack(alignment: .center, spacing: KoderaTokens.Space.s2) {
                    KIcon(.lock, size: .sm)
                        .foregroundStyle(boundaryPillColors.foreground)
                    Text(verbatim: model.scope.channelName)
                        .koderaTextStyle(.headline)
                        .foregroundStyle(palette.ink)
                        .lineLimit(dynamicTypeSize.isAccessibilitySize ? 2 : 1)
                        .accessibilityAddTraits(.isHeader)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
#if DEBUG
                if model.featureGate.isEnabled, case .ready = model.surfaceState {
                    KButton(
                        Text("confidential.devices_open_action"),
                        variant: .secondary,
                        size: .sm
                    ) {
                        showsDevicesSheet = true
                    }
                }
#endif
            }

            HStack(spacing: KoderaTokens.Space.s2) {
                boundaryPill
                if let epoch = model.epoch {
                    Text(
                        verbatim: String.localizedStringWithFormat(
                            NSLocalizedString("confidential.key_generation", comment: ""),
                            Int64(clamping: epoch)
                        )
                    )
                    .koderaTextStyle(.caption)
                    .foregroundStyle(palette.ink3)
                }
            }
        }
        .padding(.horizontal, KoderaTokens.Space.s4)
        .padding(.vertical, KoderaTokens.Space.s3)
        .background(palette.surface)
    }

    private var boundaryPillColors: (background: Color, foreground: Color) {
        switch model.boundaryState {
        case .confidentialVerified:
            return (palette.okSoft, palette.okInk)
        case .confidentialUnverified:
            return (palette.warnSoft, palette.warnInk)
        case .confidentialUnavailable, .quarantined, .ordinary, .unknown:
            return (palette.badSoft, palette.badInk)
        }
    }

    private var boundaryPill: some View {
        let colors = boundaryPillColors
        return HStack(spacing: KoderaTokens.Space.s1) {
            KIcon(.lock, size: .sm)
                .foregroundStyle(colors.foreground)
            Text(LocalizedStringKey(model.boundaryBadgeKey))
                .koderaTextStyle(.caption)
                .foregroundStyle(colors.foreground)
        }
        .padding(.horizontal, KoderaTokens.Space.s2)
        .padding(.vertical, KoderaTokens.Space.s1)
        .background(colors.background, in: Capsule())
    }

    @ViewBuilder
    private var contentSection: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
                if let actionFailure = model.deviceActionFailure {
                    KBanner(
                        Text(LocalizedStringKey(ConfidentialConversationModel.failureMessageKey(for: actionFailure))),
                        tone: .error
                    )
                }
                switch model.surfaceState {
                case .releaseDisabled:
                    KEmptyState(
                        icon: .lock,
                        title: Text("confidential.release_disabled_title"),
                        message: Text("confidential.release_disabled_message")
                    )

                case .featureDisabled:
                    KEmptyState(
                        icon: .lock,
                        title: Text("confidential.release_disabled_title"),
                        message: Text("confidential.feature_disabled_message")
                    )

                case .deviceLocked:
                    KEmptyState(
                        icon: .lock,
                        title: Text("confidential.device_locked_title"),
                        message: Text("confidential.device_locked_message"),
                        actionLabel: Text("confidential.device_unlock_action"),
                        isActionEnabled: !model.isBusy
                    ) {
                        model.launchFencedTask { await model.unlockDevice() }
                    }

                case .deviceSetupRequired:
                    KEmptyState(
                        icon: .lock,
                        title: Text("confidential.device_setup_title"),
                        message: Text("confidential.device_setup_message")
                    )

                case .resolving:
                    VStack(spacing: KoderaTokens.Space.s3) {
                        KSkeleton(height: KoderaTokens.Space.s4)
                        KSkeleton(width: KoderaTokens.Space.s12 * 3, height: KoderaTokens.Space.s3)
                        Text("confidential.resolving_message")
                            .koderaTextStyle(.footnote)
                            .foregroundStyle(palette.ink2)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }

                case .relayUnavailable:
                    KBanner(
                        Text("confidential.service_unavailable_message"),
                        tone: .warn,
                        actionLabel: Text("confidential.retry_action"),
                        isActionEnabled: !model.isBusy
                    ) {
                        model.launchFencedTask { await model.retry() }
                    }

                case let .awaitingKeys(ownDeviceId, roomExists):
                    awaitingKeysCard(ownDeviceId: ownDeviceId, roomExists: roomExists)

                case let .quarantined(reason):
                    KEmptyState(
                        icon: .lock,
                        title: Text("confidential.quarantined_title"),
                        message: Text(LocalizedStringKey(ConfidentialConversationModel.quarantineMessageKey(for: reason)))
                    )

                case let .terminalStop(stop):
                    let copy = ConfidentialConversationModel.terminalStopCopyKeys(for: stop)
                    VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                        Text(LocalizedStringKey(copy.title))
                            .koderaTextStyle(.headline)
                            .foregroundStyle(palette.badInk)
                            .accessibilityAddTraits(.isHeader)
                        KBanner(Text(LocalizedStringKey(copy.message)), tone: .error)
                        timelineList
                    }

                case let .unsupportedFeature(reason):
                    let copy = ConfidentialConversationModel.unsupportedCopyKeys(for: reason)
                    KEmptyState(
                        icon: .lock,
                        title: Text(LocalizedStringKey(copy.title)),
                        message: Text(LocalizedStringKey(copy.message))
                    )

                case let .ready(verification, rekeyRequired):
                    if rekeyRequired {
                        #if DEBUG
                        if model.featureGate.isEnabled && model.canManageDevices {
                            KBanner(
                                Text("confidential.rekey_banner"),
                                tone: .warn,
                                actionLabel: Text("confidential.rekey_action"),
                                isActionEnabled: !model.isDeviceActionBusy && !model.isBusy
                            ) {
                                model.launchDeviceActionTask {
                                    _ = await model.rekeyRoom()
                                }
                            }
                        } else {
                            KBanner(Text("confidential.rekey_waiting_banner"), tone: .warn)
                        }
                        #else
                        KBanner(Text("confidential.rekey_waiting_banner"), tone: .warn)
                        #endif
                    }
                    if model.hasTrustWarning {
                        #if DEBUG
                        if model.featureGate.isEnabled {
                            KBanner(
                                Text("confidential.trust_warning_banner"),
                                tone: .error,
                                actionLabel: Text("confidential.devices_open_action"),
                                isActionEnabled: !model.isDeviceActionBusy
                            ) {
                                showsDevicesSheet = true
                            }
                        } else {
                            KBanner(Text("confidential.trust_warning_banner"), tone: .error)
                        }
                        #else
                        KBanner(Text("confidential.trust_warning_banner"), tone: .error)
                        #endif
                    } else if !rekeyRequired && verification == .unverified {
                        KBanner(Text("confidential.unverified_banner"), tone: .warn)
                    }
                    timelineList

                case let .transientFailure(failure):
                    KBanner(
                        Text(LocalizedStringKey(ConfidentialConversationModel.failureMessageKey(for: failure))),
                        tone: .error,
                        actionLabel: Text("confidential.retry_action"),
                        isActionEnabled: !model.isBusy
                    ) {
                        model.launchFencedTask { await model.retry() }
                    }
                    if !model.items.isEmpty {
                        timelineList
                    }
                }
            }
            .padding(.horizontal, KoderaTokens.Space.s4)
            .padding(.vertical, KoderaTokens.Space.s4)
            .frame(maxWidth: KoderaTokens.Space.shellDocumentMaxWidth)
            .frame(maxWidth: .infinity)
        }
        .scrollDismissesKeyboard(.interactively)
    }

    private func awaitingKeysCard(ownDeviceId: String, roomExists: Bool) -> some View {
        KCard {
            Text("confidential.awaiting_keys_title")
                .koderaTextStyle(.headline)
                .foregroundStyle(palette.ink)
                .accessibilityAddTraits(.isHeader)

            Text(LocalizedStringKey(roomExists ? "confidential.awaiting_keys_exists" : "confidential.awaiting_keys_no_session"))
                .koderaTextStyle(.footnote)
                .foregroundStyle(palette.ink2)
                .fixedSize(horizontal: false, vertical: true)

            VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                Text("confidential.device_id_label")
                    .koderaTextStyle(.caption)
                    .foregroundStyle(palette.ink3)
                Text(verbatim: ownDeviceId)
                    .koderaTextStyle(.monoCaption)
                    .foregroundStyle(palette.ink)
                    .textSelection(.enabled)
            }
            .padding(KoderaTokens.Space.s3)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(palette.muted, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous))

            HStack(spacing: KoderaTokens.Space.s2) {
                KButton(
                    Text("confidential.copy_device_id"),
                    variant: .secondary,
                    size: .sm,
                    leadingIcon: .copy
                ) {
                    UIPasteboard.general.string = ownDeviceId
                    copiedToastID = UUID()
                }

                if !roomExists {
                    KButton(
                        Text("confidential.create_action"),
                        variant: .primary,
                        size: .sm,
                        isEnabled: !model.isBusy
                    ) {
                        model.launchFencedTask { await model.createRoom() }
                    }
                } else {
                    KButton(
                        Text("confidential.retry_action"),
                        variant: .secondary,
                        size: .sm,
                        isEnabled: !model.isBusy
                    ) {
                        model.launchFencedTask { await model.retry() }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private var timelineList: some View {
        if model.items.isEmpty {
            Text("confidential.empty_timeline")
                .koderaTextStyle(.footnote)
                .foregroundStyle(palette.ink3)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.vertical, KoderaTokens.Space.s4)
        } else {
            LazyVStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                ForEach(model.items) { item in
                    timelineRow(item)
                }
            }
        }
    }

    private func timelineRow(_ item: ConfidentialTimelineItem) -> some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
            HStack(spacing: KoderaTokens.Space.s2) {
                Text(verbatim: senderLabel(for: item))
                    .koderaTextStyle(.caption)
                    .foregroundStyle(palette.ink2)

                if item.isOwn, let stateKey = deliveryStateKey(for: item.state) {
                    Text(LocalizedStringKey(stateKey))
                        .koderaTextStyle(.caption)
                        .foregroundStyle(item.state == .failed ? palette.badInk : palette.ink3)
                }
            }

            if item.state == .undecryptable || (item.text == nil && item.attachments.isEmpty) {
                Text("confidential.undecryptable")
                    .koderaTextStyle(.footnote)
                    .italic()
                    .foregroundStyle(palette.ink3)
            } else {
                if let text = item.text, !text.isEmpty {
                    Text(verbatim: text)
                        .koderaTextStyle(.body)
                        .foregroundStyle(palette.ink)
                        .fixedSize(horizontal: false, vertical: true)
                }
                ForEach(item.attachments) { file in
                    let formattedSize = ByteCountFormatter.string(
                        fromByteCount: Int64(file.sizeBytes),
                        countStyle: .file
                    )
                    Text(
                        verbatim: String.localizedStringWithFormat(
                            NSLocalizedString("confidential.attachment_protected", comment: ""),
                            file.filename,
                            formattedSize
                        )
                    )
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(palette.ink3)
                    .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
        .padding(.horizontal, KoderaTokens.Space.s3)
        .padding(.vertical, KoderaTokens.Space.s2)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous))
    }

    private var composerSection: some View {
        let enabled = model.surfaceState.isComposerEnabled && !model.isBusy
        let fieldShape = RoundedRectangle(cornerRadius: KoderaTokens.Radius.xl)
        return VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            if let errorKey = model.validationErrorKey {
                KBanner(Text(LocalizedStringKey(errorKey)), tone: .error)
            }

            if !model.stagedAttachments.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: KoderaTokens.Space.s2) {
                        ForEach(Array(model.stagedAttachments.enumerated()), id: \.element.id) { index, file in
                            HStack(spacing: KoderaTokens.Space.s1) {
                                KIcon(.lock, size: .sm)
                                    .foregroundStyle(palette.ink3)
                                Text(verbatim: file.filename)
                                    .koderaTextStyle(.monoCaption)
                                    .foregroundStyle(palette.ink)
                                KIconButton(.close, accessibilityLabel: Text("conversation.remove_attachment")) {
                                    model.removeStagedAttachment(at: index)
                                }
                            }
                            .padding(.leading, KoderaTokens.Space.s3)
                            .background(palette.muted, in: Capsule())
                        }
                    }
                }
            }

            HStack(alignment: .bottom, spacing: KoderaTokens.Space.s2) {
                TextField(
                    text: $model.composerText,
                    prompt: Text("confidential.composer_placeholder")
                        .foregroundColor(enabled ? palette.placeholder : palette.onDisabled),
                    axis: .vertical
                ) { EmptyView() }
                .foregroundStyle(enabled ? palette.ink : palette.onDisabled)
                .koderaTextStyle(.body)
                .lineLimit(1...KoderaTokens.Mobile.Composer.maxLines)
                .padding(.horizontal, KoderaTokens.Space.s3)
                .padding(.vertical, KoderaTokens.Space.s2)
                .frame(minHeight: KoderaTokens.Mobile.Composer.minHeight)
                .background(enabled ? palette.sunken : palette.disabled, in: fieldShape)
                .overlay {
                    fieldShape.strokeBorder(
                        enabled ? palette.borderInput : palette.borderSoft,
                        lineWidth: kodera.metrics.hairline(displayScale: displayScale)
                    )
                }
                .frame(minHeight: KoderaTokens.Mobile.HitTarget.minimum)
                .disabled(!enabled)
                .accessibilityLabel(Text("confidential.composer_label"))

                Button {
                    model.launchFencedTask {
                        _ = await model.sendEncryptedMessage()
                    }
                } label: {
                    KIcon(.send, size: .sm)
                        .foregroundStyle(model.canSend ? palette.onInverse : palette.onDisabled)
                        .frame(
                            width: KoderaTokens.Mobile.Composer.sendSize,
                            height: KoderaTokens.Mobile.Composer.sendSize
                        )
                        .background(model.canSend ? palette.action : palette.disabled, in: Circle())
                        .kHitTarget()
                }
                .buttonStyle(.plain)
                .disabled(!model.canSend)
                .accessibilityLabel(Text("confidential.send_action"))
            }
        }
        .padding(.horizontal, KoderaTokens.Space.s4)
        .padding(.vertical, KoderaTokens.Space.s2)
        .background(palette.surface)
    }

    private func senderLabel(for item: ConfidentialTimelineItem) -> String {
        if item.isOwn {
            return NSLocalizedString("confidential.sender_you", comment: "")
        }
        return String.localizedStringWithFormat(
            NSLocalizedString("confidential.sender_device", comment: ""),
            String(item.senderDeviceId.prefix(8))
        )
    }

    private func deliveryStateKey(for state: ConfidentialMessageDeliveryState) -> String? {
        switch state {
        case .sending: "confidential.state_sending"
        case .delivered: "confidential.state_delivered"
        case .unsaved: "confidential.state_unsaved"
        case .failed: "confidential.state_failed"
        case .undecryptable: nil
        }
    }
}

/// Clean refusal sheet for features unavailable on confidential channels (D-G5: calls and Pages).
struct ConfidentialUnsupportedSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    let reason: ConfidentialUnsupportedReason
    let channelName: String

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let copy = ConfidentialConversationModel.unsupportedCopyKeys(for: reason)
        KSheetContainer(title: NSLocalizedString(copy.title, comment: ""), onDismiss: { dismiss() }) {
            VStack(spacing: KoderaTokens.Space.s4) {
                KIcon(.lock, size: .xl)
                    .foregroundStyle(palette.warnInk)
                    .padding(KoderaTokens.Space.s4)
                    .background(palette.warnSoft, in: Circle())

                Text(verbatim: channelName)
                    .koderaTextStyle(.headline)
                    .foregroundStyle(palette.ink)

                Text(LocalizedStringKey(copy.message))
                    .koderaTextStyle(.body)
                    .foregroundStyle(palette.ink2)
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)

                KButton(Text("kit.sheet.close"), variant: .primary, fullWidth: true) { dismiss() }
            }
            .frame(maxWidth: .infinity)
        }
    }
}

/// Defense-in-depth fail-closed surface shown if `ChannelConversationView` ever encounters a
/// confidential channel directly, ensuring plaintext timeline and composer never render.
struct ConfidentialUnavailableFallbackView: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        ScrollView {
            KEmptyState(
                icon: .lock,
                title: Text("confidential.release_disabled_title"),
                message: Text("confidential.release_disabled_message")
            )
            .padding(.horizontal, KoderaTokens.Space.s4)
            .padding(.vertical, KoderaTokens.Space.s6)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(palette.page)
    }
}
