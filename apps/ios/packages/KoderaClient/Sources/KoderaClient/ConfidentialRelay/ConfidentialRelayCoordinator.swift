import CryptoKit
import Foundation
import KoderaDomain

/// Terminal room stops that no retry can lift; persisted before any further room action.
/// Wire byte values match `packages/kodera-rs/src/confidential_records.rs::encode_krs1`:
/// - `reAdmissionRequired = 1` (`4b 52 53 31 01`)
/// - `catchUpRequired = 2` (`4b 52 53 31 02`)
public enum ConfidentialRoomTerminalStop: UInt8, Equatable, Sendable {
    /// A newer Welcome addressed this device while local room state held an older epoch.
    case reAdmissionRequired = 1
    /// An older membership envelope lacked per-epoch roster evidence and could not be verified.
    case catchUpRequired = 2
}

/// Typed coordinator outcomes / failures aligned with Core's confidential room protocol.
public enum ConfidentialCoordinatorError: Error, Equatable, Sendable {
    case relayDisabled
    case authorityInvalidated
    case invalidInput
    case notReady
    case rekeyRequired
    case channelMismatch
    case conflict
    case forbidden
    case unauthorised
    case deviceUnavailable
    case operationCap
    case serviceUnavailable(retryAfterSeconds: Int64?)
    case network
    case storage
    case protocolViolation
    case signedOut
    case signedOutNotWiped
    /// Server accepted self-device revocation and coordinator is permanently locked,
    /// but local vault/custody/trust teardown failed.
    case selfRevokedWipeFailed
    case terminal(ConfidentialRoomTerminalStop)
}

public enum ConfidentialRoomPhase: Equatable, Sendable {
    case idle
    case opening
    case awaitingWelcome
    case ready
    case error(ConfidentialCoordinatorError)
}

/// Identifies a target device's claim slot bound to its exact `Idempotency-Key` UUID
/// so a delayed settlement can never delete a newer replacement claim.
public struct ConfidentialClaimTarget: Equatable, Sendable {
    public let targetDeviceId: String
    public let expectedKey: UUID

    public init(targetDeviceId: String, expectedKey: UUID) {
        self.targetDeviceId = targetDeviceId
        self.expectedKey = expectedKey
    }
}

public struct ConfidentialPendingCommit: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    public let id: String
    /// Exact verbatim signed `commit-epoch` UTF-8 JSON body.
    public let commitRequestBody: Data
    /// Target device claim slots at the staged epoch belonging to this pending commit.
    public let claimTargets: [ConfidentialClaimTarget]

    public init(id: String, commitRequestBody: Data, claimTargets: [ConfidentialClaimTarget] = []) {
        self.id = id
        self.commitRequestBody = commitRequestBody
        self.claimTargets = claimTargets
    }

    public var description: String { "ConfidentialPendingCommit(id: \(id), body: [redacted])" }
    public var debugDescription: String { "ConfidentialPendingCommit(id: \(id), body: [redacted])" }
}

/// A staged epoch change withheld by the local engine because the head roster no longer
/// authorises every recipient of its epoch (e.g. an added device was revoked or not yet admitted).
public struct ConfidentialParkedCommit: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    public let id: String
    /// Exact verbatim signed `commit-epoch` UTF-8 JSON body.
    public let commitRequestBody: Data
    /// Target devices added by this parked commit.
    public let targets: [ConfidentialRosterEntry]
    /// Target device claim slots bound to their exact `Idempotency-Key` UUIDs so withheld
    /// settlement never deletes a newer replacement claim.
    public let claimTargets: [ConfidentialClaimTarget]

    public init(
        id: String,
        commitRequestBody: Data,
        targets: [ConfidentialRosterEntry],
        claimTargets: [ConfidentialClaimTarget] = []
    ) {
        self.id = id
        self.commitRequestBody = commitRequestBody
        self.targets = targets
        self.claimTargets = claimTargets
    }

    public var description: String { "ConfidentialParkedCommit(id: \(id), targets: \(targets.count), body: [redacted])" }
    public var debugDescription: String { "ConfidentialParkedCommit(id: \(id), targets: \(targets.count), body: [redacted])" }
}

public enum ConfidentialRestoreResult: Equatable, Sendable {
    case state(epoch: UInt64, pendingCommit: ConfidentialPendingCommit?, confirmedSequence: UInt64)
    case withheld(epoch: UInt64, parked: ConfidentialParkedCommit?)
    case absent
    case refused(ConfidentialCoordinatorError)
}

public enum ConfidentialIngestResult: Equatable, Sendable {
    case ingested(newEpoch: UInt64?)
    case replay
    case undecryptable
    case conflict
    case refused(ConfidentialCoordinatorError)
}

public struct ConfidentialCoordinatorSnapshot: Equatable, Sendable {
    public let phase: ConfidentialRoomPhase
    public let localEpoch: UInt64?
    public let headEpoch: UInt64
    public let cursor: UInt64
    public let mustReach: UInt64
    public let rekeyRequired: Bool
    public let roster: [ConfidentialRosterEntry]
    public let channelBound: Bool
    public let terminalStop: ConfidentialRoomTerminalStop?
    public let lastRetryAfterSeconds: Int64?
}

