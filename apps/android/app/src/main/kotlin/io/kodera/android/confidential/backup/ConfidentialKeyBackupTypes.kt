package io.kodera.android.confidential.backup

import io.kodera.android.client.confidential.ConfidentialKeyBackupDiscarded
import io.kodera.android.client.confidential.ConfidentialKeyBackupMetadata
import io.kodera.android.confidential.vault.ConfidentialBytes
import io.kodera.android.confidential.vault.ConfidentialDeviceAck
import io.kodera.android.confidential.vault.ConfidentialSecretBytes
import io.kodera.android.domain.Kvkb1
import java.util.Arrays

enum class ConfidentialKeyBackupMode(val wireKdfKind: String) {
    RECOVERY_KEY(Kvkb1.KDF_KIND_RECOVERY_KEY),
    PASSPHRASE(Kvkb1.KDF_KIND_PASSPHRASE),
    ;

    companion object {
        fun fromWireKdfKind(wireKind: String): ConfidentialKeyBackupMode? = when (wireKind) {
            Kvkb1.KDF_KIND_RECOVERY_KEY -> RECOVERY_KEY
            Kvkb1.KDF_KIND_PASSPHRASE -> PASSPHRASE
            else -> null
        }
    }
}

/**
 * Scope for key backup creation, status inspection, deletion, and fenced restore.
 * For restore on a fresh device, [deviceId] and [membershipId] may be null until authenticated
 * from the decrypted backup capsule.
 */
data class ConfidentialKeyBackupScope(
    val organisationId: String,
    val accountId: String,
    val deviceId: String? = null,
    val membershipId: String? = null,
)

/**
 * Thread-safe, zeroizable backup secret container. All implementations redact [toString].
 */
sealed class ConfidentialBackupSecret : AutoCloseable {
    abstract val mode: ConfidentialKeyBackupMode
    abstract val isZeroized: Boolean
    abstract fun zeroize()
    override fun close() = zeroize()

    class RecoveryKey(private val secret: ConfidentialSecretBytes) : ConfidentialBackupSecret() {
        override val mode: ConfidentialKeyBackupMode = ConfidentialKeyBackupMode.RECOVERY_KEY
        override val isZeroized: Boolean get() = secret.isZeroized

        fun <T> withKeyBytes(block: (ByteArray) -> T): T = secret.withBytes(block)

        fun copySecret(): RecoveryKey = secret.withBytes { bytes ->
            RecoveryKey(ConfidentialSecretBytes(bytes))
        }

        override fun zeroize() = secret.zeroize()

        override fun toString(): String = "ConfidentialBackupSecret.RecoveryKey([REDACTED])"
    }

    class Passphrase(
        passphrase: CharArray,
        val iterations: Int = Kvkb1.DEFAULT_PASSPHRASE_ITERATIONS,
    ) : ConfidentialBackupSecret() {
        constructor(
            passphrase: String,
            iterations: Int = Kvkb1.DEFAULT_PASSPHRASE_ITERATIONS,
        ) : this(passphrase.toCharArray(), iterations)

        private val lock = Any()
        private val chars: CharArray = passphrase.copyOf()
        private var cleared = false

        override val mode: ConfidentialKeyBackupMode = ConfidentialKeyBackupMode.PASSPHRASE
        override val isZeroized: Boolean get() = synchronized(lock) { cleared }

        fun <T> withPassphrase(block: (String) -> T): T {
            val snapshot = synchronized(lock) {
                check(!cleared) { "Passphrase secret has been zeroized" }
                chars.copyOf()
            }
            return try {
                block(String(snapshot))
            } finally {
                Arrays.fill(snapshot, '\u0000')
            }
        }

        fun copySecret(): Passphrase = synchronized(lock) {
            check(!cleared) { "Passphrase secret has been zeroized" }
            Passphrase(chars.copyOf(), iterations)
        }

        override fun zeroize() = synchronized(lock) {
            Arrays.fill(chars, '\u0000')
            cleared = true
        }

        override fun toString(): String = "ConfidentialBackupSecret.Passphrase([REDACTED])"
    }
}

/** Sealed backup awaiting publication or offline `.kvkb1` export. */
class ConfidentialPreparedBackup(
    val backupEpoch: Long,
    val mode: ConfidentialKeyBackupMode,
    val iterations: Int,
    val capsuleSha256: String,
    val idempotencyKey: String,
    capsule: ByteArray,
    signedBody: ByteArray,
    val formattedRecoveryKey: String? = null,
) {
    private val rawCapsule: ByteArray = capsule.copyOf()
    private val rawSignedBody: ByteArray = signedBody.copyOf()

    val capsule: ByteArray get() = rawCapsule.copyOf()
    val signedBody: ByteArray get() = rawSignedBody.copyOf()

    override fun toString(): String = "ConfidentialPreparedBackup([REDACTED])"
}

/**
 * Authenticated device identity and sealed vault records returned by in-memory decryption BEFORE
 * prior-incarnation fencing or vault commit (DEC-4 Step 3).
 * Owns raw copies of the vault records so [zeroize] wipes them on failure or after commit.
 */
