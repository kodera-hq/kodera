package io.kodera.android.client.confidential

import io.kodera.android.client.DiscoveryDecodingException
import io.kodera.android.client.JsonValue
import io.kodera.android.client.StrictJson
import io.kodera.android.client.TransportFailure
import io.kodera.android.client.objectValue
import io.kodera.android.domain.Ed25519Primitive
import io.kodera.android.domain.PlatformOrBundledEd25519
import io.kodera.android.domain.TrustPolicy
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Terminal room stops encoded as exact 5-byte `KRS1` records matching `packages/kodera-rs/src/confidential_records.rs`.
 */
enum class ConfidentialRoomStop(val code: Byte) {
    /** `4b 52 53 31 01` */
    RE_ADMISSION_REQUIRED(1),
    /** `4b 52 53 31 02` */
    CATCH_UP_REQUIRED(2),
}

object ConfidentialKrs1 {
    const val EXACT_BYTES = 5
    private val MAGIC = byteArrayOf(0x4b, 0x52, 0x53, 0x31) // "KRS1"

    fun encode(stop: ConfidentialRoomStop): ByteArray =
        byteArrayOf(MAGIC[0], MAGIC[1], MAGIC[2], MAGIC[3], stop.code)

    fun decode(bytes: ByteArray): ConfidentialRoomStop? {
        if (bytes.size != EXACT_BYTES) return null
        if (bytes[0] != MAGIC[0] || bytes[1] != MAGIC[1] || bytes[2] != MAGIC[2] || bytes[3] != MAGIC[3]) {
            return null
        }
        return when (bytes[4]) {
            ConfidentialRoomStop.RE_ADMISSION_REQUIRED.code -> ConfidentialRoomStop.RE_ADMISSION_REQUIRED
            ConfidentialRoomStop.CATCH_UP_REQUIRED.code -> ConfidentialRoomStop.CATCH_UP_REQUIRED
            else -> null
        }
    }
}

/** Retained verbatim signed claim request + idempotency key for a `(roomId, targetDeviceId, epoch)` slot. */
class ConfidentialRetainedClaim(
    val idempotencyKey: String,
    signedRequestBody: ByteArray,
) {
    private val rawBody: ByteArray = signedRequestBody.copyOf()
    val signedRequestBody: ByteArray get() = rawBody.copyOf()

    init {
        require(TrustPolicy.canonicalNonNilUUID(idempotencyKey)) { "Invalid claim idempotency key" }
        require(rawBody.size in 2..ConfidentialRelayClient.SMALL_REQUEST_CAP) { "Invalid signed claim body size" }
    }

    override fun equals(other: Any?): Boolean =
        other is ConfidentialRetainedClaim &&
            idempotencyKey == other.idempotencyKey &&
            rawBody.contentEquals(other.rawBody)

    override fun hashCode(): Int = 31 * idempotencyKey.hashCode() + rawBody.contentHashCode()
    override fun toString(): String = "ConfidentialRetainedClaim(key=$idempotencyKey)"
}

/** Exact claim target bound to a pending/parked commit so settlement always matches `expectedKey`. */
data class ConfidentialClaimTarget(
    val targetDeviceId: String,
    val epoch: Long,
    val expectedKey: String,
) {
    init {
        require(TrustPolicy.canonicalNonNilUUID(targetDeviceId)) { "Invalid targetDeviceId" }
        require(epoch in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) { "Invalid claim epoch" }
        require(TrustPolicy.canonicalNonNilUUID(expectedKey)) { "Invalid expectedKey" }
    }
}

/**
 * Durable claim slot store keyed by `(roomId, targetDeviceId, epoch)` plus durable
 * `operationId -> List<ConfidentialClaimTarget>` bindings so Rust-format parked commits
 * (which carry no host-side claim keys) can still settle only their exact bound keys.
 *
 * `settle` requires a non-optional canonical UUID `expectedKey` and never deletes unconditionally.
 * `pruneEpochsBelow` reclaims old slots so bounded stores (512-slot cap) never exhaust permanently.
 */
interface ConfidentialClaimKeyStore {
    fun load(roomId: String, targetDeviceId: String, epoch: Long): ConfidentialRetainedClaim?
    fun retainOrLoad(
        roomId: String,
        targetDeviceId: String,
        epoch: Long,
        create: () -> ConfidentialRetainedClaim,
    ): ConfidentialRetainedClaim
    fun settle(roomId: String, targetDeviceId: String, epoch: Long, expectedKey: String): Boolean
    fun pruneEpochsBelow(roomId: String, minEpoch: Long): Int
    fun bindOperationClaims(roomId: String, operationId: String, targets: List<ConfidentialClaimTarget>)
    fun loadOperationClaims(roomId: String, operationId: String): List<ConfidentialClaimTarget>
    fun clearOperationClaims(roomId: String, operationId: String)
    fun listOperationClaimIds(roomId: String): List<String>
}

/** Raised when the host authority token has been invalidated (distinct from transient storage errors). */
class ConfidentialAuthorityInvalidatedException : RuntimeException("AuthorityInvalidated")

/** Raised when durable claim key storage cannot be read or written. */
class ConfidentialClaimStorageException : RuntimeException("ClaimStorageUnavailable")

/** In-memory reference implementation for tests (bounded to [maxSlots], default 512). */
class InMemoryConfidentialClaimKeyStore(
    private val maxSlots: Int = 512,
) : ConfidentialClaimKeyStore {
    private data class SlotKey(val roomId: String, val targetDeviceId: String, val epoch: Long)
    private data class OpKey(val roomId: String, val operationId: String)
    private val lock = ReentrantLock()
    private val slots = LinkedHashMap<SlotKey, ConfidentialRetainedClaim>()
    private val opClaims = LinkedHashMap<OpKey, List<ConfidentialClaimTarget>>()

    override fun load(roomId: String, targetDeviceId: String, epoch: Long): ConfidentialRetainedClaim? = lock.withLock {
        validateKey(roomId, targetDeviceId, epoch)
        slots[SlotKey(roomId, targetDeviceId, epoch)]
    }

    override fun retainOrLoad(
        roomId: String,
        targetDeviceId: String,
        epoch: Long,
        create: () -> ConfidentialRetainedClaim,
    ): ConfidentialRetainedClaim = lock.withLock {
        validateKey(roomId, targetDeviceId, epoch)
        val key = SlotKey(roomId, targetDeviceId, epoch)
        slots[key]?.let { return it }
        if (slots.size >= maxSlots) throw ConfidentialClaimStorageException()
        val created = create()
        slots[key] = created
        created
    }

    override fun settle(roomId: String, targetDeviceId: String, epoch: Long, expectedKey: String): Boolean = lock.withLock {
        validateKey(roomId, targetDeviceId, epoch)
        require(TrustPolicy.canonicalNonNilUUID(expectedKey)) { "Invalid expectedKey" }
        val key = SlotKey(roomId, targetDeviceId, epoch)
        val existing = slots[key] ?: return false
        if (existing.idempotencyKey != expectedKey) return false
        slots.remove(key)
        true
    }

    override fun pruneEpochsBelow(roomId: String, minEpoch: Long): Int = lock.withLock {
        require(TrustPolicy.canonicalNonNilUUID(roomId)) { "Invalid roomId" }
        require(minEpoch in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) { "Invalid minEpoch" }
        var removed = 0
        val iter = slots.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key.roomId == roomId && entry.key.epoch < minEpoch) {
                iter.remove()
                removed++
            }
        }
        removed
    }

    override fun bindOperationClaims(roomId: String, operationId: String, targets: List<ConfidentialClaimTarget>) {
        lock.withLock {
            require(TrustPolicy.canonicalNonNilUUID(roomId)) { "Invalid roomId" }
            require(TrustPolicy.canonicalNonNilUUID(operationId)) { "Invalid operationId" }
            val key = OpKey(roomId, operationId)
            val merged = ((opClaims[key] ?: emptyList()) + targets).distinct()
            if (merged.isEmpty()) return
            if (!opClaims.containsKey(key) && opClaims.size >= maxSlots) throw ConfidentialClaimStorageException()
            opClaims[key] = merged
        }
    }

    override fun loadOperationClaims(roomId: String, operationId: String): List<ConfidentialClaimTarget> = lock.withLock {
        require(TrustPolicy.canonicalNonNilUUID(roomId)) { "Invalid roomId" }
        require(TrustPolicy.canonicalNonNilUUID(operationId)) { "Invalid operationId" }
        opClaims[OpKey(roomId, operationId)]?.toList() ?: emptyList()
    }

    override fun clearOperationClaims(roomId: String, operationId: String) = lock.withLock {
        require(TrustPolicy.canonicalNonNilUUID(roomId)) { "Invalid roomId" }
        require(TrustPolicy.canonicalNonNilUUID(operationId)) { "Invalid operationId" }
        opClaims.remove(OpKey(roomId, operationId))
        Unit
    }

    override fun listOperationClaimIds(roomId: String): List<String> = lock.withLock {
        require(TrustPolicy.canonicalNonNilUUID(roomId)) { "Invalid roomId" }
        opClaims.keys.filter { it.roomId == roomId }.map { it.operationId }
    }

    fun size(): Int = lock.withLock { slots.size }

    private fun validateKey(roomId: String, targetDeviceId: String, epoch: Long) {
        require(TrustPolicy.canonicalNonNilUUID(roomId)) { "Invalid roomId" }
        require(TrustPolicy.canonicalNonNilUUID(targetDeviceId)) { "Invalid targetDeviceId" }
        require(epoch in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) { "Invalid epoch" }
    }
}

/** Explicit persistence acknowledgement separating durable commits from verified replays and failures. */
sealed interface ConfidentialPersistenceAck {
    data class Committed(
        val epoch: Long,
        val cursor: Long,
        val hasHistoryPin: Boolean = false,
    ) : ConfidentialPersistenceAck
    data class VerifiedReplay(val epoch: Long, val persistedCursor: Long) : ConfidentialPersistenceAck
    data object Unavailable : ConfidentialPersistenceAck
}

/** Receipt returned by the visible-history writer to prove durable visible delivery before pin retirement. */
data class ConfidentialDeliveryReceipt(
    val sequence: Long,
    val receiptId: String,
    val digest: String,
) {
    init {
        require(sequence in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) { "Invalid receipt sequence" }
        require(receiptId.isNotEmpty() && digest.length == 64) { "Invalid delivery receipt" }
    }
}

/** Committed but unretired history pin reloaded from durable vault storage after a crash or restart. */
class ConfidentialPendingDelivery(
    val roomId: String,
    val cursor: Long,
    receipts: List<ConfidentialDeliveryReceipt>,
    sealedHistory: ByteArray,
) {
    val receipts: List<ConfidentialDeliveryReceipt> = receipts.toList()
    private val rawHistory: ByteArray = sealedHistory.copyOf()
    val sealedHistory: ByteArray get() = rawHistory.copyOf()

    override fun toString(): String = "ConfidentialPendingDelivery(roomId=$roomId, cursor=$cursor, receipts=${receipts.size})"
}

sealed interface ConfidentialHaltReadResult {
    data object None : ConfidentialHaltReadResult
    /** Pending halt obligation not yet sealed in the engine/vault. */
    data class Halted(val stop: ConfidentialRoomStop) : ConfidentialHaltReadResult
    /** Already durably sealed in the vault as a `KRS1` checkpoint. */
    data class Sealed(val stop: ConfidentialRoomStop) : ConfidentialHaltReadResult
    data object Unreadable : ConfidentialHaltReadResult
}

/** Persistence and halt-obligation bridge implemented by `:app`'s G-05 vault bridge. */
interface ConfidentialRoomPersistence {
    fun didAdvanceState(roomId: String, epoch: Long, cursor: Long): ConfidentialPersistenceAck
    fun didDeliverVisibleHistory(
        roomId: String,
        sequence: Long,
        visibleReceipts: List<ConfidentialDeliveryReceipt>,
    ): Boolean = true
    fun pendingVisibleDeliveries(roomId: String): List<ConfidentialPendingDelivery> = emptyList()
    fun readHaltObligation(roomId: String): ConfidentialHaltReadResult
    fun writeHaltObligation(roomId: String, stop: ConfidentialRoomStop): Boolean
    fun clearHaltObligation(roomId: String)
}

/** Redacted visible message handoff delivered after durable room/history persistence. */
class ConfidentialDeliveredMessage(
    val roomId: String,
    val sequence: Long,
    val senderDeviceId: String,
    plaintextPayload: ByteArray,
) {
    private val rawPayload: ByteArray = plaintextPayload.copyOf()
    val plaintextPayload: ByteArray get() = rawPayload.copyOf()

    override fun equals(other: Any?): Boolean =
        other is ConfidentialDeliveredMessage &&
            roomId == other.roomId &&
            sequence == other.sequence &&
            senderDeviceId == other.senderDeviceId &&
            rawPayload.contentEquals(other.rawPayload)

    override fun hashCode(): Int =
        31 * (31 * (31 * roomId.hashCode() + sequence.hashCode()) + senderDeviceId.hashCode()) + rawPayload.contentHashCode()

    override fun toString(): String = "ConfidentialDeliveredMessage(seq=$sequence)"
}

/** In-memory persistence for unit tests. */
class InMemoryConfidentialRoomPersistence : ConfidentialRoomPersistence {
    private val stops = LinkedHashMap<String, ConfidentialRoomStop>()

    override fun didAdvanceState(roomId: String, epoch: Long, cursor: Long): ConfidentialPersistenceAck =
        ConfidentialPersistenceAck.Committed(epoch, cursor)

    override fun readHaltObligation(roomId: String): ConfidentialHaltReadResult =
        stops[roomId]?.let { ConfidentialHaltReadResult.Halted(it) } ?: ConfidentialHaltReadResult.None

    override fun writeHaltObligation(roomId: String, stop: ConfidentialRoomStop): Boolean {
        stops[roomId] = stop
        return true
    }

    override fun clearHaltObligation(roomId: String) {
        stops.remove(roomId)
    }
}

class ConfidentialPendingCommit(
    val id: String,
    commitRequestBody: ByteArray,
    welcome: ByteArray? = null,
    claimTargets: List<ConfidentialClaimTarget> = emptyList(),
) {
    private val rawBody: ByteArray = commitRequestBody.copyOf()
    private val rawWelcome: ByteArray? = welcome?.copyOf()
    val commitRequestBody: ByteArray get() = rawBody.copyOf()
    val welcome: ByteArray? get() = rawWelcome?.copyOf()
    val claimTargets: List<ConfidentialClaimTarget> = claimTargets.toList()

    init {
        require(TrustPolicy.canonicalNonNilUUID(id)) { "Invalid pending commit id" }
    }

    fun withClaimTargets(extra: List<ConfidentialClaimTarget>): ConfidentialPendingCommit {
        val merged = (claimTargets + extra).distinct()
        return ConfidentialPendingCommit(id, rawBody, rawWelcome, merged)
    }

    override fun toString(): String = "ConfidentialPendingCommit(id=$id)"
}

