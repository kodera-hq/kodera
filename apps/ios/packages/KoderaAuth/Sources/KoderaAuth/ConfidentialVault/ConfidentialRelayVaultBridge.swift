import Foundation
import KoderaClient
import KoderaDomain

/// Engine-produced mutually consistent room persistence bundle bound to exact expected CAS generations.
public struct ConfidentialEngineRoomTransaction: Equatable, Sendable {
    public let expectedRoomGeneration: UInt64
    public let expectedMarksGeneration: UInt64
    public let epoch: UInt64
    public let cursor: UInt64
    public let checkpoint: Data
    public let marks: Data
    public let pendingSends: [ConfidentialPendingSend]
    public let historyPin: ConfidentialHistoryPin?

    public init(
        expectedRoomGeneration: UInt64,
        expectedMarksGeneration: UInt64,
        epoch: UInt64,
        cursor: UInt64,
        checkpoint: Data,
        marks: Data,
        pendingSends: [ConfidentialPendingSend] = [],
        historyPin: ConfidentialHistoryPin? = nil
    ) {
        self.expectedRoomGeneration = expectedRoomGeneration
        self.expectedMarksGeneration = expectedMarksGeneration
        self.epoch = epoch
        self.cursor = cursor
        self.checkpoint = checkpoint
        self.marks = marks
        self.pendingSends = pendingSends
        self.historyPin = historyPin
    }
}

/// Engine-produced terminal stop transaction pairing the exact `KRS1` stop sentinel with
/// freshly authenticated terminal marks, explicit pending-sends handoff, and expected CAS generations.
public struct ConfidentialEngineTerminalStopTransaction: Equatable, Sendable {
    public let stop: ConfidentialRoomTerminalStop
    public let expectedRoomGeneration: UInt64
    public let expectedMarksGeneration: UInt64
    public let marks: Data
    public let pendingSends: [ConfidentialPendingSend]

    public init(
        stop: ConfidentialRoomTerminalStop,
        expectedRoomGeneration: UInt64,
        expectedMarksGeneration: UInt64,
        marks: Data,
        pendingSends: [ConfidentialPendingSend] = []
    ) {
        self.stop = stop
        self.expectedRoomGeneration = expectedRoomGeneration
        self.expectedMarksGeneration = expectedMarksGeneration
        self.marks = marks
        self.pendingSends = pendingSends
    }
}

