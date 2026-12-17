package io.kodera.android.client.confidential

import io.kodera.android.client.TransportFailure

/** Closed set of Core confidential problem type URIs. */
object ConfidentialProblemTypes {
    const val PREFIX = "https://kodera.io/problems/"
    const val MALFORMED_REQUEST = "${PREFIX}malformed-request"
    const val UNAUTHENTICATED = "${PREFIX}unauthenticated"
    const val FORBIDDEN = "${PREFIX}forbidden"
    const val NOT_FOUND = "${PREFIX}not-found"
    const val METHOD_NOT_ALLOWED = "${PREFIX}method-not-allowed"
    const val CONFLICT = "${PREFIX}conflict"
    const val PACKAGE_UNAVAILABLE = "${PREFIX}package-unavailable"
    const val VALIDATION_ERROR = "${PREFIX}validation-error"
    const val OPERATION_CAP = "${PREFIX}operation-cap"
    const val SERVICE_UNAVAILABLE = "${PREFIX}service-unavailable"
    const val RATE_LIMITED = "${PREFIX}rate-limited"
    const val IDEMPOTENCY_KEY_MISSING = "${PREFIX}idempotency-key-missing"
    const val IDEMPOTENCY_KEY_MALFORMED = "${PREFIX}idempotency-key-malformed"
    const val IDEMPOTENCY_CONFLICT = "${PREFIX}idempotency-conflict"
    const val IDENTITY_UNKNOWN = "${PREFIX}identity-unknown"
    const val PAYLOAD_TOO_LARGE = "${PREFIX}payload-too-large"
}

/**
 * Compile-time Release fail-closed feature gate.
 * In Release builds (`isDebugBuild == false`), `isEnabled` is unconditionally `false` regardless of any flag.
 */
class ConfidentialRelayFeatureGate(
    private val isDebugBuild: Boolean,
    private val flagValue: String? = null,
) {
    val isEnabled: Boolean get() = isDebugBuild && flagValue == "true"

    companion object {
        fun disabled(): ConfidentialRelayFeatureGate = ConfidentialRelayFeatureGate(isDebugBuild = false, flagValue = null)
    }
}

/** Strict RFC 9457 problem payload returned by Core confidential routes. */
data class ConfidentialProblem(
    val type: String,
    val status: Int,
    val title: String? = null,
    val detail: String? = null,
    val requestId: String? = null,
    val retryAfterSeconds: Long? = null,
    val nextVerificationRevision: Long? = null,
    val nextBackupEpoch: Long? = null,
    val idempotencyReplayed: Boolean = false,
    val nextBackupEpochMalformed: Boolean = false,
)

/** Typed failure returned by [ConfidentialRelayClient]. */
sealed interface ConfidentialRelayError {
    data class Problem(val problem: ConfidentialProblem) : ConfidentialRelayError
    data class HttpStatus(
        val status: Int,
        val retryAfterSeconds: Long? = null,
        val requestId: String? = null,
        val nextBackupEpochMalformed: Boolean = false,
    ) : ConfidentialRelayError
    data object SignedOut : ConfidentialRelayError
    data object IdentityUnavailable : ConfidentialRelayError
    data class Transport(val reason: TransportFailure) : ConfidentialRelayError
    data object PayloadTooLarge : ConfidentialRelayError
    data object ResponseTooLarge : ConfidentialRelayError
    data object ProtocolViolation : ConfidentialRelayError
    data object InvalidInput : ConfidentialRelayError
    data object FeatureDisabled : ConfidentialRelayError
}

sealed interface ConfidentialRelayResult<out T> {
    data class Success<T>(val value: T) : ConfidentialRelayResult<T>
    data class Failure(val error: ConfidentialRelayError) : ConfidentialRelayResult<Nothing>
}

data class ConfidentialRegisteredDevice(
    val deviceId: String,
    val signingKey: String,
)

data class ConfidentialRevokedDevice(
    val deviceId: String,
    val revoked: Boolean,
)

data class ConfidentialPublishedKeyPackage(
    val keyPackageId: String,
    val reference: String,
    val expiresAt: String,
)

data class ConfidentialRoomCreated(
    val roomId: String,
    val algorithm: String,
    val epoch: Long,
    val deviceIds: List<String>,
)

