import Darwin
import Foundation
import KoderaClient
import KoderaDomain

/// Typed failures for G-10 KVKB1 key backup sealing, publication, deletion, and fenced restore.
///
/// Strictly separates `authenticationFailed` (AEAD tag mismatch — user re-enters passphrase or
/// recovery key) from structural/binding errors and `DEC-4` fencing refusals.
public enum ConfidentialKeyBackupError: Error, Equatable, Sendable {
    case relayDisabled
    case authorityInvalidated
    case vaultAlreadyExists
    case staleOwnerTombstone
    case scopeMismatch
    case restoreRequired
    /// AEAD authentication tag mismatch: the passphrase or recovery key did not unlock this backup.
    case authenticationFailed
    // Structural & binding errors (never conflated with authenticationFailed)
    case capsuleBounds
    case invalidMagic
    case invalidHeader
    case invalidPrincipal
    case invalidEpoch
    case invalidKdfParameters
    case kdfKindMismatch(expected: ConfidentialKvkb1KdfKind, supplied: ConfidentialKvkb1KdfKind)
    case invalidEncoding
    case ciphertextTooShort
    case organisationMismatch
    case accountMismatch
    case backupEpochMismatch
    // Relay & storage outcomes
    case noPendingBackup
    case conflict(nextBackupEpoch: UInt64?)
    case notFound
    case forbidden
    case deviceNotAdmitted
    case serviceUnavailable(retryAfterSeconds: Int64?)
    case network
    case signedOut
    case signedOutNotWiped
    case protocolViolation
    case storage(ConfidentialVaultError)

    public static func from(_ error: Kvkb1Error) -> ConfidentialKeyBackupError {
        switch error {
        case .capsuleBounds: return .capsuleBounds
        case .invalidMagic: return .invalidMagic
        case .invalidHeader: return .invalidHeader
        case .invalidPrincipal: return .invalidPrincipal
        case .invalidEpoch: return .invalidEpoch
        case .invalidKdfParameters: return .invalidKdfParameters
        case .invalidEncoding: return .invalidEncoding
        case .ciphertextTooShort: return .ciphertextTooShort
        case .organisationMismatch: return .organisationMismatch
        case .accountMismatch: return .accountMismatch
        case .epochMismatch: return .backupEpochMismatch
        case .authenticationFailed: return .authenticationFailed
        }
    }

    public static func from(_ error: ConfidentialRelayError) -> ConfidentialKeyBackupError {
        switch error {
        case .relayDisabled:
            return .relayDisabled
        case .invalidInput:
            return .invalidEncoding
        case .payloadTooLarge:
            return .capsuleBounds
        case .protocolViolation:
            return .protocolViolation
        case .signedOut:
            return .signedOut
        case .signedOutNotWiped:
            return .signedOutNotWiped
        case .identityUnavailable, .transport:
            return .network
        case let .problem(problem):
            switch problem.status {
            case 401:
                return .signedOut
            case 404:
                return .notFound
            case 403:
                return .forbidden
            case 409:
                return .conflict(nextBackupEpoch: problem.nextBackupEpoch)
            case 429, 500...599:
                return .serviceUnavailable(retryAfterSeconds: problem.retryAfterSeconds)
            default:
                return .protocolViolation
            }
        case let .httpStatus(status, retryAfterSeconds, _, nextBackupEpoch):
            switch status {
            case 401:
                return .signedOut
            case 404:
                return .notFound
            case 403:
                return .forbidden
            case 409:
                return .conflict(nextBackupEpoch: nextBackupEpoch)
            case 429, 500...599:
                return .serviceUnavailable(retryAfterSeconds: retryAfterSeconds)
            default:
                return .protocolViolation
            }
        }
    }
}

public enum ConfidentialKvkb1KdfKind: String, Equatable, Sendable {
    case recoveryKey = "recovery-key"
    case passphrase = "passphrase"
}

public enum ConfidentialKvkb1KdfSelection: Equatable, Sendable {
    case recoveryKey
    case passphrase(iterations: UInt32, salt: Data)

    public var kind: ConfidentialKvkb1KdfKind {
        switch self {
        case .recoveryKey: return .recoveryKey
        case .passphrase: return .passphrase
        }
    }

    public var iterations: UInt32 {
        switch self {
        case .recoveryKey: return 0
        case let .passphrase(iterations, _): return iterations
        }
    }
}

public enum ConfidentialBackupSource: Equatable, Sendable {
    /// Core relay server backup (strict `42...262_144` byte cap).
    case relay
    /// User-imported `.kvkb` file backup (strict `42...(20 MiB + 4096)` byte cap).
    case file

    public var maxCapsuleBytes: Int {
        switch self {
        case .relay: return Kvkb1.maxRelayCapsuleBytes
        case .file: return Kvkb1.maxFileCapsuleBytes
        }
    }
}

public struct ConfidentialBackupScope: Equatable, Sendable {
    public let organisationId: String
    public let accountId: String
    public let membershipId: String
    public let deviceId: String?

    public init(
        organisationId: String,
        accountId: String,
        membershipId: String,
        deviceId: String? = nil
    ) {
        self.organisationId = organisationId
        self.accountId = accountId
        self.membershipId = membershipId
        self.deviceId = deviceId
    }
}

/// Untrusted KVKB1 metadata validated strictly before host PBKDF2 ever runs.
public struct ConfidentialKvkb1InspectedHeader: Equatable, Sendable {
    public let organisationId: String
    public let accountId: String
    public let backupEpoch: UInt64
    public let kdfKind: ConfidentialKvkb1KdfKind
    public let iterations: UInt32
    public let salt: Data

    public init(
        organisationId: String,
        accountId: String,
        backupEpoch: UInt64,
        kdfKind: ConfidentialKvkb1KdfKind,
        iterations: UInt32,
        salt: Data
    ) {
        self.organisationId = organisationId
        self.accountId = accountId
        self.backupEpoch = backupEpoch
        self.kdfKind = kdfKind
        self.iterations = iterations
        self.salt = salt
    }
}

