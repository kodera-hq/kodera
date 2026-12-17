package io.kodera.android.confidential.vault

import java.security.MessageDigest
import java.util.Arrays
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Typed refusals contain no provider exception text or stored material. */
enum class ConfidentialVaultError {
    InvalidInput, Capacity, HostCipherUnavailable, RestoreRequired, HostStorageConflict,
    HostStorageUnavailable, Cancelled, CommittedDuringAbort, Quarantined, TeardownIncomplete,
}

class ConfidentialVaultException(val error: ConfidentialVaultError) : RuntimeException(error.name)

internal fun refuse(error: ConfidentialVaultError): Nothing = throw ConfidentialVaultException(error)
internal fun valid(condition: Boolean) { if (!condition) refuse(ConfidentialVaultError.InvalidInput) }
internal fun capacity(condition: Boolean) { if (!condition) refuse(ConfidentialVaultError.Capacity) }
internal fun conflict(condition: Boolean) { if (!condition) refuse(ConfidentialVaultError.HostStorageConflict) }
internal fun nextGeneration(old: ULong, new: ULong) { valid(old != ULong.MAX_VALUE && new == old + 1u) }

object ConfidentialVaultBounds {
    const val MAX_KMVE1_BYTES = 4_096
    const val MAX_DEVICE_CHECKPOINT_BYTES = 17 * 1024 * 1024
    const val MAX_KDR1_BYTES = 17 * 1024 * 1024
    const val MAX_KRI1_BYTES = 73 + 14 * 1024 * 1024
    const val MAX_KRH1_BYTES = 12 + 17 * 1024 * 1024
    const val EXACT_KRS1_BYTES = 5
    const val MAX_ROOM_MARKS_BYTES = 1_048_576
    const val MAX_PENDING_SENDS_COUNT = 256
    const val MAX_PENDING_SEND_ITEM_BYTES = 262_144
    const val MAX_PENDING_SENDS_TOTAL_BYTES = 4 * 1024 * 1024
    const val MAX_DEVICE_HTTP_RECORD_BYTES = 65_536
}

object ConfidentialVaultNamespace {
    const val KEY_ALIAS_PREFIX = "io.kodera.e2ee.vault."
    const val DIRECTORY_NAME = "kodera-e2ee-vault"
    private val idPattern = Regex("^[A-Za-z0-9_-]{1,128}$")
    fun validateId(id: String) { valid(idPattern.matches(id)) }
}

/** Owns a defensive copy; erasure is best effort on the managed heap. */
class ConfidentialSecretBytes(bytes: ByteArray) : AutoCloseable {
    private val lock = Any()
    private val bytes = bytes.also { valid(it.size == 32) }.copyOf()
    private var closed = false

    val isZeroized: Boolean get() = synchronized(lock) { closed }

    fun copyBytes(): ByteArray = synchronized(lock) {
        check(!closed)
        bytes.copyOf()
    }

    fun <T> withBytes(block: (ByteArray) -> T): T {
        val copy = copyBytes()
        try {
            return block(copy)
        } finally {
            Arrays.fill(copy, 0.toByte())
        }
    }

    fun zeroize() = synchronized(lock) {
        Arrays.fill(bytes, 0.toByte())
        closed = true
    }

    override fun close() = zeroize()

    override fun toString(): String = "[REDACTED]"
}

/** Invalidation is independent of every storage/handle lock and is irreversible. */
class ConfidentialAuthorityToken {
    private val live = AtomicBoolean(true)
    fun isCurrent(): Boolean = live.get()
    fun invalidate() { live.set(false) }
    internal fun requireCurrent() { if (!isCurrent()) refuse(ConfidentialVaultError.Cancelled) }
}

/** Immutable, redacted byte value for opaque sealed records and digests. */
class ConfidentialBytes(bytes: ByteArray) {
    private val value = bytes.copyOf()
    val size: Int get() = value.size
    fun copyBytes(): ByteArray = value.copyOf()
    internal fun startsWith(magic: String, offset: Int = 0): Boolean =
        value.size >= offset + magic.length && magic.indices.all { value[offset + it] == magic[it].code.toByte() }
    internal fun digest(): String = sha256(value)
    override fun equals(other: Any?): Boolean = other is ConfidentialBytes && value.contentEquals(other.value)
    override fun hashCode(): Int = value.contentHashCode()
    override fun toString(): String = "[REDACTED]"
}

/** Copy at construction and prevent mutable collection aliases in request/snapshot records. */
class ConfidentialList<T> private constructor(private val values: List<T>) : List<T> by values {
    constructor(items: Collection<T> = emptyList()) : this(Collections.unmodifiableList(ArrayList(items)))
    override fun equals(other: Any?): Boolean = values == other
    override fun hashCode(): Int = values.hashCode()
    override fun toString(): String = "[REDACTED]"
}

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
    .joinToString("") { "%02x".format(it.toInt() and 255) }
internal val digestPattern = Regex("^[0-9a-f]{64}$")
internal fun validateDigest(digest: String) { valid(digestPattern.matches(digest)) }

/** Callback receipt labels are metadata (including `mls:<sequence>:<digest>`), never path IDs. */
internal fun validateReceipt(receiptId: String, sequence: ULong, digest: String) {
    valid(Regex("^[A-Za-z0-9_:-]{1,128}$").matches(receiptId))
    validateDigest(digest)
    if (receiptId.startsWith("mls:")) valid(receiptId == "mls:$sequence:$digest")
}

