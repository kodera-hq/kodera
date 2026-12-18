import Foundation
import KoderaDomain

/// Strict plaintext, attachment, and timeline bounds enforced before sealing any confidential message.
public enum ConfidentialMessageBounds {
    /// Maximum UTF-16 code units in a confidential text message.
    public static let maxTextUTF16CodeUnits = 4_000
    /// Maximum UTF-8 byte length in a confidential text message.
    public static let maxTextUTF8Bytes = 65_472
    /// Maximum sealed attachments per confidential message.
    public static let maxAttachmentsPerMessage = 4
    /// AES-256-GCM authentication tag size in bytes (`16` bytes).
    public static let attachmentGcmTagBytes = 16
    /// Maximum plaintext size per sealed attachment: `25 MiB - 16 B` (`26_214_384` bytes).
    public static let maxAttachmentPlaintextBytes = 25 * 1024 * 1024 - attachmentGcmTagBytes
    /// Minimum ciphertext size for a non-empty AES-256-GCM sealed attachment: `1 B plaintext + 16 B GCM tag` (`17` bytes).
    public static let minAttachmentCiphertextBytes = 1 + attachmentGcmTagBytes
    /// Maximum ciphertext size for an AES-256-GCM sealed attachment: `maxAttachmentPlaintextBytes + 16 B GCM tag` (`26_214_400` bytes = `25 MiB`).
    public static let maxAttachmentCiphertextBytes = maxAttachmentPlaintextBytes + attachmentGcmTagBytes
    /// Maximum retained local history items per confidential conversation.
    public static let maxHistoryItems = 200
    public static let maxFilenameChars = 255
    public static let maxMimeChars = 127

    /// Validates raw UTF-16 code units for lone surrogates and the 4,000-unit cap.
    public static func validateUTF16Units(
        _ units: [UInt16]
    ) throws(ConfidentialMessageValidationError) {
        if units.count > maxTextUTF16CodeUnits {
            throw .textTooLongUTF16(actual: units.count, max: maxTextUTF16CodeUnits)
        }
        var index = 0
        while index < units.count {
            let unit = units[index]
            if (0xD800...0xDBFF).contains(unit) {
                let nextIndex = index + 1
                guard nextIndex < units.count, (0xDC00...0xDFFF).contains(units[nextIndex]) else {
                    throw .containsLoneSurrogate
                }
                index += 2
                continue
            }
            if (0xDC00...0xDFFF).contains(unit) {
                throw .containsLoneSurrogate
            }
            index += 1
        }
    }

    /// Validates message plaintext and staged attachment count BEFORE sealing.
    public static func validatePlaintext(
        _ text: String,
        attachmentsCount: Int = 0
    ) throws(ConfidentialMessageValidationError) {
        if attachmentsCount < 0 || attachmentsCount > maxAttachmentsPerMessage {
            throw .tooManyAttachments(actual: attachmentsCount, max: maxAttachmentsPerMessage)
        }
        let units = Array(text.utf16)
        try validateUTF16Units(units)
        let utf8Count = text.utf8.count
        if utf8Count > maxTextUTF8Bytes {
            throw .textTooLongUTF8(actual: utf8Count, max: maxTextUTF8Bytes)
        }
        let trimmedEmpty = text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        if trimmedEmpty && attachmentsCount == 0 {
            throw .emptyMessage
        }
    }

    /// Validates an attachment plaintext buffer and metadata BEFORE sealing.
    public static func validateAttachmentPlaintext(
        _ plaintext: Data,
        filename: String,
        mimeType: String
    ) throws(ConfidentialMessageValidationError) {
        if plaintext.isEmpty {
            throw .attachmentEmpty
        }
        if plaintext.count > maxAttachmentPlaintextBytes {
            throw .attachmentTooLarge(actual: plaintext.count, max: maxAttachmentPlaintextBytes)
        }
        let trimmedName = filename.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedName.isEmpty,
              trimmedName.utf16.count <= maxFilenameChars,
              !trimmedName.unicodeScalars.contains(where: { $0.value < 0x20 || $0.value == 0x7F }) else {
            throw .invalidAttachmentMetadata
        }
        let normalizedMime = mimeType.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard Self.isValidMimeType(normalizedMime) else {
            throw .invalidAttachmentMetadata
        }
    }