class ConfidentialKeyPackageClaim(
    val keyPackageId: String,
    val deviceId: String,
    val signingKey: String,
    publicKey: ByteArray,
    keyPackage: ByteArray,
    val epoch: Long,
) {
    private val rawPublicKey: ByteArray = publicKey.copyOf()
    private val rawKeyPackage: ByteArray = keyPackage.copyOf()
    val publicKey: ByteArray get() = rawPublicKey.copyOf()
    val keyPackage: ByteArray get() = rawKeyPackage.copyOf()

    override fun equals(other: Any?): Boolean =
        other is ConfidentialKeyPackageClaim &&
            keyPackageId == other.keyPackageId &&
            deviceId == other.deviceId &&
            signingKey == other.signingKey &&
            rawPublicKey.contentEquals(other.rawPublicKey) &&
            rawKeyPackage.contentEquals(other.rawKeyPackage) &&
            epoch == other.epoch

    override fun hashCode(): Int {
        var result = keyPackageId.hashCode()
        result = 31 * result + deviceId.hashCode()
        result = 31 * result + signingKey.hashCode()
        result = 31 * result + rawPublicKey.contentHashCode()
        result = 31 * result + rawKeyPackage.contentHashCode()
        result = 31 * result + epoch.hashCode()
        return result
    }

    override fun toString(): String = "ConfidentialKeyPackageClaim(deviceId=$deviceId, epoch=$epoch)"
}

data class ConfidentialEpochCommitted(
    val epoch: Long,
    val commitEnvelopeId: String,
    val commitSequence: Long,
    val headSequence: Long,
    val deviceIds: List<String>?,
    val commitSha256: String,
)

data class ConfidentialParticipantRetired(
    val epoch: Long,
    val rekeyRequired: Boolean,
)

data class ConfidentialEnvelopeAccepted(
    val envelopeId: String,
    val sequence: Long,
    val epoch: Long,
)

enum class ConfidentialEnvelopeKind(val wireName: String) {
    APPLICATION("application"),
    COMMIT("commit"),
    WELCOME("welcome"),
}

class ConfidentialRosterEntry(
    val deviceId: String,
    val signingKey: String,
    publicKey: ByteArray,
) {
    private val rawPublicKey: ByteArray = publicKey.copyOf()
    val publicKey: ByteArray get() = rawPublicKey.copyOf()

    override fun equals(other: Any?): Boolean =
        other is ConfidentialRosterEntry &&
            deviceId == other.deviceId &&
            signingKey == other.signingKey &&
            rawPublicKey.contentEquals(other.rawPublicKey)

    override fun hashCode(): Int =
        31 * (31 * deviceId.hashCode() + signingKey.hashCode()) + rawPublicKey.contentHashCode()

    override fun toString(): String = "ConfidentialRosterEntry(deviceId=$deviceId)"
}