/// Sealed opaque KVKB1 backup capsule bound to a specific backup epoch.
public struct ConfidentialSealedBackup: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    public let capsule: Data
    public let capsuleSha256: String
    public let backupEpoch: UInt64
    public let kdfKind: ConfidentialKvkb1KdfKind
    public let iterations: UInt32

    public init(
        capsule: Data,
        capsuleSha256: String,
        backupEpoch: UInt64,
        kdfKind: ConfidentialKvkb1KdfKind,
        iterations: UInt32
    ) {
        self.capsule = capsule
        self.capsuleSha256 = capsuleSha256
        self.backupEpoch = backupEpoch
        self.kdfKind = kdfKind
        self.iterations = iterations
    }

    public var description: String {
        "ConfidentialSealedBackup(epoch: \(backupEpoch), kind: \(kdfKind.rawValue), sha256: \(capsuleSha256.prefix(12))…)"
    }

    public var debugDescription: String { description }
}

/// Authenticated device records opened in memory and ready for DEC-4 fencing + atomic vault commit.
public struct ConfidentialRestoredIdentity: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public let organisationId: String
    public let accountId: String
    public let deviceId: String
    public let membershipId: String
    public let kmve1Envelope: Data
    public let deviceCheckpoint: Data
    public let deviceHttpRecord: Data?
    public let hostGeneration: UInt64
    public let nativeGeneration: UInt64

    public init(
        organisationId: String,
        accountId: String,
        deviceId: String,
        membershipId: String,
        kmve1Envelope: Data,
        deviceCheckpoint: Data,
        deviceHttpRecord: Data?,
        hostGeneration: UInt64,
        nativeGeneration: UInt64 = 1
    ) {
        self.organisationId = organisationId
        self.accountId = accountId
        self.deviceId = deviceId
        self.membershipId = membershipId
        self.kmve1Envelope = kmve1Envelope
        self.deviceCheckpoint = deviceCheckpoint
        self.deviceHttpRecord = deviceHttpRecord
        self.hostGeneration = hostGeneration
        self.nativeGeneration = nativeGeneration
    }

    public var description: String {
        "ConfidentialRestoredIdentity(deviceId: \(deviceId), hostGen: \(hostGeneration), nativeGen: \(nativeGeneration), records: [redacted])"
    }

    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: []) }
}

/// Secret input supplied by the user for restoring a backup capsule.
public enum ConfidentialRestoreSecretInput: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    case recoveryKey(String)
    case passphrase(String)

    public var expectedKdfKind: ConfidentialKvkb1KdfKind {
        switch self {
        case .recoveryKey: return .recoveryKey
        case .passphrase: return .passphrase
        }
    }

    public var description: String { "[redacted]" }
    public var debugDescription: String { "[redacted]" }
    public var customMirror: Mirror { Mirror(self, children: []) }
}

/// Secret material used when automatically re-sealing after a `409 X-Kodera-Next-Backup-Epoch` conflict.
public enum ConfidentialResealSecret: Sendable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    case recoveryKey(ConfidentialSecretBytes)
    case passphrase(String, iterations: UInt32)

    public var description: String { "[redacted]" }
    public var debugDescription: String { "[redacted]" }
    public var customMirror: Mirror { Mirror(self, children: []) }
}

/// Result of sealing a new backup capsule prior to server publication or export.
public struct ConfidentialPreparedBackup: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public let sealed: ConfidentialSealedBackup
    public let idempotencyKey: String
    /// Populated once only for recovery-key mode; `nil` for passphrase mode.
    public let formattedRecoveryKey: String?

    public init(
        sealed: ConfidentialSealedBackup,
        idempotencyKey: String,
        formattedRecoveryKey: String? = nil
    ) {
        self.sealed = sealed
        self.idempotencyKey = idempotencyKey
        self.formattedRecoveryKey = formattedRecoveryKey
    }

    public var description: String {
        "ConfidentialPreparedBackup(epoch: \(sealed.backupEpoch), key: \(idempotencyKey), recoveryKey: [redacted])"
    }

    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: []) }
}

/// Relay HTTP boundary for key backup operations, conformed by `ConfidentialRelayClient`.
public protocol ConfidentialKeyBackupRelay: Sendable {
    func getKeyBackup(
        organisationId: String
    ) async throws(ConfidentialRelayError) -> ConfidentialKeyBackup

    func publishKeyBackup(
        organisationId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialKeyBackupMetadata

    func deleteKeyBackup(
        organisationId: String
    ) async throws(ConfidentialRelayError) -> ConfidentialDiscardedKeyBackup
}

extension ConfidentialRelayClient: ConfidentialKeyBackupRelay {}

/// Pure-Swift engine protocol for KVKB1 header inspection, mobile sealing, publish signing, and fenced restore.
public protocol ConfidentialKeyBackupEngine: Sendable {
    /// Validates untrusted header metadata and principal/epoch bounds BEFORE host PBKDF2 runs.
    func inspectHeader(
        capsule: Data,
        expectedOrganisationId: String,
        expectedAccountId: String,
        expectedEpoch: UInt64?,
        source: ConfidentialBackupSource
    ) throws(ConfidentialKeyBackupError) -> ConfidentialKvkb1InspectedHeader

    /// Seals the current device backup with a pre-hardened 32-byte secret (enforcing `backupEpoch <= UInt32.max`).
    func sealMobileBackup(
        secret32: ConfidentialSecretBytes,
        kdf: ConfidentialKvkb1KdfSelection,
        backupEpoch: UInt64
    ) throws(ConfidentialKeyBackupError) -> ConfidentialSealedBackup

    /// Produces the canonical verbatim signed UTF-8 JSON body for `publish-key-backup`.
    func signPublishKeyBackup(
        capsule: Data,
        capsuleSha256Hex: String,
        backupEpoch: UInt64
    ) throws(ConfidentialKeyBackupError) -> Data