    private static func isValidMimeType(_ mime: String) -> Bool {
        guard !mime.isEmpty, mime.utf8.count <= maxMimeChars else { return false }
        let parts = mime.split(separator: "/", omittingEmptySubsequences: false)
        guard parts.count == 2, !parts[0].isEmpty, !parts[1].isEmpty else { return false }
        return parts.allSatisfy { segment in
            guard let first = segment.unicodeScalars.first,
                  (first.value >= 0x30 && first.value <= 0x39) || (first.value >= 0x61 && first.value <= 0x7A) else {
                return false
            }
            return segment.unicodeScalars.allSatisfy { scalar in
                let v = scalar.value
                return (v >= 0x30 && v <= 0x39)
                    || (v >= 0x61 && v <= 0x7A)
                    || [0x21, 0x23, 0x24, 0x26, 0x5E, 0x5F, 0x2E, 0x2B, 0x2D].contains(v)
            }
        }
    }
}

/// Typed validation errors enforced before sealing any confidential message or attachment.
public enum ConfidentialMessageValidationError: Error, Equatable, Sendable {
    case emptyMessage
    case textTooLongUTF16(actual: Int, max: Int)
    case textTooLongUTF8(actual: Int, max: Int)
    case containsLoneSurrogate
    case tooManyAttachments(actual: Int, max: Int)
    case attachmentEmpty
    case attachmentTooLarge(actual: Int, max: Int)
    case invalidAttachmentMetadata
}

/// Unsealed local file candidate staged in memory before sealing.
public struct ConfidentialStagedAttachment: Equatable, Identifiable, Sendable {
    public let id: String
    public let filename: String
    public let mimeType: String
    public let plaintext: Data

    public init(
        id: String = UUID().uuidString.lowercased(),
        filename: String,
        mimeType: String,
        plaintext: Data
    ) throws(ConfidentialMessageValidationError) {
        try ConfidentialMessageBounds.validateAttachmentPlaintext(
            plaintext,
            filename: filename,
            mimeType: mimeType
        )
        self.id = id
        self.filename = filename.trimmingCharacters(in: .whitespacesAndNewlines)
        self.mimeType = mimeType.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        self.plaintext = plaintext
    }
}

/// Opaque storage upload descriptor sent to blob storage for a sealed attachment.
/// Contains ZERO plaintext filename, ZERO plaintext MIME type, and ZERO key material.
/// Enforces the AES-256-GCM ciphertext invariant: `ciphertextBytes == plaintextBytes + 16`
/// (`minAttachmentCiphertextBytes = 17` bytes, `maxAttachmentCiphertextBytes = 26_214_400` bytes = `25 MiB`).
public struct ConfidentialSealedAttachmentStorageDescriptor: Equatable, Sendable {
    public static let opaqueContentType = "application/octet-stream"

    public let version: Int
    public let algorithm: String
    public let ciphertextSha256: String
    public let ciphertextBytes: Int
    public let contentType: String

    public init(
        version: Int,
        algorithm: String,
        ciphertextSha256: String,
        ciphertextBytes: Int,
        contentType: String = opaqueContentType
    ) throws(ConfidentialAttachmentSealingError) {
        guard version >= 1,
              !algorithm.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              ciphertextBytes >= ConfidentialMessageBounds.minAttachmentCiphertextBytes,
              ciphertextBytes <= ConfidentialMessageBounds.maxAttachmentCiphertextBytes,
              contentType == Self.opaqueContentType,
              Self.isLowercaseHexSha256(ciphertextSha256) else {
            throw .invalidStorageDescriptor
        }
        self.version = version
        self.algorithm = algorithm
        self.ciphertextSha256 = ciphertextSha256
        self.ciphertextBytes = ciphertextBytes
        self.contentType = contentType
    }

    private static func isLowercaseHexSha256(_ value: String) -> Bool {
        guard value.utf8.count == 64 else { return false }
        return value.utf8.allSatisfy { byte in
            (0x30...0x39).contains(byte) || (0x61...0x66).contains(byte)
        }
    }
}