/// Bridges `ConfidentialRelayCoordinator` onto the G-05 `AtomicConfidentialVaultStore`,
/// enforcing the debug/staging feature gate, `ConfidentialAuthorityToken` liveness,
/// exact expected-generation engine-owned room CAS updates, durable `FileConfidentialClaimKeyStore`,
/// and honest engine-authenticated `KRS1` stop persistence.
public actor ConfidentialVaultRelayBridge: ConfidentialCoordinatorPersistenceHook, ConfidentialHaltObligationStore {
    public let store: AtomicConfidentialVaultStore
    public let authority: ConfidentialAuthorityToken
    public let scope: ConfidentialRoomScope
    public let featureGate: ConfidentialRelayFeatureGate

    /// Optional engine-owned transaction supplier invoked when room state advances.
    /// Defaults to `nil` (no-op) so the bridge never fabricates a CAS write from a stale checkpoint.
    private let transactionProvider: (@Sendable (_ epoch: UInt64, _ cursor: UInt64) async throws -> ConfidentialEngineRoomTransaction?)?
    /// Optional engine-owned terminal stop transaction supplier producing freshly authenticated terminal marks.
    /// When `nil` or failing, `write(roomId:stop:)` honestly returns `false` without reusing stale marks.
    private let terminalStopTransactionProvider: (@Sendable (_ stop: ConfidentialRoomTerminalStop) async throws -> ConfidentialEngineTerminalStopTransaction?)?
    private var inMemoryObligations: [String: ConfidentialRoomTerminalStop] = [:]

    public init(
        store: AtomicConfidentialVaultStore,
        authority: ConfidentialAuthorityToken,
        scope: ConfidentialRoomScope,
        featureGate: ConfidentialRelayFeatureGate = ConfidentialRelayFeatureGate(),
        transactionProvider: (@Sendable (_ epoch: UInt64, _ cursor: UInt64) async throws -> ConfidentialEngineRoomTransaction?)? = nil,
        terminalStopTransactionProvider: (@Sendable (_ stop: ConfidentialRoomTerminalStop) async throws -> ConfidentialEngineTerminalStopTransaction?)? = nil
    ) {
        self.store = store
        self.authority = authority
        self.scope = scope
        self.featureGate = featureGate
        self.transactionProvider = transactionProvider
        self.terminalStopTransactionProvider = terminalStopTransactionProvider
    }

    // MARK: - Vault-Guarded State & CAS Operations

    public func loadSnapshot() async throws -> ConfidentialVaultSnapshot {
        try requireGateAndAuthority()
        return try await store.loadSnapshotAsync()
    }

    public func persistDevice(_ request: ConfidentialDeviceCasRequest) async throws -> ConfidentialDeviceAck {
        try requireGateAndAuthority()
        return try await store.compareAndSwapDeviceAsync(request)
    }

    public func persistInitialRoom(_ request: ConfidentialInitialRoomCasRequest) async throws -> ConfidentialCasOutcome {
        try requireGateAndAuthority()
        guard request.scope == scope else { throw ConfidentialVaultError.invalidInput }
        return try await store.compareAndSwapInitialRoomAsync(request)
    }

    /// Atomically commits a complete engine-owned room transaction bound to explicit
    /// `expectedRoomGeneration` and `expectedMarksGeneration` (rejecting stale generations even
    /// when `epoch` and `cursor` are unchanged).
    public func persistRoomTransaction(
        _ tx: ConfidentialEngineRoomTransaction
    ) async throws -> ConfidentialCasAck {
        try requireGateAndAuthority()
        let snapshot = try await store.loadSnapshotAsync()
        guard let current = snapshot.rooms[scope.roomID] else {
            throw ConfidentialVaultError.hostStorageConflict
        }
        guard current.request.scope == scope else {
            throw ConfidentialVaultError.invalidInput
        }
        guard !Self.isStopCheckpoint(current.request.checkpoint) else {
            throw ConfidentialVaultError.hostStorageConflict
        }
        guard current.request.roomGen == tx.expectedRoomGeneration,
              current.request.marksGen == tx.expectedMarksGeneration else {
            throw ConfidentialVaultError.hostStorageConflict
        }
        guard tx.epoch >= current.request.epoch, tx.cursor >= current.request.cursor else {
            throw ConfidentialVaultError.hostStorageConflict
        }
        let nextRequest = ConfidentialRoomCasRequest(
            scope: scope,
            expectedRoomGen: tx.expectedRoomGeneration,
            roomGen: tx.expectedRoomGeneration + 1,
            expectedMarksGen: tx.expectedMarksGeneration,
            marksGen: tx.expectedMarksGeneration + 1,
            epoch: tx.epoch,
            cursor: tx.cursor,
            checkpoint: tx.checkpoint,
            marks: tx.marks,
            pendingSends: tx.pendingSends,
            historyPin: tx.historyPin
        )
        let outcome = try await store.compareAndSwapRoomAsync(nextRequest)
        switch outcome {
        case let .committed(ack):
            return ack
        }
    }

    /// Seals an engine-authenticated terminal stop transaction into the room's vault record
    /// in a single snapshot read + atomic CAS commit. Never reuses stale marks.
    public func sealStopInVault(
        _ tx: ConfidentialEngineTerminalStopTransaction
    ) async throws -> ConfidentialCasAck {
        try requireGateAndAuthority()
        guard !tx.marks.isEmpty else { throw ConfidentialVaultError.invalidInput }
        let snapshot = try await store.loadSnapshotAsync()
        guard let current = snapshot.rooms[scope.roomID] else {
            throw ConfidentialVaultError.hostStorageConflict
        }
        guard current.request.scope == scope else {
            throw ConfidentialVaultError.invalidInput
        }
        guard !Self.isStopCheckpoint(current.request.checkpoint) else {
            throw ConfidentialVaultError.hostStorageConflict
        }
        guard current.request.roomGen == tx.expectedRoomGeneration,
              current.request.marksGen == tx.expectedMarksGeneration else {
            throw ConfidentialVaultError.hostStorageConflict
        }
        let nextRequest = ConfidentialRoomCasRequest(
            scope: scope,
            expectedRoomGen: tx.expectedRoomGeneration,
            roomGen: tx.expectedRoomGeneration + 1,
            expectedMarksGen: tx.expectedMarksGeneration,
            marksGen: tx.expectedMarksGeneration + 1,
            epoch: current.request.epoch,
            cursor: current.request.cursor,
            checkpoint: Self.stopCheckpoint(for: tx.stop),
            marks: tx.marks,
            pendingSends: tx.pendingSends
        )
        let outcome = try await store.compareAndSwapRoomAsync(nextRequest)
        switch outcome {
        case let .committed(ack):
            return ack
        }
    }

    public func readSealedStopFromVault() async throws -> ConfidentialRoomTerminalStop? {
        try requireGateAndAuthority()
        let snapshot = try await store.loadSnapshotAsync()
        guard let record = snapshot.rooms[scope.roomID] else { return nil }
        return Self.parseStopCheckpoint(record.request.checkpoint)
    }

    /// Tears down and wipes the local vault, host secret custody, and the revoked scope's trust pins
    /// on self-device revocation.
    /// NEVER swallows errors: invalidates authority immediately, attempts both wipes, and throws
    /// `ConfidentialVaultError.teardownIncomplete` if either fails.
    public func teardownAndWipeForSelfRevocation(
        custody: ConfidentialHostSecretCustody,
        trustStore: (any ConfidentialTrustStore)? = nil
    ) async throws {
        authority.invalidate(.revocation)
        inMemoryObligations.removeAll()
        var wipeFailed = false
        if let trustStore {
            do {
                let trustScope = try ConfidentialTrustScope(
                    organisationId: scope.orgID,
                    membershipId: scope.membershipID,
                    ownDeviceId: scope.deviceID
                )
                try await trustStore.wipeScope(trustScope)
            } catch {
                wipeFailed = true
            }
        }
        do {
            try await store.teardownAndWipeAsync(authority: authority, custody: custody)
        } catch {
            wipeFailed = true
        }
        if wipeFailed {
            throw ConfidentialVaultError.teardownIncomplete
        }
    }

    // MARK: - Factory

    /// Builds a `ConfidentialRelayCoordinator` wired to this vault bridge, a durable
    /// `FileConfidentialClaimKeyStore`, and a lazily initialized durable `FileConfidentialTrustStore`
    /// scoped under the vault directory (unless explicit stores are injected).
    /// Lazy trust-store init ensures broken trust storage never blocks chat `sync()`, while trust
    /// actions fail loudly with `.storage`.
    /// When neither `onSelfDeviceRevoked` nor `custody` is supplied, self-revocation fails closed
    /// with `ConfidentialVaultError.teardownIncomplete` rather than falsely reporting success.
    public func makeCoordinator(
        channelId: String,
        signingKeyBase64: String,
        relay: any ConfidentialRelayTransport,
        engine: any ConfidentialRoomEngine,
        claimKeys: (any ConfidentialClaimKeyStore)? = nil,
        trustStore: (any ConfidentialTrustStore)? = nil,
        custody: ConfidentialHostSecretCustody? = nil,
        onSelfDeviceRevoked: (@Sendable () async throws -> Void)? = nil,
        initialCursor: UInt64? = nil,
        pageBudget: Int = ConfidentialRelayCoordinator.defaultPageBudget,
        sendAttempts: Int = ConfidentialRelayCoordinator.defaultSendAttempts
    ) async throws -> ConfidentialRelayCoordinator {
        let resolvedClaimKeys: any ConfidentialClaimKeyStore
        if let claimKeys {
            resolvedClaimKeys = claimKeys
        } else {
            resolvedClaimKeys = try FileConfidentialClaimKeyStore(vaultStore: store, authority: authority)
        }
        let resolvedTrustStore: any ConfidentialTrustStore
        if let trustStore {
            resolvedTrustStore = trustStore
        } else {
            resolvedTrustStore = FileConfidentialTrustStore(lazyVaultStore: store, authority: authority)
        }
        let resolvedSelfRevokedCallback: @Sendable () async throws -> Void
        if let onSelfDeviceRevoked {
            resolvedSelfRevokedCallback = onSelfDeviceRevoked
        } else if let custody {
            resolvedSelfRevokedCallback = { [self, custody, resolvedTrustStore] in
                try await self.teardownAndWipeForSelfRevocation(
                    custody: custody,
                    trustStore: resolvedTrustStore
                )
            }
        } else {
            resolvedSelfRevokedCallback = { [self] in
                self.authority.invalidate(.revocation)
                throw ConfidentialVaultError.teardownIncomplete
            }
        }
        let resolvedInitialCursor: UInt64
        if let initialCursor {
            resolvedInitialCursor = initialCursor
        } else if let snapshot = try? await store.loadSnapshotAsync(),
                  let savedRoom = snapshot.rooms[scope.roomID] {
            resolvedInitialCursor = savedRoom.request.cursor
        } else {
            resolvedInitialCursor = 0
        }
        return ConfidentialRelayCoordinator(
            organisationId: scope.orgID,
            membershipId: scope.membershipID,
            roomId: scope.roomID,
            channelId: channelId,
            deviceId: scope.deviceID,
            signingKeyBase64: signingKeyBase64,
            relay: relay,
            engine: engine,
            featureGate: featureGate,
            claimKeys: resolvedClaimKeys,
            obligations: self,
            persistenceHook: self,
            trustStore: resolvedTrustStore,
            onSelfDeviceRevoked: resolvedSelfRevokedCallback,
            initialCursor: resolvedInitialCursor,
            pageBudget: pageBudget,
            sendAttempts: sendAttempts
        )
    }

    // MARK: - ConfidentialCoordinatorPersistenceHook

    public func beforeOperation(roomId: String) async throws {
        guard featureGate.isEnabled else { throw ConfidentialCoordinatorError.relayDisabled }
        guard roomId == scope.roomID else { throw ConfidentialCoordinatorError.channelMismatch }
        try checkAuthorityForCoordinator()
        let snapshot: ConfidentialVaultSnapshot
        do {
            snapshot = try await store.loadSnapshotAsync()
        } catch let error as ConfidentialVaultError {
            throw Self.mapVaultError(error)
        } catch {
            throw ConfidentialCoordinatorError.storage
        }
        if let record = snapshot.rooms[scope.roomID],
           let stop = Self.parseStopCheckpoint(record.request.checkpoint) {
            throw ConfidentialCoordinatorError.terminal(stop)
        }
    }

    public func didAdvanceState(
        roomId: String,
        epoch: UInt64,
        cursor: UInt64
    ) async throws -> ConfidentialPersistenceAck {
        guard featureGate.isEnabled else { throw ConfidentialCoordinatorError.relayDisabled }
        guard roomId == scope.roomID else { throw ConfidentialCoordinatorError.channelMismatch }
        try checkAuthorityForCoordinator()
        guard let transactionProvider else {
            return .unavailable
        }
        do {
            let snapshot = try await store.loadSnapshotAsync()
            let current = snapshot.rooms[scope.roomID]
            if let current {
                if let stop = Self.parseStopCheckpoint(current.request.checkpoint) {
                    throw ConfidentialCoordinatorError.terminal(stop)
                }
                if epoch < current.request.epoch {
                    throw ConfidentialCoordinatorError.storage
                }
                // Post-restart replay from an earlier cursor within the same persisted epoch is a clean no-op
                // until replay catches up to the persisted cursor.
                if epoch == current.request.epoch && cursor < current.request.cursor {
                    return .verifiedReplay
                }
            }
            // When advancing at or beyond the persisted epoch (e.g. confirming a restored pending/withheld
            // commit across restart), preserve monotonicity against the already-persisted cursor.
            let effectiveCursor = current.map { max(cursor, $0.request.cursor) } ?? cursor
            guard let tx = try await transactionProvider(epoch, effectiveCursor) else {
                return .unavailable
            }
            guard tx.epoch == epoch && tx.cursor == effectiveCursor else {
                throw ConfidentialCoordinatorError.storage
            }
            _ = try await persistRoomTransaction(tx)
            return .committed(epoch: tx.epoch, cursor: tx.cursor)
        } catch let error as ConfidentialCoordinatorError {
            throw error
        } catch let error as ConfidentialVaultError {
            throw Self.mapVaultError(error)
        } catch {
            throw ConfidentialCoordinatorError.storage
        }
    }

    // MARK: - ConfidentialHaltObligationStore

    public func read(roomId: String) async throws -> ConfidentialRoomTerminalStop? {
        guard roomId == scope.roomID else { throw ConfidentialCoordinatorError.channelMismatch }
        if let cached = inMemoryObligations[roomId] { return cached }
        try checkAuthorityForCoordinator()
        let snapshot: ConfidentialVaultSnapshot
        do {
            snapshot = try await store.loadSnapshotAsync()
        } catch let error as ConfidentialVaultError {
            throw Self.mapVaultError(error)
        } catch {
            throw ConfidentialCoordinatorError.storage
        }
        if let record = snapshot.rooms[scope.roomID],
           let stop = Self.parseStopCheckpoint(record.request.checkpoint) {
            return stop
        }
        return nil
    }

    /// Returns `true` ONLY when an engine-authenticated `KRS1` stop transaction was durably
    /// committed to the G-05 vault (or the exact same `KRS1` stop was already durably present).
    /// Returns `false` honestly when no engine-authenticated stop transaction succeeds.
    public func write(roomId: String, stop: ConfidentialRoomTerminalStop) async -> Bool {
        guard roomId == scope.roomID else { return false }
        inMemoryObligations[roomId] = stop
        guard featureGate.isEnabled else { return false }
        if let existing = try? await readSealedStopFromVault(), existing == stop {
            return true
        }
        guard let terminalStopTransactionProvider else {
            return false
        }
        do {
            guard let tx = try await terminalStopTransactionProvider(stop), tx.stop == stop else {
                return false
            }
            _ = try await sealStopInVault(tx)
            return true
        } catch {
            return false
        }
    }

    public func clear(roomId: String) async {
        inMemoryObligations.removeValue(forKey: roomId)
    }

    // MARK: - Helpers

    /// Exact 5-byte `KRS1` stop sentinel matching `packages/kodera-rs/src/confidential_records.rs`:
    /// - `reAdmissionRequired`: `4b 52 53 31 01`
    /// - `catchUpRequired`: `4b 52 53 31 02`
    public static func stopCheckpoint(for stop: ConfidentialRoomTerminalStop) -> Data {
        Data([0x4B, 0x52, 0x53, 0x31, stop.rawValue])
    }

    public static func parseStopCheckpoint(_ checkpoint: Data) -> ConfidentialRoomTerminalStop? {
        guard checkpoint.count == ConfidentialVaultBounds.exactKrs1Bytes,
              checkpoint.starts(with: Data([0x4B, 0x52, 0x53, 0x31])),
              let code = checkpoint.last else {
            return nil
        }
        return ConfidentialRoomTerminalStop(rawValue: code)
    }

    private static func isStopCheckpoint(_ checkpoint: Data) -> Bool {
        parseStopCheckpoint(checkpoint) != nil
    }

    private func requireGateAndAuthority() throws {
        guard featureGate.isEnabled else { throw ConfidentialRelayError.relayDisabled }
        try authority.checkCurrent()
    }

    private func checkAuthorityForCoordinator() throws {
        do {
            try authority.checkCurrent()
        } catch let error as ConfidentialVaultError {
            throw Self.mapVaultError(error)
        } catch {
            throw ConfidentialCoordinatorError.authorityInvalidated
        }
    }

    private static func mapVaultError(_ error: ConfidentialVaultError) -> ConfidentialCoordinatorError {
        switch error {
        case .cancelled, .quarantined:
            return .authorityInvalidated
        default:
            return .storage
        }
    }
}