    /// Authenticates and decrypts `capsule` in memory ONLY (zero vault write, zero device activation)
    /// so DEC-4 prior-incarnation fencing runs strictly AFTER authentication succeeds.
    func openMobileBackup(
        capsule: Data,
        secret32: ConfidentialSecretBytes,
        expectedOrganisationId: String,
        expectedAccountId: String
    ) throws(ConfidentialKeyBackupError) -> ConfidentialRestoredIdentity

    /// Finalizes a previously authenticated restore ONLY once `priorIncarnationFenced == true`.
    func finalizeFencedRestore(
        _ restored: ConfidentialRestoredIdentity,
        priorIncarnationFenced: Bool
    ) throws(ConfidentialKeyBackupError) -> ConfidentialRestoredIdentity
}

public extension ConfidentialKeyBackupEngine {
    func inspectHeader(
        capsule: Data,
        expectedOrganisationId: String,
        expectedAccountId: String,
        expectedEpoch: UInt64?
    ) throws(ConfidentialKeyBackupError) -> ConfidentialKvkb1InspectedHeader {
        try inspectHeader(
            capsule: capsule,
            expectedOrganisationId: expectedOrganisationId,
            expectedAccountId: expectedAccountId,
            expectedEpoch: expectedEpoch,
            source: .relay
        )
    }

    func finalizeFencedRestore(
        _ restored: ConfidentialRestoredIdentity,
        priorIncarnationFenced: Bool
    ) throws(ConfidentialKeyBackupError) -> ConfidentialRestoredIdentity {
        guard priorIncarnationFenced else { throw .restoreRequired }
        return restored
    }
}

/// Authoritative DEC-4 prior-incarnation fence receipt binding the exact fenced device & membership.
public struct ConfidentialPriorIncarnationFenceReceipt: Equatable, Sendable {
    public let organisationId: String
    public let accountId: String
    public let deviceId: String
    public let membershipId: String
    public let fenced: Bool