/// Secret attachment descriptor transmitted strictly INSIDE the encrypted application payload.
/// Redacts key and IV from all string descriptions.
public struct ConfidentialSealedAttachmentSecretDescriptor: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    public let attachmentId: String
    public let attachmentRef: String
    public let keyBase64: String
    public let ivBase64: String
    public let originalFilename: String
    public let originalMimeType: String
    public let plaintextBytes: Int

    public init(
        attachmentId: String,
        attachmentRef: String,
        keyBase64: String,
        ivBase64: String,
        originalFilename: String,
        originalMimeType: String,
        plaintextBytes: Int
    ) throws(ConfidentialAttachmentSealingError) {
        guard TrustPolicy.canonicalNonNilUUID(attachmentId),
              !attachmentRef.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              !keyBase64.isEmpty,
              !ivBase64.isEmpty,
              plaintextBytes > 0,
              plaintextBytes <= ConfidentialMessageBounds.maxAttachmentPlaintextBytes else {
            throw .invalidSecretDescriptor
        }
        self.attachmentId = attachmentId
        self.attachmentRef = attachmentRef
        self.keyBase64 = keyBase64
        self.ivBase64 = ivBase64
        self.originalFilename = originalFilename
        self.originalMimeType = originalMimeType
        self.plaintextBytes = plaintextBytes
    }

    public var description: String {
        "ConfidentialSealedAttachmentSecretDescriptor(id: \(attachmentId), bytes: \(plaintextBytes), key: [redacted], iv: [redacted])"
    }

    public var debugDescription: String { description }
}

/// Complete sealed attachment output combining the opaque storage descriptor and the secret payload descriptor.
/// Enforces the AES-256-GCM invariant `storage.ciphertextBytes == secret.plaintextBytes + 16`.
public struct ConfidentialSealedAttachment: Equatable, Sendable {
    public let storage: ConfidentialSealedAttachmentStorageDescriptor
    public let secret: ConfidentialSealedAttachmentSecretDescriptor

    public init(
        storage: ConfidentialSealedAttachmentStorageDescriptor,
        secret: ConfidentialSealedAttachmentSecretDescriptor
    ) throws(ConfidentialAttachmentSealingError) {
        guard storage.ciphertextBytes == secret.plaintextBytes + ConfidentialMessageBounds.attachmentGcmTagBytes else {
            throw .invalidStorageDescriptor
        }
        self.storage = storage
        self.secret = secret
    }

    public var summary: ConfidentialAttachmentSummary {
        ConfidentialAttachmentSummary(
            id: secret.attachmentId,
            filename: secret.originalFilename,
            mimeType: secret.originalMimeType,
            sizeBytes: secret.plaintextBytes
        )
    }
}

/// Safe public display summary of a received or sent sealed attachment.
/// Never carries key material and never exposes unverified ciphertext for direct preview.
public struct ConfidentialAttachmentSummary: Equatable, Hashable, Identifiable, Sendable {
    public let id: String
    public let filename: String
    public let mimeType: String
    public let sizeBytes: Int

    public init(id: String, filename: String, mimeType: String, sizeBytes: Int) {
        self.id = id
        self.filename = filename
        self.mimeType = mimeType
        self.sizeBytes = max(0, sizeBytes)
    }
}

/// Typed failures from the sealed-attachment boundary. Plaintext fallback is never permitted.
public enum ConfidentialAttachmentSealingError: Error, Equatable, Sendable {
    case validation(ConfidentialMessageValidationError)
    case sealingUnavailable
    case invalidStorageDescriptor
    case invalidSecretDescriptor
    case uploadFailed
    case plaintextFallbackForbidden
}

/// Sealed attachment boundary for confidential channels.
/// Implementations MUST seal plaintext locally and upload only opaque `application/octet-stream`
/// ciphertext; they must NEVER fall back to ordinary plaintext attachment uploads.
public protocol ConfidentialAttachmentSealer: Sendable {
    func sealAndUpload(
        organisationId: String,
        channelId: String,
        roomId: String?,
        attachment: ConfidentialStagedAttachment
    ) async throws(ConfidentialAttachmentSealingError) -> ConfidentialSealedAttachment
}

/// Default fail-closed sealer used when no sealed-attachment engine is wired.
public struct FailClosedConfidentialAttachmentSealer: ConfidentialAttachmentSealer {
    public init() {}

    public func sealAndUpload(
        organisationId: String,
        channelId: String,
        roomId: String?,
        attachment: ConfidentialStagedAttachment
    ) async throws(ConfidentialAttachmentSealingError) -> ConfidentialSealedAttachment {
        _ = (organisationId, channelId, roomId)
        do throws(ConfidentialMessageValidationError) {
            try ConfidentialMessageBounds.validateAttachmentPlaintext(
                attachment.plaintext,
                filename: attachment.filename,
                mimeType: attachment.mimeType
            )
        } catch {
            throw .validation(error)
        }
        throw .sealingUnavailable
    }
}

