package io.kodera.android.confidential.vault

import io.kodera.android.BuildConfig
import io.kodera.android.client.confidential.CONFIDENTIAL_MAX_SAFE_INTEGER
import io.kodera.android.client.confidential.ConfidentialAuthorityInvalidatedException
import io.kodera.android.client.confidential.ConfidentialDeliveryReceipt
import io.kodera.android.client.confidential.ConfidentialHaltReadResult
import io.kodera.android.client.confidential.ConfidentialKrs1
import io.kodera.android.client.confidential.ConfidentialPendingDelivery
import io.kodera.android.client.confidential.ConfidentialPersistenceAck
import io.kodera.android.client.confidential.ConfidentialRelayFeatureGate
import io.kodera.android.client.confidential.ConfidentialRoomPersistence
import io.kodera.android.client.confidential.ConfidentialRoomStop

/**
 * Binds the confidential relay feature gate unconditionally to [BuildConfig.DEBUG].
 * In Release builds (`BuildConfig.DEBUG == false`), `isEnabled` is always `false`.
 */
object ConfidentialRelayAppFeatureGate {
    fun create(flagValue: String? = null): ConfidentialRelayFeatureGate =
        ConfidentialRelayFeatureGate(isDebugBuild = BuildConfig.DEBUG, flagValue = flagValue)

    fun releaseDisabled(): ConfidentialRelayFeatureGate =
        ConfidentialRelayFeatureGate.disabled()
}

/**
 * Room state transition transaction supplied by the local engine with explicit CAS generations.
 * Rejects competing same-epoch/same-cursor stale writes via [expectedRoomGeneration] and [expectedMarksGeneration].
 */
data class ConfidentialEngineRoomTransaction(
    val expectedRoomGeneration: ULong,
    val expectedMarksGeneration: ULong,
    val epoch: ULong,
    val cursor: ULong,
    val checkpoint: ConfidentialBytes,
    val marks: ConfidentialBytes,
    val pendingSends: ConfidentialList<ConfidentialPendingSend> = ConfidentialList(),
    val historyPin: ConfidentialHistoryPin? = null,
)

/**
 * Terminal stop transaction carrying explicit CAS generations, freshly authenticated terminal marks,
 * and explicit pending-sends handoff for durable `KRS1` commit.
 */
data class ConfidentialEngineTerminalStopTransaction(
    val expectedRoomGeneration: ULong,
    val expectedMarksGeneration: ULong,
    val epoch: ULong,
    val cursor: ULong,
    val stop: ConfidentialRoomStop,
    val marks: ConfidentialBytes,
    val pendingSends: ConfidentialList<ConfidentialPendingSend> = ConfidentialList(),
    val historyPin: ConfidentialHistoryPin? = null,
)

/** Supplies engine-authenticated CAS payloads to [ConfidentialRelayVaultBridge]. */
interface ConfidentialEngineTransactionProvider {
    fun nextRoomTransaction(
        roomId: String,
        current: ConfidentialRoomRecord,
        epoch: ULong,
        effectiveCursor: ULong,
    ): ConfidentialEngineRoomTransaction?

    fun terminalStopTransaction(
        roomId: String,
        current: ConfidentialRoomRecord,
        stop: ConfidentialRoomStop,
    ): ConfidentialEngineTerminalStopTransaction?
}

/**
 * Bridges [ConfidentialRelayCoordinator] persistence, two-phase history pin handoff, halt
 * obligations, trust-store wipe, and self-device-revocation vault teardown to G-05's
 * [AtomicConfidentialVaultStore], [FileConfidentialClaimKeyStore], [FileConfidentialTrustStore],
 * [ConfidentialHostSecretCustody], and [ConfidentialRelayAppFeatureGate].
 *
 * Production construction unconditionally binds [featureGate] to [BuildConfig.DEBUG].
 */