class ConfidentialParkedTarget(
    val deviceId: String,
    publicKey: ByteArray,
) {
    private val rawPublicKey: ByteArray = publicKey.copyOf()
    val publicKey: ByteArray get() = rawPublicKey.copyOf()

    init {
        require(TrustPolicy.canonicalNonNilUUID(deviceId)) { "Invalid parked target deviceId" }
        require(rawPublicKey.size == 32) { "Invalid parked target publicKey" }
    }
}

class ConfidentialParkedCommit(
    val id: String,
    commitRequestBody: ByteArray,
    targets: List<ConfidentialParkedTarget>,
    claimTargets: List<ConfidentialClaimTarget> = emptyList(),
) {
    private val rawBody: ByteArray = commitRequestBody.copyOf()
    val commitRequestBody: ByteArray get() = rawBody.copyOf()
    val targets: List<ConfidentialParkedTarget> = targets.toList()
    val claimTargets: List<ConfidentialClaimTarget> = claimTargets.toList()

    init {
        require(TrustPolicy.canonicalNonNilUUID(id)) { "Invalid parked commit id" }
    }

    override fun toString(): String = "ConfidentialParkedCommit(id=$id, targets=${targets.size})"
}

enum class ConfidentialEngineRefusal {
    CONFLICT,
    UNAUTHORISED,
    CRYPTO,
    INVALID_INPUT,
    STORAGE,
    RESTORE_REQUIRED,
    RE_ADMISSION_REQUIRED,
    CATCH_UP_REQUIRED,
}

class ConfidentialEngineException(val code: ConfidentialEngineRefusal) : RuntimeException(code.name)

sealed interface ConfidentialRestoreResult {
    data class State(
        val epoch: Long,
        val confirmedSequence: Long = 0L,
        val pendingCommit: ConfidentialPendingCommit? = null,
        val stop: ConfidentialRoomStop? = null,
    ) : ConfidentialRestoreResult

    data class Withheld(
        val epoch: Long,
        val parked: ConfidentialParkedCommit?,
    ) : ConfidentialRestoreResult

    data object Absent : ConfidentialRestoreResult

    data class Refused(val code: ConfidentialEngineRefusal) : ConfidentialRestoreResult
}

sealed interface ConfidentialIngestResult {
    data class EpochAdvanced(val epoch: Long) : ConfidentialIngestResult
    class MessageDelivered(
        val sequence: Long,
        val senderDeviceId: String,
        plaintextPayload: ByteArray,
    ) : ConfidentialIngestResult {
        private val rawPayload: ByteArray = plaintextPayload.copyOf()
        val plaintextPayload: ByteArray get() = rawPayload.copyOf()
        override fun toString(): String = "MessageDelivered(seq=$sequence)"
    }
    data object Skipped : ConfidentialIngestResult
    data object Replay : ConfidentialIngestResult
    data class Refused(val code: ConfidentialEngineRefusal) : ConfidentialIngestResult
}

/** Outcome of acknowledging visible message delivery in the local engine (matching Rust `acknowledge_delivery`). */
enum class ConfidentialDeliveryAckResult {
    ACKNOWLEDGED,
    ALREADY_ACKNOWLEDGED,
    FAILED,
}

/** Pure Kotlin engine seam representing local MLS room state transitions. */
interface ConfidentialRoomEngine {
    fun restore(roomId: String, roster: List<ConfidentialRosterEntry>): ConfidentialRestoreResult
    fun create(roomId: String): Long
    fun join(roomId: String, welcome: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>): Long
    fun ingest(roomId: String, envelope: ConfidentialRelayEnvelope, roster: List<ConfidentialRosterEntry>): ConfidentialIngestResult
    fun stageAdd(roomId: String, target: ConfidentialKeyPackageClaim, roster: List<ConfidentialRosterEntry>): ConfidentialPendingCommit
    fun stageRemove(
        roomId: String,
        targetDeviceIds: List<String>,
        roster: List<ConfidentialRosterEntry>,
    ): ConfidentialPendingCommit = throw ConfidentialEngineException(ConfidentialEngineRefusal.UNAUTHORISED)
    fun stageRotate(roomId: String, roster: List<ConfidentialRosterEntry>): ConfidentialPendingCommit
    fun confirmPendingCommit(roomId: String, pendingCommitId: String, sequence: Long): Long
    fun abortPendingCommit(roomId: String, pendingCommitId: String, roster: List<ConfidentialRosterEntry>): Long
    fun prepareApplicationMessage(roomId: String, plaintext: ByteArray): ByteArray
    fun signClaimKeyPackage(roomId: String, targetDeviceId: String, epoch: Long): ByteArray
    fun signRevokeDevice(targetDeviceId: String): ByteArray =
        throw ConfidentialEngineException(ConfidentialEngineRefusal.UNAUTHORISED)
    fun signRetireRoomDevice(roomId: String, targetDeviceId: String, epoch: Long): ByteArray =
        throw ConfidentialEngineException(ConfidentialEngineRefusal.UNAUTHORISED)
    fun prepareVerificationBundle(revision: Long): PreparedVerificationBundle =
        throw ConfidentialEngineException(ConfidentialEngineRefusal.UNAUTHORISED)
    /** Locally held 32-byte Ed25519 cross-signing master public key (canonical base64), never from server discovery. */
    fun ownCrossSigningMasterKeyBase64(): String? = null
    /** Current MLS group member device IDs held in the local engine for [roomId], or `null` if unavailable (fail closed). */
    fun currentGroupDeviceIds(roomId: String): Set<String>? = null
    fun acknowledgeDelivery(roomId: String, sequence: Long): ConfidentialDeliveryAckResult =
        ConfidentialDeliveryAckResult.ACKNOWLEDGED
    fun halt(roomId: String, stop: ConfidentialRoomStop): Boolean
    fun readStop(roomId: String): ConfidentialRoomStop?
}

/** Result of publishing this device's signed cross-signing verification bundle (with bounded 409 single retry). */
sealed interface ConfidentialVerificationPublishResult {
    data class Success(
        val deviceId: String,
        val revision: Long,
        val masterKey: String,
        val securityCode: String,
    ) : ConfidentialVerificationPublishResult {
        override fun toString(): String =
            "ConfidentialVerificationPublishResult.Success(deviceId=$deviceId, revision=$revision)"
    }

    data class Failure(
        val failure: ConfidentialRoomFailure,
    ) : ConfidentialVerificationPublishResult
}

enum class ConfidentialRoomPhase {
    IDLE,
    OPENING,
    AWAITING_WELCOME,
    READY,
    ERROR,
}

enum class ConfidentialRoomFailure {
    FEATURE_DISABLED,
    NETWORK,
    STORAGE,
    AUTHORITY_INVALIDATED,
    CONFLICT,
    FORBIDDEN,
    OPERATION_CAP,
    DEVICE_UNAVAILABLE,
    REKEY_REQUIRED,
    NOT_READY,
    CHANNEL_MISMATCH,
    UNAUTHORISED,
    PROTOCOL_VIOLATION,
    PAYLOAD_TOO_LARGE,
    SIGNED_OUT,
    RE_ADMISSION_REQUIRED,
    CATCH_UP_REQUIRED,
}

sealed interface ConfidentialCommitAbortReason {
    data object Forbidden : ConfidentialCommitAbortReason
    data class Refused(val status: Int) : ConfidentialCommitAbortReason
    data object Superseded : ConfidentialCommitAbortReason
}

/** Explicit settlement of a staged commit; never aborts on `unknown` or ambiguous outcomes. */
sealed interface CommitSettlement {
    data class Confirmed(val sequence: Long, val epoch: Long) : CommitSettlement
    data class Aborted(val reason: ConfidentialCommitAbortReason) : CommitSettlement
    data class RetainedUndecided(val failure: ConfidentialRoomFailure) : CommitSettlement
}

data class ConfidentialCoordinatorSnapshot(
    val phase: ConfidentialRoomPhase,
    val failure: ConfidentialRoomFailure?,
    val epoch: Long?,
    val cursor: Long,
    val durableCursor: Long,
    val rekeyRequired: Boolean,
    val roster: List<ConfidentialRosterEntry>,
    val terminalStop: ConfidentialRoomStop?,
    val channelBound: Boolean,
    val channelMismatch: Boolean,
    val discoveredDevices: List<ConfidentialDiscoveredDevice> = emptyList(),
    val trustedMasterKeys: Map<String, String> = emptyMap(),
    val selfDeviceRevoked: Boolean = false,
    val selfDeviceRetired: Boolean = false,
    val ownLocalMasterKeyBase64: String? = null,
    val ownLocalSecurityCode: String? = null,
    val trustStoreUnreadable: Boolean = false,
)

/**
 * Deterministic strict-FIFO operation gate with explicit waiter queue and interrupt/cancellation support.
 */
internal class FifoOperationGate(
    private val onWaiterEnqueued: (() -> Unit)? = null,
) {
    private class Waiter(val condition: Condition) {
        var granted: Boolean = false
        var cancelled: Boolean = false
    }

    private val lock = ReentrantLock()
    private var busy = false
    private val waiters = ArrayDeque<Waiter>()

    fun <T> withGate(block: () -> T): T {
        if (Thread.currentThread().isInterrupted) throw CancellationException("Operation cancelled before gate")
        acquire()
        try {
            if (Thread.currentThread().isInterrupted) throw CancellationException("Operation cancelled after gate")
            return block()
        } finally {
            release()
        }
    }

    private fun acquire() {
        var myWaiter: Waiter? = null
        var notifyEnqueued = false
        lock.withLock {
            if (!busy && waiters.isEmpty()) {
                busy = true
                return
            }
            val waiter = Waiter(lock.newCondition())
            waiters.addLast(waiter)
            myWaiter = waiter
            notifyEnqueued = true
        }
        if (notifyEnqueued) onWaiterEnqueued?.invoke()
        val waiter = myWaiter!!
        lock.withLock {
            while (!waiter.granted) {
                try {
                    waiter.condition.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    if (waiter.granted) {
                        // Ownership was already handed to us; release cleanly to the next waiter.
                        releaseLocked()
                    } else {
                        waiter.cancelled = true
                        waiters.remove(waiter)
                    }
                    throw CancellationException("Operation cancelled while waiting in FIFO queue")
                }
            }
        }
    }

    private fun release() {
        lock.withLock { releaseLocked() }
    }

    private fun releaseLocked() {
        while (waiters.isNotEmpty()) {
            val next = waiters.removeFirst()
            if (!next.cancelled) {
                next.granted = true
                next.condition.signal()
                return
            }
        }
        busy = false
    }
}

/**
 * Ring 0 confidential relay coordinator for one room.
 *
 * Guarantees strict FIFO operation serialization, permanent channel binding before any room action,
 * staged-commit never-abort-on-unknown settlement, withheld(parked) restore settlement, durable
 * cursor rollback on persistence failure, KRS1 terminal stops, bounded 410 claim recovery, and
 * idempotent application send retries.
 */
