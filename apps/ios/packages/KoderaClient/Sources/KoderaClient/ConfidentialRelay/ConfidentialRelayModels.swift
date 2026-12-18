import Foundation

/// Known Core confidential problem URIs (`https://kodera.io/problems/*`).
public enum ConfidentialProblemType {
    public static let prefix = "https://kodera.io/problems/"
    public static let packageUnavailable = "https://kodera.io/problems/package-unavailable"
    public static let operationCap = "https://kodera.io/problems/operation-cap"
    public static let notFound = "https://kodera.io/problems/not-found"
    public static let conflict = "https://kodera.io/problems/conflict"
    public static let forbidden = "https://kodera.io/problems/forbidden"
    public static let serviceUnavailable = "https://kodera.io/problems/service-unavailable"
    public static let malformedRequest = "https://kodera.io/problems/malformed-request"
    public static let validationError = "https://kodera.io/problems/validation-error"
    public static let identityUnknown = "https://kodera.io/problems/identity-unknown"
}

/// Structured Core RFC 9457 `application/problem+json` response for confidential relay calls.
public struct ConfidentialProblem: Equatable, Sendable {
    public let type: String
    public let status: Int
    public let title: String?
    public let detail: String?
    public let requestId: String?
    public let retryAfterSeconds: Int64?
    public let nextVerificationRevision: UInt64?
    public let nextBackupEpoch: UInt64?
    public let idempotencyReplayed: Bool

    public init(
        type: String,
        status: Int,
        title: String? = nil,
        detail: String? = nil,
        requestId: String? = nil,
        retryAfterSeconds: Int64? = nil,
        nextVerificationRevision: UInt64? = nil,
        nextBackupEpoch: UInt64? = nil,
        idempotencyReplayed: Bool = false
    ) {
        self.type = type
        self.status = status
        self.title = title
        self.detail = detail
        self.requestId = requestId
        self.retryAfterSeconds = retryAfterSeconds
        self.nextVerificationRevision = nextVerificationRevision
        self.nextBackupEpoch = nextBackupEpoch
        self.idempotencyReplayed = idempotencyReplayed
    }
}

/// Typed failures from `ConfidentialRelayClient`.
public enum ConfidentialRelayError: Error, Equatable, Sendable {
    /// Feature gate is off (Release build or `KODERA_E2EE_RELAY_ENABLED != "true"`).
    case relayDisabled
    case invalidInput
    case payloadTooLarge
    case protocolViolation
    /// Structured Core `application/problem+json` response with validated `type` URI and headers.
    case problem(ConfidentialProblem)
    /// Non-problem HTTP status (e.g. generic proxy/edge 410 or 404). Never treated as a typed Kodera problem.
    case httpStatus(
        status: Int,
        retryAfterSeconds: Int64?,
        nextVerificationRevision: UInt64?,
        nextBackupEpoch: UInt64?
    )
    case signedOut
    case signedOutNotWiped
    case identityUnavailable
    case transport(TransportFailure)

    public var httpStatusCode: Int? {
        switch self {
        case let .problem(problem): return problem.status
        case let .httpStatus(status, _, _, _): return status
        default: return nil
        }
    }

    public var retryAfterSeconds: Int64? {
        switch self {
        case let .problem(problem): return problem.retryAfterSeconds
        case let .httpStatus(_, retryAfterSeconds, _, _): return retryAfterSeconds
        default: return nil
        }
    }
}

public struct ConfidentialRegisteredDevice: Equatable, Sendable {
    public let deviceId: String
    public let signingKey: Data
    public let signingKeyBase64: String
    public let idempotencyReplayed: Bool

    public init(deviceId: String, signingKey: Data, signingKeyBase64: String, idempotencyReplayed: Bool = false) {
        self.deviceId = deviceId
        self.signingKey = signingKey
        self.signingKeyBase64 = signingKeyBase64
        self.idempotencyReplayed = idempotencyReplayed
    }
}