    public init(
        organisationId: String,
        accountId: String,
        deviceId: String,
        membershipId: String,
        fenced: Bool
    ) {
        self.organisationId = organisationId
        self.accountId = accountId
        self.deviceId = deviceId
        self.membershipId = membershipId
        self.fenced = fenced
    }
}

/// Authoritative DEC-4 prior-incarnation fence boundary.
///
/// Invoked strictly AFTER the backup capsule has been authenticated/decrypted in memory, receiving
/// the authenticated non-nil `deviceId` and `membershipId`. Returning `fenced == false`, mismatching
/// any principal/device/membership binding, or throwing causes fail-closed `.restoreRequired` with
/// zero vault mutations.
public protocol ConfidentialPriorIncarnationFence: Sendable {
    func establishPriorIncarnationFence(
        organisationId: String,
        accountId: String,
        deviceId: String,
        membershipId: String,
        backupEpoch: UInt64
    ) async throws(ConfidentialKeyBackupError) -> ConfidentialPriorIncarnationFenceReceipt
}

/// Pure-Swift pre-PBKDF2 header inspector backed directly by `KoderaDomain.Kvkb1`.
public enum Kvkb1HeaderInspector: Sendable {
    public static func inspect(
        capsule: Data,
        expectedOrganisationId: String,
        expectedAccountId: String,
        expectedEpoch: UInt64?,
        source: ConfidentialBackupSource
    ) throws(ConfidentialKeyBackupError) -> ConfidentialKvkb1InspectedHeader {
        let parsed: ParsedKvkb1Header
        do {
            parsed = try Kvkb1.inspectKvkb1Header(
                capsule,
                expectedOrganisationId: expectedOrganisationId,
                expectedAccountId: expectedAccountId,
                expectedEpoch: expectedEpoch,
                maxCapsuleBytes: source.maxCapsuleBytes,
                requireCanonicalUUIDs: true
            )
        } catch {
            throw .from(error)
        }
        guard let kind = ConfidentialKvkb1KdfKind(rawValue: parsed.kdfKind) else {
            throw .invalidKdfParameters
        }
        return ConfidentialKvkb1InspectedHeader(
            organisationId: parsed.context.organisationId,
            accountId: parsed.context.accountId,
            backupEpoch: parsed.context.backupEpoch,
            kdfKind: kind,
            iterations: parsed.iterations,
            salt: parsed.salt
        )
    }
}

/// Coordinates G-10 KVKB1 key backup sealing, idempotent server publish/rotation, deletion,
/// and DEC-4 fenced identity restore across G-05 `ConfidentialPbkdf2` + `AtomicConfidentialVaultStore`
/// and G-06 `ConfidentialRelayClient`.
public actor ConfidentialKeyBackupCoordinator {
    public typealias Pbkdf2Deriver = @Sendable (String, Data, Int) throws(ConfidentialVaultError) -> ConfidentialSecretBytes
    public typealias RandomBytesGenerator = @Sendable (Int) -> Data
    public typealias IdempotencyKeyGenerator = @Sendable () -> String
    public typealias TombstoneChecker = @Sendable () -> Bool

    private struct PendingPublish: Sendable {
        let sealed: ConfidentialSealedBackup
        let idempotencyKey: String
        let rotatedFromIdempotencyKey: String?
    }

    public nonisolated let scope: ConfidentialBackupScope
    public nonisolated let store: AtomicConfidentialVaultStore
    public nonisolated let authority: ConfidentialAuthorityToken
    public nonisolated let featureGate: ConfidentialRelayFeatureGate

    private let relay: any ConfidentialKeyBackupRelay
    private let engine: any ConfidentialKeyBackupEngine
    private let fence: any ConfidentialPriorIncarnationFence
    private let pbkdf2Derive: Pbkdf2Deriver
    private let generateRandomBytes: RandomBytesGenerator
    private let generateIdempotencyKey: IdempotencyKeyGenerator
    private let staleOwnerTombstonePresent: TombstoneChecker

    public private(set) var backupEpoch: UInt64
    public private(set) var lastPublishedMetadata: ConfidentialKeyBackupMetadata?
    private var pendingPublish: PendingPublish?

    /// Non-empty sentinel persisted in `httpRecord` when a generation-1 restored device carries
    /// no pending HTTP record yet (`AtomicConfidentialVaultStore` requires non-empty `httpRecord`).
    public static let emptyDeviceHttpRecordSentinel = Data("{}".utf8)

    public init(
        scope: ConfidentialBackupScope,
        store: AtomicConfidentialVaultStore,
        authority: ConfidentialAuthorityToken,
        relay: any ConfidentialKeyBackupRelay,
        engine: any ConfidentialKeyBackupEngine,
        fence: any ConfidentialPriorIncarnationFence,
        featureGate: ConfidentialRelayFeatureGate = ConfidentialRelayFeatureGate(),
        initialBackupEpoch: UInt64 = 1,
        pbkdf2Derive: @escaping Pbkdf2Deriver = ConfidentialKeyBackupCoordinator.defaultPbkdf2Derive,
        generateRandomBytes: @escaping RandomBytesGenerator = ConfidentialKeyBackupCoordinator.defaultRandomBytes,
        generateIdempotencyKey: @escaping IdempotencyKeyGenerator = { UUID().uuidString.lowercased() },
        staleOwnerTombstonePresent: @escaping TombstoneChecker = { true }
    ) {
        self.scope = scope
        self.store = store
        self.authority = authority
        self.relay = relay
        self.engine = engine
        self.fence = fence
        #if DEBUG
        self.featureGate = featureGate
        #else
        _ = featureGate
        self.featureGate = .disabled
        #endif
        self.backupEpoch = max(1, initialBackupEpoch)
        self.pbkdf2Derive = pbkdf2Derive
        self.generateRandomBytes = generateRandomBytes
        self.generateIdempotencyKey = generateIdempotencyKey
        self.staleOwnerTombstonePresent = staleOwnerTombstonePresent
    }

    public static func defaultPbkdf2Derive(
        passphrase: String,
        salt: Data,
        iterations: Int
    ) throws(ConfidentialVaultError) -> ConfidentialSecretBytes {
        do {
            return try ConfidentialPbkdf2.derive(
                passphrase: passphrase,
                salt: salt,
                iterations: iterations,
                derivedKeyLength: 32
            )
        } catch let error as ConfidentialVaultError {
            throw error
        } catch {
            throw .hostCipherUnavailable
        }
    }

    public static func defaultRandomBytes(_ count: Int) -> Data {
        var rng = SystemRandomNumberGenerator()
        return Data((0..<count).map { _ in UInt8.random(in: .min ... .max, using: &rng) })
    }

    /// Current pending `Idempotency-Key` UUID if a sealed capsule awaits publication.
    public var pendingIdempotencyKey: String? { pendingPublish?.idempotencyKey }

    /// Current pending sealed backup metadata if a sealed capsule awaits publication.
    public var pendingSealedBackup: ConfidentialSealedBackup? { pendingPublish?.sealed }

    /// Current pending `(idempotencyKey, rotatedFromIdempotencyKey, capsule)` snapshot for
    /// synchronizing UI export/reseal state. `rotatedFromIdempotencyKey` is non-nil ONLY when this
    /// pending capsule was created by a 409 auto-reseal from that exact prior `Idempotency-Key`.
    public func currentPendingSnapshot() -> (idempotencyKey: String, rotatedFromIdempotencyKey: String?, capsule: Data)? {
        guard let pending = pendingPublish else { return nil }
        return (
            idempotencyKey: pending.idempotencyKey,
            rotatedFromIdempotencyKey: pending.rotatedFromIdempotencyKey,
            capsule: pending.sealed.capsule
        )
    }

    /// Explicitly discards any un-published sealed capsule in memory.
    /// When `expectedKey` is provided, discards ONLY if the pending backup matches that exact `Idempotency-Key`.
    public func discardPendingBackup(matchingIdempotencyKey expectedKey: String? = nil) {
        if let expectedKey {
            guard pendingPublish?.idempotencyKey == expectedKey else { return }
        }
        pendingPublish = nil
    }

    // MARK: - Server Backup Inspection

    /// Fetches the current server backup for `scope.organisationId`, returning `nil` on HTTP 404.
    public func fetchServerBackup() async throws(ConfidentialKeyBackupError) -> ConfidentialKeyBackup? {
        try requireGateAuthorityAndScope()
        do {
            let backup = try await relay.getKeyBackup(organisationId: scope.organisationId)
            lastPublishedMetadata = backup.metadata
            advanceMonotonicEpoch(toAtLeast: saturatingNextEpoch(after: backup.metadata.backupEpoch))
            return backup
        } catch {
            let mapped = ConfidentialKeyBackupError.from(error)
            if case .notFound = mapped {
                if case let .problem(problem) = error, let next = problem.nextBackupEpoch {
                    advanceMonotonicEpoch(toAtLeast: next)
                } else if case let .httpStatus(_, _, _, next?) = error {
                    advanceMonotonicEpoch(toAtLeast: next)
                }
                lastPublishedMetadata = nil
                return nil
            }
            throw mapped
        }
    }

    // MARK: - Sealing

    /// Seals a fresh recovery-key backup at the current monotonic `backupEpoch` (`<= UInt32.max`)
    /// and binds it to ONE `Idempotency-Key` UUID for subsequent publish/retry attempts.
    public func sealWithRecoveryKey() async throws(ConfidentialKeyBackupError) -> ConfidentialPreparedBackup {
        try requireGateAuthorityAndScope()
        try validateSealingEpoch(backupEpoch)
        try await requireExistingLocalVaultForSealing()

        var rawKey = generateRandomBytes(32)
        defer { Self.zeroize(&rawKey) }
        guard rawKey.count == 32 else { throw .invalidEncoding }

        let formatted: String
        do {
            formatted = try Kvkb1.formatRecoveryKey(rawKey)
        } catch let error as Kvkb1Error {
            throw .from(error)
        } catch {
            throw .invalidEncoding
        }

        let secret = try makeSecretBytes(rawKey)
        defer { secret.zeroize() }
        let sealed = try engine.sealMobileBackup(
            secret32: secret,
            kdf: .recoveryKey,
            backupEpoch: backupEpoch
        )
        try verifySealedMetadata(sealed, expectedEpoch: backupEpoch, expectedKind: .recoveryKey)
        let idempotencyKey = try nextValidIdempotencyKey()
        pendingPublish = PendingPublish(
            sealed: sealed,
            idempotencyKey: idempotencyKey,
            rotatedFromIdempotencyKey: nil
        )
        return ConfidentialPreparedBackup(
            sealed: sealed,
            idempotencyKey: idempotencyKey,
            formattedRecoveryKey: formatted
        )
    }

    /// Validates passphrase bounds, derives 32B secret via host G-05 `ConfidentialPbkdf2`,
    /// seals at the current monotonic `backupEpoch` (`<= UInt32.max`), and binds ONE `Idempotency-Key`.
    public func sealWithPassphrase(
        _ passphrase: String,
        iterations: UInt32 = Kvkb1.minPassphraseIterations
    ) async throws(ConfidentialKeyBackupError) -> ConfidentialPreparedBackup {
        try requireGateAuthorityAndScope()
        try validateSealingEpoch(backupEpoch)
        try await requireExistingLocalVaultForSealing()
        try validatePassphraseAndIterations(passphrase, iterations: iterations)

        let salt = generateRandomBytes(16)
        guard salt.count == 16 else { throw .invalidEncoding }

        let secret: ConfidentialSecretBytes
        do {
            secret = try pbkdf2Derive(passphrase, salt, Int(iterations))
        } catch {
            throw .storage(error)
        }
        defer { secret.zeroize() }

        let sealed = try engine.sealMobileBackup(
            secret32: secret,
            kdf: .passphrase(iterations: iterations, salt: salt),
            backupEpoch: backupEpoch
        )
        try verifySealedMetadata(sealed, expectedEpoch: backupEpoch, expectedKind: .passphrase)
        let idempotencyKey = try nextValidIdempotencyKey()
        pendingPublish = PendingPublish(
            sealed: sealed,
            idempotencyKey: idempotencyKey,
            rotatedFromIdempotencyKey: nil
        )
        return ConfidentialPreparedBackup(
            sealed: sealed,
            idempotencyKey: idempotencyKey,
            formattedRecoveryKey: nil
        )
    }

    // MARK: - Server Publication & Conflict Rotation

    /// Publishes the currently pending sealed backup capsule under its retained `Idempotency-Key`.
    ///
    /// - Retrying without re-sealing replays the EXACT same `Idempotency-Key` UUID.
    /// - On `409` with `X-Kodera-Next-Backup-Epoch`, immediately discards the stale sealed capsule
    ///   and advances monotonic `backupEpoch` (capped at `UInt32.max`). If `resealSecret` is supplied,
    ///   re-seals cleanly at the new epoch under a fresh `Idempotency-Key` for ONE bounded retry;
    ///   otherwise throws `.conflict(nextBackupEpoch:)`.
    public func publishPendingBackup(
        expectedIdempotencyKey: String? = nil,
        resealSecret: ConfidentialResealSecret? = nil
    ) async throws(ConfidentialKeyBackupError) -> ConfidentialKeyBackupMetadata {
        defer {
            if case let .recoveryKey(secret) = resealSecret {
                secret.zeroize()
            }
        }
        try requireGateAuthorityAndScope()
        var current = pendingPublish
        guard let initial = current else { throw .noPendingBackup }
        if let expectedIdempotencyKey, initial.idempotencyKey != expectedIdempotencyKey {
            throw .noPendingBackup
        }

        for attempt in 0..<2 {
            guard let pending = current else { throw .noPendingBackup }
            try requireGateAuthorityAndScope()

            // Capture identity of this pending backup before awaiting network I/O so an earlier
            // in-flight publish can never clobber a newer backup sealed during actor suspension.
            let expectedKey = pending.idempotencyKey
            let expectedSha256 = pending.sealed.capsuleSha256

            var signedBody = try engine.signPublishKeyBackup(
                capsule: pending.sealed.capsule,
                capsuleSha256Hex: pending.sealed.capsuleSha256,
                backupEpoch: pending.sealed.backupEpoch
            )
            defer { Self.zeroize(&signedBody) }

            do {
                let published = try await relay.publishKeyBackup(
                    organisationId: scope.organisationId,
                    signedBody: signedBody,
                    idempotencyKey: expectedKey
                )
                guard published.backupEpoch == pending.sealed.backupEpoch,
                      published.capsuleSha256 == expectedSha256,
                      published.kdfKind == pending.sealed.kdfKind.rawValue,
                      published.iterations == pending.sealed.iterations else {
                    throw ConfidentialKeyBackupError.protocolViolation
                }
                if pendingPublish?.idempotencyKey == expectedKey,
                   pendingPublish?.sealed.capsuleSha256 == expectedSha256 {
                    pendingPublish = nil
                }
                if published.backupEpoch >= (lastPublishedMetadata?.backupEpoch ?? 0) {
                    lastPublishedMetadata = published
                }
                advanceMonotonicEpoch(toAtLeast: saturatingNextEpoch(after: published.backupEpoch))
                return published
            } catch let error as ConfidentialKeyBackupError {
                throw error
            } catch let error as ConfidentialRelayError {
                let mapped = ConfidentialKeyBackupError.from(error)
                guard case let .conflict(nextEpoch) = mapped else {
                    throw mapped
                }
                let stillOwnsPending = pendingPublish?.idempotencyKey == expectedKey
                    && pendingPublish?.sealed.capsuleSha256 == expectedSha256
                if stillOwnsPending {
                    pendingPublish = nil
                }
                current = nil

                guard let nextEpoch else {
                    throw .conflict(nextBackupEpoch: nil)
                }
                guard nextEpoch <= Kvkb1.maxMobileBackupEpoch else {
                    throw .invalidEpoch
                }
                advanceMonotonicEpoch(toAtLeast: nextEpoch)

                // Never reseal or overwrite a newer pending backup created while we were suspended.
                guard stillOwnsPending, attempt == 0, let resealSecret else {
                    throw .conflict(nextBackupEpoch: nextEpoch)
                }
                let resealed = try resealForConflict(secret: resealSecret, epoch: backupEpoch)
                let freshKey = try nextValidIdempotencyKey()
                let refreshed = PendingPublish(
                    sealed: resealed,
                    idempotencyKey: freshKey,
                    rotatedFromIdempotencyKey: expectedKey
                )
                pendingPublish = refreshed
                current = refreshed
            } catch {
                throw .protocolViolation
            }
        }
        throw .conflict(nextBackupEpoch: backupEpoch)
    }

    // MARK: - Server Deletion

    /// Deletes the server-stored key backup while preserving monotonic `backupEpoch` (never resets).
    public func deleteServerBackup() async throws(ConfidentialKeyBackupError) -> ConfidentialDiscardedKeyBackup {
        try requireGateAuthorityAndScope()
        let previousEpoch = lastPublishedMetadata?.backupEpoch
        do {
            let discarded = try await relay.deleteKeyBackup(organisationId: scope.organisationId)
            if let next = discarded.nextBackupEpoch {
                advanceMonotonicEpoch(toAtLeast: next)
            } else if let previousEpoch {
                advanceMonotonicEpoch(toAtLeast: saturatingNextEpoch(after: previousEpoch))
            }
            lastPublishedMetadata = nil
            pendingPublish = nil
            return discarded
        } catch {
            throw .from(error)
        }
    }

    // MARK: - Fenced Restore (DEC-4: Identity Transfer, NOT Cloning)

    /// Fetches the active server backup and performs a DEC-4 fenced restore into an empty local vault.
    public func restoreFromServer(
        secretInput: ConfidentialRestoreSecretInput
    ) async throws(ConfidentialKeyBackupError) -> ConfidentialDeviceAck {
        try requireGateAuthorityAndScope()
        try await requireEmptyLocalVaultForRestore()

        let remote: ConfidentialKeyBackup
        do {
            remote = try await relay.getKeyBackup(organisationId: scope.organisationId)
        } catch {
            throw .from(error)
        }
        return try await restoreBackup(
            capsule: remote.capsule,
            source: .relay,
            secretInput: secretInput,
            expectedEpoch: remote.metadata.backupEpoch,
            sourceDeviceId: remote.metadata.sourceDeviceId
        )
    }

    /// Performs a DEC-4 fenced restore from either a relay capsule or a `.kvkb` file:
    /// 1. Refuses immediately if local vault already exists, stale owner tombstone exists, or scope mismatches.
    /// 2. Runs `engine.inspectHeader(...)` BEFORE PBKDF2 ever executes (accepting Web-interoperable KVKB1 epochs
    ///    `1...Kvkb1.maxEpoch` (`2^53 - 1`), whereas mobile sealing enforces `<= UInt32.max` per FFI-ADR-0002 §5),
    ///    and verifies KDF kind matches the user's chosen restore mode (`.kdfKindMismatch` otherwise).
    /// 3. Validates recovery key checksum / passphrase bounds BEFORE PBKDF2, then derives 32B secret
    ///    (via G-05 `ConfidentialPbkdf2` for passphrase) with deterministic `defer { secretBytes.zeroize() }`.
    /// 4. Authenticates & decrypts the capsule in memory FIRST (`engine.openMobileBackup(...)`, zero vault writes,
    ///    zero device activation) so a wrong passphrase/recovery key NEVER triggers prior-incarnation fencing!
    /// 5. Verifies authenticated `organisationId`, `accountId`, non-nil canonical `deviceId` & `membershipId`,
    ///    optional `sourceDeviceId`/`scope.deviceId`, and `hostGeneration >= nativeGeneration >= 1`.
    /// 6. ONLY AFTER authentication & binding succeed, establishes the DEC-4 prior-incarnation fence with the
    ///    authenticated `deviceId` and `membershipId`, verifying exact non-nil match on the returned receipt.
    /// 7. Finalizes with `priorIncarnationFenced: true` and atomically commits verbatim generations to
    ///    `AtomicConfidentialVaultStore` before returning ready ack.
    public func restoreBackup(
        capsule: Data,
        source: ConfidentialBackupSource,
        secretInput: ConfidentialRestoreSecretInput,
        expectedEpoch: UInt64? = nil,
        sourceDeviceId: String? = nil
    ) async throws(ConfidentialKeyBackupError) -> ConfidentialDeviceAck {
        // Step 0: Gate, authority, scope, tombstone, and empty-vault check (DEC-4 refuses cloning!).
        try requireGateAuthorityAndScope()
        try await requireEmptyLocalVaultForRestore()

        // Step 1: Pre-PBKDF2 untrusted header inspection!
        let inspected = try engine.inspectHeader(
            capsule: capsule,
            expectedOrganisationId: scope.organisationId,
            expectedAccountId: scope.accountId,
            expectedEpoch: expectedEpoch,
            source: source
        )
        guard inspected.organisationId == scope.organisationId else { throw .organisationMismatch }
        guard inspected.accountId == scope.accountId else { throw .accountMismatch }
        if let expectedEpoch, inspected.backupEpoch != expectedEpoch {
            throw .backupEpochMismatch
        }
        guard inspected.kdfKind == secretInput.expectedKdfKind else {
            throw .kdfKindMismatch(expected: inspected.kdfKind, supplied: secretInput.expectedKdfKind)
        }

        // Step 2: Validate user secret syntax/checksum/bounds BEFORE PBKDF2, then derive 32B secret.
        var parsedRecoveryKey: Data?
        defer {
            if parsedRecoveryKey != nil {
                Self.zeroize(&parsedRecoveryKey!)
            }
        }
        switch secretInput {
        case let .recoveryKey(formatted):
            guard inspected.iterations == 0 else { throw .invalidKdfParameters }
            do {
                parsedRecoveryKey = try Kvkb1.parseRecoveryKey(formatted)
            } catch let error as Kvkb1Error {
                throw .from(error)
            } catch {
                throw .invalidEncoding
            }
        case let .passphrase(passphrase):
            guard (Kvkb1.minPassphraseIterations...Kvkb1.maxPassphraseIterations).contains(inspected.iterations),
                  (16...64).contains(inspected.salt.count) else {
                throw .invalidKdfParameters
            }
            var validatedBytes: Data
            do {
                validatedBytes = try Kvkb1.validatePassphrase(passphrase)
            } catch {
                throw .from(error)
            }
            Self.zeroize(&validatedBytes)
        }

        let secretBytes: ConfidentialSecretBytes
        switch secretInput {
        case .recoveryKey:
            guard let key = parsedRecoveryKey else { throw .invalidEncoding }
            secretBytes = try makeSecretBytes(key)
        case let .passphrase(passphrase):
            do {
                secretBytes = try pbkdf2Derive(passphrase, inspected.salt, Int(inspected.iterations))
            } catch {
                throw .storage(error)
            }
        }
        defer { secretBytes.zeroize() }

        // Step 3: Authenticate & decrypt in memory FIRST (zero fence calls, zero vault writes on wrong secret!).
        let opened = try engine.openMobileBackup(
            capsule: capsule,
            secret32: secretBytes,
            expectedOrganisationId: scope.organisationId,
            expectedAccountId: scope.accountId
        )

        // Step 4: Verify authenticated principal, non-nil deviceId & membershipId, and generation bounds.
        guard opened.organisationId == scope.organisationId,
              opened.accountId == scope.accountId,
              TrustPolicy.canonicalNonNilUUID(opened.deviceId),
              TrustPolicy.canonicalNonNilUUID(opened.membershipId),
              opened.membershipId == scope.membershipId else {
            throw .restoreRequired
        }
        if let sourceDeviceId, opened.deviceId != sourceDeviceId {
            throw .restoreRequired
        }
        if let scopedDeviceId = scope.deviceId, opened.deviceId != scopedDeviceId {
            throw .restoreRequired
        }
        guard opened.hostGeneration >= 1,
              opened.nativeGeneration >= 1,
              opened.hostGeneration >= opened.nativeGeneration else {
            throw .invalidHeader
        }

        // Step 5: Recheck authority & tombstone immediately BEFORE calling DEC-4 fence so invalidation
        // or teardown appearing during PBKDF2/decryption aborts BEFORE retiring the prior incarnation.
        try requireGateAuthorityAndScope()
        guard !staleOwnerTombstonePresent() else { throw .staleOwnerTombstone }

        // ONLY after authentication, binding, authority, and tombstone checks succeed, establish DEC-4 fence.
        let fenceReceipt: ConfidentialPriorIncarnationFenceReceipt
        do {
            fenceReceipt = try await fence.establishPriorIncarnationFence(
                organisationId: opened.organisationId,
                accountId: opened.accountId,
                deviceId: opened.deviceId,
                membershipId: opened.membershipId,
                backupEpoch: inspected.backupEpoch
            )
        } catch {
            if error == .authorityInvalidated || error == .relayDisabled {
                throw error
            }
            throw .restoreRequired
        }
        guard fenceReceipt.fenced,
              fenceReceipt.organisationId == opened.organisationId,
              fenceReceipt.accountId == opened.accountId,
              TrustPolicy.canonicalNonNilUUID(fenceReceipt.deviceId),
              TrustPolicy.canonicalNonNilUUID(fenceReceipt.membershipId),
              fenceReceipt.deviceId == opened.deviceId,
              fenceReceipt.membershipId == opened.membershipId else {
            throw .restoreRequired
        }

        // Step 6: Re-check authority after async fence, finalize with priorIncarnationFenced: true, and commit atomically.
        try requireGateAuthorityAndScope()
        let restored = try engine.finalizeFencedRestore(opened, priorIncarnationFenced: true)

        let httpRecord: Data
        if let candidate = restored.deviceHttpRecord, !candidate.isEmpty {
            httpRecord = candidate
        } else {
            httpRecord = Self.emptyDeviceHttpRecordSentinel
        }
        let casRequest = ConfidentialDeviceCasRequest(
            expectedHostGen: 0,
            newHostGen: restored.hostGeneration,
            expectedDeviceNativeGen: 0,
            newNativeGen: restored.nativeGeneration,
            kmve1: restored.kmve1Envelope,
            checkpoint: restored.deviceCheckpoint,
            httpRecord: httpRecord
        )

        let ack: ConfidentialDeviceAck
        do {
            ack = try await store.restoreDeviceAsync(casRequest)
        } catch let error as ConfidentialVaultError {
            if error == .hostStorageConflict {
                throw .vaultAlreadyExists
            }
            if error == .teardownIncomplete {
                throw .staleOwnerTombstone
            }
            if error == .cancelled || error == .quarantined {
                throw .authorityInvalidated
            }
            throw .storage(error)
        } catch {
            throw .storage(.hostStorageUnavailable)
        }

        // Only advance the server backup epoch floor for relay restores; restoring an unpublished local
        // `.kvkb` file at epoch 1 must still allow publishing epoch 1 to an empty relay.
        if source == .relay {
            advanceMonotonicEpoch(toAtLeast: saturatingNextEpoch(after: inspected.backupEpoch))
        }
        return ack
    }

    // MARK: - Helpers

    private func requireGateAuthorityAndScope() throws(ConfidentialKeyBackupError) {
        guard featureGate.isEnabled else { throw .relayDisabled }
        do {
            try authority.checkCurrent()
        } catch {
            throw .authorityInvalidated
        }
        guard TrustPolicy.canonicalNonNilUUID(scope.organisationId),
              TrustPolicy.canonicalNonNilUUID(scope.accountId),
              TrustPolicy.canonicalNonNilUUID(scope.membershipId) else {
            throw .scopeMismatch
        }
        if let deviceId = scope.deviceId, !TrustPolicy.canonicalNonNilUUID(deviceId) {
            throw .scopeMismatch
        }
    }

    private func requireEmptyLocalVaultForRestore() async throws(ConfidentialKeyBackupError) {
        guard !staleOwnerTombstonePresent() else { throw .staleOwnerTombstone }
        let snapshot: ConfidentialVaultSnapshot
        do {
            snapshot = try await store.loadSnapshotAsync()
        } catch let error as ConfidentialVaultError {
            switch error {
            case .teardownIncomplete:
                throw .staleOwnerTombstone
            case .cancelled, .quarantined:
                throw .authorityInvalidated
            default:
                throw .storage(error)
            }
        } catch {
            throw .storage(.hostStorageUnavailable)
        }
        if snapshot.device != nil || !snapshot.rooms.isEmpty {
            throw .vaultAlreadyExists
        }
    }

    private func requireExistingLocalVaultForSealing() async throws(ConfidentialKeyBackupError) {
        guard !staleOwnerTombstonePresent() else { throw .staleOwnerTombstone }
        let snapshot: ConfidentialVaultSnapshot
        do {
            snapshot = try await store.loadSnapshotAsync()
        } catch let error as ConfidentialVaultError {
            switch error {
            case .teardownIncomplete:
                throw .staleOwnerTombstone
            case .cancelled, .quarantined:
                throw .authorityInvalidated
            default:
                throw .storage(error)
            }
        } catch {
            throw .storage(.hostStorageUnavailable)
        }
        guard snapshot.device != nil else { throw .restoreRequired }
    }

    private func validateSealingEpoch(_ epoch: UInt64) throws(ConfidentialKeyBackupError) {
        do {
            try Kvkb1.validateMobileBackupEpoch(epoch)
        } catch {
            throw .from(error)
        }
    }

    private func validatePassphraseAndIterations(
        _ passphrase: String,
        iterations: UInt32
    ) throws(ConfidentialKeyBackupError) {
        guard (Kvkb1.minPassphraseIterations...Kvkb1.maxPassphraseIterations).contains(iterations) else {
            throw .invalidKdfParameters
        }
        var bytes: Data
        do {
            bytes = try Kvkb1.validatePassphrase(passphrase)
        } catch {
            throw .from(error)
        }
        Self.zeroize(&bytes)
    }

    private func resealForConflict(
        secret: ConfidentialResealSecret,
        epoch: UInt64
    ) throws(ConfidentialKeyBackupError) -> ConfidentialSealedBackup {
        try validateSealingEpoch(epoch)
        switch secret {
        case let .recoveryKey(secret32):
            defer { secret32.zeroize() }
            let sealed = try engine.sealMobileBackup(
                secret32: secret32,
                kdf: .recoveryKey,
                backupEpoch: epoch
            )
            try verifySealedMetadata(sealed, expectedEpoch: epoch, expectedKind: .recoveryKey)
            return sealed
        case let .passphrase(passphrase, iterations):
            try validatePassphraseAndIterations(passphrase, iterations: iterations)
            let salt = generateRandomBytes(16)
            guard salt.count == 16 else { throw .invalidEncoding }
            let secret32: ConfidentialSecretBytes
            do {
                secret32 = try pbkdf2Derive(passphrase, salt, Int(iterations))
            } catch {
                throw .storage(error)
            }
            defer { secret32.zeroize() }
            let sealed = try engine.sealMobileBackup(
                secret32: secret32,
                kdf: .passphrase(iterations: iterations, salt: salt),
                backupEpoch: epoch
            )
            try verifySealedMetadata(sealed, expectedEpoch: epoch, expectedKind: .passphrase)
            return sealed
        }
    }

    private func verifySealedMetadata(
        _ sealed: ConfidentialSealedBackup,
        expectedEpoch: UInt64,
        expectedKind: ConfidentialKvkb1KdfKind
    ) throws(ConfidentialKeyBackupError) {
        guard sealed.backupEpoch == expectedEpoch else { throw .backupEpochMismatch }
        guard sealed.kdfKind == expectedKind else { throw .invalidKdfParameters }
        guard (Kvkb1.minCapsuleBytes...Kvkb1.maxRelayCapsuleBytes).contains(sealed.capsule.count) else {
            throw .capsuleBounds
        }
        guard Kvkb1.capsuleSha256(sealed.capsule) == sealed.capsuleSha256 else {
            throw .invalidHeader
        }
    }

    private func makeSecretBytes(_ data: Data) throws(ConfidentialKeyBackupError) -> ConfidentialSecretBytes {
        do {
            return try ConfidentialSecretBytes(data)
        } catch let error as ConfidentialVaultError {
            throw .storage(error)
        } catch {
            throw .invalidEncoding
        }
    }

    private func nextValidIdempotencyKey() throws(ConfidentialKeyBackupError) -> String {
        let key = generateIdempotencyKey().lowercased()
        guard TrustPolicy.canonicalNonNilUUID(key) else { throw .invalidEncoding }
        return key
    }

    private func advanceMonotonicEpoch(toAtLeast candidate: UInt64) {
        if candidate > backupEpoch {
            backupEpoch = candidate
        }
    }

    private func saturatingNextEpoch(after epoch: UInt64) -> UInt64 {
        epoch < UInt64.max ? epoch + 1 : UInt64.max
    }

    private static func zeroize(_ data: inout Data) {
        guard !data.isEmpty else { return }
        data.withUnsafeMutableBytes { raw in
            if let base = raw.baseAddress {
                _ = memset_s(base, raw.count, 0, raw.count)
            }
        }
        data = Data()
    }
}