class ConfidentialRelayCoordinator(
    val organisationId: String,
    val roomId: String,
    val channelId: String,
    val deviceId: String,
    val signingKey: String,
    private val relay: ConfidentialRelayApi,
    private val engine: ConfidentialRoomEngine,
    private val claimStore: ConfidentialClaimKeyStore,
    private val persistence: ConfidentialRoomPersistence,
    private val featureGate: ConfidentialRelayFeatureGate,
    initialCursor: Long = 0L,
    private val pageBudget: Int = DEFAULT_PAGE_BUDGET,
    private val uuidGenerator: () -> String = { UUID.randomUUID().toString() },
    private val onMessageDelivered: ((ConfidentialDeliveredMessage) -> List<ConfidentialDeliveryReceipt>?)? = null,
    private val onReplayPendingDelivery: ((ConfidentialPendingDelivery) -> List<ConfidentialDeliveryReceipt>?)? = null,
    onWaiterEnqueued: (() -> Unit)? = null,
    val membershipId: String? = null,
    private val trustStore: ConfidentialTrustStore? = null,
    private val ed25519Verifier: Ed25519Primitive = PlatformOrBundledEd25519(),
    private val onSelfDeviceRevoked: (() -> Unit)? = null,
    private val onSelfDeviceRetired: (() -> Unit)? = null,
) {
    init {
        require(TrustPolicy.canonicalNonNilUUID(organisationId)) { "Invalid organisationId" }
        require(TrustPolicy.canonicalNonNilUUID(roomId)) { "Invalid roomId" }
        require(TrustPolicy.canonicalNonNilUUID(channelId)) { "Invalid channelId" }
        require(TrustPolicy.canonicalNonNilUUID(deviceId)) { "Invalid deviceId" }
        if (membershipId != null) {
            require(TrustPolicy.canonicalNonNilUUID(membershipId)) { "Invalid membershipId" }
        }
        require(initialCursor in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) { "Invalid initialCursor" }
        require(pageBudget in 1..MAX_PAGE_BUDGET) { "Invalid pageBudget" }
    }

    private val gate = FifoOperationGate(onWaiterEnqueued)
    private val stateLock = Any()

    private var phase: ConfidentialRoomPhase = ConfidentialRoomPhase.IDLE
    private var failure: ConfidentialRoomFailure? = null
    private var epoch: Long? = null
    private var durableCursor: Long = initialCursor
    private var cursor: Long = initialCursor
    private var rekeyRequired: Boolean = false
    private var roster: List<ConfidentialRosterEntry> = emptyList()
    private var opened: Boolean = false
    private var headEpoch: Long = 0L
    private var maxHead: Long = 0L
    private var mustReach: Long = 0L
    private var confirmedInDrain: Boolean = false
    private var channelBound: Boolean = false
    private var channelMismatch: Boolean = false
    private var terminalStop: ConfidentialRoomStop? = null
    private var owedStop: ConfidentialRoomStop? = null
    private var discoveredDevices: List<ConfidentialDiscoveredDevice> = emptyList()
    private var trustedMasterKeys: Map<String, String> = emptyMap()
    private var selfDeviceRevoked: Boolean = false
    private var selfDeviceRetired: Boolean = false
    private var ownLocalMasterKeyBase64: String? = null
    private var ownLocalSecurityCode: String? = null
    private var trustStoreUnreadable: Boolean = false
    private var rekeyPinnedAtEpoch: Long? = null

    fun snapshot(): ConfidentialCoordinatorSnapshot = synchronized(stateLock) {
        ConfidentialCoordinatorSnapshot(
            phase = phase,
            failure = failure,
            epoch = epoch,
            cursor = cursor,
            durableCursor = durableCursor,
            rekeyRequired = rekeyRequired,
            roster = roster.toList(),
            terminalStop = terminalStop,
            channelBound = channelBound,
            channelMismatch = channelMismatch,
            discoveredDevices = discoveredDevices.toList(),
            trustedMasterKeys = trustedMasterKeys.toMap(),
            selfDeviceRevoked = selfDeviceRevoked,
            selfDeviceRetired = selfDeviceRetired,
            ownLocalMasterKeyBase64 = ownLocalMasterKeyBase64,
            ownLocalSecurityCode = ownLocalSecurityCode,
            trustStoreUnreadable = trustStoreUnreadable,
        )
    }

    /** Bind channel, honour halt obligations, restore/join/create, settle pending commits, and drain feed. */
    fun sync(): ConfidentialCoordinatorSnapshot = gate.withGate {
        if (!featureGate.isEnabled) {
            return@withGate failClosed(ConfidentialRoomFailure.FEATURE_DISABLED)
        }
        if (channelMismatch) {
            return@withGate failClosed(ConfidentialRoomFailure.CHANNEL_MISMATCH)
        }
        if (selfDeviceRevoked || selfDeviceRetired) {
            return@withGate failClosed(ConfidentialRoomFailure.UNAUTHORISED)
        }
        terminalStop?.let { stop ->
            return@withGate failClosed(stop.toFailure())
        }
        try {
            honourObligation()
            bindChannel()
            val reachedHead = drain()
            if (!reachedHead && phase == ConfidentialRoomPhase.READY) {
                updateState(phase = ConfidentialRoomPhase.OPENING)
            }
            refreshLocalOwnMasterKeyLocked()
            refreshTrustStoreBestEffortForSyncLocked()
            snapshot()
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            failClosed(mapFailure(error))
        }
    }

    /**
     * Publish an already-staged commit with strict channel binding, fresh authoritative engine restore,
     * and never-abort-on-unknown settlement.
     */
    fun publishPendingCommit(pending: ConfidentialPendingCommit): CommitSettlement = gate.withGate {
        if (!featureGate.isEnabled) {
            failClosed(ConfidentialRoomFailure.FEATURE_DISABLED)
            return@withGate CommitSettlement.RetainedUndecided(ConfidentialRoomFailure.FEATURE_DISABLED)
        }
        if (channelMismatch) {
            failClosed(ConfidentialRoomFailure.CHANNEL_MISMATCH)
            return@withGate CommitSettlement.RetainedUndecided(ConfidentialRoomFailure.CHANNEL_MISMATCH)
        }
        if (selfDeviceRevoked || selfDeviceRetired) {
            failClosed(ConfidentialRoomFailure.UNAUTHORISED)
            return@withGate CommitSettlement.RetainedUndecided(ConfidentialRoomFailure.UNAUTHORISED)
        }
        terminalStop?.let { stop ->
            failClosed(stop.toFailure())
            return@withGate CommitSettlement.RetainedUndecided(stop.toFailure())
        }
        try {
            honourObligation()
            bindChannel()
            // Refresh head roster and validate pending commit against authoritative engine restore.
            val headPage = when (val result = relay.listEnvelopes(organisationId, roomId, deviceId, cursor)) {
                is ConfidentialRelayResult.Success -> result.value
                is ConfidentialRelayResult.Failure -> throw CoordinatorStop(mapRelayError(result.error))
            }
            if (headPage.roomId != roomId) {
                latchChannelMismatch()
                throw CoordinatorStop(ConfidentialRoomFailure.CHANNEL_MISMATCH)
            }
            headEpoch = headPage.epoch
            maxHead = maxOf(maxHead, headPage.epoch)
            updateState(rekeyRequired = headPage.rekeyRequired, roster = headPage.devices)

            val settlement = when (val restored = engine.restore(roomId, roster)) {
                is ConfidentialRestoreResult.State -> {
                    val sealedStop = restored.stop ?: engine.readStop(roomId)
                    if (sealedStop != null) stopTerminal(sealedStop)
                    stopOnReadmission(headPage, restored.epoch, cursor)
                    mustReach = maxOf(mustReach, restored.confirmedSequence)
                    updateState(epoch = restored.epoch)
                    val authoritative = restored.pendingCommit
                    if (authoritative == null ||
                        authoritative.id != pending.id ||
                        !authoritative.commitRequestBody.contentEquals(pending.commitRequestBody)) {
                        throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
                    }
                    publishCommitInternal(authoritative)
                }
                is ConfidentialRestoreResult.Withheld -> {
                    stopOnReadmission(headPage, restored.epoch, cursor)
                    val parked = restored.parked
                    if (parked == null ||
                        parked.id != pending.id ||
                        !parked.commitRequestBody.contentEquals(pending.commitRequestBody)) {
                        throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
                    }
                    settleWithheldForSettlement(parked)
                }
                ConfidentialRestoreResult.Absent -> throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
                is ConfidentialRestoreResult.Refused -> {
                    if (restored.code == ConfidentialEngineRefusal.RE_ADMISSION_REQUIRED) {
                        stopTerminal(ConfidentialRoomStop.RE_ADMISSION_REQUIRED)
                    }
                    if (restored.code == ConfidentialEngineRefusal.CATCH_UP_REQUIRED) {
                        stopTerminal(ConfidentialRoomStop.CATCH_UP_REQUIRED)
                    }
                    throw CoordinatorStop(mapEngineRefusal(restored.code))
                }
            }
            if (settlement is CommitSettlement.RetainedUndecided) {
                failClosed(settlement.failure)
            } else if (settlement is CommitSettlement.Aborted) {
                val mapped = when (settlement.reason) {
                    ConfidentialCommitAbortReason.Forbidden -> ConfidentialRoomFailure.FORBIDDEN
                    is ConfidentialCommitAbortReason.Refused,
                    ConfidentialCommitAbortReason.Superseded -> ConfidentialRoomFailure.CONFLICT
                }
                failClosed(mapped)
            }
            settlement
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            val mapped = mapFailure(error)
            failClosed(mapped)
            CommitSettlement.RetainedUndecided(mapped)
        }
    }

    /** Add one device to the room with bounded 410 package-unavailable recovery (max 1 rotate, max 2 claims). */
    fun addDevice(targetDeviceId: String): Boolean = gate.withGate {
        if (!featureGate.isEnabled) {
            failClosed(ConfidentialRoomFailure.FEATURE_DISABLED)
            return@withGate false
        }
        if (!TrustPolicy.canonicalNonNilUUID(targetDeviceId)) {
            failClosed(ConfidentialRoomFailure.PROTOCOL_VIOLATION)
            return@withGate false
        }
        if (channelMismatch) {
            failClosed(ConfidentialRoomFailure.CHANNEL_MISMATCH)
            return@withGate false
        }
        if (selfDeviceRevoked || selfDeviceRetired) {
            failClosed(ConfidentialRoomFailure.UNAUTHORISED)
            return@withGate false
        }
        terminalStop?.let { stop ->
            failClosed(stop.toFailure())
            return@withGate false
        }
        clearFailureLocked()
        try {
            honourObligation()
            val spentEpochs = HashSet<Long>()
            var rotated = false
            var claimAttemptCount = 0
            var claimedEpoch: Long
            var claimedResult: ClaimOutcome.Claimed

            var loopAttempt = 0
            while (true) {
                checkNotCancelled()
                if (loopAttempt++ > 3) throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
                bindChannel()
                val reachedHead = drain()
                if (!reachedHead) throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
                requireReadyForSend()
                val currentEpoch = epoch ?: throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
                if (currentEpoch != headEpoch) throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
                if (roster.any { it.deviceId == targetDeviceId }) {
                    throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
                }
                if (currentEpoch in spentEpochs) {
                    if (rotated) throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
                    rotated = true
                    rotateInternal()
                    continue
                }
                if (claimAttemptCount >= MAX_ADD_CLAIMS) {
                    throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
                }
                claimAttemptCount++
                when (val outcome = claimTarget(targetDeviceId, currentEpoch)) {
                    is ClaimOutcome.Claimed -> {
                        claimedEpoch = currentEpoch
                        claimedResult = outcome
                        break
                    }
                    ClaimOutcome.PackageUnavailable -> {
                        spentEpochs.add(currentEpoch)
                        if (spentEpochs.size > 1) throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
                    }
                }
            }

            val claim = claimedResult.claim
            // Mismatched 200 claim response MUST preserve the claim slot (do NOT settle).
            if (claim.deviceId != targetDeviceId || claim.epoch != claimedEpoch) {
                throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
            }
            val addedEntry = ConfidentialRosterEntry(claim.deviceId, claim.signingKey, claim.publicKey)
            val claimTarget = ConfidentialClaimTarget(targetDeviceId, claimedEpoch, claimedResult.idempotencyKey)
            val staged = engine.stageAdd(roomId, claim, roster + addedEntry)
                .withClaimTargets(listOf(claimTarget))
            // Persist authoritative operationId -> claimTargets binding before publishing so restarts
            // from Rust-format RoomParkedCommit records can settle only their exact bound expectedKey.
            claimStore.bindOperationClaims(roomId, staged.id, listOf(claimTarget))
            when (val settlement = publishCommitInternal(staged)) {
                is CommitSettlement.Confirmed -> {
                    val updatedRoster = roster + addedEntry
                    updateState(roster = updatedRoster)
                    val postDrainReached = drain()
                    if (!postDrainReached && phase == ConfidentialRoomPhase.READY) {
                        updateState(phase = ConfidentialRoomPhase.OPENING)
                    }
                    refreshDiscoveryBestEffortLocked()
                    true
                }
                is CommitSettlement.Aborted -> {
                    val mapped = when (settlement.reason) {
                        ConfidentialCommitAbortReason.Forbidden -> ConfidentialRoomFailure.FORBIDDEN
                        is ConfidentialCommitAbortReason.Refused,
                        ConfidentialCommitAbortReason.Superseded -> ConfidentialRoomFailure.CONFLICT
                    }
                    failClosed(mapped)
                    false
                }
                is CommitSettlement.RetainedUndecided -> {
                    failClosed(settlement.failure)
                    false
                }
            }
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            failClosed(mapFailure(error))
            false
        }
    }

    /** Publish a self-update rotation commit over the current roster (permitted when `rekeyRequired`). */
    fun rotate(): Boolean = gate.withGate {
        if (!featureGate.isEnabled) {
            failClosed(ConfidentialRoomFailure.FEATURE_DISABLED)
            return@withGate false
        }
        if (channelMismatch) {
            failClosed(ConfidentialRoomFailure.CHANNEL_MISMATCH)
            return@withGate false
        }
        if (selfDeviceRevoked || selfDeviceRetired) {
            failClosed(ConfidentialRoomFailure.UNAUTHORISED)
            return@withGate false
        }
        terminalStop?.let { stop ->
            failClosed(stop.toFailure())
            return@withGate false
        }
        clearFailureLocked()
        try {
            honourObligation()
            bindChannel()
            val reachedHead = drain()
            if (!reachedHead) throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
            requireReadyForEpochMutation()
            rotateInternal()
            synchronized(stateLock) { rekeyPinnedAtEpoch = null }
            updateState(rekeyRequired = false)
            val postDrainReached = drain()
            if (!postDrainReached && phase == ConfidentialRoomPhase.READY) {
                updateState(phase = ConfidentialRoomPhase.OPENING)
            }
            refreshDiscoveryBestEffortLocked()
            true
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            failClosed(mapFailure(error))
            false
        }
    }

    /**
     * Admin: remove [targetDeviceId] from the room roster and advance the epoch.
     *
     * Drains the feed to head, verifies session/epoch authority, stages removal, commits via
     * strict never-abort-on-unknown settlement, confirms, clears `rekeyRequired`, and refreshes discovery.
     */
    fun removeDevice(targetDeviceId: String): Boolean = gate.withGate {
        if (!featureGate.isEnabled) {
            failClosed(ConfidentialRoomFailure.FEATURE_DISABLED)
            return@withGate false
        }
        if (!TrustPolicy.canonicalNonNilUUID(targetDeviceId) || targetDeviceId == deviceId) {
            failClosed(ConfidentialRoomFailure.PROTOCOL_VIOLATION)
            return@withGate false
        }
        if (channelMismatch) {
            failClosed(ConfidentialRoomFailure.CHANNEL_MISMATCH)
            return@withGate false
        }
        if (selfDeviceRevoked || selfDeviceRetired) {
            failClosed(ConfidentialRoomFailure.UNAUTHORISED)
            return@withGate false
        }
        terminalStop?.let { stop ->
            failClosed(stop.toFailure())
            return@withGate false
        }
        clearFailureLocked()
        try {
            honourObligation()
            bindChannel()
            val reachedHead = drain()
            if (!reachedHead) throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
            requireReadyForEpochMutation()
            val currentEpoch = epoch ?: throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
            if (currentEpoch != headEpoch) throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
            if (roster.none { it.deviceId == targetDeviceId }) {
                throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
            }
            val nextRoster = roster.filterNot { it.deviceId == targetDeviceId }
            if (nextRoster.isEmpty() || nextRoster.none { it.deviceId == deviceId }) {
                throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
            }
            val staged = engine.stageRemove(roomId, listOf(targetDeviceId), nextRoster)
            when (val settlement = publishCommitInternal(staged)) {
                is CommitSettlement.Confirmed -> {
                    synchronized(stateLock) { rekeyPinnedAtEpoch = null }
                    updateState(roster = nextRoster, rekeyRequired = false)
                    val postDrainReached = drain()
                    if (!postDrainReached && phase == ConfidentialRoomPhase.READY) {
                        updateState(phase = ConfidentialRoomPhase.OPENING)
                    }
                    refreshDiscoveryBestEffortLocked()
                    true
                }
                is CommitSettlement.Aborted -> {
                    val mapped = when (settlement.reason) {
                        ConfidentialCommitAbortReason.Forbidden -> ConfidentialRoomFailure.FORBIDDEN
                        is ConfidentialCommitAbortReason.Refused,
                        ConfidentialCommitAbortReason.Superseded -> ConfidentialRoomFailure.CONFLICT
                    }
                    failClosed(mapped)
                    false
                }
                is CommitSettlement.RetainedUndecided -> {
                    failClosed(settlement.failure)
                    false
                }
            }
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            failClosed(mapFailure(error))
            false
        }
    }

    /**
     * Retires [targetDeviceId] from the room via `/participants/retire` (self-retire or admin retire).
     * Reflects `rekeyRequired` from the relay response and cleanly fences local state on self-retire.
     */
    fun retireParticipant(targetDeviceId: String): Boolean = gate.withGate {
        if (!featureGate.isEnabled) {
            failClosed(ConfidentialRoomFailure.FEATURE_DISABLED)
            return@withGate false
        }
        if (!TrustPolicy.canonicalNonNilUUID(targetDeviceId)) {
            failClosed(ConfidentialRoomFailure.PROTOCOL_VIOLATION)
            return@withGate false
        }
        if (channelMismatch) {
            failClosed(ConfidentialRoomFailure.CHANNEL_MISMATCH)
            return@withGate false
        }
        if (selfDeviceRevoked || selfDeviceRetired) {
            failClosed(ConfidentialRoomFailure.UNAUTHORISED)
            return@withGate false
        }
        terminalStop?.let { stop ->
            failClosed(stop.toFailure())
            return@withGate false
        }
        clearFailureLocked()
        try {
            honourObligation()
            bindChannel()
            val reachedHead = drain()
            if (!reachedHead) throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
            requireReadyForEpochMutation()
            val currentEpoch = epoch ?: throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
            val signedBody = engine.signRetireRoomDevice(roomId, targetDeviceId, currentEpoch)
            when (val result = relay.retireRoomDevice(organisationId, roomId, signedBody, uuidGenerator())) {
                is ConfidentialRelayResult.Success -> {
                    val retired = result.value
                    if (retired.epoch < currentEpoch || !retired.rekeyRequired) {
                        throw CoordinatorStop(ConfidentialRoomFailure.PROTOCOL_VIOLATION)
                    }
                    if (targetDeviceId == deviceId) {
                        synchronized(stateLock) {
                            rekeyPinnedAtEpoch = maxOf(rekeyPinnedAtEpoch ?: -1L, retired.epoch)
                            rekeyRequired = true
                            selfDeviceRetired = true
                            opened = false
                            phase = ConfidentialRoomPhase.ERROR
                            failure = ConfidentialRoomFailure.UNAUTHORISED
                        }
                        runCatching { onSelfDeviceRetired?.invoke() }
                    } else {
                        synchronized(stateLock) {
                            rekeyPinnedAtEpoch = maxOf(rekeyPinnedAtEpoch ?: -1L, retired.epoch)
                        }
                        updateState(rekeyRequired = true, failure = null)
                        refreshDiscoveryBestEffortLocked(preserveRekeyRequired = true)
                    }
                    true
                }
                is ConfidentialRelayResult.Failure -> {
                    throw CoordinatorStop(mapRelayError(result.error))
                }
            }
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            failClosed(mapFailure(error))
            false
        }
    }

    /**
     * Revokes [targetDeviceId] via `/devices/revoke` (own membership/identity only).
     * When revoking this device (`targetDeviceId == deviceId`), cleanly fences local room state,
     * wipes local trust store pins, and invokes [onSelfDeviceRevoked] for vault teardown.
     */
    fun revokeDevice(targetDeviceId: String): Boolean = gate.withGate {
        if (!featureGate.isEnabled) {
            failClosed(ConfidentialRoomFailure.FEATURE_DISABLED)
            return@withGate false
        }
        if (!TrustPolicy.canonicalNonNilUUID(targetDeviceId)) {
            failClosed(ConfidentialRoomFailure.PROTOCOL_VIOLATION)
            return@withGate false
        }
        if (channelMismatch) {
            failClosed(ConfidentialRoomFailure.CHANNEL_MISMATCH)
            return@withGate false
        }
        if (selfDeviceRevoked) {
            failClosed(ConfidentialRoomFailure.UNAUTHORISED)
            return@withGate false
        }
        terminalStop?.let { stop ->
            failClosed(stop.toFailure())
            return@withGate false
        }
        clearFailureLocked()
        try {
            honourObligation()
            val signedBody = engine.signRevokeDevice(targetDeviceId)
            when (val result = relay.revokeDevice(organisationId, signedBody, uuidGenerator())) {
                is ConfidentialRelayResult.Success -> {
                    val revoked = result.value
                    if (revoked.deviceId != targetDeviceId || !revoked.revoked) {
                        throw CoordinatorStop(ConfidentialRoomFailure.PROTOCOL_VIOLATION)
                    }
                    if (targetDeviceId == deviceId) {
                        synchronized(stateLock) {
                            selfDeviceRevoked = true
                            opened = false
                            phase = ConfidentialRoomPhase.ERROR
                            failure = ConfidentialRoomFailure.UNAUTHORISED
                            discoveredDevices = emptyList()
                            trustedMasterKeys = emptyMap()
                            ownLocalMasterKeyBase64 = null
                            ownLocalSecurityCode = null
                            trustStoreUnreadable = false
                        }
                        var teardownError: Throwable? = null
                        val store = trustStore
                        if (store != null) {
                            val scope = trustScopeOrNull()
                            try {
                                if (scope != null) store.wipeScope(scope) else store.wipeAll()
                            } catch (error: Throwable) {
                                rethrowIfCancelled(error)
                                teardownError = error
                            }
                        }
                        try {
                            onSelfDeviceRevoked?.invoke()
                        } catch (error: Throwable) {
                            rethrowIfCancelled(error)
                            if (teardownError == null) teardownError = error
                        }
                        if (teardownError != null) {
                            synchronized(stateLock) {
                                selfDeviceRevoked = true
                                opened = false
                                phase = ConfidentialRoomPhase.ERROR
                                failure = ConfidentialRoomFailure.STORAGE
                            }
                            return@withGate false
                        }
                    } else {
                        val scope = trustScopeOrNull()
                        val store = trustStore
                        if (scope != null && store != null) {
                            try {
                                store.unpin(scope, targetDeviceId)
                            } catch (error: Throwable) {
                                rethrowIfCancelled(error)
                                failClosed(mapFailure(error))
                                return@withGate false
                            }
                            refreshTrustStoreLocked()
                        }
                    }
                    true
                }
                is ConfidentialRelayResult.Failure -> {
                    throw CoordinatorStop(mapRelayError(result.error))
                }
            }
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            failClosed(mapFailure(error))
            false
        }
    }

    /**
     * Admin remediation when `rekeyRequired == true`: drains feed to head, removes any still-present
     * [retiredOrRevokedDeviceIds] via `stageRemove` (or executes `stageRotate` when empty / already removed),
     * commits with strict never-abort-on-unknown settlement, drains feed, and re-verifies discovery.
     */
    fun rekeyRoom(retiredOrRevokedDeviceIds: List<String> = emptyList()): Boolean = gate.withGate {
        if (!featureGate.isEnabled) {
            failClosed(ConfidentialRoomFailure.FEATURE_DISABLED)
            return@withGate false
        }
        val seenTargets = HashSet<String>(retiredOrRevokedDeviceIds.size)
        for (target in retiredOrRevokedDeviceIds) {
            if (!TrustPolicy.canonicalNonNilUUID(target) || target == deviceId || !seenTargets.add(target)) {
                failClosed(ConfidentialRoomFailure.PROTOCOL_VIOLATION)
                return@withGate false
            }
        }
        if (channelMismatch) {
            failClosed(ConfidentialRoomFailure.CHANNEL_MISMATCH)
            return@withGate false
        }
        if (selfDeviceRevoked || selfDeviceRetired) {
            failClosed(ConfidentialRoomFailure.UNAUTHORISED)
            return@withGate false
        }
        terminalStop?.let { stop ->
            failClosed(stop.toFailure())
            return@withGate false
        }
        clearFailureLocked()
        try {
            honourObligation()
            bindChannel()
            val reachedHead = drain()
            if (!reachedHead) throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
            requireReadyForEpochMutation()
            val currentEpoch = epoch ?: throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
            if (currentEpoch != headEpoch) throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)

            // Fetch fresh authoritative discovery and diff MLS engine group members against active discovery roster
            // so retired/revoked devices already dropped from discovery.deviceIds are removed via stageRemove
            // rather than attempting stageRotate over a mismatched MLS group.
            val discovery = when (val discResult = relay.discoverRoom(organisationId, roomId, deviceId)) {
                is ConfidentialRelayResult.Success -> discResult.value
                is ConfidentialRelayResult.Failure -> throw CoordinatorStop(mapRelayError(discResult.error))
            }
            if (discovery.roomId != roomId ||
                discovery.channelId != channelId ||
                discovery.algorithm != ConfidentialRelayAlgorithm.OPEN_MLS.wireName
            ) {
                latchChannelMismatch()
                throw CoordinatorStop(ConfidentialRoomFailure.CHANNEL_MISMATCH)
            }
            val activeDiscoverySet = discovery.deviceIds.toSet()
            val groupMembers = engine.currentGroupDeviceIds(roomId)
            val validGroupMembers = groupMembers?.takeIf { deviceId in it }
            if (validGroupMembers == null && retiredOrRevokedDeviceIds.isEmpty()) {
                throw CoordinatorStop(ConfidentialRoomFailure.UNAUTHORISED)
            }
            val staleGroupMembers = validGroupMembers
                ?.filter { it != deviceId && it !in activeDiscoverySet }
                .orEmpty()
            val explicitTargets = retiredOrRevokedDeviceIds.filter { target ->
                (validGroupMembers != null && target in validGroupMembers) ||
                    target in activeDiscoverySet ||
                    roster.any { it.deviceId == target }
            }
            val targetsToRemove = LinkedHashSet<String>().apply {
                addAll(staleGroupMembers)
                addAll(explicitTargets)
            }.toList()

            if (targetsToRemove.isNotEmpty()) {
                val removeSet = targetsToRemove.toHashSet()
                val nextRoster = roster.filterNot { it.deviceId in removeSet }
                if (nextRoster.isEmpty() || nextRoster.none { it.deviceId == deviceId }) {
                    throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
                }
                val staged = engine.stageRemove(roomId, targetsToRemove, nextRoster)
                when (val settlement = publishCommitInternal(staged)) {
                    is CommitSettlement.Confirmed -> {
                        synchronized(stateLock) { rekeyPinnedAtEpoch = null }
                        updateState(roster = nextRoster, rekeyRequired = false)
                    }
                    is CommitSettlement.Aborted -> {
                        val mapped = when (settlement.reason) {
                            ConfidentialCommitAbortReason.Forbidden -> ConfidentialRoomFailure.FORBIDDEN
                            is ConfidentialCommitAbortReason.Refused,
                            ConfidentialCommitAbortReason.Superseded -> ConfidentialRoomFailure.CONFLICT
                        }
                        failClosed(mapped)
                        return@withGate false
                    }
                    is CommitSettlement.RetainedUndecided -> {
                        failClosed(settlement.failure)
                        return@withGate false
                    }
                }
            } else {
                if (validGroupMembers == null) {
                    throw CoordinatorStop(ConfidentialRoomFailure.UNAUTHORISED)
                }
                rotateInternal()
                synchronized(stateLock) { rekeyPinnedAtEpoch = null }
                updateState(rekeyRequired = false)
            }

            val postDrainReached = drain()
            if (!postDrainReached && phase == ConfidentialRoomPhase.READY) {
                updateState(phase = ConfidentialRoomPhase.OPENING)
            }
            refreshDiscoveryBestEffortLocked()
            true
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            failClosed(mapFailure(error))
            false
        }
    }

    /**
     * Publishes this device's signed verification bundle via `engine.prepareVerificationBundle(revision)`
     * and `relay.publishVerificationBundle(...)` with a bounded single retry on HTTP 409 using
     * `X-Kodera-Next-Verification-Revision` (fail-closed if missing, invalid, non-increasing, or second attempt fails).
     */
    fun publishOwnVerificationBundle(initialRevision: Long = 1L): ConfidentialVerificationPublishResult = gate.withGate {
        if (!featureGate.isEnabled) {
            return@withGate ConfidentialVerificationPublishResult.Failure(ConfidentialRoomFailure.FEATURE_DISABLED)
        }
        if (initialRevision !in 1L..CONFIDENTIAL_MAX_SAFE_INTEGER) {
            return@withGate ConfidentialVerificationPublishResult.Failure(ConfidentialRoomFailure.PROTOCOL_VIOLATION)
        }
        if (channelMismatch) {
            return@withGate ConfidentialVerificationPublishResult.Failure(ConfidentialRoomFailure.CHANNEL_MISMATCH)
        }
        if (selfDeviceRevoked) {
            return@withGate ConfidentialVerificationPublishResult.Failure(ConfidentialRoomFailure.UNAUTHORISED)
        }
        terminalStop?.let { stop ->
            return@withGate ConfidentialVerificationPublishResult.Failure(stop.toFailure())
        }
        clearFailureLocked()
        try {
            honourObligation()
            var revision = initialRevision
            for (attempt in 0 until MAX_VERIFICATION_PUBLISH_ATTEMPTS) {
                checkNotCancelled()
                val prepared = engine.prepareVerificationBundle(revision)
                if (prepared.request.operation != ConfidentialRelayOperation.PUBLISH_VERIFICATION_BUNDLE ||
                    prepared.masterKey.size != 32 ||
                    prepared.selfSigningKey.size != 32 ||
                    prepared.masterKey.contentEquals(prepared.selfSigningKey)
                ) {
                    return@withGate ConfidentialVerificationPublishResult.Failure(ConfidentialRoomFailure.PROTOCOL_VIOLATION)
                }
                when (val result = relay.publishVerificationBundle(organisationId, prepared.request.body, uuidGenerator())) {
                    is ConfidentialRelayResult.Success -> {
                        val published = result.value
                        if (published.deviceId != deviceId || published.revision != revision) {
                            return@withGate ConfidentialVerificationPublishResult.Failure(ConfidentialRoomFailure.PROTOCOL_VIOLATION)
                        }
                        val code = ConfidentialRelayRequestSigner.crossSigningSecurityCode(
                            organisationId = organisationId,
                            deviceId = deviceId,
                            masterKey = prepared.masterKey,
                        )
                        val masterKeyB64 = Base64.getEncoder().encodeToString(prepared.masterKey)
                        synchronized(stateLock) {
                            ownLocalMasterKeyBase64 = masterKeyB64
                            ownLocalSecurityCode = code
                        }
                        return@withGate ConfidentialVerificationPublishResult.Success(
                            deviceId = published.deviceId,
                            revision = published.revision,
                            masterKey = masterKeyB64,
                            securityCode = code,
                        )
                    }
                    is ConfidentialRelayResult.Failure -> {
                        val error = result.error
                        if (attempt == 0 &&
                            error is ConfidentialRelayError.Problem &&
                            error.problem.status == 409
                        ) {
                            val next = error.problem.nextVerificationRevision
                            if (next != null && next > revision && next <= CONFIDENTIAL_MAX_SAFE_INTEGER) {
                                revision = next
                                continue
                            }
                            return@withGate ConfidentialVerificationPublishResult.Failure(ConfidentialRoomFailure.CONFLICT)
                        }
                        return@withGate ConfidentialVerificationPublishResult.Failure(mapRelayError(error))
                    }
                }
            }
            ConfidentialVerificationPublishResult.Failure(ConfidentialRoomFailure.CONFLICT)
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            ConfidentialVerificationPublishResult.Failure(mapFailure(error))
        }
    }

    /**
     * Fetches room discovery, enforces permanent channel binding, and verifies every device's
     * cross-signing bundle locally via Ed25519 without trusting server assertions.
     */
    fun refreshDiscovery(): List<ConfidentialDiscoveredDevice>? = gate.withGate {
        if (!featureGate.isEnabled) {
            failClosed(ConfidentialRoomFailure.FEATURE_DISABLED)
            return@withGate null
        }
        if (channelMismatch) {
            failClosed(ConfidentialRoomFailure.CHANNEL_MISMATCH)
            return@withGate null
        }
        if (selfDeviceRevoked) {
            failClosed(ConfidentialRoomFailure.UNAUTHORISED)
            return@withGate null
        }
        terminalStop?.let { stop ->
            failClosed(stop.toFailure())
            return@withGate null
        }
        clearFailureLocked()
        try {
            honourObligation()
            refreshDiscoveryLocked(preserveRekeyRequired = false)
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            failClosed(mapFailure(error))
            null
        }
    }

    /**
     * Pins [targetDeviceId]'s locally verified master key in [trustStore].
     * Always refreshes live discovery & local Ed25519 verification BEFORE pinning, succeeding ONLY when:
     * 1. Live local verification is `SIGNED`,
     * 2. `bundle.signingKey == rosterDevice.signingKey` (constant-time), and
     * 3. `discovered.masterKey == expectedMasterKeyBase64` (constant-time TOCTOU guard against
     *    master-key substitution between rendering the security code and tapping "Mark as verified").
     */
    fun trustDevice(targetDeviceId: String, expectedMasterKeyBase64: String): Boolean = gate.withGate {
        if (!featureGate.isEnabled) {
            updateState(failure = ConfidentialRoomFailure.FEATURE_DISABLED)
            return@withGate false
        }
        if (channelMismatch) {
            updateState(failure = ConfidentialRoomFailure.CHANNEL_MISMATCH)
            return@withGate false
        }
        if (selfDeviceRevoked) {
            updateState(failure = ConfidentialRoomFailure.UNAUTHORISED)
            return@withGate false
        }
        terminalStop?.let { stop ->
            updateState(failure = stop.toFailure())
            return@withGate false
        }
        clearFailureLocked()
        if (!TrustPolicy.canonicalNonNilUUID(targetDeviceId) || targetDeviceId == deviceId) {
            updateState(failure = ConfidentialRoomFailure.PROTOCOL_VIOLATION)
            return@withGate false
        }
        val expectedBytes = decodeCanonicalExact(expectedMasterKeyBase64, 32) ?: run {
            updateState(failure = ConfidentialRoomFailure.PROTOCOL_VIOLATION)
            return@withGate false
        }
        val store = trustStore ?: run {
            updateState(failure = ConfidentialRoomFailure.STORAGE)
            return@withGate false
        }
        val scope = trustScopeOrNull() ?: run {
            updateState(failure = ConfidentialRoomFailure.STORAGE)
            return@withGate false
        }
        try {
            honourObligation()
            // Live discovery refresh before pinning eliminates stale-cache TOCTOU races.
            refreshDiscoveryLocked(preserveRekeyRequired = false)
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            failClosed(mapFailure(error))
            return@withGate false
        }
        val discovered = synchronized(stateLock) {
            discoveredDevices.firstOrNull { it.deviceId == targetDeviceId }
        } ?: run {
            updateState(failure = ConfidentialRoomFailure.CONFLICT)
            return@withGate false
        }
        val currentMasterKey = discovered.masterKey ?: run {
            updateState(failure = ConfidentialRoomFailure.CONFLICT)
            return@withGate false
        }
        val currentMasterBytes = decodeCanonicalExact(currentMasterKey, 32) ?: run {
            updateState(failure = ConfidentialRoomFailure.CONFLICT)
            return@withGate false
        }
        if (!MessageDigest.isEqual(currentMasterBytes, expectedBytes) || currentMasterKey != expectedMasterKeyBase64) {
            updateState(failure = ConfidentialRoomFailure.CONFLICT)
            return@withGate false
        }
        val rosterEntry = synchronized(stateLock) {
            roster.firstOrNull { it.deviceId == targetDeviceId }
        } ?: run {
            updateState(failure = ConfidentialRoomFailure.CONFLICT)
            return@withGate false
        }
        val pinned = try {
            store.pinVerifiedDevice(scope, discovered, rosterEntry)
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            updateState(failure = mapFailure(error))
            return@withGate false
        }
        if (!pinned) {
            updateState(failure = ConfidentialRoomFailure.CONFLICT)
            return@withGate false
        }
        try {
            refreshTrustStoreLocked()
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            failClosed(mapFailure(error))
            return@withGate false
        }
        true
    }

    /** Removes a previously pinned master key for [targetDeviceId] from [trustStore]. */
    fun untrustDevice(targetDeviceId: String): Boolean = gate.withGate {
        if (!featureGate.isEnabled) {
            updateState(failure = ConfidentialRoomFailure.FEATURE_DISABLED)
            return@withGate false
        }
        if (channelMismatch) {
            updateState(failure = ConfidentialRoomFailure.CHANNEL_MISMATCH)
            return@withGate false
        }
        if (selfDeviceRevoked) {
            updateState(failure = ConfidentialRoomFailure.UNAUTHORISED)
            return@withGate false
        }
        terminalStop?.let { stop ->
            updateState(failure = stop.toFailure())
            return@withGate false
        }
        clearFailureLocked()
        if (!TrustPolicy.canonicalNonNilUUID(targetDeviceId)) {
            updateState(failure = ConfidentialRoomFailure.PROTOCOL_VIOLATION)
            return@withGate false
        }
        val store = trustStore ?: run {
            updateState(failure = ConfidentialRoomFailure.STORAGE)
            return@withGate false
        }
        val scope = trustScopeOrNull() ?: run {
            updateState(failure = ConfidentialRoomFailure.STORAGE)
            return@withGate false
        }
        val removed = try {
            store.unpin(scope, targetDeviceId)
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            updateState(failure = mapFailure(error))
            return@withGate false
        }
        if (removed) {
            try {
                refreshTrustStoreLocked()
            } catch (error: Throwable) {
                rethrowIfCancelled(error)
                failClosed(mapFailure(error))
                return@withGate false
            }
        }
        removed
    }

    /**
     * Encrypt and deliver an application message with 1 retained Idempotency-Key UUID across up to 3 attempts.
     * Retries only explicit transient network/5xx (!= 503) errors; stops immediately on TLS,
     * auth challenge, 4xx, 503, ProtocolViolation, or PayloadTooLarge.
     */
    fun sendApplication(plaintext: ByteArray): ConfidentialEnvelopeAccepted? = gate.withGate {
        if (!featureGate.isEnabled) {
            failClosed(ConfidentialRoomFailure.FEATURE_DISABLED)
            return@withGate null
        }
        if (channelMismatch) {
            failClosed(ConfidentialRoomFailure.CHANNEL_MISMATCH)
            return@withGate null
        }
        if (selfDeviceRevoked || selfDeviceRetired) {
            failClosed(ConfidentialRoomFailure.UNAUTHORISED)
            return@withGate null
        }
        terminalStop?.let { stop ->
            failClosed(stop.toFailure())
            return@withGate null
        }
        try {
            honourObligation()
            bindChannel()
            requireReadyForSend()
            val signedBody = engine.prepareApplicationMessage(roomId, plaintext)
            val idempotencyKey = uuidGenerator()
            var lastError: ConfidentialRelayError? = null
            for (attempt in 0 until MAX_SEND_ATTEMPTS) {
                checkNotCancelled()
                honourObligation()
                when (val result = relay.sendEnvelope(organisationId, roomId, signedBody, idempotencyKey)) {
                    is ConfidentialRelayResult.Success -> {
                        updateState(failure = null)
                        return@withGate result.value
                    }
                    is ConfidentialRelayResult.Failure -> {
                        lastError = result.error
                        if (!isRetryableSendError(result.error)) break
                    }
                }
            }
            throw CoordinatorStop(mapRelayError(lastError ?: ConfidentialRelayError.ProtocolViolation))
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            failClosed(mapFailure(error))
            null
        }
    }

    /** Explicit transient-error allowlist for application send retries. */
    private fun isRetryableSendError(error: ConfidentialRelayError): Boolean = when (error) {
        is ConfidentialRelayError.Transport -> when (error.reason) {
            TransportFailure.TIMEOUT,
            TransportFailure.OFFLINE,
            TransportFailure.OTHER -> true
            TransportFailure.TLS,
            TransportFailure.AUTHENTICATION_CHALLENGE -> false
        }
        is ConfidentialRelayError.HttpStatus -> error.status in 500..599 && error.status != 503
        is ConfidentialRelayError.Problem -> error.problem.status in 500..599 && error.problem.status != 503
        ConfidentialRelayError.ProtocolViolation,
        ConfidentialRelayError.PayloadTooLarge,
        ConfidentialRelayError.ResponseTooLarge,
        ConfidentialRelayError.SignedOut,
        ConfidentialRelayError.InvalidInput,
        ConfidentialRelayError.FeatureDisabled,
        ConfidentialRelayError.IdentityUnavailable -> false
    }

    private fun bindChannel() {
        checkNotCancelled()
        if (channelMismatch) throw CoordinatorStop(ConfidentialRoomFailure.CHANNEL_MISMATCH)
        if (channelBound) return
        when (val result = relay.discoverRoom(organisationId, roomId, deviceId)) {
            is ConfidentialRelayResult.Success -> {
                val discovery = result.value
                if (discovery.roomId != roomId ||
                    discovery.channelId != channelId ||
                    discovery.algorithm != ConfidentialRelayAlgorithm.OPEN_MLS.wireName) {
                    latchChannelMismatch()
                    throw CoordinatorStop(ConfidentialRoomFailure.CHANNEL_MISMATCH)
                }
                val verified = verifyDiscoveredDevices(
                    organisationId = organisationId,
                    discovery = discovery,
                    roster = synchronized(stateLock) { roster },
                    verifier = ed25519Verifier,
                )
                synchronized(stateLock) {
                    channelBound = true
                    discoveredDevices = verified
                }
            }
            is ConfidentialRelayResult.Failure -> {
                throw CoordinatorStop(mapRelayError(result.error))
            }
        }
    }

    private fun refreshDiscoveryLocked(preserveRekeyRequired: Boolean): List<ConfidentialDiscoveredDevice> {
        checkNotCancelled()
        when (val result = relay.discoverRoom(organisationId, roomId, deviceId)) {
            is ConfidentialRelayResult.Success -> {
                val discovery = result.value
                if (discovery.roomId != roomId ||
                    discovery.channelId != channelId ||
                    discovery.algorithm != ConfidentialRelayAlgorithm.OPEN_MLS.wireName) {
                    latchChannelMismatch()
                    throw CoordinatorStop(ConfidentialRoomFailure.CHANNEL_MISMATCH)
                }
                val currentRoster = synchronized(stateLock) { roster }
                val verified = verifyDiscoveredDevices(
                    organisationId = organisationId,
                    discovery = discovery,
                    roster = currentRoster,
                    verifier = ed25519Verifier,
                )
                refreshLocalOwnMasterKeyLocked()
                val effectiveRekey = synchronized(stateLock) {
                    val pinned = rekeyPinnedAtEpoch
                    val currentLocal = epoch
                    // Clear rekeyPinnedAtEpoch ONLY when the local MLS engine epoch strictly advances past pinned.
                    if (pinned != null && currentLocal != null && currentLocal > pinned) {
                        rekeyPinnedAtEpoch = null
                    }
                    val heldByRetire = rekeyPinnedAtEpoch != null
                    preserveRekeyRequired || heldByRetire || discovery.rekeyRequired
                }
                synchronized(stateLock) {
                    channelBound = true
                    discoveredDevices = verified
                    rekeyRequired = effectiveRekey
                }
                refreshTrustStoreLocked()
                return verified
            }
            is ConfidentialRelayResult.Failure -> {
                throw CoordinatorStop(mapRelayError(result.error))
            }
        }
    }

    private fun refreshDiscoveryBestEffortLocked(preserveRekeyRequired: Boolean = false) {
        try {
            refreshDiscoveryLocked(preserveRekeyRequired)
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            if (error is ConfidentialAuthorityInvalidatedException) throw error
            if (error is CoordinatorStop &&
                (error.failure == ConfidentialRoomFailure.CHANNEL_MISMATCH ||
                    error.failure == ConfidentialRoomFailure.STORAGE ||
                    error.failure == ConfidentialRoomFailure.AUTHORITY_INVALIDATED)
            ) {
                throw error
            }
            // Non-fatal network discovery refresh failure leaves the committed state intact.
        }
    }

    private fun refreshLocalOwnMasterKeyLocked() {
        val existing = synchronized(stateLock) { ownLocalMasterKeyBase64 }
        val candidate = existing ?: engine.ownCrossSigningMasterKeyBase64() ?: return
        val rawBytes = decodeCanonicalExact(candidate, 32) ?: return
        val code = try {
            ConfidentialRelayRequestSigner.crossSigningSecurityCode(organisationId, deviceId, rawBytes)
        } catch (_: ConfidentialSigningException) {
            return
        }
        synchronized(stateLock) {
            ownLocalMasterKeyBase64 = candidate
            ownLocalSecurityCode = code
        }
    }

    private fun trustScopeOrNull(): ConfidentialTrustScope? {
        val member = membershipId ?: return null
        return ConfidentialTrustScope(
            organisationId = organisationId,
            membershipId = member,
            ownDeviceId = deviceId,
        )
    }

    private fun refreshTrustStoreLocked() {
        val store = trustStore ?: return
        val scope = trustScopeOrNull() ?: return
        val pins = try {
            store.read(scope)
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            if (error is ConfidentialAuthorityInvalidatedException) throw error
            synchronized(stateLock) {
                trustStoreUnreadable = true
                trustedMasterKeys = emptyMap()
            }
            throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
        }
        synchronized(stateLock) {
            trustStoreUnreadable = false
            trustedMasterKeys = pins
        }
    }

    /**
     * Non-blocking trust store refresh for [sync]: an unreadable `pins.json` marks
     * [trustStoreUnreadable] so device verification fails explicitly with `STORAGE`, without
     * blocking encrypted messaging sync.
     */
    private fun refreshTrustStoreBestEffortForSyncLocked() {
        val store = trustStore ?: return
        val scope = trustScopeOrNull() ?: return
        try {
            val pins = store.read(scope)
            synchronized(stateLock) {
                trustStoreUnreadable = false
                trustedMasterKeys = pins
            }
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            if (error is ConfidentialAuthorityInvalidatedException) throw error
            synchronized(stateLock) {
                trustStoreUnreadable = true
                trustedMasterKeys = emptyMap()
            }
        }
    }

    private fun clearFailureLocked() {
        synchronized(stateLock) {
            failure = null
        }
    }

    private fun latchChannelMismatch() {
        synchronized(stateLock) {
            channelMismatch = true
            channelBound = false
            opened = false
            phase = ConfidentialRoomPhase.ERROR
            failure = ConfidentialRoomFailure.CHANNEL_MISMATCH
        }
    }

    private fun drain(): Boolean {
        if (!opened) updateState(phase = ConfidentialRoomPhase.OPENING, failure = null)
        confirmedInDrain = false
        for (pageIndex in 0 until pageBudget) {
            checkNotCancelled()
            val page = when (val result = relay.listEnvelopes(organisationId, roomId, deviceId, cursor)) {
                is ConfidentialRelayResult.Success -> result.value
                is ConfidentialRelayResult.Failure -> throw CoordinatorStop(mapRelayError(result.error))
            }
            if (page.roomId != roomId) {
                latchChannelMismatch()
                throw CoordinatorStop(ConfidentialRoomFailure.CHANNEL_MISMATCH)
            }
            headEpoch = page.epoch
            maxHead = maxOf(maxHead, page.epoch)
            val effectiveRekey = synchronized(stateLock) {
                val pinned = rekeyPinnedAtEpoch
                val currentLocal = epoch
                if (pinned != null && currentLocal != null && currentLocal > pinned) {
                    rekeyPinnedAtEpoch = null
                }
                val heldByRetire = rekeyPinnedAtEpoch != null
                heldByRetire || page.rekeyRequired
            }
            updateState(rekeyRequired = effectiveRekey, roster = page.devices)

            if (!opened) {
                when (openFromPage(page)) {
                    OpenOutcome.OPENED -> Unit
                    OpenOutcome.REREAD -> continue
                    OpenOutcome.AWAITING_WELCOME -> {
                        if (page.hasMore) {
                            cursor = page.nextAfter
                            continue
                        }
                        updateState(phase = ConfidentialRoomPhase.AWAITING_WELCOME, failure = null)
                        return false
                    }
                }
            }

            val localEpoch = epoch
            if (localEpoch != null) {
                stopOnReadmission(page, localEpoch, cursor)
                maxHead = maxOf(maxHead, localEpoch)
            }

            // Crash recovery: replay & retire any committed unretired history pins BEFORE normal feed advancement.
            flushPendingDeliveries()

            var reread = false
            for (envelope in page.envelopes) {
                checkNotCancelled()
                if (envelope.sequence <= cursor) continue
                if (ingestEnvelope(envelope)) {
                    reread = true
                    break
                }
            }
            if (reread) continue

            val nextCursor = maxOf(cursor, page.nextAfter)
            if (nextCursor > cursor) {
                val activeEpoch = epoch ?: page.epoch
                persistProgress(activeEpoch, nextCursor)
            }

            if (!page.hasMore) {
                if (cursor < mustReach) {
                    if (!confirmedInDrain) {
                        updateState(phase = ConfidentialRoomPhase.OPENING)
                        return false
                    }
                    confirmedInDrain = false
                    continue
                }
                if (page.epoch < maxHead) {
                    updateState(phase = ConfidentialRoomPhase.OPENING)
                    return false
                }
                val finalRekey = synchronized(stateLock) {
                    val pinned = rekeyPinnedAtEpoch
                    val currentLocal = epoch
                    if (pinned != null && currentLocal != null && currentLocal > pinned) {
                        rekeyPinnedAtEpoch = null
                    }
                    rekeyPinnedAtEpoch != null || page.rekeyRequired
                }
                updateState(phase = ConfidentialRoomPhase.READY, failure = null, rekeyRequired = finalRekey)
                return true
            }
        }
        // Page budget exhausted before reaching head: clear READY readiness.
        updateState(phase = ConfidentialRoomPhase.OPENING)
        return false
    }

    private enum class OpenOutcome { OPENED, REREAD, AWAITING_WELCOME }

    private fun openFromPage(page: ConfidentialEnvelopePage): OpenOutcome {
        honourObligation()
        val restored = engine.restore(roomId, roster)
        when (restored) {
            is ConfidentialRestoreResult.Withheld -> {
                stopOnReadmission(page, restored.epoch, cursor)
                settleWithheld(restored.parked)
                opened = false
                return OpenOutcome.REREAD
            }
            is ConfidentialRestoreResult.State -> {
                val sealedStop = restored.stop ?: engine.readStop(roomId)
                if (sealedStop != null) stopTerminal(sealedStop)
                stopOnReadmission(page, restored.epoch, cursor)
                mustReach = maxOf(mustReach, restored.confirmedSequence)
                updateState(epoch = restored.epoch)
                // Retry settling any orphaned operationClaims bindings whose commit outcome is already durable.
                // Keep `opened = false` until BOTH orphan recovery and pending commit settlement complete so
                // cancellation cannot skip openFromPage() on the next sync.
                recoverOrphanedOperationClaims(activeOperationId = restored.pendingCommit?.id)
                if (restored.pendingCommit != null) {
                    when (val settlement = publishCommitInternal(restored.pendingCommit)) {
                        is CommitSettlement.Confirmed -> {
                            opened = false
                            return OpenOutcome.REREAD
                        }
                        is CommitSettlement.Aborted -> {
                            opened = false
                            val mapped = when (settlement.reason) {
                                ConfidentialCommitAbortReason.Forbidden -> ConfidentialRoomFailure.FORBIDDEN
                                is ConfidentialCommitAbortReason.Refused,
                                ConfidentialCommitAbortReason.Superseded -> ConfidentialRoomFailure.CONFLICT
                            }
                            throw CoordinatorStop(mapped)
                        }
                        is CommitSettlement.RetainedUndecided -> {
                            opened = false
                            throw CoordinatorStop(settlement.failure)
                        }
                    }
                }
                opened = true
                return OpenOutcome.OPENED
            }
            is ConfidentialRestoreResult.Refused -> {
                if (restored.code == ConfidentialEngineRefusal.RE_ADMISSION_REQUIRED) {
                    stopTerminal(ConfidentialRoomStop.RE_ADMISSION_REQUIRED)
                }
                if (restored.code == ConfidentialEngineRefusal.CATCH_UP_REQUIRED) {
                    stopTerminal(ConfidentialRoomStop.CATCH_UP_REQUIRED)
                }
                throw CoordinatorStop(mapEngineRefusal(restored.code))
            }
            ConfidentialRestoreResult.Absent -> Unit
        }

        val welcome = page.envelopes.lastOrNull { it.kind == ConfidentialEnvelopeKind.WELCOME }
        if (welcome == null) {
            val solo = cursor == 0L &&
                page.epoch == 0L &&
                page.devices.size == 1 &&
                page.devices[0].deviceId == deviceId &&
                page.devices[0].signingKey == signingKey &&
                page.envelopes.none { it.kind != ConfidentialEnvelopeKind.APPLICATION }
            if (!solo) return OpenOutcome.AWAITING_WELCOME
            val createdEpoch = engine.create(roomId)
            persistProgress(createdEpoch, cursor)
            opened = true
            updateState(epoch = createdEpoch)
            return OpenOutcome.OPENED
        }

        val joinRoster = welcome.roster ?: roster
        val joinedEpoch = try {
            engine.join(roomId, welcome, joinRoster)
        } catch (error: Throwable) {
            // Always propagate cancellation/interruption & authority invalidation BEFORE interpreting join errors!
            rethrowIfCancelled(error)
            if (error is ConfidentialAuthorityInvalidatedException) throw error
            if (error is ConfidentialEngineException) {
                if (error.code == ConfidentialEngineRefusal.RE_ADMISSION_REQUIRED) {
                    halt(ConfidentialRoomStop.RE_ADMISSION_REQUIRED)
                }
                if (error.code == ConfidentialEngineRefusal.CATCH_UP_REQUIRED ||
                    (welcome.roster == null && welcome.epoch < page.epoch && error.code in CRYPTO_OR_MEMBERSHIP_REFUSALS)) {
                    halt(ConfidentialRoomStop.CATCH_UP_REQUIRED)
                }
                throw CoordinatorStop(mapEngineRefusal(error.code))
            }
            // Never permanently halt into CATCH_UP_REQUIRED on transient/unknown host exceptions.
            throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
        }

        persistProgress(joinedEpoch, welcome.sequence)
        opened = true
        updateState(epoch = joinedEpoch)
        return OpenOutcome.OPENED
    }

    /** Returns `true` when the page must be re-read after settling a staged change. */
    private fun ingestEnvelope(envelope: ConfidentialRelayEnvelope): Boolean {
        val envelopeRoster = envelope.roster ?: roster
        var reply = engine.ingest(roomId, envelope, envelopeRoster)
        if (reply is ConfidentialIngestResult.Refused && reply.code == ConfidentialEngineRefusal.CONFLICT) {
            val restored = engine.restore(roomId, roster)
            when (restored) {
                is ConfidentialRestoreResult.Withheld -> {
                    settleWithheld(restored.parked)
                    opened = false
                    return true
                }
                is ConfidentialRestoreResult.State -> {
                    if (restored.pendingCommit != null) {
                        when (val settlement = publishCommitInternal(restored.pendingCommit)) {
                            is CommitSettlement.Confirmed -> {
                                opened = false
                                return true
                            }
                            is CommitSettlement.Aborted -> {
                                opened = false
                                val mapped = when (settlement.reason) {
                                    ConfidentialCommitAbortReason.Forbidden -> ConfidentialRoomFailure.FORBIDDEN
                                    is ConfidentialCommitAbortReason.Refused,
                                    ConfidentialCommitAbortReason.Superseded -> ConfidentialRoomFailure.CONFLICT
                                }
                                throw CoordinatorStop(mapped)
                            }
                            is CommitSettlement.RetainedUndecided -> {
                                opened = false
                                throw CoordinatorStop(settlement.failure)
                            }
                        }
                    }
                    reply = engine.ingest(roomId, envelope, envelopeRoster)
                }
                is ConfidentialRestoreResult.Refused -> throw CoordinatorStop(mapEngineRefusal(restored.code))
                ConfidentialRestoreResult.Absent -> throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
            }
        }

        when (reply) {
            is ConfidentialIngestResult.EpochAdvanced -> {
                persistProgress(reply.epoch, envelope.sequence)
                synchronized(stateLock) {
                    val pinned = rekeyPinnedAtEpoch
                    if (pinned != null && reply.epoch > pinned) {
                        rekeyPinnedAtEpoch = null
                    }
                }
                updateState(epoch = reply.epoch)
                claimStore.pruneEpochsBelow(roomId, reply.epoch)
                return false
            }
            is ConfidentialIngestResult.MessageDelivered -> {
                val activeEpoch = epoch ?: envelope.epoch
                val previousDurable = durableCursor
                val committedHasPin = persistProgress(activeEpoch, envelope.sequence)
                try {
                    val deliveryHandler = onMessageDelivered
                    if (deliveryHandler == null) {
                        // Fail closed whenever a durable history pin was committed without a visible-delivery handler.
                        if (committedHasPin) throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
                        acknowledgeDeliveryOrFail(envelope.sequence)
                    } else {
                        val receipts = deliveryHandler.invoke(
                            ConfidentialDeliveredMessage(
                                roomId = roomId,
                                sequence = reply.sequence,
                                senderDeviceId = reply.senderDeviceId,
                                plaintextPayload = reply.plaintextPayload,
                            )
                        ) ?: throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
                        if (committedHasPin && receipts.isEmpty()) {
                            throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
                        }
                        if (receipts.any { it.sequence > envelope.sequence }) {
                            throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
                        }
                        // Acknowledge engine delivery BEFORE retiring the durable history pin so a crash or
                        // acknowledgement failure keeps the pin on disk for replay recovery.
                        val sequencesToAck = (receipts.map { it.sequence } + envelope.sequence).distinct().sorted()
                        for (seq in sequencesToAck) {
                            acknowledgeDeliveryOrFail(seq)
                        }
                        if (!persistence.didDeliverVisibleHistory(roomId, envelope.sequence, receipts)) {
                            throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
                        }
                    }
                } catch (error: Throwable) {
                    // Roll back coordinator durableCursor until visible handoff + pin retirement + ack complete.
                    synchronized(stateLock) {
                        durableCursor = previousDurable
                        cursor = previousDurable
                    }
                    throw error
                }
                return false
            }
            ConfidentialIngestResult.Skipped -> {
                val activeEpoch = epoch ?: envelope.epoch
                persistProgress(activeEpoch, envelope.sequence)
                if (envelope.kind == ConfidentialEnvelopeKind.APPLICATION && envelope.senderDeviceId != deviceId) {
                    acknowledgeDeliveryOrFail(envelope.sequence)
                }
                return false
            }
            ConfidentialIngestResult.Replay -> {
                val activeEpoch = epoch ?: envelope.epoch
                persistProgress(activeEpoch, envelope.sequence)
                return false
            }
            is ConfidentialIngestResult.Refused -> {
                if (reply.code == ConfidentialEngineRefusal.RE_ADMISSION_REQUIRED) {
                    stopTerminal(ConfidentialRoomStop.RE_ADMISSION_REQUIRED)
                }
                if (reply.code == ConfidentialEngineRefusal.CATCH_UP_REQUIRED) {
                    stopTerminal(ConfidentialRoomStop.CATCH_UP_REQUIRED)
                }
                if (envelope.kind == ConfidentialEnvelopeKind.APPLICATION &&
                    reply.code in CRYPTO_OR_MEMBERSHIP_REFUSALS) {
                    val activeEpoch = epoch ?: envelope.epoch
                    persistProgress(activeEpoch, envelope.sequence)
                    return false
                }
                if (envelope.kind != ConfidentialEnvelopeKind.APPLICATION &&
                    envelope.roster == null &&
                    reply.code in CRYPTO_OR_MEMBERSHIP_REFUSALS &&
                    envelope.epoch < headEpoch) {
                    halt(ConfidentialRoomStop.CATCH_UP_REQUIRED)
                }
                throw CoordinatorStop(mapEngineRefusal(reply.code))
            }
        }
    }

    private fun publishCommitInternal(pending: ConfidentialPendingCommit): CommitSettlement {
        honourObligation()
        val staged = parseCommitIdentity(pending.commitRequestBody)
        var initialFailure: ConfidentialRoomFailure? = null

        when (val postResult = relay.commitEpoch(organisationId, roomId, pending.commitRequestBody, pending.id)) {
            is ConfidentialRelayResult.Success -> {
                val committed = postResult.value
                if (staged != null &&
                    committed.epoch == staged.epoch + 1L &&
                    committed.commitSha256 == staged.commitSha256) {
                    maxHead = maxOf(maxHead, committed.epoch)
                    return finalizeConfirmedCommit(pending, committed.commitSequence)
                }
                // 201 about other bytes or epoch confirms nothing: readOperation decides.
                initialFailure = ConfidentialRoomFailure.NETWORK
            }
            is ConfidentialRelayResult.Failure -> {
                initialFailure = mapRelayError(postResult.error)
            }
        }

        if (staged == null) {
            return CommitSettlement.RetainedUndecided(initialFailure)
        }

        return when (val decision = decideCommit(pending.id, pending.commitRequestBody, staged)) {
            is CommitDecision.Accepted -> {
                maxHead = maxOf(maxHead, decision.epoch)
                finalizeConfirmedCommit(pending, decision.commitSequence)
            }
            is CommitDecision.Refused -> {
                val abortedEpoch = engine.abortPendingCommit(roomId, pending.id, roster)
                persistProgress(abortedEpoch, cursor)
                updateState(epoch = abortedEpoch)
                settleOperationClaimTargets(pending.id)
                CommitSettlement.Aborted(
                    if (decision.status == 403) ConfidentialCommitAbortReason.Forbidden
                    else ConfidentialCommitAbortReason.Refused(decision.status)
                )
            }
            CommitDecision.Superseded -> {
                val abortedEpoch = engine.abortPendingCommit(roomId, pending.id, roster)
                persistProgress(abortedEpoch, cursor)
                updateState(epoch = abortedEpoch)
                settleOperationClaimTargets(pending.id)
                CommitSettlement.Aborted(ConfidentialCommitAbortReason.Superseded)
            }
            CommitDecision.Undecided -> {
                // NEVER abort and NEVER settle claim slots when undecided!
                CommitSettlement.RetainedUndecided(initialFailure)
            }
        }
    }

    private fun finalizeConfirmedCommit(
        pending: ConfidentialPendingCommit,
        commitSequence: Long,
    ): CommitSettlement.Confirmed {
        val confirmedEpoch = engine.confirmPendingCommit(roomId, pending.id, commitSequence)
        persistProgress(confirmedEpoch, cursor)
        mustReach = maxOf(mustReach, commitSequence)
        confirmedInDrain = true
        synchronized(stateLock) {
            val pinned = rekeyPinnedAtEpoch
            if (pinned != null && confirmedEpoch > pinned) {
                rekeyPinnedAtEpoch = null
            }
        }
        updateState(epoch = confirmedEpoch)
        settleOperationClaimTargets(pending.id)
        claimStore.pruneEpochsBelow(roomId, confirmedEpoch)
        return CommitSettlement.Confirmed(commitSequence, confirmedEpoch)
    }

    private fun settleWithheld(parked: ConfidentialParkedCommit?) {
        when (val settlement = settleWithheldForSettlement(parked)) {
            is CommitSettlement.Confirmed -> Unit
            is CommitSettlement.Aborted -> {
                val mapped = when (settlement.reason) {
                    ConfidentialCommitAbortReason.Forbidden -> ConfidentialRoomFailure.FORBIDDEN
                    is ConfidentialCommitAbortReason.Refused,
                    ConfidentialCommitAbortReason.Superseded -> ConfidentialRoomFailure.CONFLICT
                }
                throw CoordinatorStop(mapped)
            }
            is CommitSettlement.RetainedUndecided -> throw CoordinatorStop(settlement.failure)
        }
    }

    private fun settleWithheldForSettlement(
        parked: ConfidentialParkedCommit?,
    ): CommitSettlement {
        honourObligation()
        if (parked == null) throw CoordinatorStop(ConfidentialRoomFailure.UNAUTHORISED)
        val staged = parseCommitIdentity(parked.commitRequestBody)
            ?: throw CoordinatorStop(ConfidentialRoomFailure.UNAUTHORISED)

        return when (val decision = decideCommit(parked.id, parked.commitRequestBody, staged)) {
            is CommitDecision.Accepted -> {
                val recordedRoster = fetchRecordedRoster(decision.commitSequence, staged.epoch + 1L)
                    ?: throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
                val restored = engine.restore(roomId, recordedRoster)
                if (restored !is ConfidentialRestoreResult.State) {
                    throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
                }
                val pending = restored.pendingCommit
                if (pending == null ||
                    pending.id != parked.id ||
                    !pending.commitRequestBody.contentEquals(parked.commitRequestBody)) {
                    throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
                }
                // Confirm directly at Core's sequence with 0 commitEpoch publish attempts!
                finalizeConfirmedCommit(pending, decision.commitSequence)
            }
            is CommitDecision.Refused -> {
                val abortedEpoch = engine.abortPendingCommit(roomId, parked.id, roster)
                persistProgress(abortedEpoch, cursor)
                updateState(epoch = abortedEpoch)
                settleOperationClaimTargets(parked.id)
                CommitSettlement.Aborted(
                    if (decision.status == 403) ConfidentialCommitAbortReason.Forbidden
                    else ConfidentialCommitAbortReason.Refused(decision.status)
                )
            }
            CommitDecision.Superseded -> {
                val abortedEpoch = engine.abortPendingCommit(roomId, parked.id, roster)
                persistProgress(abortedEpoch, cursor)
                updateState(epoch = abortedEpoch)
                settleOperationClaimTargets(parked.id)
                CommitSettlement.Aborted(ConfidentialCommitAbortReason.Superseded)
            }
            CommitDecision.Undecided -> {
                val admitted = verifyAdmittedParkedTargets(parked, staged.epoch)
                    ?: throw CoordinatorStop(ConfidentialRoomFailure.NETWORK)
                val restored = engine.restore(roomId, roster + admitted)
                if (restored !is ConfidentialRestoreResult.State) {
                    throw CoordinatorStop(ConfidentialRoomFailure.NETWORK)
                }
                val pending = restored.pendingCommit
                if (pending == null ||
                    pending.id != parked.id ||
                    !pending.commitRequestBody.contentEquals(parked.commitRequestBody)) {
                    throw CoordinatorStop(ConfidentialRoomFailure.CONFLICT)
                }
                publishCommitInternal(pending)
            }
        }
    }

    private fun fetchRecordedRoster(commitSequence: Long, expectedEpoch: Long): List<ConfidentialRosterEntry>? {
        val after = (commitSequence - 1L).coerceAtLeast(0L)
        val page = when (val result = relay.listEnvelopes(organisationId, roomId, deviceId, after)) {
            is ConfidentialRelayResult.Success -> result.value
            is ConfidentialRelayResult.Failure -> return null
        }
        val envelope = page.envelopes.firstOrNull { it.sequence == commitSequence } ?: return null
        if (envelope.kind != ConfidentialEnvelopeKind.COMMIT || envelope.epoch != expectedEpoch) return null
        return envelope.roster
    }

    private fun verifyAdmittedParkedTargets(
        parked: ConfidentialParkedCommit,
        stagedEpoch: Long,
    ): List<ConfidentialRosterEntry>? {
        val missing = parked.targets.filter { target ->
            roster.none { it.deviceId == target.deviceId }
        }
        if (missing.isEmpty() || headEpoch != stagedEpoch) return null
        // Use ONLY the persisted operationClaims binding as authority for expectedKey matching.
        val boundClaims = claimStore.loadOperationClaims(roomId, parked.id)
        val admitted = ArrayList<ConfidentialRosterEntry>(missing.size)
        for (target in missing) {
            checkNotCancelled()
            val bound = boundClaims.firstOrNull {
                it.targetDeviceId == target.deviceId && it.epoch == stagedEpoch
            } ?: return null
            val retained = claimStore.load(roomId, target.deviceId, stagedEpoch) ?: return null
            if (retained.idempotencyKey != bound.expectedKey) return null
            val outcomeResult = relay.readOperation(
                organisationId = organisationId,
                roomId = roomId,
                operationId = retained.idempotencyKey,
                operation = ConfidentialRecordedOperation.CLAIM_KEY_PACKAGE,
                signedBody = retained.signedRequestBody,
            )
            val outcome = (outcomeResult as? ConfidentialRelayResult.Success)?.value ?: return null
            if (outcome !is ConfidentialOperationOutcome.AcceptedClaim ||
                outcome.epoch != stagedEpoch ||
                outcome.targetDeviceId != target.deviceId) {
                return null
            }
            honourObligation()
            val claimResult = relay.claimKeyPackage(
                organisationId = organisationId,
                roomId = roomId,
                signedBody = retained.signedRequestBody,
                idempotencyKey = retained.idempotencyKey,
            )
            val claim = (claimResult as? ConfidentialRelayResult.Success)?.value ?: return null
            if (claim.deviceId != target.deviceId ||
                claim.epoch != stagedEpoch ||
                !claim.publicKey.contentEquals(target.publicKey)) {
                return null
            }
            admitted.add(ConfidentialRosterEntry(claim.deviceId, claim.signingKey, claim.publicKey))
        }
        return admitted
    }

    private sealed interface ClaimOutcome {
        data class Claimed(val claim: ConfidentialKeyPackageClaim, val idempotencyKey: String) : ClaimOutcome
        data object PackageUnavailable : ClaimOutcome
    }

    private fun claimTarget(targetDeviceId: String, targetEpoch: Long): ClaimOutcome {
        honourObligation()
        val retained = claimStore.retainOrLoad(roomId, targetDeviceId, targetEpoch) {
            val signed = engine.signClaimKeyPackage(roomId, targetDeviceId, targetEpoch)
            ConfidentialRetainedClaim(uuidGenerator(), signed)
        }
        honourObligation()
        return when (val result = relay.claimKeyPackage(
            organisationId = organisationId,
            roomId = roomId,
            signedBody = retained.signedRequestBody,
            idempotencyKey = retained.idempotencyKey,
        )) {
            is ConfidentialRelayResult.Success -> ClaimOutcome.Claimed(result.value, retained.idempotencyKey)
            is ConfidentialRelayResult.Failure -> {
                val error = result.error
                if (error is ConfidentialRelayError.Problem &&
                    error.problem.status == 410 &&
                    error.problem.type == ConfidentialProblemTypes.PACKAGE_UNAVAILABLE) {
                    claimStore.settle(roomId, targetDeviceId, targetEpoch, retained.idempotencyKey)
                    return ClaimOutcome.PackageUnavailable
                }
                if (error is ConfidentialRelayError.Problem &&
                    error.problem.status == 404 &&
                    error.problem.type == ConfidentialProblemTypes.NOT_FOUND) {
                    claimStore.settle(roomId, targetDeviceId, targetEpoch, retained.idempotencyKey)
                    throw CoordinatorStop(ConfidentialRoomFailure.DEVICE_UNAVAILABLE)
                }
                // Check whether Core recorded a refusal/supersession for this claim before settling.
                val outcomeResult = relay.readOperation(
                    organisationId = organisationId,
                    roomId = roomId,
                    operationId = retained.idempotencyKey,
                    operation = ConfidentialRecordedOperation.CLAIM_KEY_PACKAGE,
                    signedBody = retained.signedRequestBody,
                )
                if (outcomeResult is ConfidentialRelayResult.Success) {
                    when (val outcome = outcomeResult.value) {
                        is ConfidentialOperationOutcome.Refused -> {
                            if (outcome.operation == ConfidentialRecordedOperation.CLAIM_KEY_PACKAGE &&
                                outcome.requestEpoch == targetEpoch) {
                                claimStore.settle(roomId, targetDeviceId, targetEpoch, retained.idempotencyKey)
                            }
                        }
                        is ConfidentialOperationOutcome.Superseded -> {
                            if (outcome.operation == ConfidentialRecordedOperation.CLAIM_KEY_PACKAGE &&
                                outcome.requestEpoch == targetEpoch &&
                                outcome.roomEpoch > targetEpoch) {
                                claimStore.settle(roomId, targetDeviceId, targetEpoch, retained.idempotencyKey)
                            }
                        }
                        else -> Unit
                    }
                }
                throw CoordinatorStop(mapRelayError(error))
            }
        }
    }

    private fun rotateInternal() {
        val staged = engine.stageRotate(roomId, roster)
        when (val settlement = publishCommitInternal(staged)) {
            is CommitSettlement.Confirmed -> Unit
            is CommitSettlement.Aborted -> {
                val mapped = when (settlement.reason) {
                    ConfidentialCommitAbortReason.Forbidden -> ConfidentialRoomFailure.FORBIDDEN
                    is ConfidentialCommitAbortReason.Refused,
                    ConfidentialCommitAbortReason.Superseded -> ConfidentialRoomFailure.CONFLICT
                }
                throw CoordinatorStop(mapped)
            }
            is CommitSettlement.RetainedUndecided -> throw CoordinatorStop(settlement.failure)
        }
    }

    /**
     * Authoritative disk-only settlement: loads bound targets strictly from [claimStore], settles
     * each bound slot with its exact `expectedKey`, and clears the binding ONLY after every
     * settlement completes without failure.
     */
    private fun settleOperationClaimTargets(operationId: String) {
        val persistedTargets = claimStore.loadOperationClaims(roomId, operationId)
        for (target in persistedTargets) {
            claimStore.settle(roomId, target.targetDeviceId, target.epoch, target.expectedKey)
        }
        if (persistedTargets.isNotEmpty()) {
            claimStore.clearOperationClaims(roomId, operationId)
        }
    }

    /**
     * Retries settling orphaned `operationClaims` bindings whose commit outcome is already durable
     * (never touching [activeOperationId]), preventing exhaustion of bounded 512-slot claim stores.
     */
    private fun recoverOrphanedOperationClaims(activeOperationId: String?) {
        val boundOperationIds = claimStore.listOperationClaimIds(roomId)
        for (operationId in boundOperationIds) {
            checkNotCancelled()
            if (operationId == activeOperationId) continue
            settleOperationClaimTargets(operationId)
        }
    }

    private sealed interface CommitDecision {
        data class Accepted(val commitSequence: Long, val epoch: Long) : CommitDecision
        data class Refused(val status: Int) : CommitDecision
        data object Superseded : CommitDecision
        data object Undecided : CommitDecision
    }

    private fun decideCommit(
        operationId: String,
        signedBody: ByteArray,
        staged: StagedCommitIdentity,
    ): CommitDecision {
        val result = relay.readOperation(
            organisationId = organisationId,
            roomId = roomId,
            operationId = operationId,
            operation = ConfidentialRecordedOperation.COMMIT_EPOCH,
            signedBody = signedBody,
        )
        val outcome = (result as? ConfidentialRelayResult.Success)?.value ?: return CommitDecision.Undecided
        if (outcome.operation != ConfidentialRecordedOperation.COMMIT_EPOCH || outcome.requestEpoch != staged.epoch) {
            return CommitDecision.Undecided
        }
        return when (outcome) {
            is ConfidentialOperationOutcome.AcceptedCommit -> {
                if (outcome.epoch == staged.epoch + 1L && outcome.commitSha256 == staged.commitSha256) {
                    CommitDecision.Accepted(outcome.commitSequence, outcome.epoch)
                } else {
                    CommitDecision.Undecided
                }
            }
            is ConfidentialOperationOutcome.Refused -> {
                if (outcome.status in 400..499 && outcome.status != 429) {
                    CommitDecision.Refused(outcome.status)
                } else {
                    CommitDecision.Undecided
                }
            }
            is ConfidentialOperationOutcome.Superseded -> {
                if (outcome.roomEpoch > staged.epoch) CommitDecision.Superseded else CommitDecision.Undecided
            }
            is ConfidentialOperationOutcome.AcceptedClaim,
            is ConfidentialOperationOutcome.Unknown -> CommitDecision.Undecided
        }
    }

    /** Returns `true` if a durable G-05 history pin was committed with this state advance. */
    private fun persistProgress(newEpoch: Long, newCursor: Long): Boolean {
        val ack = persistence.didAdvanceState(roomId, newEpoch, newCursor)
        return when (ack) {
            is ConfidentialPersistenceAck.Committed -> {
                if (ack.epoch != newEpoch || ack.cursor < newCursor || ack.cursor < durableCursor) {
                    throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
                }
                synchronized(stateLock) {
                    durableCursor = ack.cursor
                    cursor = ack.cursor
                }
                ack.hasHistoryPin
            }
            is ConfidentialPersistenceAck.VerifiedReplay -> {
                if (ack.epoch != newEpoch || ack.persistedCursor < newCursor || ack.persistedCursor < durableCursor) {
                    throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
                }
                synchronized(stateLock) {
                    durableCursor = ack.persistedCursor
                    cursor = maxOf(cursor, ack.persistedCursor)
                }
                false
            }
            ConfidentialPersistenceAck.Unavailable -> {
                throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
            }
        }
    }

    /** Replays and retires any committed unretired history pins reloaded from durable vault storage. */
    private fun flushPendingDeliveries() {
        val pending = persistence.pendingVisibleDeliveries(roomId)
        if (pending.isEmpty()) return
        val replayHandler = onReplayPendingDelivery
            ?: throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
        for (delivery in pending) {
            checkNotCancelled()
            if (delivery.receipts.any { it.sequence > delivery.cursor }) {
                throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
            }
            val receipts = replayHandler.invoke(delivery)
                ?: throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
            if (receipts.isEmpty() ||
                delivery.receipts.any { it !in receipts } ||
                receipts.any { it.sequence > delivery.cursor }) {
                throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
            }
            // Acknowledge EVERY receipt sequence covered by the pin (plus pin cursor) BEFORE retiring it on disk.
            // Both ACKNOWLEDGED and ALREADY_ACKNOWLEDGED succeed idempotently across crash restarts.
            val sequencesToAck = (delivery.receipts.map { it.sequence } + receipts.map { it.sequence } + delivery.cursor)
                .distinct()
                .sorted()
            for (seq in sequencesToAck) {
                acknowledgeDeliveryOrFail(seq)
            }
            if (!persistence.didDeliverVisibleHistory(roomId, delivery.cursor, receipts)) {
                throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
            }
            synchronized(stateLock) {
                if (delivery.cursor > durableCursor) {
                    durableCursor = delivery.cursor
                }
                if (delivery.cursor > cursor) {
                    cursor = delivery.cursor
                }
            }
        }
    }

    private fun acknowledgeDeliveryOrFail(sequence: Long) {
        when (engine.acknowledgeDelivery(roomId, sequence)) {
            ConfidentialDeliveryAckResult.ACKNOWLEDGED,
            ConfidentialDeliveryAckResult.ALREADY_ACKNOWLEDGED -> Unit
            ConfidentialDeliveryAckResult.FAILED -> throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
        }
    }

    private fun stopOnReadmission(page: ConfidentialEnvelopePage, localEpoch: Long, afterCursor: Long) {
        val newerWelcome = page.envelopes.any {
            it.kind == ConfidentialEnvelopeKind.WELCOME && it.sequence > afterCursor && it.epoch > localEpoch
        }
        if (newerWelcome) {
            halt(ConfidentialRoomStop.RE_ADMISSION_REQUIRED)
        }
    }

    private fun halt(stop: ConfidentialRoomStop): Nothing {
        owedStop = stop
        val kept = try {
            persistence.writeHaltObligation(roomId, stop)
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            if (error is ConfidentialAuthorityInvalidatedException) throw error
            false
        }
        val sealed = try {
            engine.halt(roomId, stop)
        } catch (error: Throwable) {
            rethrowIfCancelled(error)
            if (error is ConfidentialAuthorityInvalidatedException) throw error
            false
        }
        if (sealed) {
            owedStop = null
            try {
                persistence.clearHaltObligation(roomId)
            } catch (error: Throwable) {
                rethrowIfCancelled(error)
                if (error is ConfidentialAuthorityInvalidatedException) throw error
            }
            stopTerminal(stop)
        }
        if (!kept) {
            stopTerminal(stop)
        }
        throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
    }

    private fun honourObligation() {
        terminalStop?.let { stopTerminal(it) }
        // Check durable vault seal FIRST so an already-sealed KRS1 stop terminates immediately
        // instead of looping STORAGE if an earlier engine.halt returned false.
        val persisted = persistence.readHaltObligation(roomId)
        if (persisted is ConfidentialHaltReadResult.Sealed) {
            owedStop = null
            stopTerminal(persisted.stop)
        }
        val inMemory = owedStop
        if (inMemory != null) halt(inMemory)
        when (persisted) {
            ConfidentialHaltReadResult.None -> Unit
            ConfidentialHaltReadResult.Unreadable -> throw CoordinatorStop(ConfidentialRoomFailure.STORAGE)
            is ConfidentialHaltReadResult.Sealed -> stopTerminal(persisted.stop)
            is ConfidentialHaltReadResult.Halted -> halt(persisted.stop)
        }
    }

    private fun stopTerminal(stop: ConfidentialRoomStop): Nothing {
        synchronized(stateLock) {
            terminalStop = stop
            opened = false
            phase = ConfidentialRoomPhase.ERROR
            failure = stop.toFailure()
        }
        throw CoordinatorStop(stop.toFailure())
    }

    private fun requireReadyForEpochMutation() {
        terminalStop?.let { throw CoordinatorStop(it.toFailure()) }
        if (channelMismatch) throw CoordinatorStop(ConfidentialRoomFailure.CHANNEL_MISMATCH)
        if (!opened || phase != ConfidentialRoomPhase.READY || !channelBound) {
            throw CoordinatorStop(ConfidentialRoomFailure.NOT_READY)
        }
    }

    private fun requireReadyForSend() {
        requireReadyForEpochMutation()
        if (rekeyRequired) throw CoordinatorStop(ConfidentialRoomFailure.REKEY_REQUIRED)
    }

    private fun failClosed(reason: ConfidentialRoomFailure): ConfidentialCoordinatorSnapshot = synchronized(stateLock) {
        cursor = durableCursor
        opened = false
        phase = ConfidentialRoomPhase.ERROR
        failure = reason
        ConfidentialCoordinatorSnapshot(
            phase = phase,
            failure = failure,
            epoch = epoch,
            cursor = cursor,
            durableCursor = durableCursor,
            rekeyRequired = rekeyRequired,
            roster = roster.toList(),
            terminalStop = terminalStop,
            channelBound = channelBound,
            channelMismatch = channelMismatch,
            discoveredDevices = discoveredDevices.toList(),
            trustedMasterKeys = trustedMasterKeys.toMap(),
            selfDeviceRevoked = selfDeviceRevoked,
            selfDeviceRetired = selfDeviceRetired,
            ownLocalMasterKeyBase64 = ownLocalMasterKeyBase64,
            ownLocalSecurityCode = ownLocalSecurityCode,
            trustStoreUnreadable = trustStoreUnreadable,
        )
    }

    private fun updateState(
        phase: ConfidentialRoomPhase = this.phase,
        failure: ConfidentialRoomFailure? = this.failure,
        epoch: Long? = this.epoch,
        rekeyRequired: Boolean = this.rekeyRequired,
        roster: List<ConfidentialRosterEntry> = this.roster,
    ) {
        synchronized(stateLock) {
            this.phase = phase
            this.failure = failure
            this.epoch = epoch
            this.rekeyRequired = rekeyRequired
            this.roster = roster.toList()
        }
    }

    private fun checkNotCancelled() {
        if (Thread.currentThread().isInterrupted) throw CancellationException("Operation cancelled")
    }

    private fun rethrowIfCancelled(error: Throwable) {
        if (error is CancellationException) throw error
        if (error is InterruptedException ||
            (error is java.io.InterruptedIOException && error !is java.net.SocketTimeoutException) ||
            error is java.nio.channels.ClosedByInterruptException ||
            error is java.nio.channels.FileLockInterruptionException) {
            Thread.currentThread().interrupt()
            throw CancellationException("Operation interrupted").apply { initCause(error) }
        }
        if (Thread.currentThread().isInterrupted) {
            throw CancellationException("Operation cancelled").apply { initCause(error) }
        }
    }

    private class CoordinatorStop(val failure: ConfidentialRoomFailure) : RuntimeException(failure.name)

    private fun ConfidentialRoomStop.toFailure(): ConfidentialRoomFailure = when (this) {
        ConfidentialRoomStop.RE_ADMISSION_REQUIRED -> ConfidentialRoomFailure.RE_ADMISSION_REQUIRED
        ConfidentialRoomStop.CATCH_UP_REQUIRED -> ConfidentialRoomFailure.CATCH_UP_REQUIRED
    }

    private fun mapFailure(error: Throwable): ConfidentialRoomFailure = when (error) {
        is CoordinatorStop -> error.failure
        is ConfidentialAuthorityInvalidatedException -> ConfidentialRoomFailure.AUTHORITY_INVALIDATED
        is ConfidentialClaimStorageException,
        is ConfidentialTrustStorageException -> ConfidentialRoomFailure.STORAGE
        is ConfidentialEngineException -> mapEngineRefusal(error.code)
        else -> ConfidentialRoomFailure.STORAGE
    }

    private fun mapEngineRefusal(code: ConfidentialEngineRefusal): ConfidentialRoomFailure = when (code) {
        ConfidentialEngineRefusal.CONFLICT -> ConfidentialRoomFailure.CONFLICT
        ConfidentialEngineRefusal.UNAUTHORISED -> ConfidentialRoomFailure.UNAUTHORISED
        ConfidentialEngineRefusal.CRYPTO,
        ConfidentialEngineRefusal.INVALID_INPUT -> ConfidentialRoomFailure.PROTOCOL_VIOLATION
        ConfidentialEngineRefusal.STORAGE,
        ConfidentialEngineRefusal.RESTORE_REQUIRED -> ConfidentialRoomFailure.STORAGE
        ConfidentialEngineRefusal.RE_ADMISSION_REQUIRED -> ConfidentialRoomFailure.RE_ADMISSION_REQUIRED
        ConfidentialEngineRefusal.CATCH_UP_REQUIRED -> ConfidentialRoomFailure.CATCH_UP_REQUIRED
    }

    private fun mapRelayError(error: ConfidentialRelayError): ConfidentialRoomFailure = when (error) {
        is ConfidentialRelayError.Problem -> when {
            error.problem.status == 409 -> ConfidentialRoomFailure.CONFLICT
            error.problem.status == 403 -> ConfidentialRoomFailure.FORBIDDEN
            error.problem.status == 429 && error.problem.type == ConfidentialProblemTypes.OPERATION_CAP ->
                ConfidentialRoomFailure.OPERATION_CAP
            error.problem.status == 413 -> ConfidentialRoomFailure.PAYLOAD_TOO_LARGE
            else -> ConfidentialRoomFailure.NETWORK
        }
        is ConfidentialRelayError.HttpStatus -> when (error.status) {
            409 -> ConfidentialRoomFailure.CONFLICT
            403 -> ConfidentialRoomFailure.FORBIDDEN
            413 -> ConfidentialRoomFailure.PAYLOAD_TOO_LARGE
            else -> ConfidentialRoomFailure.NETWORK
        }
        ConfidentialRelayError.SignedOut -> ConfidentialRoomFailure.SIGNED_OUT
        ConfidentialRelayError.PayloadTooLarge -> ConfidentialRoomFailure.PAYLOAD_TOO_LARGE
        ConfidentialRelayError.ProtocolViolation,
        ConfidentialRelayError.ResponseTooLarge,
        ConfidentialRelayError.InvalidInput -> ConfidentialRoomFailure.PROTOCOL_VIOLATION
        ConfidentialRelayError.FeatureDisabled -> ConfidentialRoomFailure.FEATURE_DISABLED
        ConfidentialRelayError.IdentityUnavailable,
        is ConfidentialRelayError.Transport -> ConfidentialRoomFailure.NETWORK
    }

    private data class StagedCommitIdentity(val epoch: Long, val commitSha256: String)

    private fun parseCommitIdentity(body: ByteArray): StagedCommitIdentity? {
        return try {
            val obj = StrictJson.parse(body, ConfidentialRelayClient.COMMIT_REQUEST_CAP).objectValue()
            val epochRaw = (obj["epoch"] as? JsonValue.NumberValue)?.raw ?: return null
            if (!Regex("^(?:0|[1-9][0-9]{0,15})$").matches(epochRaw)) return null
            val parsedEpoch = epochRaw.toLongOrNull()?.takeIf { it in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER } ?: return null
            val (_, ciphertext) = ConfidentialRelayClient.decodeCanonicalBase64(obj["ciphertext"], 16, 262_144)
            StagedCommitIdentity(parsedEpoch, ConfidentialRelayClient.sha256Hex(ciphertext))
        } catch (_: DiscoveryDecodingException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        const val DEFAULT_PAGE_BUDGET = 1_000
        const val MAX_PAGE_BUDGET = 10_000
        const val MAX_SEND_ATTEMPTS = 3
        const val MAX_ADD_CLAIMS = 2
        const val MAX_VERIFICATION_PUBLISH_ATTEMPTS = 2
        private val CRYPTO_OR_MEMBERSHIP_REFUSALS = setOf(
            ConfidentialEngineRefusal.UNAUTHORISED,
            ConfidentialEngineRefusal.CRYPTO,
            ConfidentialEngineRefusal.INVALID_INPUT,
        )
    }
}