public struct ConfidentialRevokedDevice: Equatable, Sendable {
    public let deviceId: String
    public let revoked: Bool
    public let idempotencyReplayed: Bool

    public init(deviceId: String, revoked: Bool, idempotencyReplayed: Bool = false) {
        self.deviceId = deviceId
        self.revoked = revoked
        self.idempotencyReplayed = idempotencyReplayed
    }
}

public struct ConfidentialPublishedKeyPackage: Equatable, Sendable {
    public let keyPackageId: String
    public let reference: Data
    public let expiresAt: String
    public let idempotencyReplayed: Bool

    public init(keyPackageId: String, reference: Data, expiresAt: String, idempotencyReplayed: Bool = false) {
        self.keyPackageId = keyPackageId
        self.reference = reference
        self.expiresAt = expiresAt
        self.idempotencyReplayed = idempotencyReplayed
    }
}

public struct ConfidentialRoomCreated: Equatable, Sendable {
    public let roomId: String
    public let algorithm: ConfidentialRelayAlgorithm
    public let epoch: UInt64
    public let deviceIds: [String]
    public let idempotencyReplayed: Bool

    public init(
        roomId: String,
        algorithm: ConfidentialRelayAlgorithm,
        epoch: UInt64,
        deviceIds: [String],
        idempotencyReplayed: Bool = false
    ) {
        self.roomId = roomId
        self.algorithm = algorithm
        self.epoch = epoch
        self.deviceIds = deviceIds
        self.idempotencyReplayed = idempotencyReplayed
    }
}

public struct ConfidentialKeyPackageClaim: Equatable, Sendable {
    public let keyPackageId: String
    public let deviceId: String
    public let publicKey: Data
    public let signingKeyBase64: String
    public let keyPackage: Data
    public let epoch: UInt64

    public init(
        keyPackageId: String,
        deviceId: String,
        publicKey: Data,
        signingKeyBase64: String,
        keyPackage: Data,
        epoch: UInt64
    ) {
        self.keyPackageId = keyPackageId
        self.deviceId = deviceId
        self.publicKey = publicKey
        self.signingKeyBase64 = signingKeyBase64
        self.keyPackage = keyPackage
        self.epoch = epoch
    }
}

public struct ConfidentialEpochCommitted: Equatable, Sendable {
    public let epoch: UInt64
    public let commitEnvelopeId: String
    public let commitSequence: UInt64
    public let headSequence: UInt64
    public let deviceIds: [String]?
    public let commitSha256: String

    public init(
        epoch: UInt64,
        commitEnvelopeId: String,
        commitSequence: UInt64,
        headSequence: UInt64,
        deviceIds: [String]? = nil,
        commitSha256: String
    ) {
        self.epoch = epoch
        self.commitEnvelopeId = commitEnvelopeId
        self.commitSequence = commitSequence
        self.headSequence = headSequence
        self.deviceIds = deviceIds
        self.commitSha256 = commitSha256
    }
}

public struct ConfidentialRetiredDevice: Equatable, Sendable {
    public let epoch: UInt64
    public let rekeyRequired: Bool
    public let deviceId: String?
    public let roomId: String?
    public let idempotencyReplayed: Bool

    public init(
        epoch: UInt64,
        rekeyRequired: Bool,
        deviceId: String? = nil,
        roomId: String? = nil,
        idempotencyReplayed: Bool = false
    ) {
        self.epoch = epoch
        self.rekeyRequired = rekeyRequired
        self.deviceId = deviceId
        self.roomId = roomId
        self.idempotencyReplayed = idempotencyReplayed
    }
}

public struct ConfidentialEnvelopeAccepted: Equatable, Sendable {
    public let envelopeId: String
    public let sequence: UInt64
    public let epoch: UInt64
    public let idempotencyReplayed: Bool

    public init(envelopeId: String, sequence: UInt64, epoch: UInt64, idempotencyReplayed: Bool = false) {
        self.envelopeId = envelopeId
        self.sequence = sequence
        self.epoch = epoch
        self.idempotencyReplayed = idempotencyReplayed
    }
}