/// Local room engine boundary (implemented by crypto room engine or test doubles).
public protocol ConfidentialRoomEngine: Sendable {
    func readStopMark(roomId: String) async throws -> ConfidentialRoomTerminalStop?
    func sealStop(roomId: String, stop: ConfidentialRoomTerminalStop) async throws
    func restore(roomId: String, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialRestoreResult
    func create(roomId: String) async throws -> UInt64
    func join(roomId: String, welcome: ConfidentialRelayEnvelope, roster: [ConfidentialRosterEntry]) async throws -> Result<UInt64, ConfidentialCoordinatorError>
    func ingest(roomId: String, envelope: ConfidentialRelayEnvelope, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialIngestResult
    func confirm(roomId: String, pendingCommitId: String, sequence: UInt64) async throws -> UInt64
    func abort(roomId: String, pendingCommitId: String, roster: [ConfidentialRosterEntry]) async throws -> UInt64
    func signClaim(roomId: String, targetDeviceId: String, epoch: UInt64) async throws -> Data
    func stageAdd(roomId: String, claim: ConfidentialKeyPackageClaim, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialPendingCommit
    func stageRemove(roomId: String, targetDeviceIds: [String], roster: [ConfidentialRosterEntry]) async throws -> ConfidentialPendingCommit
    func stageRotate(roomId: String, roster: [ConfidentialRosterEntry]) async throws -> ConfidentialPendingCommit
    func signRevokeDevice(targetDeviceId: String) async throws -> Data
    func signRetireRoomDevice(roomId: String, targetDeviceId: String, epoch: UInt64) async throws -> Data
    func prepareVerificationBundle(revision: UInt64) async throws -> Data
    /// Locally held 32-byte cross-signing master public key (standard Base64), or `nil` if unavailable.
    /// Own security codes are computed EXCLUSIVELY from this value, never from server discovery.
    func ownCrossSigningMasterKeyBase64() async -> String?
    /// Current local group member device IDs for `roomId`, or `nil` if unavailable.
    /// Returning `nil` causes `rekeyRoom` (with no explicit removals) to fail closed rather than silently rotating.
    func currentGroupDeviceIds(roomId: String) async -> Set<String>?
}

public extension ConfidentialRoomEngine {
    func ownCrossSigningMasterKeyBase64() async -> String? { nil }
    func currentGroupDeviceIds(roomId: String) async -> Set<String>? { nil }
}

/// Relay HTTP transport abstraction implemented by `ConfidentialRelayClient`.
public protocol ConfidentialRelayTransport: Sendable {
    func discoverRoom(
        organisationId: String,
        roomId: String,
        deviceId: String
    ) async throws(ConfidentialRelayError) -> ConfidentialRoomDiscovery

    func listEnvelopes(
        organisationId: String,
        roomId: String,
        deviceId: String,
        after: UInt64
    ) async throws(ConfidentialRelayError) -> ConfidentialEnvelopePage

    func commitEpoch(
        organisationId: String,
        roomId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialEpochCommitted

    func claimKeyPackage(
        organisationId: String,
        roomId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialKeyPackageClaim

    func retireRoomDevice(
        organisationId: String,
        roomId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialRetiredDevice

    func revokeDevice(
        organisationId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialRevokedDevice

    func publishVerificationBundle(
        organisationId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialPublishedVerificationBundle

    func readOperation(
        organisationId: String,
        roomId: String,
        operationId: String,
        operation: ConfidentialRecordedOperationName,
        signedBody: Data
    ) async throws(ConfidentialRelayError) -> ConfidentialOperationOutcome

    func sendApplication(
        organisationId: String,
        roomId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialEnvelopeAccepted
}

extension ConfidentialRelayClient: ConfidentialRelayTransport {}

/// A retained claim operation binding one canonical lowercase non-nil UUID `Idempotency-Key`
/// to the exact verbatim signed `claim-key-package` UTF-8 JSON bytes.
public struct ConfidentialRetainedClaim: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    public let idempotencyKey: String
    public let signedRequestBody: Data

    public init(idempotencyKey: String, signedRequestBody: Data) {
        self.idempotencyKey = idempotencyKey
        self.signedRequestBody = signedRequestBody
    }

    public var description: String { "ConfidentialRetainedClaim(key: \(idempotencyKey), body: [redacted])" }
    public var debugDescription: String { "ConfidentialRetainedClaim(key: \(idempotencyKey), body: [redacted])" }
}

/// Retains one `(idempotencyKey, signedRequestBody)` pair per `(roomId, targetDeviceId, epoch)`
/// so retries always send identical verbatim signed bytes under the same key, and settles it
/// ONLY on final outcomes matching the exact non-optional `expectedKey` UUID.
public protocol ConfidentialClaimKeyStore: Sendable {
    func retainedClaim(roomId: String, targetDeviceId: String, epoch: UInt64) async throws -> ConfidentialRetainedClaim?
    func retainClaim(
        roomId: String,
        targetDeviceId: String,
        epoch: UInt64,
        sign: @Sendable () async throws -> Data
    ) async throws -> ConfidentialRetainedClaim
    func settle(roomId: String, targetDeviceId: String, epoch: UInt64, expectedKey: UUID) async
    func pruneEpochsBelow(roomId: String, minEpoch: UInt64) async
}

/// In-memory `ConfidentialClaimKeyStore` retaining canonical lowercase non-nil UUIDs and verbatim
/// signed claim bytes per `(roomId, targetDeviceId, epoch)` slot.
public actor InMemoryConfidentialClaimKeyStore: ConfidentialClaimKeyStore {
    private struct Slot: Hashable {
        let roomId: String
        let targetDeviceId: String
        let epoch: UInt64
    }

    private var claims: [Slot: ConfidentialRetainedClaim] = [:]
    private let generator: @Sendable () -> String

    public init(generator: @escaping @Sendable () -> String = { UUID().uuidString.lowercased() }) {
        self.generator = generator
    }

    public func retainedClaim(roomId: String, targetDeviceId: String, epoch: UInt64) async throws -> ConfidentialRetainedClaim? {
        claims[Slot(roomId: roomId, targetDeviceId: targetDeviceId, epoch: epoch)]
    }

    public func retainClaim(
        roomId: String,
        targetDeviceId: String,
        epoch: UInt64,
        sign: @Sendable () async throws -> Data
    ) async throws -> ConfidentialRetainedClaim {
        let slot = Slot(roomId: roomId, targetDeviceId: targetDeviceId, epoch: epoch)
        if let existing = claims[slot] { return existing }
        let candidate = generator()
        guard TrustPolicy.canonicalNonNilUUID(candidate) else {
            throw ConfidentialCoordinatorError.storage
        }
        let body = try await sign()
        guard body.count >= 2 else {
            throw ConfidentialCoordinatorError.invalidInput
        }
        if let existing = claims[slot] { return existing }
        let retained = ConfidentialRetainedClaim(idempotencyKey: candidate, signedRequestBody: body)
        claims[slot] = retained
        return retained
    }

    public func settle(roomId: String, targetDeviceId: String, epoch: UInt64, expectedKey: UUID) async {
        let canonicalExpected = expectedKey.uuidString.lowercased()
        guard TrustPolicy.canonicalNonNilUUID(canonicalExpected) else { return }
        let slot = Slot(roomId: roomId, targetDeviceId: targetDeviceId, epoch: epoch)
        guard claims[slot]?.idempotencyKey == canonicalExpected else {
            return
        }
        claims.removeValue(forKey: slot)
    }

    public func pruneEpochsBelow(roomId: String, minEpoch: UInt64) async {
        claims = claims.filter { slot, _ in
            !(slot.roomId == roomId && slot.epoch < minEpoch)
        }
    }

    public func retainedKey(roomId: String, targetDeviceId: String, epoch: UInt64) -> String? {
        claims[Slot(roomId: roomId, targetDeviceId: targetDeviceId, epoch: epoch)]?.idempotencyKey
    }
}

/// Durable stop obligation store checked before every read, publish, claim, or send.
public protocol ConfidentialHaltObligationStore: Sendable {
    func read(roomId: String) async throws -> ConfidentialRoomTerminalStop?
    /// Returns `true` ONLY when the stop obligation was durably persisted.
    func write(roomId: String, stop: ConfidentialRoomTerminalStop) async -> Bool
    func clear(roomId: String) async
}

public actor InMemoryConfidentialHaltObligationStore: ConfidentialHaltObligationStore {
    private var stops: [String: ConfidentialRoomTerminalStop] = [:]
    public init() {}
    public func read(roomId: String) async throws -> ConfidentialRoomTerminalStop? { stops[roomId] }
    public func write(roomId: String, stop: ConfidentialRoomTerminalStop) async -> Bool {
        stops[roomId] = stop
        return true
    }
    public func clear(roomId: String) async { stops.removeValue(forKey: roomId) }
}

/// Explicit durability acknowledgement returned by `ConfidentialCoordinatorPersistenceHook.didAdvanceState`.
public enum ConfidentialPersistenceAck: Equatable, Sendable {
    /// State was durably committed at `(epoch, cursor)`.
    case committed(epoch: UInt64, cursor: UInt64)
    /// Post-restart replay within the already-persisted epoch (`cursor < persistedCursor`); durable state is already ahead.
    case verifiedReplay
    /// Persistence provider was unavailable or declined to commit; coordinator must NOT advance `durableCursor`.
    case unavailable
}

/// Persistence boundary invoked by the coordinator (e.g. G-05 vault bridge).
public protocol ConfidentialCoordinatorPersistenceHook: Sendable {
    func beforeOperation(roomId: String) async throws
    func didAdvanceState(roomId: String, epoch: UInt64, cursor: UInt64) async throws -> ConfidentialPersistenceAck
}

/// Pure Swift actor implementing the confidential relay state machine:
/// 1. FIFO async operation serialization across suspension points (matching web `#serial()`).
/// 2. Fail-closed feature gate (`ConfidentialRelayFeatureGate`).
/// 3. Room-to-channel binding via `discoverRoom` before opening, draining, or publishing commits.
/// 4. Staged-commit loop with strict NEVER-ABORT-ON-UNKNOWN semantics and `withheld` settlement.
/// 5. Bounded epoch feed pagination with monotonic sequence, durable cursor rollback on CAS failure,
///    `mustReach`, `reAdmissionRequired`, and `catchUpRequired` enforcement.
/// 6. Bounded `410 package-unavailable` recovery (max 1 self-update rotate, max 2 claims).
/// 7. Application send retry (1 retained UUID `Idempotency-Key`, up to 3 attempts, stop on 4xx/503).
public actor ConfidentialRelayCoordinator {
    public static let defaultPageBudget = 1_000
    public static let defaultSendAttempts = 3

    public let organisationId: String
    public let membershipId: String?
    public let roomId: String
    public let channelId: String
    public let deviceId: String
    public let signingKeyBase64: String
    public let featureGate: ConfidentialRelayFeatureGate

    private let relay: any ConfidentialRelayTransport
    private let engine: any ConfidentialRoomEngine
    private let claimKeys: any ConfidentialClaimKeyStore
    private let obligations: any ConfidentialHaltObligationStore
    private let persistenceHook: (any ConfidentialCoordinatorPersistenceHook)?
    private let trustStore: (any ConfidentialTrustStore)?
    private let onSelfDeviceRevoked: (@Sendable () async throws -> Void)?
    private let idempotencyKeyGenerator: @Sendable () -> String
    private let onGateWaiterEnqueued: (@Sendable () -> Void)?
    private let pageBudget: Int
    private let sendAttempts: Int

    // Explicit FIFO async operation serialization across suspension points.
    private var gateBusy = false
    private var gateWaiters: [CheckedContinuation<Void, Never>] = []

    private var phase: ConfidentialRoomPhase = .idle
    private var opened = false
    private var selfRevokedLocked = false
    private var channelBound = false
    private var channelMismatch = false
    private var localEpoch: UInt64?
    private var headEpoch: UInt64 = 0
    private var maxHead: UInt64 = 0
    private var cursor: UInt64 = 0
    /// Highest cursor durably acknowledged by `persistenceHook`; restored on any failure so
    /// uncommitted envelopes are never skipped after a failed CAS write.
    private var durableCursor: UInt64 = 0
    private var mustReach: UInt64 = 0
    private var confirmedInDrain = false
    private var rekeyRequired = false
    /// Epoch latched when `retireParticipant` returns `rekeyRequired == true`.
    /// Holds `rekeyRequired == true` until the local engine's committed epoch strictly advances (`localEpoch > pinnedEpoch`).
    private var rekeyPinnedAtEpoch: UInt64?
    private var ownKnownVerificationRevision: UInt64?
    private var roster: [ConfidentialRosterEntry] = []
    private var terminalStop: ConfidentialRoomTerminalStop?
    private var lastRetryAfterSeconds: Int64?

    public init(
        organisationId: String,
        membershipId: String? = nil,
        roomId: String,
        channelId: String,
        deviceId: String,
        signingKeyBase64: String,
        relay: any ConfidentialRelayTransport,
        engine: any ConfidentialRoomEngine,
        featureGate: ConfidentialRelayFeatureGate = ConfidentialRelayFeatureGate(),
        claimKeys: any ConfidentialClaimKeyStore = InMemoryConfidentialClaimKeyStore(),
        obligations: any ConfidentialHaltObligationStore = InMemoryConfidentialHaltObligationStore(),
        persistenceHook: (any ConfidentialCoordinatorPersistenceHook)? = nil,
        trustStore: (any ConfidentialTrustStore)? = nil,
        onSelfDeviceRevoked: (@Sendable () async throws -> Void)? = nil,
        initialCursor: UInt64 = 0,
        pageBudget: Int = defaultPageBudget,
        sendAttempts: Int = defaultSendAttempts,
        idempotencyKeyGenerator: @escaping @Sendable () -> String = { UUID().uuidString.lowercased() }
    ) {
        self.init(
            organisationId: organisationId,
            membershipId: membershipId,
            roomId: roomId,
            channelId: channelId,
            deviceId: deviceId,
            signingKeyBase64: signingKeyBase64,
            relay: relay,
            engine: engine,
            featureGate: featureGate,
            claimKeys: claimKeys,
            obligations: obligations,
            persistenceHook: persistenceHook,
            trustStore: trustStore,
            onSelfDeviceRevoked: onSelfDeviceRevoked,
            initialCursor: initialCursor,
            pageBudget: pageBudget,
            sendAttempts: sendAttempts,
            idempotencyKeyGenerator: idempotencyKeyGenerator,
            onGateWaiterEnqueued: nil
        )
    }

    init(
        organisationId: String,
        membershipId: String? = nil,
        roomId: String,
        channelId: String,
        deviceId: String,
        signingKeyBase64: String,
        relay: any ConfidentialRelayTransport,
        engine: any ConfidentialRoomEngine,
        featureGate: ConfidentialRelayFeatureGate = ConfidentialRelayFeatureGate(),
        claimKeys: any ConfidentialClaimKeyStore = InMemoryConfidentialClaimKeyStore(),
        obligations: any ConfidentialHaltObligationStore = InMemoryConfidentialHaltObligationStore(),
        persistenceHook: (any ConfidentialCoordinatorPersistenceHook)? = nil,
        trustStore: (any ConfidentialTrustStore)? = nil,
        onSelfDeviceRevoked: (@Sendable () async throws -> Void)? = nil,
        initialCursor: UInt64 = 0,
        pageBudget: Int = defaultPageBudget,
        sendAttempts: Int = defaultSendAttempts,
        idempotencyKeyGenerator: @escaping @Sendable () -> String = { UUID().uuidString.lowercased() },
        onGateWaiterEnqueued: (@Sendable () -> Void)? = nil
    ) {
        self.organisationId = organisationId
        self.membershipId = membershipId
        self.roomId = roomId
        self.channelId = channelId
        self.deviceId = deviceId
        self.signingKeyBase64 = signingKeyBase64
        self.relay = relay
        self.engine = engine
        self.featureGate = featureGate
        self.claimKeys = claimKeys
        self.obligations = obligations
        self.persistenceHook = persistenceHook
        self.trustStore = trustStore
        self.onSelfDeviceRevoked = onSelfDeviceRevoked
        self.cursor = initialCursor
        self.durableCursor = initialCursor
        self.pageBudget = max(1, pageBudget)
        self.sendAttempts = max(1, sendAttempts)
        self.idempotencyKeyGenerator = idempotencyKeyGenerator
        self.onGateWaiterEnqueued = onGateWaiterEnqueued
    }

    public var snapshot: ConfidentialCoordinatorSnapshot {
        ConfidentialCoordinatorSnapshot(
            phase: phase,
            localEpoch: localEpoch,
            headEpoch: headEpoch,
            cursor: cursor,
            mustReach: mustReach,
            rekeyRequired: rekeyRequired,
            roster: roster,
            channelBound: channelBound,
            terminalStop: terminalStop,
            lastRetryAfterSeconds: lastRetryAfterSeconds
        )
    }

    // MARK: - FIFO Async Operation Gate

    private func withSerialGate<T>(_ operation: () async throws -> T) async throws -> T {
        if gateBusy {
            let notify = onGateWaiterEnqueued
            await withCheckedContinuation { continuation in
                gateWaiters.append(continuation)
                notify?()
            }
        } else {
            gateBusy = true
        }
        defer {
            if gateWaiters.isEmpty {
                gateBusy = false
            } else {
                let next = gateWaiters.removeFirst()
                next.resume()
            }
        }
        try Task.checkCancellation()
        try requireNotSelfRevoked()
        return try await operation()
    }

    // MARK: - Public Operations

    /// Binds the relay room to `channelId` via discovery, then drains the ordered epoch feed through
    /// the relay's head, restoring/joining and settling any staged or withheld commit first.
    /// Returns `true` only when the drain reached the relay head.
    @discardableResult
    public func sync() async throws -> Bool {
        try await withSerialGate {
            try requireNotSelfRevoked()
            try requireEnabled()
            do {
                try await checkPersistenceBeforeOperation()
                try await honourObligation()
                let reachedHead = try await catchUp()
                if reachedHead { lastRetryAfterSeconds = nil }
                return reachedHead
            } catch is CancellationError {
                opened = false
                cursor = durableCursor
                throw CancellationError()
            } catch {
                throw failClosed(error)
            }
        }
    }

    /// Directly executes the staged-commit publish loop for `pending`.
    /// Enforces room-to-channel binding (`discoverRoom` / `channelMismatch`) before touching commits.
    public func publishPendingCommit(_ pending: ConfidentialPendingCommit) async throws {
        try await withSerialGate {
            try requireNotSelfRevoked()
            try requireEnabled()
            do {
                try await checkPersistenceBeforeOperation()
                try await honourObligation()
                if channelMismatch { throw ConfidentialCoordinatorError.channelMismatch }
                if !channelBound { try await bindChannel() }
                switch try await publish(pending) {
                case .confirmed:
                    return
                case let .aborted(reason):
                    throw reason
                case let .retainedUndecided(error):
                    throw error
                }
            } catch is CancellationError {
                opened = false
                cursor = durableCursor
                throw CancellationError()
            } catch {
                throw failClosed(error)
            }
        }
    }

    /// Adds `targetDeviceId` to the room with bounded `410 package-unavailable` recovery
    /// (max 1 self-update rotate, max 2 claims). Refuses unless drain reaches head.
    public func addDevice(targetDeviceId: String) async throws {
        try await withSerialGate {
            try requireNotSelfRevoked()
            try requireEnabled()
            guard TrustPolicy.canonicalNonNilUUID(targetDeviceId) else {
                throw ConfidentialCoordinatorError.invalidInput
            }
            do {
                try await checkPersistenceBeforeOperation()
                try await honourObligation()

                var spentEpochs = Set<UInt64>()
                var rotated = false
                var selectedClaim: ConfidentialKeyPackageClaim?
                var selectedClaimKey: String?
                var selectedEpoch: UInt64 = 0

                for _ in 0...3 {
                    guard try await catchUp() else { throw ConfidentialCoordinatorError.notReady }
                    try requireReadyForAdd()
                    guard let head = localEpoch, head == headEpoch else {
                        throw ConfidentialCoordinatorError.notReady
                    }
                    if roster.contains(where: { $0.deviceId == targetDeviceId }) {
                        throw ConfidentialCoordinatorError.conflict
                    }
                    if spentEpochs.contains(head) {
                        if rotated { throw ConfidentialCoordinatorError.conflict }
                        rotated = true
                        try await performRotate()
                        continue
                    }
                    switch try await claim(targetDeviceId: targetDeviceId, epoch: head) {
                    case let .claimed(claim, key):
                        selectedEpoch = head
                        selectedClaim = claim
                        selectedClaimKey = key
                    case .gone:
                        spentEpochs.insert(head)
                        if spentEpochs.count > 1 {
                            throw ConfidentialCoordinatorError.conflict
                        }
                        continue
                    }
                    break
                }

                guard let claim = selectedClaim,
                      let selectedClaimKey,
                      let selectedClaimUUID = UUID(uuidString: selectedClaimKey),
                      TrustPolicy.canonicalNonNilUUID(selectedClaimUUID.uuidString.lowercased()) else {
                    throw ConfidentialCoordinatorError.conflict
                }
                // Mismatched 200 claim response: fail with protocolViolation WITHOUT retiring the retained slot.
                guard claim.deviceId == targetDeviceId, claim.epoch == selectedEpoch else {
                    throw ConfidentialCoordinatorError.protocolViolation
                }

                let added = ConfidentialRosterEntry(
                    deviceId: claim.deviceId,
                    publicKey: claim.publicKey,
                    signingKeyBase64: claim.signingKeyBase64
                )
                let staged = try await engine.stageAdd(roomId: roomId, claim: claim, roster: roster + [added])
                let expectedTargets: [ConfidentialClaimTarget] = staged.claimTargets.isEmpty
                    ? [ConfidentialClaimTarget(targetDeviceId: targetDeviceId, expectedKey: selectedClaimUUID)]
                    : staged.claimTargets
                let pending = ConfidentialPendingCommit(
                    id: staged.id,
                    commitRequestBody: staged.commitRequestBody,
                    claimTargets: expectedTargets
                )
                // Centralized claim settlement occurs inside `publish()` ONLY on definitive confirm/abort.
                switch try await publish(pending) {
                case .confirmed:
                    break
                case let .aborted(reason):
                    throw reason
                case let .retainedUndecided(error):
                    throw error
                }

                roster.append(added)
                _ = try await drain()
                lastRetryAfterSeconds = nil
            } catch is CancellationError {
                opened = false
                cursor = durableCursor
                throw CancellationError()
            } catch {
                throw failClosed(error)
            }
        }
    }

    /// Removes `targetDeviceId` from the room via `stageRemove` and the staged-commit publish loop
    /// (strict NEVER-ABORT-ON-UNKNOWN semantics). Permitted when `rekeyRequired == true`.
    public func removeDevice(targetDeviceId: String) async throws {
        try await withSerialGate {
            try requireNotSelfRevoked()
            try requireEnabled()
            guard TrustPolicy.canonicalNonNilUUID(targetDeviceId),
                  targetDeviceId != deviceId else {
                throw ConfidentialCoordinatorError.invalidInput
            }
            do {
                try await checkPersistenceBeforeOperation()
                try await honourObligation()
                guard try await catchUp() else { throw ConfidentialCoordinatorError.notReady }
                guard opened, phase == .ready, channelBound, let head = localEpoch, head == headEpoch else {
                    throw ConfidentialCoordinatorError.notReady
                }
                let nextRoster = roster.filter { $0.deviceId != targetDeviceId }
                guard !nextRoster.isEmpty, nextRoster.contains(where: { $0.deviceId == deviceId }) else {
                    throw ConfidentialCoordinatorError.conflict
                }
                let staged = try await engine.stageRemove(
                    roomId: roomId,
                    targetDeviceIds: [targetDeviceId],
                    roster: nextRoster
                )
                switch try await publish(staged) {
                case .confirmed:
                    break
                case let .aborted(reason):
                    throw reason
                case let .retainedUndecided(error):
                    throw error
                }
                roster = nextRoster
                _ = try await drain()
                lastRetryAfterSeconds = nil
            } catch is CancellationError {
                opened = false
                cursor = durableCursor
                throw CancellationError()
            } catch {
                throw failClosed(error)
            }
        }
    }

    /// Retires `targetDeviceId` (self or admin-targeted peer) via `/participants/retire`.
    /// Verifies server returned `rekeyRequired == true` (fail-closed) and latches `rekeyPinnedAtEpoch`
    /// so `rekeyRequired` stays `true` across same-epoch polls until the local engine's committed
    /// epoch strictly advances (`localEpoch > pinnedEpoch`).
    @discardableResult
    public func retireParticipant(targetDeviceId: String) async throws -> ConfidentialRetiredDevice {
        try await withSerialGate {
            try requireNotSelfRevoked()
            try requireEnabled()
            guard TrustPolicy.canonicalNonNilUUID(targetDeviceId) else {
                throw ConfidentialCoordinatorError.invalidInput
            }
            do {
                try await checkPersistenceBeforeOperation()
                try await honourObligation()
                guard try await catchUp() else { throw ConfidentialCoordinatorError.notReady }
                guard opened, phase == .ready, channelBound, let head = localEpoch, head == headEpoch else {
                    throw ConfidentialCoordinatorError.notReady
                }
                let signedBody = try await engine.signRetireRoomDevice(
                    roomId: roomId,
                    targetDeviceId: targetDeviceId,
                    epoch: head
                )
                let idempotencyKey = idempotencyKeyGenerator()
                guard TrustPolicy.canonicalNonNilUUID(idempotencyKey) else {
                    throw ConfidentialCoordinatorError.invalidInput
                }
                let retired: ConfidentialRetiredDevice
                do {
                    retired = try await relay.retireRoomDevice(
                        organisationId: organisationId,
                        roomId: roomId,
                        signedBody: signedBody,
                        idempotencyKey: idempotencyKey
                    )
                } catch let error as ConfidentialRelayError {
                    if error.httpStatusCode == 503 { lastRetryAfterSeconds = error.retryAfterSeconds }
                    throw mapRelayError(error)
                }
                guard retired.rekeyRequired,
                      retired.epoch == head,
                      retired.deviceId.map({ $0 == targetDeviceId }) ?? true,
                      retired.roomId.map({ $0 == roomId }) ?? true else {
                    throw ConfidentialCoordinatorError.protocolViolation
                }
                if let existingPin = rekeyPinnedAtEpoch {
                    rekeyPinnedAtEpoch = max(existingPin, head)
                } else {
                    rekeyPinnedAtEpoch = head
                }
                rekeyRequired = true
                lastRetryAfterSeconds = nil
                return retired
            } catch is CancellationError {
                opened = false
                cursor = durableCursor
                throw CancellationError()
            } catch {
                throw mapActionError(error)
            }
        }
    }

    /// Remediates `rekeyRequired` by removing stale group members not in fresh discovery (plus any
    /// valid non-self `explicitRemoveDeviceIds`) via `stageRemove`, or rotating ONLY when local
    /// membership evidence (`currentGroupDeviceIds`) is present, includes this device, and contains no stale members.
    /// Unconditionally fails closed when `currentGroupDeviceIds` is `nil` or excludes this device,
    /// and rejects `explicitRemoveDeviceIds` containing this device with `.invalidInput`.
    public func rekeyRoom(explicitRemoveDeviceIds: [String] = []) async throws {
        try await withSerialGate {
            try requireNotSelfRevoked()
            try requireEnabled()
            for candidate in explicitRemoveDeviceIds {
                guard TrustPolicy.canonicalNonNilUUID(candidate),
                      candidate != deviceId else {
                    throw ConfidentialCoordinatorError.invalidInput
                }
            }
            let validExplicit = Set(explicitRemoveDeviceIds)
            do {
                try await checkPersistenceBeforeOperation()
                try await honourObligation()
                guard try await catchUp() else { throw ConfidentialCoordinatorError.notReady }
                guard opened, phase == .ready, channelBound, let head = localEpoch, head == headEpoch else {
                    throw ConfidentialCoordinatorError.notReady
                }
                let discovery = try await fetchBoundDiscovery()
                guard discovery.epoch == head else {
                    throw ConfidentialCoordinatorError.conflict
                }
                guard let mlsMembers = await engine.currentGroupDeviceIds(roomId: roomId),
                      mlsMembers.contains(deviceId) else {
                    throw ConfidentialCoordinatorError.notReady
                }
                let activeSet = Set(discovery.deviceIds)
                let stale = mlsMembers.subtracting(activeSet).subtracting([deviceId])
                let targetsToRemove = validExplicit.union(stale)

                if !targetsToRemove.isEmpty {
                    let sortedTargets = targetsToRemove.sorted()
                    let nextRoster = roster.filter { !targetsToRemove.contains($0.deviceId) }
                    guard !nextRoster.isEmpty, nextRoster.contains(where: { $0.deviceId == deviceId }) else {
                        throw ConfidentialCoordinatorError.conflict
                    }
                    let staged = try await engine.stageRemove(
                        roomId: roomId,
                        targetDeviceIds: sortedTargets,
                        roster: nextRoster
                    )
                    switch try await publish(staged) {
                    case .confirmed:
                        break
                    case let .aborted(reason):
                        throw reason
                    case let .retainedUndecided(error):
                        throw error
                    }
                    roster = nextRoster
                    _ = try await drain()
                } else {
                    try await performRotate()
                    _ = try await drain()
                }
                lastRetryAfterSeconds = nil
            } catch is CancellationError {
                opened = false
                cursor = durableCursor
                throw CancellationError()
            } catch {
                throw failClosed(error)
            }
        }
    }

    /// Revokes `targetDeviceId` via `/devices/revoke`.
    /// On self-revoke (`targetDeviceId == deviceId`), permanently locks/fences this coordinator,
    /// wipes ONLY this device's scope in `ConfidentialTrustStore`, and unconditionally requires
    /// `onSelfDeviceRevoked` teardown to succeed (never silently reporting success when teardown
    /// capability is absent or fails — coordinator stays locked and throws `.storage`).
    @discardableResult
    public func revokeDevice(targetDeviceId: String) async throws -> ConfidentialRevokedDevice {
        try await withSerialGate {
            try requireNotSelfRevoked()
            try requireEnabled()
            guard TrustPolicy.canonicalNonNilUUID(targetDeviceId) else {
                throw ConfidentialCoordinatorError.invalidInput
            }
            do {
                try await checkPersistenceBeforeOperation()
                try await honourObligation()
                let signedBody = try await engine.signRevokeDevice(targetDeviceId: targetDeviceId)
                let idempotencyKey = idempotencyKeyGenerator()
                guard TrustPolicy.canonicalNonNilUUID(idempotencyKey) else {
                    throw ConfidentialCoordinatorError.invalidInput
                }
                let revoked: ConfidentialRevokedDevice
                do {
                    revoked = try await relay.revokeDevice(
                        organisationId: organisationId,
                        signedBody: signedBody,
                        idempotencyKey: idempotencyKey
                    )
                } catch let error as ConfidentialRelayError {
                    if error.httpStatusCode == 503 { lastRetryAfterSeconds = error.retryAfterSeconds }
                    throw mapRelayError(error)
                }
                guard revoked.deviceId == targetDeviceId, revoked.revoked else {
                    throw ConfidentialCoordinatorError.protocolViolation
                }
                if targetDeviceId == deviceId {
                    // Permanently fence coordinator before attempting local wipe.
                    selfRevokedLocked = true
                    opened = false
                    cursor = durableCursor
                    phase = .error(.authorityInvalidated)

                    var wipeFailed = false
                    if let trustStore {
                        if let scope = trustScope() {
                            do {
                                try await trustStore.wipeScope(scope)
                            } catch {
                                wipeFailed = true
                            }
                        } else {
                            // Never widen to wipeAll on a shared store when scope is invalid; fail closed.
                            wipeFailed = true
                        }
                    }
                    if let onSelfDeviceRevoked {
                        do {
                            try await onSelfDeviceRevoked()
                        } catch {
                            wipeFailed = true
                        }
                    } else {
                        // Missing vault/custody teardown capability must fail loudly rather than report success.
                        wipeFailed = true
                    }
                    if wipeFailed {
                        phase = .error(.selfRevokedWipeFailed)
                        throw ConfidentialCoordinatorError.selfRevokedWipeFailed
                    }
                }
                lastRetryAfterSeconds = nil
                return revoked
            } catch is CancellationError {
                if selfRevokedLocked {
                    phase = .error(.selfRevokedWipeFailed)
                    throw ConfidentialCoordinatorError.selfRevokedWipeFailed
                }
                opened = false
                cursor = durableCursor
                throw CancellationError()
            } catch {
                if selfRevokedLocked {
                    let mapped = mapCoordinatorError(error)
                    phase = .error(mapped)
                    throw mapped
                }
                throw mapActionError(error)
            }
        }
    }

    /// Publishes this device's cross-signing verification bundle starting from `startingRevision`
    /// or `(ownKnownVerificationRevision ?? 0) + 1`, with a single bounded retry on HTTP `409`
    /// using a strictly increasing `X-Kodera-Next-Verification-Revision` header.
    @discardableResult
    public func publishOwnVerificationBundle(
        startingRevision: UInt64? = nil
    ) async throws -> ConfidentialPublishedVerificationBundle {
        try await withSerialGate {
            try requireNotSelfRevoked()
            try requireEnabled()
            do {
                try await checkPersistenceBeforeOperation()
                try await honourObligation()
                var revision: UInt64
                if let startingRevision {
                    revision = startingRevision
                } else {
                    let known = ownKnownVerificationRevision ?? 0
                    guard known < ConfidentialCanonicalJSON.maxSafeInteger else {
                        throw ConfidentialCoordinatorError.invalidInput
                    }
                    revision = known + 1
                }
                guard (1...ConfidentialCanonicalJSON.maxSafeInteger).contains(revision) else {
                    throw ConfidentialCoordinatorError.invalidInput
                }

                for attempt in 0..<2 {
                    let signedBody = try await engine.prepareVerificationBundle(revision: revision)
                    guard signedBody.count >= 2,
                          signedBody.count <= ConfidentialRelayClient.maxVerificationBundleRequestBytes else {
                        throw ConfidentialCoordinatorError.invalidInput
                    }
                    let idempotencyKey = idempotencyKeyGenerator()
                    guard TrustPolicy.canonicalNonNilUUID(idempotencyKey) else {
                        throw ConfidentialCoordinatorError.invalidInput
                    }
                    do {
                        let published = try await relay.publishVerificationBundle(
                            organisationId: organisationId,
                            signedBody: signedBody,
                            idempotencyKey: idempotencyKey
                        )
                        guard published.deviceId == deviceId, published.revision == revision else {
                            throw ConfidentialCoordinatorError.protocolViolation
                        }
                        ownKnownVerificationRevision = published.revision
                        lastRetryAfterSeconds = nil
                        return published
                    } catch let relayError as ConfidentialRelayError {
                        if relayError.httpStatusCode == 503 {
                            lastRetryAfterSeconds = relayError.retryAfterSeconds
                        }
                        if attempt == 0 && relayError.httpStatusCode == 409 {
                            let nextRevision: UInt64? = switch relayError {
                            case let .problem(problem): problem.nextVerificationRevision
                            case let .httpStatus(_, _, nextRev, _): nextRev
                            default: nil
                            }
                            guard let nextRevision,
                                  nextRevision > revision,
                                  nextRevision <= ConfidentialCanonicalJSON.maxSafeInteger else {
                                throw ConfidentialCoordinatorError.conflict
                            }
                            revision = nextRevision
                            continue
                        }
                        throw mapRelayError(relayError)
                    }
                }
                throw ConfidentialCoordinatorError.conflict
            } catch is CancellationError {
                opened = false
                cursor = durableCursor
                throw CancellationError()
            } catch {
                throw mapActionError(error)
            }
        }
    }

    /// Fetches fresh room discovery, verifies all discovered bundles locally via Ed25519 against
    /// the authenticated room roster, computes own security code exclusively from local master key,
    /// and reconciles durable trust pins (propagating storage errors rather than downgrading `.keyChanged`).
    public func refreshDeviceTrust() async throws -> ConfidentialRoomTrustSnapshot {
        try await withSerialGate {
            try requireNotSelfRevoked()
            try requireEnabled()
            do {
                try await checkPersistenceBeforeOperation()
                try await honourObligation()
                let discovery = try await fetchBoundDiscovery()
                mergeDiscoveryRekeyState(serverRekeyRequired: discovery.rekeyRequired)
                return try await buildTrustSnapshot(using: discovery)
            } catch is CancellationError {
                opened = false
                cursor = durableCursor
                throw CancellationError()
            } catch {
                throw mapActionError(error)
            }
        }
    }

    /// Pins `targetDeviceId -> expectedMasterKeyBase64` ONLY after refreshing fresh discovery and
    /// verifying: (a) live bundle is `.signed`, (b) `bundle.signingKey == roster.signingKey`, and
    /// (c) constant-time equality `liveBundle.masterKey == expectedMasterKeyBase64` (TOCTOU defense).
    @discardableResult
    public func pinDevice(
        targetDeviceId: String,
        expectedMasterKeyBase64: String
    ) async throws -> ConfidentialRoomTrustSnapshot {
        try await withSerialGate {
            try requireNotSelfRevoked()
            try requireEnabled()
            guard TrustPolicy.canonicalNonNilUUID(targetDeviceId),
                  targetDeviceId != deviceId,
                  let expectedRaw = ConfidentialDiscoveryVerifier.decodeCanonicalBase64(expectedMasterKeyBase64, exactBytes: 32) else {
                throw ConfidentialCoordinatorError.invalidInput
            }
            guard let trustStore, let scope = trustScope() else {
                throw ConfidentialCoordinatorError.storage
            }
            do {
                try await checkPersistenceBeforeOperation()
                try await honourObligation()
                let discovery = try await fetchBoundDiscovery()
                mergeDiscoveryRekeyState(serverRekeyRequired: discovery.rekeyRequired)

                // Fail closed if discovery epoch does not match the authoritative local MLS epoch.
                guard opened,
                      phase == .ready,
                      channelBound,
                      terminalStop == nil,
                      let local = localEpoch,
                      discovery.epoch == local,
                      headEpoch == local else {
                    throw ConfidentialCoordinatorError.conflict
                }

                let verified = ConfidentialDiscoveryVerifier.verifyDiscoveredDevices(
                    organisationId: organisationId,
                    discovery: discovery,
                    roster: roster
                )
                guard let live = verified.first(where: { $0.deviceId == targetDeviceId }),
                      case .signed = live.status,
                      let liveMasterB64 = live.masterKeyBase64,
                      let liveMasterRaw = ConfidentialDiscoveryVerifier.decodeCanonicalBase64(liveMasterB64, exactBytes: 32) else {
                    throw ConfidentialCoordinatorError.conflict
                }
                guard ConfidentialConstantTime.equals(liveMasterRaw, expectedRaw) else {
                    throw ConfidentialCoordinatorError.conflict
                }
                do {
                    try await trustStore.pin(
                        deviceId: targetDeviceId,
                        masterKeyBase64: liveMasterB64,
                        scope: scope
                    )
                } catch let storeError as ConfidentialTrustStoreError {
                    throw mapTrustStoreError(storeError)
                } catch {
                    throw ConfidentialCoordinatorError.storage
                }
                return try await buildTrustSnapshot(using: discovery)
            } catch is CancellationError {
                opened = false
                cursor = durableCursor
                throw CancellationError()
            } catch {
                throw mapActionError(error)
            }
        }
    }

    /// Removes the durable verification pin for `targetDeviceId` and returns refreshed trust state.
    @discardableResult
    public func unpinDevice(targetDeviceId: String) async throws -> ConfidentialRoomTrustSnapshot {
        try await withSerialGate {
            try requireNotSelfRevoked()
            try requireEnabled()
            guard TrustPolicy.canonicalNonNilUUID(targetDeviceId),
                  targetDeviceId != deviceId else {
                throw ConfidentialCoordinatorError.invalidInput
            }
            guard let trustStore, let scope = trustScope() else {
                throw ConfidentialCoordinatorError.storage
            }
            do {
                try await checkPersistenceBeforeOperation()
                try await honourObligation()
                do {
                    try await trustStore.unpin(deviceId: targetDeviceId, scope: scope)
                } catch let storeError as ConfidentialTrustStoreError {
                    throw mapTrustStoreError(storeError)
                } catch {
                    throw ConfidentialCoordinatorError.storage
                }
                let discovery = try await fetchBoundDiscovery()
                mergeDiscoveryRekeyState(serverRekeyRequired: discovery.rekeyRequired)
                return try await buildTrustSnapshot(using: discovery)
            } catch is CancellationError {
                opened = false
                cursor = durableCursor
                throw CancellationError()
            } catch {
                throw mapActionError(error)
            }
        }
    }

    /// Publishes a self-update rotation commit. Refuses unless the drain reached head.
    public func rotate() async throws {
        try await withSerialGate {
            try requireNotSelfRevoked()
            try requireEnabled()
            do {
                try await checkPersistenceBeforeOperation()
                try await honourObligation()
                guard try await catchUp() else { throw ConfidentialCoordinatorError.notReady }
                guard opened, phase == .ready, let head = localEpoch, head == headEpoch else {
                    throw ConfidentialCoordinatorError.notReady
                }
                try await performRotate()
                _ = try await drain()
                lastRetryAfterSeconds = nil
            } catch is CancellationError {
                opened = false
                cursor = durableCursor
                throw CancellationError()
            } catch {
                throw failClosed(error)
            }
        }
    }

    /// Sends a pre-signed application envelope retaining one `Idempotency-Key` UUID across up to 3 attempts.
    /// Stops immediately on any 4xx, 503, or non-transient protocol/payload failure.
    public func sendApplication(signedBody: Data) async throws -> ConfidentialEnvelopeAccepted {
        try await withSerialGate {
            try requireNotSelfRevoked()
            try requireEnabled()
            do {
                try await checkPersistenceBeforeOperation()
                try await honourObligation()
                try requireReadyForSend()

                let idempotencyKey = idempotencyKeyGenerator()
                guard TrustPolicy.canonicalNonNilUUID(idempotencyKey) else {
                    throw ConfidentialCoordinatorError.invalidInput
                }

                return try await deliverApplication(signedBody: signedBody, idempotencyKey: idempotencyKey)
            } catch is CancellationError {
                opened = false
                cursor = durableCursor
                throw CancellationError()
            } catch {
                throw failClosed(error)
            }
        }
    }

    private func deliverApplication(
        signedBody: Data,
        idempotencyKey: String
    ) async throws -> ConfidentialEnvelopeAccepted {
        var lastError: ConfidentialCoordinatorError = .network
        for _ in 0..<sendAttempts {
            try Task.checkCancellation()
            try await honourObligation()
            do {
                let accepted = try await relay.sendApplication(
                    organisationId: organisationId,
                    roomId: roomId,
                    signedBody: signedBody,
                    idempotencyKey: idempotencyKey
                )
                lastRetryAfterSeconds = nil
                return accepted
            } catch let error {
                if error.httpStatusCode == 503 {
                    lastRetryAfterSeconds = error.retryAfterSeconds
                }
                let mapped = mapRelayError(error)
                lastError = mapped
                if let status = error.httpStatusCode, status == 503 || status < 500 {
                    break
                }
                if error == .payloadTooLarge || mapped == .protocolViolation || mapped == .relayDisabled
                    || mapped == .signedOut || mapped == .signedOutNotWiped || mapped == .invalidInput {
                    break
                }
            }
        }
        throw lastError
    }

    // MARK: - Room-to-Channel Binding & Feed Pagination

    private func catchUp() async throws -> Bool {
        if channelMismatch { throw ConfidentialCoordinatorError.channelMismatch }
        if !channelBound {
            try await bindChannel()
        }
        return try await drain()
    }

    private func bindChannel() async throws {
        guard TrustPolicy.canonicalNonNilUUID(channelId) else {
            channelMismatch = true
            channelBound = false
            throw ConfidentialCoordinatorError.channelMismatch
        }
        let discovery: ConfidentialRoomDiscovery
        do {
            discovery = try await relay.discoverRoom(
                organisationId: organisationId,
                roomId: roomId,
                deviceId: deviceId
            )
        } catch let error {
            if error.httpStatusCode == 503 { lastRetryAfterSeconds = error.retryAfterSeconds }
            throw mapRelayError(error)
        }
        guard discovery.roomId == roomId,
              discovery.channelId == channelId,
              discovery.algorithm == .openMLS else {
            channelMismatch = true
            channelBound = false
            opened = false
            phase = .error(.channelMismatch)
            throw ConfidentialCoordinatorError.channelMismatch
        }
        channelBound = true
    }

    private func drain() async throws -> Bool {
        if !opened { phase = .opening }
        confirmedInDrain = false

        for _ in 0..<pageBudget {
            try Task.checkCancellation()
            let page: ConfidentialEnvelopePage
            do {
                page = try await relay.listEnvelopes(
                    organisationId: organisationId,
                    roomId: roomId,
                    deviceId: deviceId,
                    after: cursor
                )
            } catch let error {
                if error.httpStatusCode == 503 { lastRetryAfterSeconds = error.retryAfterSeconds }
                throw mapRelayError(error)
            }
            guard page.roomId == roomId else {
                channelMismatch = true
                channelBound = false
                throw ConfidentialCoordinatorError.channelMismatch
            }
            guard !(page.hasMore && page.envelopes.isEmpty) else {
                throw ConfidentialCoordinatorError.protocolViolation
            }
            roster = page.devices
            headEpoch = page.epoch
            updateRekeyState(serverRekeyRequired: page.rekeyRequired)
            maxHead = max(maxHead, page.epoch)

            if !opened {
                switch try await openRoom(using: page) {
                case .reread:
                    continue
                case .opened:
                    break
                case .awaitingWelcome:
                    if page.hasMore {
                        cursor = page.nextAfter
                        continue
                    }
                    phase = .awaitingWelcome
                    return false
                }
            }

            if let local = localEpoch {
                try await stopOnReadmission(page: page, localEpoch: local, after: cursor)
                maxHead = max(maxHead, local)
            }

            var reread = false
            var workingCursor = cursor
            for envelope in page.envelopes where envelope.sequence > workingCursor {
                if try await ingest(envelope, workingCursor: &workingCursor) == .reread {
                    reread = true
                    break
                }
            }
            if reread { continue }

            // Re-evaluate latched `rekeyRequired` after any local epoch advance from `openRoom`/`ingest`.
            updateRekeyState(serverRekeyRequired: page.rekeyRequired)

            let nextCursor = max(workingCursor, page.nextAfter)
            if let epoch = localEpoch {
                // Only advance `durableCursor` when persistence acknowledges `.committed` or `.verifiedReplay`.
                try await persistStateAdvance(epoch: epoch, targetCursor: nextCursor)
                await claimKeys.pruneEpochsBelow(roomId: roomId, minEpoch: epoch)
            } else {
                cursor = nextCursor
                durableCursor = nextCursor
            }

            if !page.hasMore {
                if cursor < mustReach {
                    if !confirmedInDrain {
                        phase = .opening
                        return false
                    }
                    confirmedInDrain = false
                    continue
                }
                if page.epoch < maxHead {
                    phase = .opening
                    return false
                }
                phase = .ready
                return true
            }
        }
        phase = .opening
        return false
    }

    private enum OpenOutcome {
        case opened
        case reread
        case awaitingWelcome
    }

    private func openRoom(using page: ConfidentialEnvelopePage) async throws -> OpenOutcome {
        try requireNotSelfRevoked()
        try await honourObligation()
        let restored = try await engine.restore(roomId: roomId, roster: roster)
        switch restored {
        case let .withheld(epoch, parked):
            try await stopOnReadmission(page: page, localEpoch: epoch, after: cursor)
            try await settleWithheld(parked)
            opened = false
            return .reread

        case let .state(epoch, pendingCommit, confirmedSequence):
            if let stop = try await engine.readStopMark(roomId: roomId) {
                try stopPermanently(stop)
            }
            try await stopOnReadmission(page: page, localEpoch: epoch, after: cursor)
            mustReach = max(mustReach, confirmedSequence)
            opened = true
            localEpoch = epoch
            if let pendingCommit {
                switch try await publish(pendingCommit) {
                case .confirmed:
                    opened = false
                    return .reread
                case let .aborted(reason):
                    throw reason
                case let .retainedUndecided(error):
                    throw error
                }
            }
            return .opened

        case let .refused(error):
            if case let .terminal(stop) = error {
                try stopPermanently(stop)
            }
            throw error

        case .absent:
            break
        }

        if let welcome = page.envelopes.last(where: { $0.kind == .welcome }) {
            let effectiveRoster = welcome.roster ?? roster
            let joined: Result<UInt64, ConfidentialCoordinatorError>
            do {
                joined = try await engine.join(roomId: roomId, welcome: welcome, roster: effectiveRoster)
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                if welcome.roster == nil && welcome.epoch < page.epoch {
                    try await halt(.catchUpRequired)
                }
                throw error
            }
            switch joined {
            case let .success(epoch):
                try await persistStateAdvance(epoch: epoch, targetCursor: welcome.sequence)
                opened = true
                localEpoch = epoch
                await claimKeys.pruneEpochsBelow(roomId: roomId, minEpoch: epoch)
                return .opened
            case let .failure(error):
                if welcome.roster == nil && welcome.epoch < page.epoch {
                    try await halt(.catchUpRequired)
                }
                throw error
            }
        }

        let isSolo = cursor == 0
            && page.epoch == 0
            && page.devices.count == 1
            && page.devices[0].deviceId == deviceId
            && page.devices[0].signingKeyBase64 == signingKeyBase64
            && !page.envelopes.contains(where: { $0.kind != .application })
        guard isSolo else { return .awaitingWelcome }

        let createdEpoch = try await engine.create(roomId: roomId)
        try await persistStateAdvance(epoch: createdEpoch, targetCursor: cursor)
        opened = true
        localEpoch = createdEpoch
        return .opened
    }

    private enum IngestStep {
        case done
        case reread
    }

    private func ingest(_ envelope: ConfidentialRelayEnvelope, workingCursor: inout UInt64) async throws -> IngestStep {
        try requireNotSelfRevoked()
        let effectiveRoster = envelope.roster ?? roster
        var result = try await engine.ingest(roomId: roomId, envelope: envelope, roster: effectiveRoster)

        if result == .conflict {
            let restored = try await engine.restore(roomId: roomId, roster: roster)
            switch restored {
            case let .withheld(_, parked):
                try await settleWithheld(parked)
                opened = false
                return .reread
            case let .state(_, pendingCommit, _):
                if let pendingCommit {
                    switch try await publish(pendingCommit) {
                    case .confirmed:
                        opened = false
                        return .reread
                    case let .aborted(reason):
                        throw reason
                    case let .retainedUndecided(error):
                        throw error
                    }
                }
                result = try await engine.ingest(roomId: roomId, envelope: envelope, roster: effectiveRoster)
            case let .refused(error):
                throw error
            case .absent:
                throw ConfidentialCoordinatorError.notReady
            }
        }

        switch result {
        case let .ingested(newEpoch):
            if let newEpoch { localEpoch = newEpoch }
            workingCursor = envelope.sequence
            return .done
        case .replay:
            workingCursor = envelope.sequence
            return .done
        case .undecryptable:
            guard envelope.kind == .application else {
                if envelope.roster == nil && envelope.epoch < headEpoch {
                    try await halt(.catchUpRequired)
                }
                throw ConfidentialCoordinatorError.conflict
            }
            workingCursor = envelope.sequence
            return .done
        case .conflict:
            throw ConfidentialCoordinatorError.conflict
        case let .refused(error):
            if case let .terminal(stop) = error {
                try stopPermanently(stop)
            }
            if envelope.kind != .application && envelope.roster == nil && envelope.epoch < headEpoch {
                try await halt(.catchUpRequired)
            }
            throw error
        }
    }

    // MARK: - Withheld (Parked) Commit Settlement

    private func settleWithheld(_ parked: ConfidentialParkedCommit?) async throws {
        try requireNotSelfRevoked()
        try await honourObligation()
        guard let parked, let staged = parseCommitIdentity(parked.commitRequestBody) else {
            throw ConfidentialCoordinatorError.forbidden
        }
        // Always use the parked commit's own bound `claimTargets` (carrying non-optional expected UUIDs);
        // never reconstruct a nil fallback key that could delete a newer replacement claim.
        let claimTargets = parked.claimTargets
        let pending = ConfidentialPendingCommit(
            id: parked.id,
            commitRequestBody: parked.commitRequestBody,
            claimTargets: claimTargets
        )

        switch await decide(pending: pending, staged: staged) {
        case let .accepted(sequence, epoch):
            guard let recordedRoster = await recordedCommitRoster(sequence: sequence, epoch: staged.epoch + 1) else {
                throw ConfidentialCoordinatorError.notReady
            }
            let restored = try await engine.restore(roomId: roomId, roster: recordedRoster)
            guard case let .state(_, restoredPending, _) = restored else {
                throw ConfidentialCoordinatorError.notReady
            }
            guard let restoredPending, restoredPending.id == parked.id else {
                throw ConfidentialCoordinatorError.conflict
            }
            maxHead = max(maxHead, epoch)
            try await confirm(pending: restoredPending, sequence: sequence)
            await settleTargetClaims(claimTargets, epoch: staged.epoch)
            await claimKeys.pruneEpochsBelow(roomId: roomId, minEpoch: epoch)
            return

        case let .refused(status):
            let abortedEpoch = try await engine.abort(roomId: roomId, pendingCommitId: parked.id, roster: roster)
            localEpoch = abortedEpoch
            await settleTargetClaims(claimTargets, epoch: staged.epoch)
            throw status == 403 ? ConfidentialCoordinatorError.forbidden : ConfidentialCoordinatorError.conflict

        case .undecided:
            guard let admitted = try await admittedParkedTargets(parked: parked, epoch: staged.epoch) else {
                throw ConfidentialCoordinatorError.network
            }
            let restored = try await engine.restore(roomId: roomId, roster: roster + admitted)
            guard case let .state(_, restoredPending, _) = restored else {
                throw ConfidentialCoordinatorError.network
            }
            guard let restoredPending, restoredPending.id == parked.id else {
                throw ConfidentialCoordinatorError.conflict
            }
            let pendingWithTargets = ConfidentialPendingCommit(
                id: restoredPending.id,
                commitRequestBody: restoredPending.commitRequestBody,
                claimTargets: claimTargets
            )
            // Centralized settlement happens inside `publish()`.
            switch try await publish(pendingWithTargets) {
            case .confirmed:
                return
            case let .aborted(reason):
                throw reason
            case let .retainedUndecided(error):
                throw error
            }
        }
    }

    private func recordedCommitRoster(sequence: UInt64, epoch: UInt64) async -> [ConfidentialRosterEntry]? {
        guard sequence >= 1 else { return nil }
        do {
            let page = try await relay.listEnvelopes(
                organisationId: organisationId,
                roomId: roomId,
                deviceId: deviceId,
                after: sequence - 1
            )
            guard let envelope = page.envelopes.first(where: { $0.sequence == sequence }),
                  envelope.kind == .commit,
                  envelope.epoch == epoch,
                  let recorded = envelope.roster else {
                return nil
            }
            return recorded
        } catch let error {
            if error.httpStatusCode == 503 { lastRetryAfterSeconds = error.retryAfterSeconds }
            return nil
        }
    }

    private func admittedParkedTargets(
        parked: ConfidentialParkedCommit,
        epoch: UInt64
    ) async throws -> [ConfidentialRosterEntry]? {
        let missing = parked.targets.filter { target in
            !roster.contains(where: { $0.deviceId == target.deviceId })
        }
        guard !missing.isEmpty, headEpoch == epoch else { return nil }

        var admitted: [ConfidentialRosterEntry] = []
        admitted.reserveCapacity(missing.count)
        for target in missing {
            guard let retained = try await claimKeys.retainedClaim(
                roomId: roomId, targetDeviceId: target.deviceId, epoch: epoch
            ) else {
                return nil
            }
            if let bound = parked.claimTargets.first(where: { $0.targetDeviceId == target.deviceId }),
               retained.idempotencyKey != bound.expectedKey.uuidString.lowercased() {
                return nil
            }
            let outcome: ConfidentialOperationOutcome
            do {
                outcome = try await relay.readOperation(
                    organisationId: organisationId,
                    roomId: roomId,
                    operationId: retained.idempotencyKey,
                    operation: .claimKeyPackage,
                    signedBody: retained.signedRequestBody
                )
            } catch let error {
                if error.httpStatusCode == 503 { lastRetryAfterSeconds = error.retryAfterSeconds }
                return nil
            }
            guard case let .acceptedClaim(requestEpoch, _, acceptedEpoch, targetDeviceId, _) = outcome,
                  requestEpoch == epoch,
                  acceptedEpoch == epoch,
                  targetDeviceId == target.deviceId else {
                return nil
            }

            try await honourObligation()
            let claim: ConfidentialKeyPackageClaim
            do {
                claim = try await relay.claimKeyPackage(
                    organisationId: organisationId,
                    roomId: roomId,
                    signedBody: retained.signedRequestBody,
                    idempotencyKey: retained.idempotencyKey
                )
            } catch let error {
                if error.httpStatusCode == 503 { lastRetryAfterSeconds = error.retryAfterSeconds }
                return nil
            }
            guard claim.deviceId == target.deviceId,
                  claim.epoch == epoch,
                  claim.signingKeyBase64 == target.signingKeyBase64 else {
                return nil
            }
            admitted.append(target)
        }
        return admitted
    }

    private func settleTargetClaims(_ targets: [ConfidentialClaimTarget], epoch: UInt64) async {
        for target in targets {
            await claimKeys.settle(
                roomId: roomId,
                targetDeviceId: target.targetDeviceId,
                epoch: epoch,
                expectedKey: target.expectedKey
            )
        }
    }

    // MARK: - Staged-Commit Loop (NEVER-ABORT-ON-UNKNOWN)

    private struct StagedCommitIdentity {
        let epoch: UInt64
        let digestHex: String
    }

    private func parseCommitIdentity(_ body: Data) -> StagedCommitIdentity? {
        guard let obj = try? StrictJSON.parse(body, byteLimit: ConfidentialRelayClient.maxCommitRequestBytes).object,
              let rawEpoch = obj["epoch"]?.integer,
              rawEpoch >= 0,
              UInt64(rawEpoch) <= ConfidentialCanonicalJSON.maxSafeInteger,
              let b64 = obj["ciphertext"]?.string,
              !b64.isEmpty,
              b64.utf8.count % 4 == 0,
              let rawCiphertext = Data(base64Encoded: b64),
              (16...262_144).contains(rawCiphertext.count),
              rawCiphertext.base64EncodedString() == b64 else {
            return nil
        }
        let digestHex = SHA256.hash(data: rawCiphertext).map { String(format: "%02x", $0) }.joined()
        return StagedCommitIdentity(epoch: UInt64(rawEpoch), digestHex: digestHex)
    }

    private enum CommitDecision {
        case accepted(sequence: UInt64, epoch: UInt64)
        case refused(status: Int?)
        case undecided
    }

    private enum CommitSettlement {
        case confirmed(sequence: UInt64)
        case aborted(reason: ConfidentialCoordinatorError)
        case retainedUndecided(error: ConfidentialCoordinatorError)
    }

    private func publish(_ pending: ConfidentialPendingCommit) async throws -> CommitSettlement {
        try requireNotSelfRevoked()
        try await honourObligation()
        let staged = parseCommitIdentity(pending.commitRequestBody)

        var commitFailure: ConfidentialCoordinatorError?
        var mismatch = false
        var acceptedSequence: UInt64?
        var acceptedEpoch: UInt64?

        do {
            let committed = try await relay.commitEpoch(
                organisationId: organisationId,
                roomId: roomId,
                signedBody: pending.commitRequestBody,
                idempotencyKey: pending.id
            )
            if let staged,
               committed.epoch == staged.epoch + 1,
               committed.commitSha256 == staged.digestHex {
                acceptedSequence = committed.commitSequence
                acceptedEpoch = committed.epoch
            } else {
                mismatch = true
                commitFailure = .network
            }
        } catch let error {
            if error.httpStatusCode == 503 { lastRetryAfterSeconds = error.retryAfterSeconds }
            commitFailure = mapRelayError(error)
        }

        if let acceptedSequence, let acceptedEpoch {
            maxHead = max(maxHead, acceptedEpoch)
            try await confirm(pending: pending, sequence: acceptedSequence)
            if let staged {
                await settleTargetClaims(pending.claimTargets, epoch: staged.epoch)
            }
            await claimKeys.pruneEpochsBelow(roomId: roomId, minEpoch: acceptedEpoch)
            return .confirmed(sequence: acceptedSequence)
        }

        switch await decide(pending: pending, staged: staged) {
        case let .accepted(sequence, epoch):
            maxHead = max(maxHead, epoch)
            try await confirm(pending: pending, sequence: sequence)
            if let staged {
                await settleTargetClaims(pending.claimTargets, epoch: staged.epoch)
            }
            await claimKeys.pruneEpochsBelow(roomId: roomId, minEpoch: epoch)
            return .confirmed(sequence: sequence)

        case let .refused(status):
            let abortedEpoch = try await engine.abort(roomId: roomId, pendingCommitId: pending.id, roster: roster)
            localEpoch = abortedEpoch
            if let staged {
                await settleTargetClaims(pending.claimTargets, epoch: staged.epoch)
            }
            let reason: ConfidentialCoordinatorError = status == 403 ? .forbidden : .conflict
            return .aborted(reason: reason)

        case .undecided:
            return .retainedUndecided(error: mismatch ? .network : (commitFailure ?? .network))
        }
    }

    private func decide(pending: ConfidentialPendingCommit, staged: StagedCommitIdentity?) async -> CommitDecision {
        guard let staged else { return .undecided }
        let outcome: ConfidentialOperationOutcome
        do {
            outcome = try await relay.readOperation(
                organisationId: organisationId,
                roomId: roomId,
                operationId: pending.id,
                operation: .commitEpoch,
                signedBody: pending.commitRequestBody
            )
        } catch let error {
            if error.httpStatusCode == 503 { lastRetryAfterSeconds = error.retryAfterSeconds }
            return .undecided
        }

        switch outcome {
        case let .acceptedCommit(requestEpoch, _, epoch, commitSequence, commitSha256):
            guard requestEpoch == staged.epoch,
                  epoch == staged.epoch + 1,
                  commitSha256 == staged.digestHex else {
                return .undecided
            }
            return .accepted(sequence: commitSequence, epoch: epoch)

        case let .refused(operation, requestEpoch, _, status):
            guard operation == .commit,
                  requestEpoch == staged.epoch,
                  (400...499).contains(status),
                  status != 429 else {
                return .undecided
            }
            return .refused(status: status)

        case let .superseded(operation, requestEpoch, roomEpoch):
            guard operation == .commit,
                  requestEpoch == staged.epoch,
                  roomEpoch > staged.epoch else {
                return .undecided
            }
            return .refused(status: nil)

        case .acceptedClaim, .unknown:
            return .undecided
        }
    }

    private func confirm(pending: ConfidentialPendingCommit, sequence: UInt64) async throws {
        try requireNotSelfRevoked()
        let newEpoch = try await engine.confirm(roomId: roomId, pendingCommitId: pending.id, sequence: sequence)
        try await persistStateAdvance(epoch: newEpoch, targetCursor: cursor)
        mustReach = max(mustReach, sequence)
        confirmedInDrain = true
        localEpoch = newEpoch
    }

    private func persistStateAdvance(epoch: UInt64, targetCursor: UInt64) async throws {
        if let hook = persistenceHook {
            let ack = try await hook.didAdvanceState(roomId: roomId, epoch: epoch, cursor: targetCursor)
            switch ack {
            case let .committed(committedEpoch, committedCursor):
                guard committedEpoch == epoch, committedCursor >= targetCursor else {
                    throw ConfidentialCoordinatorError.storage
                }
                cursor = committedCursor
                durableCursor = committedCursor
            case .verifiedReplay:
                cursor = targetCursor
                durableCursor = max(durableCursor, targetCursor)
            case .unavailable:
                // Not durably persisted; leave durableCursor untouched so failure rolls back safely.
                cursor = targetCursor
            }
        } else {
            cursor = targetCursor
            durableCursor = targetCursor
        }
    }

    // MARK: - Claim & Rotate Helpers

    private enum ClaimOutcome {
        case claimed(ConfidentialKeyPackageClaim, key: String)
        case gone
    }

    private func claim(targetDeviceId: String, epoch: UInt64) async throws -> ClaimOutcome {
        try await honourObligation()
        let retained: ConfidentialRetainedClaim
        do {
            retained = try await claimKeys.retainClaim(
                roomId: roomId,
                targetDeviceId: targetDeviceId,
                epoch: epoch,
                sign: { [engine, roomId] in
                    try await engine.signClaim(roomId: roomId, targetDeviceId: targetDeviceId, epoch: epoch)
                }
            )
        } catch let error as ConfidentialCoordinatorError {
            throw error
        } catch {
            throw ConfidentialCoordinatorError.storage
        }
        guard let retainedUUID = UUID(uuidString: retained.idempotencyKey),
              TrustPolicy.canonicalNonNilUUID(retainedUUID.uuidString.lowercased()) else {
            throw ConfidentialCoordinatorError.storage
        }
        try await honourObligation()

        do {
            let claimed = try await relay.claimKeyPackage(
                organisationId: organisationId,
                roomId: roomId,
                signedBody: retained.signedRequestBody,
                idempotencyKey: retained.idempotencyKey
            )
            return .claimed(claimed, key: retained.idempotencyKey)
        } catch let error {
            if error.httpStatusCode == 503 { lastRetryAfterSeconds = error.retryAfterSeconds }

            // Only Core's typed 410 `package-unavailable` counts as a spent slot.
            if case let .problem(problem) = error,
               problem.status == 410,
               problem.type == ConfidentialProblemType.packageUnavailable {
                await claimKeys.settle(
                    roomId: roomId, targetDeviceId: targetDeviceId, epoch: epoch, expectedKey: retainedUUID
                )
                return .gone
            }

            // Only Core's typed 404 `not-found` counts as device unavailable.
            if case let .problem(problem) = error,
               problem.status == 404,
               problem.type == ConfidentialProblemType.notFound {
                await claimKeys.settle(
                    roomId: roomId, targetDeviceId: targetDeviceId, epoch: epoch, expectedKey: retainedUUID
                )
                throw ConfidentialCoordinatorError.deviceUnavailable
            }

            // Generic 410 / 404 / 409 / 429 / 503 / transport: consult readOperation; settle ONLY on refused/superseded.
            if let outcome = try? await relay.readOperation(
                organisationId: organisationId,
                roomId: roomId,
                operationId: retained.idempotencyKey,
                operation: .claimKeyPackage,
                signedBody: retained.signedRequestBody
            ) {
                switch outcome {
                case let .refused(operation, requestEpoch, _, status)
                    where operation == .claim && requestEpoch == epoch && (400...499).contains(status) && status != 429:
                    await claimKeys.settle(
                        roomId: roomId, targetDeviceId: targetDeviceId, epoch: epoch, expectedKey: retainedUUID
                    )
                case let .superseded(operation, requestEpoch, roomEpoch)
                    where operation == .claim && requestEpoch == epoch && roomEpoch > epoch:
                    await claimKeys.settle(
                        roomId: roomId, targetDeviceId: targetDeviceId, epoch: epoch, expectedKey: retainedUUID
                    )
                default:
                    break
                }
            }

            throw mapRelayError(error)
        }
    }

    private func performRotate() async throws {
        let pending = try await engine.stageRotate(roomId: roomId, roster: roster)
        switch try await publish(pending) {
        case .confirmed:
            return
        case let .aborted(reason):
            throw reason
        case let .retainedUndecided(error):
            throw error
        }
    }

    // MARK: - Stop Obligations & Guards

    private func stopOnReadmission(
        page: ConfidentialEnvelopePage,
        localEpoch: UInt64,
        after: UInt64
    ) async throws {
        let hasNewerWelcome = page.envelopes.contains { envelope in
            envelope.kind == .welcome && envelope.sequence > after && envelope.epoch > localEpoch
        }
        if hasNewerWelcome {
            try await halt(.reAdmissionRequired)
        }
    }

    private func halt(_ stop: ConfidentialRoomTerminalStop) async throws -> Never {
        let kept = await obligations.write(roomId: roomId, stop: stop)
        do {
            try await engine.sealStop(roomId: roomId, stop: stop)
            await obligations.clear(roomId: roomId)
            try stopPermanently(stop)
        } catch let error as ConfidentialCoordinatorError {
            if case .terminal = error {
                await obligations.clear(roomId: roomId)
                throw error
            }
            if !kept { try stopPermanently(stop) }
            throw ConfidentialCoordinatorError.storage
        } catch {
            if !kept { try stopPermanently(stop) }
            throw ConfidentialCoordinatorError.storage
        }
    }

    private func stopPermanently(_ stop: ConfidentialRoomTerminalStop) throws -> Never {
        terminalStop = stop
        opened = false
        cursor = durableCursor
        let err = ConfidentialCoordinatorError.terminal(stop)
        phase = .error(err)
        throw err
    }

    private func honourObligation() async throws {
        try requireNotSelfRevoked()
        if let terminalStop {
            throw ConfidentialCoordinatorError.terminal(terminalStop)
        }
        let owed: ConfidentialRoomTerminalStop?
        do {
            owed = try await obligations.read(roomId: roomId)
        } catch let error as ConfidentialCoordinatorError {
            throw error
        } catch {
            throw ConfidentialCoordinatorError.storage
        }
        if let owed {
            try await halt(owed)
        }
    }

    private func failClosed(_ error: any Error) -> ConfidentialCoordinatorError {
        let mapped: ConfidentialCoordinatorError
        if let coordinatorError = error as? ConfidentialCoordinatorError {
            mapped = coordinatorError
        } else {
            mapped = .storage
        }
        if case let .terminal(stop) = mapped {
            terminalStop = stop
        }
        opened = false
        cursor = durableCursor
        phase = .error(mapped)
        return mapped
    }

    private func requireNotSelfRevoked() throws {
        if selfRevokedLocked {
            throw ConfidentialCoordinatorError.authorityInvalidated
        }
    }

    private func updateRekeyState(serverRekeyRequired: Bool) {
        if let pinned = rekeyPinnedAtEpoch {
            if let local = localEpoch, local > pinned {
                rekeyPinnedAtEpoch = nil
                rekeyRequired = serverRekeyRequired
            } else {
                rekeyRequired = true
            }
        } else {
            rekeyRequired = serverRekeyRequired
        }
    }

    /// Applies `discovery.rekeyRequired` monotonically: discovery may latch `rekeyRequired = true`,
    /// but MUST NEVER clear an existing `rekeyRequired == true` flag without a local MLS epoch
    /// advance processed through `drain()`.
    private func mergeDiscoveryRekeyState(serverRekeyRequired: Bool) {
        let heldByRetire: Bool
        if let pinned = rekeyPinnedAtEpoch {
            heldByRetire = (localEpoch.map { $0 <= pinned } ?? true)
        } else {
            heldByRetire = false
        }
        rekeyRequired = rekeyRequired || serverRekeyRequired || heldByRetire
    }

    private func fetchBoundDiscovery() async throws -> ConfidentialRoomDiscovery {
        if channelMismatch { throw ConfidentialCoordinatorError.channelMismatch }
        guard TrustPolicy.canonicalNonNilUUID(channelId) else {
            channelMismatch = true
            channelBound = false
            throw ConfidentialCoordinatorError.channelMismatch
        }
        let discovery: ConfidentialRoomDiscovery
        do {
            discovery = try await relay.discoverRoom(
                organisationId: organisationId,
                roomId: roomId,
                deviceId: deviceId
            )
        } catch let error {
            if error.httpStatusCode == 503 { lastRetryAfterSeconds = error.retryAfterSeconds }
            throw mapRelayError(error)
        }
        guard discovery.roomId == roomId,
              discovery.channelId == channelId,
              discovery.algorithm == .openMLS else {
            channelMismatch = true
            channelBound = false
            opened = false
            phase = .error(.channelMismatch)
            throw ConfidentialCoordinatorError.channelMismatch
        }
        channelBound = true
        return discovery
    }

    private func trustScope() -> ConfidentialTrustScope? {
        guard let membershipId else { return nil }
        return try? ConfidentialTrustScope(
            organisationId: organisationId,
            membershipId: membershipId,
            ownDeviceId: deviceId
        )
    }

    private func buildTrustSnapshot(using discovery: ConfidentialRoomDiscovery) async throws -> ConfidentialRoomTrustSnapshot {
        let pinnedKeys: [String: String]
        if let trustStore {
            guard let scope = trustScope() else {
                throw ConfidentialCoordinatorError.invalidInput
            }
            do {
                pinnedKeys = try await trustStore.pinnedMasterKeys(for: scope)
            } catch let storeError as ConfidentialTrustStoreError {
                throw mapTrustStoreError(storeError)
            } catch {
                // Never swallow trust-store read errors (would downgrade .keyChanged to .unverifiedSigned).
                throw ConfidentialCoordinatorError.storage
            }
        } else {
            pinnedKeys = [:]
        }

        let ownLocalMasterKeyBase64 = await engine.ownCrossSigningMasterKeyBase64()
        let epochConsistent = (localEpoch != nil && discovery.epoch == localEpoch && headEpoch == localEpoch)
        let isReady = opened && phase == .ready && channelBound && terminalStop == nil && epochConsistent
        return ConfidentialDiscoveryVerifier.evaluateRoomTrust(
            organisationId: organisationId,
            discovery: discovery,
            roster: roster,
            ownDeviceId: deviceId,
            ownSigningKeyBase64: signingKeyBase64,
            ownLocalMasterKeyBase64: ownLocalMasterKeyBase64,
            pinnedMasterKeys: pinnedKeys,
            effectiveRekeyRequired: rekeyRequired,
            sessionReady: isReady
        )
    }

    private func mapCoordinatorError(_ error: any Error) -> ConfidentialCoordinatorError {
        if let coordinatorError = error as? ConfidentialCoordinatorError {
            return coordinatorError
        }
        if let storeError = error as? ConfidentialTrustStoreError {
            return mapTrustStoreError(storeError)
        }
        if let relayError = error as? ConfidentialRelayError {
            return mapRelayError(relayError)
        }
        return .storage
    }

    private func mapActionError(_ error: any Error) -> ConfidentialCoordinatorError {
        let mapped = mapCoordinatorError(error)
        switch mapped {
        case .terminal, .channelMismatch, .authorityInvalidated, .signedOut, .signedOutNotWiped, .relayDisabled:
            return failClosed(mapped)
        default:
            return mapped
        }
    }

    private func mapTrustStoreError(_ error: ConfidentialTrustStoreError) -> ConfidentialCoordinatorError {
        switch error {
        case .invalidInput: return .invalidInput
        case .authorityInvalidated: return .authorityInvalidated
        case .storage: return .storage
        }
    }

    private func requireEnabled() throws {
        guard featureGate.isEnabled else {
            throw ConfidentialCoordinatorError.relayDisabled
        }
    }

    private func checkPersistenceBeforeOperation() async throws {
        guard let persistenceHook else { return }
        do {
            try await persistenceHook.beforeOperation(roomId: roomId)
        } catch let error as ConfidentialCoordinatorError {
            if case let .terminal(stop) = error {
                terminalStop = stop
            }
            throw error
        } catch {
            throw ConfidentialCoordinatorError.storage
        }
    }

    private func requireReadyForAdd() throws {
        if let terminalStop { throw ConfidentialCoordinatorError.terminal(terminalStop) }
        if channelMismatch { throw ConfidentialCoordinatorError.channelMismatch }
        guard opened, phase == .ready, channelBound else { throw ConfidentialCoordinatorError.notReady }
        guard !rekeyRequired else { throw ConfidentialCoordinatorError.rekeyRequired }
    }

    private func requireReadyForSend() throws {
        if let terminalStop { throw ConfidentialCoordinatorError.terminal(terminalStop) }
        if channelMismatch { throw ConfidentialCoordinatorError.channelMismatch }
        guard opened, phase == .ready, channelBound else { throw ConfidentialCoordinatorError.notReady }
        guard !rekeyRequired else { throw ConfidentialCoordinatorError.rekeyRequired }
    }

    private func mapRelayError(_ error: ConfidentialRelayError) -> ConfidentialCoordinatorError {
        switch error {
        case .relayDisabled:
            return .relayDisabled
        case .invalidInput:
            return .invalidInput
        case .payloadTooLarge, .protocolViolation:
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
                return .unauthorised
            case 403:
                return .forbidden
            case 409:
                return .conflict
            case 429 where problem.type == ConfidentialProblemType.operationCap:
                return .operationCap
            case 503:
                return .serviceUnavailable(retryAfterSeconds: problem.retryAfterSeconds)
            default:
                return .network
            }
        case let .httpStatus(status, retryAfterSeconds, _, _):
            switch status {
            case 401:
                return .unauthorised
            case 403:
                return .forbidden
            case 409:
                return .conflict
            case 503:
                return .serviceUnavailable(retryAfterSeconds: retryAfterSeconds)
            default:
                return .network
            }
        }
    }
}