class ConfidentialRestoredIdentity(
    val organisationId: String,
    val accountId: String,
    val deviceId: String,
    val membershipId: String,
    val hostGeneration: ULong,
    val nativeGeneration: ULong,
    deviceCheckpoint: ByteArray,
    deviceHttpRecord: ByteArray,
    kmve1: ByteArray? = null,
) : AutoCloseable {
    constructor(
        organisationId: String,
        accountId: String,
        deviceId: String,
        membershipId: String,
        hostGeneration: ULong,
        nativeGeneration: ULong,
        deviceCheckpoint: ConfidentialBytes,
        deviceHttpRecord: ConfidentialBytes,
        kmve1: ConfidentialBytes? = null,
    ) : this(
        organisationId = organisationId,
        accountId = accountId,
        deviceId = deviceId,
        membershipId = membershipId,
        hostGeneration = hostGeneration,
        nativeGeneration = nativeGeneration,
        deviceCheckpoint = deviceCheckpoint.copyBytes(),
        deviceHttpRecord = deviceHttpRecord.copyBytes(),
        kmve1 = kmve1?.copyBytes(),
    )

    private val lock = Any()
    private val rawDeviceCheckpoint: ByteArray = deviceCheckpoint.copyOf()
    private val rawDeviceHttpRecord: ByteArray = deviceHttpRecord.copyOf()
    private val rawKmve1: ByteArray? = kmve1?.copyOf()
    private var cleared = false

    val isZeroized: Boolean get() = synchronized(lock) { cleared }

    fun toDeviceCheckpoint(): ConfidentialBytes = synchronized(lock) {
        check(!cleared) { "Restored identity buffers have been zeroized" }
        ConfidentialBytes(rawDeviceCheckpoint)
    }

    fun toDeviceHttpRecord(): ConfidentialBytes = synchronized(lock) {
        check(!cleared) { "Restored identity buffers have been zeroized" }
        ConfidentialBytes(rawDeviceHttpRecord)
    }

    fun toKmve1(): ConfidentialBytes? = synchronized(lock) {
        check(!cleared) { "Restored identity buffers have been zeroized" }
        rawKmve1?.let(::ConfidentialBytes)
    }

    fun summary(): ConfidentialRestoreSummary = ConfidentialRestoreSummary(
        organisationId = organisationId,
        accountId = accountId,
        deviceId = deviceId,
        membershipId = membershipId,
        hostGeneration = hostGeneration,
        nativeGeneration = nativeGeneration,
    )

    fun zeroize() = synchronized(lock) {
        Arrays.fill(rawDeviceCheckpoint, 0.toByte())
        Arrays.fill(rawDeviceHttpRecord, 0.toByte())
        rawKmve1?.let { Arrays.fill(it, 0.toByte()) }
        cleared = true
    }

    override fun close() = zeroize()

    override fun toString(): String = "ConfidentialRestoredIdentity([REDACTED])"
}

/** Safe metadata summary of a restored identity (carries zero raw vault blobs). */
data class ConfidentialRestoreSummary(
    val organisationId: String,
    val accountId: String,
    val deviceId: String,
    val membershipId: String,
    val hostGeneration: ULong,
    val nativeGeneration: ULong,
)

/** Receipt returned by the prior-incarnation fence before atomic vault restore commit. */
data class ConfidentialPriorIncarnationFenceReceipt(
    val fenced: Boolean,
    val organisationId: String,
    val accountId: String,
    val deviceId: String,
    val membershipId: String,
)

/** Result of a verified fenced restore committed atomically into an empty vault (carries zero raw blobs). */
class ConfidentialRestoreCompleted(
    val identity: ConfidentialRestoreSummary,
    val backupEpoch: Long,
    val fenceReceipt: ConfidentialPriorIncarnationFenceReceipt,
    val deviceAck: ConfidentialDeviceAck,
) {
    override fun toString(): String = "ConfidentialRestoreCompleted([REDACTED])"
}

sealed interface ConfidentialKeyBackupStatus {
    data object Absent : ConfidentialKeyBackupStatus
    data class Present(val metadata: ConfidentialKeyBackupMetadata) : ConfidentialKeyBackupStatus
}