public struct ConfidentialRosterEntry: Equatable, Sendable {
    public let deviceId: String
    public let publicKey: Data
    public let signingKeyBase64: String

    public init(deviceId: String, publicKey: Data, signingKeyBase64: String) {
        self.deviceId = deviceId
        self.publicKey = publicKey
        self.signingKeyBase64 = signingKeyBase64
    }
}

public enum ConfidentialEnvelopeKind: String, Equatable, Sendable {
    case application
    case commit
    case welcome
}

public struct ConfidentialRelayEnvelope: Equatable, Sendable {
    public let id: String
    public let kind: ConfidentialEnvelopeKind
    public let epoch: UInt64
    public let sequence: UInt64
    public let senderDeviceId: String
    public let ciphertext: Data
    public let roster: [ConfidentialRosterEntry]?

    public init(
        id: String,
        kind: ConfidentialEnvelopeKind,
        epoch: UInt64,
        sequence: UInt64,
        senderDeviceId: String,
        ciphertext: Data,
        roster: [ConfidentialRosterEntry]? = nil
    ) {
        self.id = id
        self.kind = kind
        self.epoch = epoch
        self.sequence = sequence
        self.senderDeviceId = senderDeviceId
        self.ciphertext = ciphertext
        self.roster = roster
    }
}

public struct ConfidentialEnvelopePage: Equatable, Sendable {
    public let roomId: String
    public let epoch: UInt64
    public let rekeyRequired: Bool
    public let hasMore: Bool
    public let nextAfter: UInt64
    public let devices: [ConfidentialRosterEntry]
    public let envelopes: [ConfidentialRelayEnvelope]

    public init(
        roomId: String,
        epoch: UInt64,
        rekeyRequired: Bool,
        hasMore: Bool,
        nextAfter: UInt64,
        devices: [ConfidentialRosterEntry],
        envelopes: [ConfidentialRelayEnvelope]
    ) {
        self.roomId = roomId
        self.epoch = epoch
        self.rekeyRequired = rekeyRequired
        self.hasMore = hasMore
        self.nextAfter = nextAfter
        self.devices = devices
        self.envelopes = envelopes
    }
}

public enum ConfidentialOperationKind: String, Equatable, Sendable {
    case commit
    case claim
}

public enum ConfidentialRecordedOperationName: String, Equatable, Sendable {
    case commitEpoch = "commit-epoch"
    case claimKeyPackage = "claim-key-package"

    public var kind: ConfidentialOperationKind {
        switch self {
        case .commitEpoch: return .commit
        case .claimKeyPackage: return .claim
        }
    }
}

/// Core's durable answer about one signed commit or claim of this device.
public enum ConfidentialOperationOutcome: Equatable, Sendable {
    case acceptedCommit(
        requestEpoch: UInt64,
        roomEpoch: UInt64,
        epoch: UInt64,
        commitSequence: UInt64,
        commitSha256: String
    )
    case acceptedClaim(
        requestEpoch: UInt64,
        roomEpoch: UInt64,
        epoch: UInt64,
        targetDeviceId: String,
        keyPackageId: String
    )
    /// Recorded refusal (HTTP status in `400...499`, never `429`).
    case refused(
        operation: ConfidentialOperationKind,
        requestEpoch: UInt64,
        roomEpoch: UInt64,
        status: Int
    )
    /// Derived supersession (valid only when `roomEpoch > requestEpoch`).
    case superseded(
        operation: ConfidentialOperationKind,
        requestEpoch: UInt64,
        roomEpoch: UInt64
    )
    /// Core's uniform 404: nothing is known about these bytes; decides nothing.
    case unknown(operation: ConfidentialOperationKind, requestEpoch: UInt64)
}

public struct ConfidentialDiscoveredVerificationBundle: Equatable, Sendable {
    public let deviceId: String
    public let revision: UInt64
    public let masterKeyBase64: String
    public let selfSigningKeyBase64: String
    public let crossSigningSignatureBase64: String
    public let deviceSignatureBase64: String
    public let signatureBase64: String
    public let signingKeyBase64: String
    public let membershipId: String