/// Per-message delivery/decryption state in a confidential timeline.
public enum ConfidentialMessageDeliveryState: Equatable, Sendable {
    case sending
    case delivered
    /// Delivered to the server, but local durable save is still pending.
    case unsaved
    case failed
    /// Could not be decrypted on this device (rendered as an italicized notice; NEVER raw ciphertext).
    case undecryptable
}

/// One timeline row in a confidential conversation.
public struct ConfidentialTimelineItem: Equatable, Identifiable, Sendable {
    public let id: String
    public let sequence: UInt64?
    public let senderDeviceId: String
    public let isOwn: Bool
    public let state: ConfidentialMessageDeliveryState
    /// Strictly `nil` whenever `state == .undecryptable` so raw ciphertext can never render.
    public let text: String?
    /// Strictly empty whenever `state == .undecryptable`.
    public let attachments: [ConfidentialAttachmentSummary]
    public let timestampMs: Int64?

    public init(
        id: String,
        sequence: UInt64? = nil,
        senderDeviceId: String,
        isOwn: Bool,
        state: ConfidentialMessageDeliveryState,
        text: String?,
        attachments: [ConfidentialAttachmentSummary] = [],
        timestampMs: Int64? = nil
    ) {
        self.id = id
        self.sequence = sequence
        self.senderDeviceId = senderDeviceId
        self.isOwn = isOwn
        self.state = state
        if state == .undecryptable {
            self.text = nil
            self.attachments = []
        } else {
            self.text = text
            self.attachments = attachments
        }
        self.timestampMs = timestampMs
    }
}

/// Transient or actionable confidential room failures mapped to user-facing copy.
public enum ConfidentialRoomFailure: Error, Equatable, Sendable {
    case network
    case conflict
    case operationCap
    case forbidden
    case deviceUnavailable
    case notReady
    case rekeyRequired
    case restoreRequired
    case ineligible
    case unauthorised
    case channelMismatch
    case storage
    case generic

    public static func from(_ error: ConfidentialCoordinatorError) -> ConfidentialRoomFailure? {
        switch error {
        case .network: .network
        case .conflict: .conflict
        case .operationCap: .operationCap
        case .forbidden: .forbidden
        case .unauthorised: .unauthorised
        case .deviceUnavailable: .deviceUnavailable
        case .notReady: .notReady
        case .rekeyRequired: .rekeyRequired
        case .channelMismatch: .channelMismatch
        case .storage, .selfRevokedWipeFailed: .storage
        case .invalidInput, .protocolViolation, .authorityInvalidated: .generic
        case .relayDisabled, .serviceUnavailable, .signedOut, .signedOutNotWiped, .terminal:
            nil
        }
    }
}

/// Explicit surface states of a confidential channel (mirroring Web `ConfidentialChannelPanel`).
/// None of these states ever permits plaintext rendering or plaintext fallback.
public enum ConfidentialSurfaceState: Equatable, Sendable {
    /// Unconditionally active in Release builds while the confidential relay feature gate is closed.
    case releaseDisabled
    /// Feature gate is disabled in Debug/Staging builds.
    case featureDisabled
    /// Device holds encryption keys for this workspace but needs to be unlocked.
    case deviceLocked
    /// Device has no admitted encryption device yet; user must set one up in Security settings.
    case deviceSetupRequired
    /// Resolving the channel's confidential room and device identity.
    case resolving
    /// Confidential service is temporarily unavailable (`503`); shows Retry, never falls back to plaintext.
    case relayUnavailable(retryAfterSeconds: Int64?)
    /// Device is waiting to be admitted; shows copyable `ownDeviceId`, hides Create when `roomExists == true`.
    case awaitingKeys(ownDeviceId: String, roomExists: Bool)
    /// Fail-closed quarantine; never renders or transmits plaintext.
    case quarantined(reason: ConfidentialQuarantineReason)
    /// Permanent room stop (`reAdmissionRequired = 0x01`, `catchUpRequired = 0x02`):
    /// NO Retry button, composer hidden, read-only history preserved.
    case terminalStop(ConfidentialRoomTerminalStop)
    /// Clean refusal for unsupported features (Megolm legacy encryption, confidential calls, confidential Pages).
    case unsupportedFeature(ConfidentialUnsupportedReason)
    /// Encrypted session is ready; composer is disabled when `rekeyRequired == true`.
    case ready(verification: ConfidentialVerificationLevel, rekeyRequired: Bool)
    /// Recoverable error showing Retry while preserving read-only history.
    case transientFailure(ConfidentialRoomFailure)