sealed interface ConfidentialKeyBackupError {
    data object RelayDisabled : ConfidentialKeyBackupError
    data object SignedOut : ConfidentialKeyBackupError
    data object Forbidden : ConfidentialKeyBackupError
    data object BackupNotFound : ConfidentialKeyBackupError
    data object NoPendingBackup : ConfidentialKeyBackupError
    data object PublishAlreadyInProgress : ConfidentialKeyBackupError
    data object RestoreAlreadyInProgress : ConfidentialKeyBackupError
    data object AuthenticationFailed : ConfidentialKeyBackupError
    data class KdfKindMismatch(
        val expected: ConfidentialKeyBackupMode,
        val actual: ConfidentialKeyBackupMode,
    ) : ConfidentialKeyBackupError
    data object InvalidBackup : ConfidentialKeyBackupError
    data object InvalidSecret : ConfidentialKeyBackupError
    data object ScopeMismatch : ConfidentialKeyBackupError
    data object VaultNotEmpty : ConfidentialKeyBackupError
    data object StaleOwnerTombstonePresent : ConfidentialKeyBackupError
    data object FenceFailed : ConfidentialKeyBackupError
    data object FenceVerificationFailed : ConfidentialKeyBackupError
    data class Conflict(val nextBackupEpoch: Long? = null) : ConfidentialKeyBackupError
    data object EpochOverflow : ConfidentialKeyBackupError
    data object BackupTooLarge : ConfidentialKeyBackupError
    data class RateLimited(val retryAfterSeconds: Long? = null) : ConfidentialKeyBackupError
    data object ServiceUnavailable : ConfidentialKeyBackupError
    data object NetworkUnavailable : ConfidentialKeyBackupError
    data object CipherUnavailable : ConfidentialKeyBackupError
    data object StorageUnavailable : ConfidentialKeyBackupError
    data object ProtocolViolation : ConfidentialKeyBackupError
    data object InvalidInput : ConfidentialKeyBackupError
    data object CommittedDuringAbort : ConfidentialKeyBackupError
    data object Cancelled : ConfidentialKeyBackupError
}

sealed interface ConfidentialKeyBackupOutcome<out T> {
    data class Success<T>(val value: T) : ConfidentialKeyBackupOutcome<T>
    data class Failure(val error: ConfidentialKeyBackupError) : ConfidentialKeyBackupOutcome<Nothing>
}

/**
 * Splits local backup plaintext export, relay request signing, and in-memory restore decryption
 * from durable vault commit so DEC-4 can authenticate BEFORE fencing and commit ONLY after fencing.
 */
interface ConfidentialKeyBackupEngine {
    /** Exports the plaintext bytes to be encrypted into a KVKB1 capsule. */
    fun exportBackupPlaintext(scope: ConfidentialKeyBackupScope): ByteArray

    /** Produces the canonical signed request body for `POST /key-backup`. */
    fun signPublishKeyBackup(
        scope: ConfidentialKeyBackupScope,
        backupEpoch: Long,
        capsule: ByteArray,
    ): ByteArray

    /**
     * Authenticates and parses decrypted backup plaintext IN MEMORY ONLY.
     * Must perform ZERO vault writes and ZERO device activation.
     */
    fun openRestoredIdentityInMemory(
        plaintext: ByteArray,
        scope: ConfidentialKeyBackupScope,
    ): ConfidentialRestoredIdentity
}

/** Server-side fence established strictly AFTER backup authentication and BEFORE vault commit. */
interface ConfidentialPriorIncarnationFence {
    fun establishPriorIncarnationFence(
        organisationId: String,
        accountId: String,
        deviceId: String,
        membershipId: String,
    ): ConfidentialPriorIncarnationFenceReceipt
}

/** Snapshot of the currently pending sealed capsule for UI sync after 409 auto-reseal rotation. */
class ConfidentialPendingBackupSnapshot(
    val backupEpoch: Long,
    val idempotencyKey: String,
    val rotatedFromIdempotencyKey: String? = null,
    capsule: ByteArray,
) {
    private val rawCapsule: ByteArray = capsule.copyOf()
    val capsule: ByteArray get() = rawCapsule.copyOf()

    override fun toString(): String = "ConfidentialPendingBackupSnapshot([REDACTED])"
}

/** Operations surface exposed to UI models and tests. */
interface ConfidentialKeyBackupOperations {
    fun hasLocalDevice(): Boolean = false

    fun fetchStatus(scope: ConfidentialKeyBackupScope): ConfidentialKeyBackupOutcome<ConfidentialKeyBackupStatus>

    fun prepareRecoveryKeyBackup(scope: ConfidentialKeyBackupScope): ConfidentialKeyBackupOutcome<ConfidentialPreparedBackup>

    fun preparePassphraseBackup(
        scope: ConfidentialKeyBackupScope,
        passphrase: String,
        iterations: Int = Kvkb1.DEFAULT_PASSPHRASE_ITERATIONS,
    ): ConfidentialKeyBackupOutcome<ConfidentialPreparedBackup>

    fun publishPendingBackup(
        expectedIdempotencyKey: String? = null,
    ): ConfidentialKeyBackupOutcome<ConfidentialKeyBackupMetadata>

    fun currentPendingSnapshot(): ConfidentialPendingBackupSnapshot? = null

    fun deleteBackup(scope: ConfidentialKeyBackupScope): ConfidentialKeyBackupOutcome<ConfidentialKeyBackupDiscarded>

    fun restoreFromRelay(
        scope: ConfidentialKeyBackupScope,
        secret: ConfidentialBackupSecret,
    ): ConfidentialKeyBackupOutcome<ConfidentialRestoreCompleted>

    fun restoreFromFile(
        scope: ConfidentialKeyBackupScope,
        capsule: ByteArray,
        secret: ConfidentialBackupSecret,
    ): ConfidentialKeyBackupOutcome<ConfidentialRestoreCompleted>

    fun discardPendingBackup(expectedIdempotencyKey: String? = null)

    fun clearSensitiveState()
}