    public init(
        deviceId: String,
        revision: UInt64,
        masterKeyBase64: String,
        selfSigningKeyBase64: String,
        crossSigningSignatureBase64: String,
        deviceSignatureBase64: String,
        signatureBase64: String,
        signingKeyBase64: String,
        membershipId: String
    ) {
        self.deviceId = deviceId
        self.revision = revision
        self.masterKeyBase64 = masterKeyBase64
        self.selfSigningKeyBase64 = selfSigningKeyBase64
        self.crossSigningSignatureBase64 = crossSigningSignatureBase64
        self.deviceSignatureBase64 = deviceSignatureBase64
        self.signatureBase64 = signatureBase64
        self.signingKeyBase64 = signingKeyBase64
        self.membershipId = membershipId
    }
}

public struct ConfidentialRoomDiscovery: Equatable, Sendable {
    public let roomId: String
    public let channelId: String
    public let epoch: UInt64
    public let algorithm: ConfidentialRelayAlgorithm
    public let rekeyRequired: Bool
    public let deviceIds: [String]
    public let commitSequence: UInt64
    public let commitDigest: String
    public let acceptedAt: String
    public let verificationBundles: [ConfidentialDiscoveredVerificationBundle]

    public init(
        roomId: String,
        channelId: String,
        epoch: UInt64,
        algorithm: ConfidentialRelayAlgorithm,
        rekeyRequired: Bool,
        deviceIds: [String],
        commitSequence: UInt64,
        commitDigest: String,
        acceptedAt: String,
        verificationBundles: [ConfidentialDiscoveredVerificationBundle]
    ) {
        self.roomId = roomId
        self.channelId = channelId
        self.epoch = epoch
        self.algorithm = algorithm
        self.rekeyRequired = rekeyRequired
        self.deviceIds = deviceIds
        self.commitSequence = commitSequence
        self.commitDigest = commitDigest
        self.acceptedAt = acceptedAt
        self.verificationBundles = verificationBundles
    }
}

public struct ConfidentialPublishedVerificationBundle: Equatable, Sendable {
    public let deviceId: String
    public let revision: UInt64
    public let idempotencyReplayed: Bool

    public init(deviceId: String, revision: UInt64, idempotencyReplayed: Bool = false) {
        self.deviceId = deviceId
        self.revision = revision
        self.idempotencyReplayed = idempotencyReplayed
    }
}

public struct ConfidentialKeyBackupMetadata: Equatable, Sendable {
    public let backupEpoch: UInt64
    public let kdfKind: String
    public let iterations: UInt32
    public let capsuleSha256: String
    public let sourceDeviceId: String
    public let publishedAt: String
    public let idempotencyReplayed: Bool

    public init(
        backupEpoch: UInt64,
        kdfKind: String,
        iterations: UInt32,
        capsuleSha256: String,
        sourceDeviceId: String,
        publishedAt: String,
        idempotencyReplayed: Bool = false
    ) {
        self.backupEpoch = backupEpoch
        self.kdfKind = kdfKind
        self.iterations = iterations
        self.capsuleSha256 = capsuleSha256
        self.sourceDeviceId = sourceDeviceId
        self.publishedAt = publishedAt
        self.idempotencyReplayed = idempotencyReplayed
    }
}

public struct ConfidentialKeyBackup: Equatable, Sendable {
    public let metadata: ConfidentialKeyBackupMetadata
    public let capsule: Data

    public init(metadata: ConfidentialKeyBackupMetadata, capsule: Data) {
        self.metadata = metadata
        self.capsule = capsule
    }
}

public struct ConfidentialDiscardedKeyBackup: Equatable, Sendable {
    public let nextBackupEpoch: UInt64?

    public init(nextBackupEpoch: UInt64?) {
        self.nextBackupEpoch = nextBackupEpoch
    }
}