// Unsigned generations preserve the callback's u64 space; overflow is always refused.
data class ConfidentialRoomScope(
    val ownerId: String, val orgId: String, val membershipId: String,
    val devicePublicKey: String, val deviceId: String, val roomId: String,
) {
    internal fun validate() {
        listOf(ownerId, orgId, membershipId, deviceId, roomId).forEach(ConfidentialVaultNamespace::validateId)
        validateDigest(devicePublicKey)
    }
}
data class ConfidentialPendingSend(val id: String, val ciphertext: ConfidentialBytes)
data class ConfidentialPendingDigest(val id: String, val digest: String)
data class ConfidentialHistoryReceipt(val sequence: ULong, val receiptId: String, val digest: String)
data class ConfidentialWelcomeBinding(val epoch: ULong, val sequence: ULong, val envelopeId: String, val digest: String)

data class ConfidentialDeviceCasRequest(
    val expectedHostGen: ULong, val newHostGen: ULong,
    val expectedDeviceNativeGen: ULong, val newNativeGen: ULong,
    val checkpoint: ConfidentialBytes, val httpRecord: ConfidentialBytes,
    val kmve1: ConfidentialBytes? = null,
)
data class ConfidentialDeviceRestoreRequest(
    val hostGen: ULong, val nativeGen: ULong,
    val checkpoint: ConfidentialBytes, val httpRecord: ConfidentialBytes,
    val kmve1: ConfidentialBytes? = null,
) {
    override fun toString(): String = "[REDACTED]"
}
data class ConfidentialRoomCasRequest(
    val scope: ConfidentialRoomScope,
    val expectedRoomGen: ULong, val roomGen: ULong,
    val expectedMarksGen: ULong, val marksGen: ULong,
    val epoch: ULong, val cursor: ULong,
    val checkpoint: ConfidentialBytes, val marks: ConfidentialBytes,
    val pendingSends: ConfidentialList<ConfidentialPendingSend> = ConfidentialList(),
    val historyPin: ConfidentialHistoryPin? = null,
)
data class ConfidentialInitialRoomCasRequest(
    val scope: ConfidentialRoomScope, val device: ConfidentialDeviceCasRequest,
    val room: ConfidentialRoomCasRequest, val welcome: ConfidentialWelcomeBinding? = null,
)
data class ConfidentialHistoryPin(
    val scope: ConfidentialRoomScope, val expectedGeneration: ULong, val generation: ULong,
    val checkpointSha256: String, val cursor: ULong,
    val receipts: ConfidentialList<ConfidentialHistoryReceipt>, val sealedHistory: ConfidentialBytes,
    // Optional KRS1 stop evidence; its exact length is checked before any write/read.
    val roomStop: ConfidentialBytes? = null,
)
data class ConfidentialPendingHistoryPin(val pin: ConfidentialHistoryPin, val committedAck: ConfidentialCasAck?)

data class ConfidentialDeviceAck(
    val hostGen: ULong, val nativeGen: ULong, val checkpointSha256: String, val httpRecordSha256: String,
)
data class ConfidentialCasAck(
    val roomGeneration: ULong, val marksGeneration: ULong,
    val checkpointSha256: String, val marksSha256: String,
    val pendingSends: ConfidentialList<ConfidentialPendingDigest> = ConfidentialList(),
    val device: ConfidentialDeviceAck? = null,
)
sealed class ConfidentialCasOutcome {
    data class Committed(val acknowledgement: ConfidentialCasAck) : ConfidentialCasOutcome()
}
data class ConfidentialDeviceRecord(
    val hostGen: ULong, val nativeGen: ULong, val checkpoint: ConfidentialBytes,
    val httpRecord: ConfidentialBytes, val kmve1: ConfidentialBytes?,
)
data class ConfidentialRoomRecord(
    val scope: ConfidentialRoomScope, val generation: ULong, val marksGeneration: ULong,
    val epoch: ULong, val cursor: ULong, val checkpoint: ConfidentialBytes, val marks: ConfidentialBytes,
    val pendingSends: ConfidentialList<ConfidentialPendingSend>, val welcome: ConfidentialWelcomeBinding?,
)
data class ConfidentialVaultSnapshot(
    val device: ConfidentialDeviceRecord?, val rooms: ConfidentialList<ConfidentialRoomRecord>,
    val historyPins: ConfidentialList<ConfidentialHistoryPin>,
)

/** Persisted schema failures require restore; resource bounds keep their own refusal. */
internal fun <T> persistedSchema(block: () -> T): T = try { block() }
catch (error: ConfidentialVaultException) {
    if (error.error == ConfidentialVaultError.InvalidInput) refuse(ConfidentialVaultError.RestoreRequired)
    throw error
} catch (_: org.json.JSONException) { refuse(ConfidentialVaultError.RestoreRequired) }

internal fun org.json.JSONObject.vaultString(name: String): String {
    val value = get(name)
    valid(value is String)
    return value as String
}

/** Provider causes can be arbitrarily nested or cyclic. */
internal fun Throwable.causeChain(): Sequence<Throwable> = sequence {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var next: Throwable? = this@causeChain
    while (next != null && seen.add(next)) {
        yield(next)
        next = next.cause
    }
}