class ConfidentialRelayVaultBridge internal constructor(
    val store: AtomicConfidentialVaultStore,
    val claimStore: FileConfidentialClaimKeyStore,
    private val authority: ConfidentialAuthorityToken,
    private val transactions: ConfidentialEngineTransactionProvider,
    featureGate: ConfidentialRelayFeatureGate,
    val trustStore: FileConfidentialTrustStore? = null,
    private val custody: ConfidentialHostSecretCustody? = null,
) : ConfidentialRoomPersistence {

    /**
     * Unconditionally disabled in Release builds (`BuildConfig.DEBUG == false`), even if internal
     * callers supply a debug-configured [ConfidentialRelayFeatureGate].
     */
    val featureGate: ConfidentialRelayFeatureGate =
        if (!BuildConfig.DEBUG) ConfidentialRelayAppFeatureGate.releaseDisabled() else featureGate

    /** Production constructor: feature gate is unconditionally bound to [BuildConfig.DEBUG]. */
    constructor(
        store: AtomicConfidentialVaultStore,
        claimStore: FileConfidentialClaimKeyStore,
        authority: ConfidentialAuthorityToken,
        transactions: ConfidentialEngineTransactionProvider,
        flagValue: String? = null,
        trustStore: FileConfidentialTrustStore? = null,
        custody: ConfidentialHostSecretCustody? = null,
    ) : this(store, claimStore, authority, transactions, ConfidentialRelayAppFeatureGate.create(flagValue), trustStore, custody)

    /** Wipes all persisted peer trust pins for this vault (called on sign-out, erasure, or self-revocation). */
    fun wipeTrustStore() {
        trustStore?.wipeAll()
    }

    /**
     * Self-device revocation teardown wired to [ConfidentialRelayCoordinator.onSelfDeviceRevoked]:
     * irreversibly invalidates [authority], wipes persisted peer trust pins, and tears down & wipes
     * [store] and [custody] (including vault manifests, blobs, claim slots, and trust store files).
     *
     * Fails loudly with [IllegalStateException] if no [ConfidentialHostSecretCustody] is provided
     * so callers never treat an un-wiped vault as a successful teardown.
     */
    fun teardownOnSelfDeviceRevoked(
        custodyOverride: ConfidentialHostSecretCustody? = null,
        beforeVaultWipe: () -> Unit = {},
    ) {
        authority.invalidate()
        var primaryError: Throwable? = null
        fun recordError(error: Throwable) {
            val existing = primaryError
            if (existing == null) {
                primaryError = error
            } else {
                existing.addSuppressed(error)
            }
        }
        try {
            beforeVaultWipe()
        } catch (error: Throwable) {
            recordError(error)
        }
        try {
            trustStore?.wipeAll()
        } catch (error: Throwable) {
            recordError(error)
        }
        val activeCustody = custodyOverride ?: custody
        if (activeCustody == null) {
            recordError(
                IllegalStateException("ConfidentialHostSecretCustody is required for self-device revocation vault teardown")
            )
        } else {
            try {
                store.teardownAndWipe(authority, activeCustody)
            } catch (error: Throwable) {
                recordError(error)
            }
        }
        primaryError?.let { throw it }
    }

    /** Returns an `onSelfDeviceRevoked` callback ready to pass into [ConfidentialRelayCoordinator]. */
    fun createSelfDeviceRevokedHandler(
        custodyOverride: ConfidentialHostSecretCustody? = null,
        beforeVaultWipe: () -> Unit = {},
    ): () -> Unit = {
        teardownOnSelfDeviceRevoked(custodyOverride, beforeVaultWipe)
    }

    /**
     * Reads the persisted cursor for [roomId] to seed coordinator `initialCursor` after restart.
     * Returns `0L` strictly when the room is absent; propagates vault read failures instead of masking them.
     */
    fun initialCursor(roomId: String): Long {
        requireAuthority()
        val snapshot = try {
            store.loadSnapshot()
        } catch (error: ConfidentialVaultException) {
            rethrowIfAuthorityInvalidated(error)
            throw error
        }
        val room = snapshot.rooms.firstOrNull { it.scope.roomId == roomId } ?: return 0L
        return room.cursor.coerceAtMost(CONFIDENTIAL_MAX_SAFE_INTEGER.toULong()).toLong()
    }

    override fun didAdvanceState(roomId: String, epoch: Long, cursor: Long): ConfidentialPersistenceAck {
        requireAuthority()
        if (epoch !in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER || cursor !in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) {
            return ConfidentialPersistenceAck.Unavailable
        }
        val snapshot = try {
            store.loadSnapshot()
        } catch (error: ConfidentialVaultException) {
            rethrowIfAuthorityInvalidated(error)
            return ConfidentialPersistenceAck.Unavailable
        }
        val current = snapshot.rooms.firstOrNull { it.scope.roomId == roomId }
            ?: return ConfidentialPersistenceAck.Unavailable
        if (ConfidentialKrs1.decode(current.checkpoint.copyBytes()) != null) {
            return ConfidentialPersistenceAck.Unavailable
        }

        val targetEpoch = epoch.toULong()
        val targetCursor = cursor.toULong()
        if (targetEpoch < current.epoch) {
            return ConfidentialPersistenceAck.Unavailable
        }

        // Same-epoch post-restart replay: cursor behind already-durable cursor is a clean no-op
        // carrying the exact persisted epoch and cursor floor.
        if (targetEpoch == current.epoch && targetCursor < current.cursor) {
            return ConfidentialPersistenceAck.VerifiedReplay(
                epoch = current.epoch.toLong(),
                persistedCursor = current.cursor.toLong(),
            )
        }

        // Preserve monotonic cursor when epoch advances (E -> E+1) after restart.
        val effectiveCursor = if (targetEpoch >= current.epoch) {
            maxOf(targetCursor, current.cursor)
        } else {
            targetCursor
        }

        val tx = transactions.nextRoomTransaction(roomId, current, targetEpoch, effectiveCursor)
        if (tx == null) {
            return if (targetEpoch == current.epoch && effectiveCursor == current.cursor) {
                ConfidentialPersistenceAck.VerifiedReplay(
                    epoch = current.epoch.toLong(),
                    persistedCursor = current.cursor.toLong(),
                )
            } else {
                ConfidentialPersistenceAck.Unavailable
            }
        }

        // Verify the engine transaction matches the exact epoch and effective cursor being persisted.
        if (tx.epoch != targetEpoch || tx.cursor != effectiveCursor) {
            return ConfidentialPersistenceAck.Unavailable
        }

        val nextRoomGen = nextGenOrNull(tx.expectedRoomGeneration) ?: return ConfidentialPersistenceAck.Unavailable
        val nextMarksGen = nextGenOrNull(tx.expectedMarksGeneration) ?: return ConfidentialPersistenceAck.Unavailable

        val request = ConfidentialRoomCasRequest(
            scope = current.scope,
            expectedRoomGen = tx.expectedRoomGeneration,
            roomGen = nextRoomGen,
            expectedMarksGen = tx.expectedMarksGeneration,
            marksGen = nextMarksGen,
            epoch = tx.epoch,
            cursor = tx.cursor,
            checkpoint = tx.checkpoint,
            marks = tx.marks,
            pendingSends = tx.pendingSends,
            historyPin = tx.historyPin,
        )
        return try {
            val pin = tx.historyPin
            if (pin != null) {
                store.pinHistory(pin, authority)
            }
            val outcome = try {
                store.compareAndSwapRoom(request, authority) as ConfidentialCasOutcome.Committed
            } catch (error: ConfidentialVaultException) {
                if (pin != null &&
                    error.error != ConfidentialVaultError.CommittedDuringAbort &&
                    authority.isCurrent()) {
                    try {
                        store.discardUncommittedHistoryPin(pin, authority)
                    } catch (discardError: ConfidentialVaultException) {
                        rethrowIfAuthorityInvalidated(discardError)
                    }
                }
                throw error
            }
            if (pin != null) {
                val verified = store.verifyHistoryPin(pin, outcome.acknowledgement, authority)
                if (!verified) return ConfidentialPersistenceAck.Unavailable
            }
            ConfidentialPersistenceAck.Committed(
                epoch = tx.epoch.toLong(),
                cursor = tx.cursor.toLong(),
                hasHistoryPin = pin != null,
            )
        } catch (error: ConfidentialVaultException) {
            rethrowIfAuthorityInvalidated(error)
            ConfidentialPersistenceAck.Unavailable
        }
    }

    /**
     * Reloads committed, unretired G-05 history pins for [roomId] directly from durable vault storage
     * so crash recovery replays visible-history delivery before normal feed advancement.
     */
    override fun pendingVisibleDeliveries(roomId: String): List<ConfidentialPendingDelivery> {
        requireAuthority()
        val records = try {
            store.pendingHistoryPinRecords()
        } catch (error: ConfidentialVaultException) {
            rethrowIfAuthorityInvalidated(error)
            throw error
        }
        return records
            .filter { it.committedAck != null && it.pin.scope.roomId == roomId }
            .sortedBy { it.pin.cursor }
            .map { record ->
                ConfidentialPendingDelivery(
                    roomId = roomId,
                    cursor = record.pin.cursor.coerceAtMost(CONFIDENTIAL_MAX_SAFE_INTEGER.toULong()).toLong(),
                    receipts = record.pin.receipts.map { receipt ->
                        ConfidentialDeliveryReceipt(
                            sequence = receipt.sequence.coerceAtMost(CONFIDENTIAL_MAX_SAFE_INTEGER.toULong()).toLong(),
                            receiptId = receipt.receiptId,
                            digest = receipt.digest,
                        )
                    },
                    sealedHistory = record.pin.sealedHistory.copyBytes(),
                )
            }
    }

    /**
     * Retires ONLY the exact committed G-05 history pin at [sequence] using the caller-supplied
     * [visibleReceipts] produced by the visible-history writer.
     */
    override fun didDeliverVisibleHistory(
        roomId: String,
        sequence: Long,
        visibleReceipts: List<ConfidentialDeliveryReceipt>,
    ): Boolean {
        requireAuthority()
        if (sequence !in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) return false
        val records = try {
            store.pendingHistoryPinRecords()
        } catch (error: ConfidentialVaultException) {
            rethrowIfAuthorityInvalidated(error)
            return false
        }
        val matching = records.filter { record ->
            record.committedAck != null &&
                record.pin.scope.roomId == roomId &&
                record.pin.cursor == sequence.toULong()
        }
        if (matching.isEmpty()) return true
        if (visibleReceipts.isEmpty()) return false
        val mappedReceipts = ConfidentialList(
            visibleReceipts.map { receipt ->
                if (receipt.sequence !in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) return false
                ConfidentialHistoryReceipt(
                    sequence = receipt.sequence.toULong(),
                    receiptId = receipt.receiptId,
                    digest = receipt.digest,
                )
            }
        )
        for (record in matching) {
            val ack = record.committedAck ?: continue
            try {
                store.retireHistoryPin(
                    pin = record.pin,
                    ack = ack,
                    visibleCursor = sequence.toULong(),
                    visibleReceipts = mappedReceipts,
                    authority = authority,
                )
            } catch (error: ConfidentialVaultException) {
                rethrowIfAuthorityInvalidated(error)
                return false
            }
        }
        return true
    }

    /**
     * Durably seals a terminal `KRS1` stop into the vault in a single snapshot load + room CAS.
     * Returns `true` ONLY when durable vault CAS succeeds; returns honest `false` on failure.
     */
    fun write(roomId: String, stop: ConfidentialRoomStop): Boolean {
        requireAuthority()
        val snapshot = try {
            store.loadSnapshot()
        } catch (error: ConfidentialVaultException) {
            rethrowIfAuthorityInvalidated(error)
            return false
        }
        val current = snapshot.rooms.firstOrNull { it.scope.roomId == roomId } ?: return false
        val tx = transactions.terminalStopTransaction(roomId, current, stop) ?: return false
        if (tx.stop != stop || tx.epoch < current.epoch || tx.cursor < current.cursor) return false
        // A terminal KRS1 stop seals the room permanently; refuse transactions carrying a history pin
        // that could never be replayed or retired after the room is sealed.
        if (tx.historyPin != null) return false

        val nextRoomGen = nextGenOrNull(tx.expectedRoomGeneration) ?: return false
        val nextMarksGen = nextGenOrNull(tx.expectedMarksGeneration) ?: return false

        val request = ConfidentialRoomCasRequest(
            scope = current.scope,
            expectedRoomGen = tx.expectedRoomGeneration,
            roomGen = nextRoomGen,
            expectedMarksGen = tx.expectedMarksGeneration,
            marksGen = nextMarksGen,
            epoch = tx.epoch,
            cursor = tx.cursor,
            checkpoint = ConfidentialBytes(ConfidentialKrs1.encode(stop)),
            marks = tx.marks,
            pendingSends = tx.pendingSends,
            historyPin = null,
        )
        return try {
            store.compareAndSwapRoom(request, authority)
            true
        } catch (error: ConfidentialVaultException) {
            rethrowIfAuthorityInvalidated(error)
            false
        }
    }

    override fun writeHaltObligation(roomId: String, stop: ConfidentialRoomStop): Boolean = write(roomId, stop)

    override fun readHaltObligation(roomId: String): ConfidentialHaltReadResult {
        requireAuthority()
        val snapshot = try {
            store.loadSnapshot()
        } catch (error: ConfidentialVaultException) {
            rethrowIfAuthorityInvalidated(error)
            return ConfidentialHaltReadResult.Unreadable
        }
        val current = snapshot.rooms.firstOrNull { it.scope.roomId == roomId }
            ?: return ConfidentialHaltReadResult.None
        val sealed = ConfidentialKrs1.decode(current.checkpoint.copyBytes())
        return if (sealed != null) ConfidentialHaltReadResult.Sealed(sealed) else ConfidentialHaltReadResult.None
    }

    override fun clearHaltObligation(roomId: String) {
        // Sealed KRS1 checkpoints in the vault are permanent terminal stops and are never cleared.
    }

    private fun requireAuthority() {
        if (!authority.isCurrent()) throw ConfidentialAuthorityInvalidatedException()
    }

    private fun rethrowIfAuthorityInvalidated(error: ConfidentialVaultException) {
        if (error.error == ConfidentialVaultError.Cancelled || !authority.isCurrent()) {
            throw ConfidentialAuthorityInvalidatedException()
        }
    }

    private fun nextGenOrNull(expected: ULong): ULong? =
        if (expected == ULong.MAX_VALUE) null else expected + 1uL
}