class ConfidentialRelayEnvelope(
    val id: String,
    val kind: ConfidentialEnvelopeKind,
    val epoch: Long,
    val sequence: Long,
    val senderDeviceId: String,
    ciphertext: ByteArray,
    val roster: List<ConfidentialRosterEntry>? = null,
) {
    private val rawCiphertext: ByteArray = ciphertext.copyOf()
    val ciphertext: ByteArray get() = rawCiphertext.copyOf()

    override fun equals(other: Any?): Boolean =
        other is ConfidentialRelayEnvelope &&
            id == other.id &&
            kind == other.kind &&
            epoch == other.epoch &&
            sequence == other.sequence &&
            senderDeviceId == other.senderDeviceId &&
            rawCiphertext.contentEquals(other.rawCiphertext) &&
            roster == other.roster

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + epoch.hashCode()
        result = 31 * result + sequence.hashCode()
        result = 31 * result + senderDeviceId.hashCode()
        result = 31 * result + rawCiphertext.contentHashCode()
        result = 31 * result + (roster?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String = "ConfidentialRelayEnvelope(id=$id, kind=$kind, epoch=$epoch, seq=$sequence)"
}

data class ConfidentialEnvelopePage(
    val roomId: String,
    val algorithm: String,
    val epoch: Long,
    val rekeyRequired: Boolean,
    val hasMore: Boolean,
    val nextAfter: Long,
    val devices: List<ConfidentialRosterEntry>,
    val envelopes: List<ConfidentialRelayEnvelope>,
)

/** Operation discriminator used by `POST .../operations/{operationId}`. */
enum class ConfidentialRecordedOperation(val wireStatement: String, val wireKind: String) {
    COMMIT_EPOCH("commit-epoch", "commit"),
    CLAIM_KEY_PACKAGE("claim-key-package", "claim"),
}

sealed interface ConfidentialOperationOutcome {
    val operation: ConfidentialRecordedOperation
    val requestEpoch: Long

    data class AcceptedCommit(
        val idempotencyKey: String,
        val roomEpoch: Long,
        override val requestEpoch: Long,
        val epoch: Long,
        val commitSequence: Long,
        val commitSha256: String,
    ) : ConfidentialOperationOutcome {
        override val operation: ConfidentialRecordedOperation = ConfidentialRecordedOperation.COMMIT_EPOCH
    }

    data class AcceptedClaim(
        val idempotencyKey: String,
        val roomEpoch: Long,
        override val requestEpoch: Long,
        val epoch: Long,
        val targetDeviceId: String,
        val keyPackageId: String,
    ) : ConfidentialOperationOutcome {
        override val operation: ConfidentialRecordedOperation = ConfidentialRecordedOperation.CLAIM_KEY_PACKAGE
    }

    data class Refused(
        val idempotencyKey: String,
        val roomEpoch: Long,
        override val requestEpoch: Long,
        override val operation: ConfidentialRecordedOperation,
        val status: Int,
    ) : ConfidentialOperationOutcome

    data class Superseded(
        val idempotencyKey: String,
        val roomEpoch: Long,
        override val requestEpoch: Long,
        override val operation: ConfidentialRecordedOperation,
    ) : ConfidentialOperationOutcome

    data class Unknown(
        override val operation: ConfidentialRecordedOperation,
        override val requestEpoch: Long,
    ) : ConfidentialOperationOutcome
}

data class ConfidentialVerificationBundleEntry(
    val deviceId: String,
    val membershipId: String,
    val revision: Long,
    val masterKey: String,
    val selfSigningKey: String,
    val signingKey: String,
    val crossSigningSignature: String,
    val deviceSignature: String,
    val signature: String,
)

data class ConfidentialRoomDiscovery(
    val roomId: String,
    val channelId: String,
    val epoch: Long,
    val algorithm: String,
    val rekeyRequired: Boolean,
    val deviceIds: List<String>,
    val commitSequence: Long,
    val commitDigest: String,
    val acceptedAt: String,
    val verificationBundles: List<ConfidentialVerificationBundleEntry>,
)

data class ConfidentialVerificationBundlePublished(
    val deviceId: String,
    val revision: Long,
)

data class ConfidentialKeyBackupMetadata(
    val backupEpoch: Long,
    val kdfKind: String,
    val iterations: Long,
    val capsuleSha256: String,
    val sourceDeviceId: String,
    val publishedAt: String,
)

class ConfidentialKeyBackupArchive(
    val metadata: ConfidentialKeyBackupMetadata,
    capsule: ByteArray,
) {
    private val rawCapsule: ByteArray = capsule.copyOf()
    val capsule: ByteArray get() = rawCapsule.copyOf()

    override fun equals(other: Any?): Boolean =
        other is ConfidentialKeyBackupArchive &&
            metadata == other.metadata &&
            rawCapsule.contentEquals(other.rawCapsule)

    override fun hashCode(): Int = 31 * metadata.hashCode() + rawCapsule.contentHashCode()
    override fun toString(): String = "ConfidentialKeyBackupArchive(epoch=${metadata.backupEpoch})"
}

data class ConfidentialKeyBackupDiscarded(
    val nextBackupEpoch: Long,
)

/** Client interface covering all 13 confidential relay endpoints. */
interface ConfidentialRelayApi {
    fun registerDevice(
        organisationId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialRegisteredDevice>

    fun revokeDevice(
        organisationId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialRevokedDevice>

    fun publishKeyPackage(
        organisationId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialPublishedKeyPackage>

    fun createRoom(
        organisationId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialRoomCreated>

    fun claimKeyPackage(
        organisationId: String,
        roomId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialKeyPackageClaim>

    fun commitEpoch(
        organisationId: String,
        roomId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialEpochCommitted>

    fun retireRoomDevice(
        organisationId: String,
        roomId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialParticipantRetired>

    fun sendEnvelope(
        organisationId: String,
        roomId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialEnvelopeAccepted>

    fun listEnvelopes(
        organisationId: String,
        roomId: String,
        deviceId: String,
        after: Long,
    ): ConfidentialRelayResult<ConfidentialEnvelopePage>

    fun readOperation(
        organisationId: String,
        roomId: String,
        operationId: String,
        operation: ConfidentialRecordedOperation,
        signedBody: ByteArray,
    ): ConfidentialRelayResult<ConfidentialOperationOutcome>

    fun discoverRoom(
        organisationId: String,
        roomId: String,
        deviceId: String,
    ): ConfidentialRelayResult<ConfidentialRoomDiscovery>

    fun publishVerificationBundle(
        organisationId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialVerificationBundlePublished>

    fun getKeyBackup(
        organisationId: String,
    ): ConfidentialRelayResult<ConfidentialKeyBackupArchive>

    fun publishKeyBackup(
        organisationId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialKeyBackupMetadata>

    fun discardKeyBackup(
        organisationId: String,
    ): ConfidentialRelayResult<ConfidentialKeyBackupDiscarded>
}