    /// No confidential surface state ever admits plaintext.
    public var permitsPlaintext: Bool { false }

    public var boundaryState: ConfidentialBoundaryState {
        switch self {
        case .ready(verification: .verified, rekeyRequired: false):
            return .confidentialVerified
        case .ready(verification: .unverified, _),
             .ready(verification: .verified, rekeyRequired: true):
            return .confidentialUnverified
        case let .quarantined(reason):
            return .quarantined(reason)
        case .releaseDisabled,
             .featureDisabled,
             .deviceLocked,
             .deviceSetupRequired,
             .resolving,
             .relayUnavailable,
             .awaitingKeys,
             .terminalStop,
             .unsupportedFeature,
             .transientFailure:
            return .confidentialUnavailable
        }
    }

    /// Whether a Retry action is offered. Strictly `false` for terminal stops, quarantine, disabled, and unsupported states.
    public var showsRetryAction: Bool {
        switch self {
        case .relayUnavailable, .transientFailure:
            return true
        case let .awaitingKeys(_, roomExists):
            return roomExists
        case .releaseDisabled,
             .featureDisabled,
             .deviceLocked,
             .deviceSetupRequired,
             .resolving,
             .quarantined,
             .terminalStop,
             .unsupportedFeature,
             .ready:
            return false
        }
    }

    /// Whether the Create channel action is shown (hidden when `roomExists == true`).
    public var showsCreateRoomAction: Bool {
        if case let .awaitingKeys(_, roomExists) = self {
            return !roomExists
        }
        return false
    }

    /// Whether the encrypted composer is mounted. Strictly hidden on terminal stops and non-ready states.
    public var isComposerVisible: Bool {
        if case .ready = self {
            return true
        }
        return false
    }

    /// Whether the encrypted composer accepts sending. Disabled when `rekeyRequired == true`.
    public var isComposerEnabled: Bool {
        if case let .ready(_, rekeyRequired) = self {
            return !rekeyRequired
        }
        return false
    }

    /// Whether decrypted read-only history stays visible in this state.
    public var preservesReadOnlyHistory: Bool {
        switch self {
        case .ready, .terminalStop, .transientFailure:
            return true
        case .releaseDisabled,
             .featureDisabled,
             .deviceLocked,
             .deviceSetupRequired,
             .resolving,
             .relayUnavailable,
             .awaitingKeys,
             .quarantined,
             .unsupportedFeature:
            return false
        }
    }
}

/// Typed outcome of a mutating device management or verification action on a confidential conversation.
/// Preserves exact failures (`.forbidden`, `.rekeyRequired`, `.unauthorised`, `.conflict`, `.storage`, `.network`)
/// without stale error bleed across actions.
public enum ConfidentialDeviceActionResult: Equatable, Sendable {
    case succeeded(snapshot: ConfidentialConversationSnapshot, trustSnapshot: ConfidentialRoomTrustSnapshot?)
    /// Own device was revoked and local vault/trust state was torn down cleanly.
    case selfRevoked
    /// Own device was revoked on the server, coordinator is permanently locked, and local wipe failed.
    /// UI MUST still wipe in-memory decrypted messages, close the screen, and display the preserved failure.
    case selfRevokedWithWipeFailure(ConfidentialRoomFailure)
    case failed(ConfidentialRoomFailure, snapshot: ConfidentialConversationSnapshot?)

    /// Maps a `ConfidentialRelayCoordinator.revokeDevice` error into the exact UI action outcome,
    /// preserving `.selfRevokedWithWipeFailure(.storage)` when local vault/trust teardown failed
    /// after server-side self-revocation.
    public static func fromRevokeError(
        _ error: ConfidentialCoordinatorError
    ) -> ConfidentialDeviceActionResult {
        switch error {
        case .selfRevokedWipeFailed:
            return .selfRevokedWithWipeFailure(.storage)
        default:
            return .failed(ConfidentialRoomFailure.from(error) ?? .generic, snapshot: nil)
        }
    }
}

