package io.kodera.android.confidential.vault

import io.kodera.android.BuildConfig
import io.kodera.android.client.confidential.CONFIDENTIAL_MAX_SAFE_INTEGER
import io.kodera.android.client.confidential.ConfidentialAuthorityInvalidatedException
import io.kodera.android.client.confidential.ConfidentialHaltReadResult
import io.kodera.android.client.confidential.ConfidentialKrs1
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
 * Bridges [ConfidentialRelayCoordinator] persistence and halt obligations to G-05's
 * [AtomicConfidentialVaultStore], [FileConfidentialClaimKeyStore], and [ConfidentialRelayAppFeatureGate].
 */
class ConfidentialRelayVaultBridge(
    val store: AtomicConfidentialVaultStore,
    val claimStore: FileConfidentialClaimKeyStore,
    private val authority: ConfidentialAuthorityToken,
    private val transactions: ConfidentialEngineTransactionProvider,
    val featureGate: ConfidentialRelayFeatureGate = ConfidentialRelayAppFeatureGate.create(),
) : ConfidentialRoomPersistence {

    /**
     * Reads the persisted cursor for [roomId] to seed coordinator `initialCursor` after restart.
     * Returns `0L` when the room is not yet persisted.
     */
    fun initialCursor(roomId: String): Long {
        requireAuthority()
        val snapshot = try {
            store.loadSnapshot()
        } catch (error: ConfidentialVaultException) {
            rethrowIfAuthorityInvalidated(error)
            return 0L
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

        // Same-epoch post-restart replay: cursor behind already-durable cursor is a clean no-op.
        if (targetEpoch == current.epoch && targetCursor < current.cursor) {
            return ConfidentialPersistenceAck.VerifiedReplay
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
                ConfidentialPersistenceAck.VerifiedReplay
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
            store.compareAndSwapRoom(request, authority)
            ConfidentialPersistenceAck.Committed(tx.epoch.toLong(), tx.cursor.toLong())
        } catch (error: ConfidentialVaultException) {
            rethrowIfAuthorityInvalidated(error)
            ConfidentialPersistenceAck.Unavailable
        }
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
            historyPin = tx.historyPin,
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