/// Immutable UI snapshot produced by a `ConfidentialConversationController`.
public struct ConfidentialConversationSnapshot: Equatable, Sendable {
    public let surfaceState: ConfidentialSurfaceState
    public let epoch: UInt64?
    public let roomId: String?
    public let ownDeviceId: String?
    public let items: [ConfidentialTimelineItem]
    public let isBusy: Bool
    /// Courtesy admin affordance flag (server always re-enforces authorization).
    public let canManageDevices: Bool
    /// `true` when any device in the room has `.keyChanged` or `.invalid` trust status.
    public let hasTrustWarning: Bool
    public let trustSnapshot: ConfidentialRoomTrustSnapshot?

    public init(
        surfaceState: ConfidentialSurfaceState,
        epoch: UInt64? = nil,
        roomId: String? = nil,
        ownDeviceId: String? = nil,
        items: [ConfidentialTimelineItem] = [],
        isBusy: Bool = false,
        canManageDevices: Bool = false,
        hasTrustWarning: Bool = false,
        trustSnapshot: ConfidentialRoomTrustSnapshot? = nil
    ) {
        self.surfaceState = surfaceState
        self.epoch = epoch
        self.roomId = roomId
        self.ownDeviceId = ownDeviceId
        if items.count > ConfidentialMessageBounds.maxHistoryItems {
            self.items = Array(items.suffix(ConfidentialMessageBounds.maxHistoryItems))
        } else {
            self.items = items
        }
        self.isBusy = isBusy
        self.canManageDevices = canManageDevices
        self.hasTrustWarning = hasTrustWarning || (trustSnapshot?.hasTrustWarning ?? false)
        self.trustSnapshot = trustSnapshot
    }
}

/// Async pure-Swift controller seam injected into `ConfidentialConversationModel` in DEBUG builds.
/// Keeps all confidential UI wiring decoupled from native FFI linkage (REL-10).
public protocol ConfidentialConversationController: Sendable {
    func loadInitialState() async -> ConfidentialConversationSnapshot
    func retry() async -> ConfidentialConversationSnapshot
    func unlockDevice() async -> ConfidentialConversationSnapshot
    func createRoom() async -> ConfidentialConversationSnapshot
    func sendMessage(
        text: String,
        attachments: [ConfidentialSealedAttachment]
    ) async -> ConfidentialConversationSnapshot
    func refreshDevices() async -> Result<ConfidentialRoomTrustSnapshot, ConfidentialRoomFailure>
    func addDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult
    func removeDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult
    func retireParticipant(targetDeviceId: String) async -> ConfidentialDeviceActionResult
    func rekeyRoom() async -> ConfidentialDeviceActionResult
    func revokeDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult
    func publishOwnVerificationBundle() async -> ConfidentialDeviceActionResult
    func pinDevice(targetDeviceId: String, expectedMasterKeyBase64: String) async -> ConfidentialDeviceActionResult
    func unpinDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult
    func close() async
}

public extension ConfidentialConversationController {
    func refreshDevices() async -> Result<ConfidentialRoomTrustSnapshot, ConfidentialRoomFailure> {
        .failure(.notReady)
    }

    func addDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult {
        _ = targetDeviceId
        return .failed(.notReady, snapshot: nil)
    }

    func removeDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult {
        _ = targetDeviceId
        return .failed(.notReady, snapshot: nil)
    }

    func retireParticipant(targetDeviceId: String) async -> ConfidentialDeviceActionResult {
        _ = targetDeviceId
        return .failed(.notReady, snapshot: nil)
    }

    func rekeyRoom() async -> ConfidentialDeviceActionResult {
        .failed(.notReady, snapshot: nil)
    }

    func revokeDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult {
        _ = targetDeviceId
        return .failed(.notReady, snapshot: nil)
    }

    func publishOwnVerificationBundle() async -> ConfidentialDeviceActionResult {
        .failed(.notReady, snapshot: nil)
    }

    func pinDevice(targetDeviceId: String, expectedMasterKeyBase64: String) async -> ConfidentialDeviceActionResult {
        _ = (targetDeviceId, expectedMasterKeyBase64)
        return .failed(.notReady, snapshot: nil)
    }

    func unpinDevice(targetDeviceId: String) async -> ConfidentialDeviceActionResult {
        _ = targetDeviceId
        return .failed(.notReady, snapshot: nil)
    }
}
