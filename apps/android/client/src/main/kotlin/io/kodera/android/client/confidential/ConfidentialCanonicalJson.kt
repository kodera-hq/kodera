package io.kodera.android.client.confidential

import io.kodera.android.domain.BundledEd25519
import io.kodera.android.domain.Ed25519Primitive
import io.kodera.android.domain.Kvkb1
import io.kodera.android.domain.Kvkb1Failure
import io.kodera.android.domain.PlatformOrBundledEd25519
import io.kodera.android.domain.TrustPolicy
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/** Maximum IEEE-754 safe integer admitted on the confidential relay wire (`2^53 - 1`). */
const val CONFIDENTIAL_MAX_SAFE_INTEGER: Long = 9_007_199_254_740_991L

enum class ConfidentialSigningError {
    INVALID_INPUT,
    DEPTH_EXCEEDED,
    SCOPE_MISMATCH,
    AUTHENTICATION_FAILED,
    CAPACITY,
}

class ConfidentialSigningException(val error: ConfidentialSigningError) : RuntimeException(error.name)

private fun failSigning(error: ConfidentialSigningError): Nothing = throw ConfidentialSigningException(error)

/**
 * Integer-only JSON AST for canonical relay signing. Floating-point numbers are absent by design.
 */
sealed interface ConfidentialJsonValue {
    data object Null : ConfidentialJsonValue
    data class Bool(val value: Boolean) : ConfidentialJsonValue

    class UInt64(val value: Long) : ConfidentialJsonValue {
        init {
            if (value !in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) {
                failSigning(ConfidentialSigningError.INVALID_INPUT)
            }
        }
        override fun equals(other: Any?): Boolean = other is UInt64 && value == other.value
        override fun hashCode(): Int = value.hashCode()
        override fun toString(): String = "UInt64($value)"
    }

    class Str(val value: String) : ConfidentialJsonValue {
        init {
            validateScalars(value)
        }
        override fun equals(other: Any?): Boolean = other is Str && value == other.value
        override fun hashCode(): Int = value.hashCode()
        override fun toString(): String = "Str([redacted])"
    }

    class Arr(values: List<ConfidentialJsonValue>) : ConfidentialJsonValue {
        val values: List<ConfidentialJsonValue> = values.toList()
        override fun equals(other: Any?): Boolean = other is Arr && values == other.values
        override fun hashCode(): Int = values.hashCode()
        override fun toString(): String = "Arr(size=${values.size})"
    }

    class Obj(entries: Map<String, ConfidentialJsonValue>) : ConfidentialJsonValue {
        val entries: Map<String, ConfidentialJsonValue> = entries.entries.associate { (k, v) ->
            validateScalars(k)
            k to v
        }
        override fun equals(other: Any?): Boolean = other is Obj && entries == other.entries
        override fun hashCode(): Int = entries.hashCode()
        override fun toString(): String = "Obj(size=${entries.size})"
    }
}

private fun validateScalars(value: String) {
    var i = 0
    while (i < value.length) {
        val c = value[i++]
        if (Character.isHighSurrogate(c)) {
            if (i >= value.length || !Character.isLowSurrogate(value[i])) {
                failSigning(ConfidentialSigningError.INVALID_INPUT)
            }
            i++
        } else if (Character.isLowSurrogate(c)) {
            failSigning(ConfidentialSigningError.INVALID_INPUT)
        }
    }
}

/**
 * Byte-for-byte canonical JSON encoder matching Python
 * `json.dumps(sort_keys=True, separators=(",", ":"), ensure_ascii=True, allow_nan=False)`
 * and Rust `relay_statement.rs`.
 */
object ConfidentialCanonicalJson {
    const val MAX_DEPTH = 16

    fun encode(value: ConfidentialJsonValue): ByteArray =
        encodeToString(value).toByteArray(Charsets.US_ASCII)

    fun encodeToString(value: ConfidentialJsonValue): String {
        val out = StringBuilder(256)
        writeValue(value, out, 0)
        return out.toString()
    }

    private fun writeValue(value: ConfidentialJsonValue, out: StringBuilder, depth: Int) {
        if (depth > MAX_DEPTH) failSigning(ConfidentialSigningError.DEPTH_EXCEEDED)
        when (value) {
            ConfidentialJsonValue.Null -> out.append("null")
            is ConfidentialJsonValue.Bool -> out.append(if (value.value) "true" else "false")
            is ConfidentialJsonValue.UInt64 -> out.append(value.value)
            is ConfidentialJsonValue.Str -> writeString(value.value, out)
            is ConfidentialJsonValue.Arr -> {
                if (depth + 1 > MAX_DEPTH) failSigning(ConfidentialSigningError.DEPTH_EXCEEDED)
                out.append('[')
                for (index in value.values.indices) {
                    if (index > 0) out.append(',')
                    writeValue(value.values[index], out, depth + 1)
                }
                out.append(']')
            }
            is ConfidentialJsonValue.Obj -> {
                if (depth + 1 > MAX_DEPTH) failSigning(ConfidentialSigningError.DEPTH_EXCEEDED)
                val sortedKeys = value.entries.keys.sortedWith(::compareUnicodeScalars)
                out.append('{')
                for (index in sortedKeys.indices) {
                    if (index > 0) out.append(',')
                    val key = sortedKeys[index]
                    writeString(key, out)
                    out.append(':')
                    writeValue(value.entries.getValue(key), out, depth + 1)
                }
                out.append('}')
            }
        }
    }

    /** Compare strings lexicographically by Unicode scalar code point (matching Python/Rust). */
    internal fun compareUnicodeScalars(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val cpa = Character.codePointAt(a, ia)
            val cpb = Character.codePointAt(b, ib)
            if (cpa != cpb) return cpa.compareTo(cpb)
            ia += Character.charCount(cpa)
            ib += Character.charCount(cpb)
        }
        return (a.length - ia).compareTo(b.length - ib)
    }

    private fun writeString(text: String, out: StringBuilder) {
        validateScalars(text)
        out.append('"')
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val code = c.code
            when {
                c == '"' -> { out.append("\\\""); i++ }
                c == '\\' -> { out.append("\\\\"); i++ }
                code == 0x08 -> { out.append("\\b"); i++ }
                code == 0x0C -> { out.append("\\f"); i++ }
                code == 0x0A -> { out.append("\\n"); i++ }
                code == 0x0D -> { out.append("\\r"); i++ }
                code == 0x09 -> { out.append("\\t"); i++ }
                code < 0x20 -> { appendUnicodeEscape(code, out); i++ }
                code in 0x20..0x7E -> { out.append(c); i++ } // `/` is NOT escaped.
                Character.isHighSurrogate(c) -> {
                    val low = text[i + 1]
                    appendUnicodeEscape(c.code, out)
                    appendUnicodeEscape(low.code, out)
                    i += 2
                }
                else -> {
                    appendUnicodeEscape(code, out)
                    i++
                }
            }
        }
        out.append('"')
    }

    private fun appendUnicodeEscape(unit: Int, out: StringBuilder) {
        out.append("\\u")
        out.append(HEX[(unit ushr 12) and 0xF])
        out.append(HEX[(unit ushr 8) and 0xF])
        out.append(HEX[(unit ushr 4) and 0xF])
        out.append(HEX[unit and 0xF])
    }

    private const val HEX = "0123456789abcdef"
}

/** Closed set of all 10 signed confidential relay operations. */
enum class ConfidentialRelayOperation(val wireName: String) {
    REGISTER_DEVICE("register-device"),
    PUBLISH_KEY_PACKAGE("publish-key-package"),
    PUBLISH_KEY_BACKUP("publish-key-backup"),
    PUBLISH_VERIFICATION_BUNDLE("publish-verification-bundle"),
    CREATE_ROOM("create-room"),
    CLAIM_KEY_PACKAGE("claim-key-package"),
    SEND_APPLICATION("send-application"),
    COMMIT_EPOCH("commit-epoch"),
    RETIRE_ROOM_DEVICE("retire-room-device"),
    REVOKE_DEVICE("revoke-device"),
}

/** Android mobile strictly supports MLS (`io.kodera.mls.v1`) per FFI-ADR-0002. */
enum class ConfidentialRelayAlgorithm(val wireName: String) {
    OPEN_MLS("io.kodera.mls.v1"),
}

data class ConfidentialRelayScope(
    val organisationId: String,
    val membershipId: String,
) {
    init {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId) || !TrustPolicy.canonicalNonNilUUID(membershipId)) {
            failSigning(ConfidentialSigningError.INVALID_INPUT)
        }
    }
}

sealed interface ConfidentialRelayStatement {
    data object RegisterDevice : ConfidentialRelayStatement

    class PublishKeyPackage(val deviceId: String, keyPackage: ByteArray) : ConfidentialRelayStatement {
        val keyPackage: ByteArray = keyPackage.copyOf()
        override fun toString(): String = "PublishKeyPackage([redacted])"
    }

    class PublishKeyBackup(val deviceId: String, val backupEpoch: Long, capsule: ByteArray) : ConfidentialRelayStatement {
        val capsule: ByteArray = capsule.copyOf()
        override fun toString(): String = "PublishKeyBackup([redacted])"
    }

    class PublishVerificationBundle(
        val deviceId: String,
        val revision: Long,
        masterKey: ByteArray,
        selfSigningKey: ByteArray,
        crossSigningSignature: ByteArray,
        deviceSignature: ByteArray,
    ) : ConfidentialRelayStatement {
        val masterKey: ByteArray = masterKey.copyOf()
        val selfSigningKey: ByteArray = selfSigningKey.copyOf()
        val crossSigningSignature: ByteArray = crossSigningSignature.copyOf()
        val deviceSignature: ByteArray = deviceSignature.copyOf()
        override fun toString(): String = "PublishVerificationBundle([redacted])"
    }

    data class CreateRoom(
        val deviceId: String,
        val channelId: String,
        val algorithm: ConfidentialRelayAlgorithm = ConfidentialRelayAlgorithm.OPEN_MLS,
    ) : ConfidentialRelayStatement

    data class ClaimKeyPackage(
        val deviceId: String,
        val roomId: String,
        val targetDeviceId: String,
        val epoch: Long,
    ) : ConfidentialRelayStatement

    class SendApplication(
        val deviceId: String,
        val roomId: String,
        val epoch: Long,
        ciphertext: ByteArray,
    ) : ConfidentialRelayStatement {
        val ciphertext: ByteArray = ciphertext.copyOf()
        override fun toString(): String = "SendApplication([redacted])"
    }

    class CommitEpoch(
        val deviceId: String,
        val roomId: String,
        val epoch: Long,
        deviceIds: List<String>,
        ciphertext: ByteArray,
        welcome: ByteArray? = null,
    ) : ConfidentialRelayStatement {
        val deviceIds: List<String> = deviceIds.toList()
        val ciphertext: ByteArray = ciphertext.copyOf()
        val welcome: ByteArray? = welcome?.copyOf()
        override fun toString(): String = "CommitEpoch([redacted])"
    }

    data class RetireRoomDevice(
        val deviceId: String,
        val roomId: String,
        val targetDeviceId: String,
        val epoch: Long,
    ) : ConfidentialRelayStatement

    data class RevokeDevice(
        val deviceId: String,
        val targetDeviceId: String,
    ) : ConfidentialRelayStatement
}

/** Verbatim UTF-8 signed JSON body transmitted directly on the wire (never re-serialized after signing). */
class ConfidentialSignedRelayRequest(
    val operation: ConfidentialRelayOperation,
    val roomId: String?,
    body: ByteArray,
) {
    private val rawBody: ByteArray = body.copyOf()
    val body: ByteArray get() = rawBody.copyOf()

    override fun equals(other: Any?): Boolean =
        other is ConfidentialSignedRelayRequest &&
            operation == other.operation &&
            roomId == other.roomId &&
            rawBody.contentEquals(other.rawBody)

    override fun hashCode(): Int =
        31 * (31 * operation.hashCode() + (roomId?.hashCode() ?: 0)) + rawBody.contentHashCode()

    override fun toString(): String = "ConfidentialSignedRelayRequest([redacted])"
}

/** Signing abstraction over the device's 32-byte Ed25519 identity key. */
interface ConfidentialRelaySigner {
    val signingPublicKey: ByteArray
    fun signRelayPreimage(preimage: ByteArray): ByteArray
}

/** Deterministic RFC 8032 Ed25519 signer backed by `:domain`'s platform/bundled Ed25519 primitive. */
class Ed25519ConfidentialRelaySigner(
    seed: ByteArray,
    private val ed25519: Ed25519Primitive = PlatformOrBundledEd25519(),
) : ConfidentialRelaySigner {
    private val privateSeed: ByteArray
    private val publicKeyBytes: ByteArray

    init {
        if (seed.size != 32) failSigning(ConfidentialSigningError.INVALID_INPUT)
        privateSeed = seed.copyOf()
        publicKeyBytes = BundledEd25519.publicKey(privateSeed)
    }

    override val signingPublicKey: ByteArray get() = publicKeyBytes.copyOf()

    override fun signRelayPreimage(preimage: ByteArray): ByteArray {
        val seedCopy = privateSeed.copyOf()
        return try {
            ed25519.sign(seedCopy, preimage)
        } finally {
            seedCopy.fill(0)
        }
    }
}

data class PreparedVerificationBundle(
    val masterKey: ByteArray,
    val selfSigningKey: ByteArray,
    val request: ConfidentialSignedRelayRequest,
) {
    override fun equals(other: Any?): Boolean =
        other is PreparedVerificationBundle &&
            masterKey.contentEquals(other.masterKey) &&
            selfSigningKey.contentEquals(other.selfSigningKey) &&
            request == other.request

    override fun hashCode(): Int =
        31 * (31 * masterKey.contentHashCode() + selfSigningKey.contentHashCode()) + request.hashCode()

    override fun toString(): String = "PreparedVerificationBundle([redacted])"
}

/** Builds domain-separated `kodera-e2ee-relay-v1\0` transcripts and signs all 10 closed relay operations. */
object ConfidentialRelayRequestSigner {
    private val RELAY_DOMAIN_PREFIX = "kodera-e2ee-relay-v1\u0000".toByteArray(Charsets.US_ASCII)
    private val CROSS_SIGNING_CODE_PREFIX = "kodera-cross-signing-code-v1\u0000"
    const val MAX_KEY_PACKAGE_BYTES = 16_384
    const val MAX_APPLICATION_CIPHERTEXT_BYTES = 81_920
    const val MAX_HANDSHAKE_CIPHERTEXT_BYTES = 262_144
    const val MIN_CIPHERTEXT_BYTES = 16
    const val MAX_ROSTER_MEMBERS = 128
    const val MAX_SIGNED_HTTP_BODY_BYTES = 786_432

    private val base64Encoder = Base64.getEncoder()
    private val base64Decoder = Base64.getDecoder()

    /**
     * Derives the 8x4 space-separated decimal security code byte-exact with Web and iOS:
     * `SHA-256("kodera-cross-signing-code-v1\0" || orgId || "\0" || deviceId || "\0" || rawMasterKey32)`
     * split into 8 big-endian unsigned 32-bit words modulo `10_000`, zero-padded to 4 ASCII digits.
     *
     * Rejects non-canonical UUIDs, non-canonical base64, and non-32-byte keys fail-closed.
     */
    fun crossSigningSecurityCode(
        organisationId: String,
        deviceId: String,
        masterKeyBase64: String,
    ): String {
        val rawMasterKey = decodeCanonicalKey32(masterKeyBase64)
        return crossSigningSecurityCode(organisationId, deviceId, rawMasterKey)
    }

    /** Overload accepting raw 32-byte Ed25519 master public key bytes. */
    fun crossSigningSecurityCode(
        organisationId: String,
        deviceId: String,
        masterKey: ByteArray,
    ): String = crossSigningSecurityCodeGroups(organisationId, deviceId, masterKey).joinToString(" ")

    /** Returns the 8 individual 4-digit decimal groups for structured UI rendering. */
    fun crossSigningSecurityCodeGroups(
        organisationId: String,
        deviceId: String,
        masterKey: ByteArray,
    ): List<String> {
        requireUuid(organisationId)
        requireUuid(deviceId)
        if (masterKey.size != 32) failSigning(ConfidentialSigningError.INVALID_INPUT)
        val prefix = "$CROSS_SIGNING_CODE_PREFIX$organisationId\u0000$deviceId\u0000".toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update(prefix)
            update(masterKey)
        }.digest()
        return List(8) { index ->
            val offset = index * 4
            val word =
                ((digest[offset].toLong() and 0xFFL) shl 24) or
                    ((digest[offset + 1].toLong() and 0xFFL) shl 16) or
                    ((digest[offset + 2].toLong() and 0xFFL) shl 8) or
                    (digest[offset + 3].toLong() and 0xFFL)
            String.format(Locale.US, "%04d", word % 10_000L)
        }
    }

    internal fun decodeCanonicalKey32(base64Text: String): ByteArray {
        if (base64Text.length != 44 || base64Text.any { it.isWhitespace() }) {
            failSigning(ConfidentialSigningError.INVALID_INPUT)
        }
        val decoded = try {
            base64Decoder.decode(base64Text)
        } catch (_: IllegalArgumentException) {
            failSigning(ConfidentialSigningError.INVALID_INPUT)
        }
        if (decoded.size != 32 || base64Encoder.encodeToString(decoded) != base64Text) {
            failSigning(ConfidentialSigningError.INVALID_INPUT)
        }
        return decoded
    }

    /**
     * Builds the exact domain-separated cross-signing JSON statement verified by
     * `apps/server/apps/confidential/services.py::verification_statement` and Rust
     * `relay_statement.rs::build_verification_statement`.
     */
    fun buildVerificationStatement(
        scope: ConfidentialRelayScope,
        deviceId: String,
        revision: Long,
        masterKey: ByteArray,
        selfSigningKey: ByteArray,
        signingKey: ByteArray,
        purpose: String,
    ): ByteArray {
        requireUuid(deviceId)
        if (revision !in 1L..CONFIDENTIAL_MAX_SAFE_INTEGER) failSigning(ConfidentialSigningError.INVALID_INPUT)
        if (purpose != "self-signing-key" && purpose != "device-verification") {
            failSigning(ConfidentialSigningError.INVALID_INPUT)
        }
        if (masterKey.size != 32 || selfSigningKey.size != 32 || signingKey.size != 32) {
            failSigning(ConfidentialSigningError.INVALID_INPUT)
        }
        val statement = ConfidentialJsonValue.Obj(
            mapOf(
                "deviceId" to ConfidentialJsonValue.Str(deviceId),
                "masterKey" to ConfidentialJsonValue.Str(base64Encoder.encodeToString(masterKey)),
                "membershipId" to ConfidentialJsonValue.Str(scope.membershipId),
                "organisationId" to ConfidentialJsonValue.Str(scope.organisationId),
                "purpose" to ConfidentialJsonValue.Str(purpose),
                "revision" to ConfidentialJsonValue.UInt64(revision),
                "selfSigningKey" to ConfidentialJsonValue.Str(base64Encoder.encodeToString(selfSigningKey)),
                "signingKey" to ConfidentialJsonValue.Str(base64Encoder.encodeToString(signingKey)),
            )
        )
        return ConfidentialCanonicalJson.encode(statement)
    }

    /** Builds `"kodera-e2ee-relay-v1\0" || canonical([operation, orgUuid, membershipUuid, roomUuidOrNull, unsignedBody])`. */
    fun buildRelayPreimage(
        operation: ConfidentialRelayOperation,
        scope: ConfidentialRelayScope,
        roomId: String?,
        unsignedBody: ConfidentialJsonValue.Obj,
    ): ByteArray {
        if (roomId != null) requireUuid(roomId)
        val transcript = ConfidentialCanonicalJson.encode(
            ConfidentialJsonValue.Arr(
                listOf(
                    ConfidentialJsonValue.Str(operation.wireName),
                    ConfidentialJsonValue.Str(scope.organisationId),
                    ConfidentialJsonValue.Str(scope.membershipId),
                    roomId?.let { ConfidentialJsonValue.Str(it) } ?: ConfidentialJsonValue.Null,
                    unsignedBody,
                )
            )
        )
        return RELAY_DOMAIN_PREFIX + transcript
    }

    fun sign(
        scope: ConfidentialRelayScope,
        statement: ConfidentialRelayStatement,
        signer: ConfidentialRelaySigner,
        verifier: Ed25519Primitive = PlatformOrBundledEd25519(),
    ): ConfidentialSignedRelayRequest {
        val signingKey = signer.signingPublicKey
        if (signingKey.size != 32) failSigning(ConfidentialSigningError.INVALID_INPUT)

        val fields = linkedMapOf<String, ConfidentialJsonValue>()
        var roomId: String? = null
        val operation = when (statement) {
            ConfidentialRelayStatement.RegisterDevice -> {
                fields["signingKey"] = ConfidentialJsonValue.Str(base64Encoder.encodeToString(signingKey))
                ConfidentialRelayOperation.REGISTER_DEVICE
            }
            is ConfidentialRelayStatement.PublishKeyPackage -> {
                requireUuid(statement.deviceId)
                if (statement.keyPackage.size !in 1..MAX_KEY_PACKAGE_BYTES) {
                    failSigning(ConfidentialSigningError.INVALID_INPUT)
                }
                fields["deviceId"] = ConfidentialJsonValue.Str(statement.deviceId)
                fields["keyPackage"] = ConfidentialJsonValue.Str(base64Encoder.encodeToString(statement.keyPackage))
                ConfidentialRelayOperation.PUBLISH_KEY_PACKAGE
            }
            is ConfidentialRelayStatement.PublishKeyBackup -> {
                requireUuid(statement.deviceId)
                if (statement.backupEpoch !in 1L..CONFIDENTIAL_MAX_SAFE_INTEGER) {
                    failSigning(ConfidentialSigningError.INVALID_INPUT)
                }
                val parsed = try {
                    Kvkb1.parseKvkb1Capsule(statement.capsule, Kvkb1.MAX_RELAY_CAPSULE_BYTES)
                } catch (_: Kvkb1Failure) {
                    failSigning(ConfidentialSigningError.INVALID_INPUT)
                }
                requireUuid(parsed.context.accountId)
                if (parsed.context.organisationId != scope.organisationId) {
                    failSigning(ConfidentialSigningError.SCOPE_MISMATCH)
                }
                if (parsed.context.backupEpoch != statement.backupEpoch) {
                    failSigning(ConfidentialSigningError.INVALID_INPUT)
                }
                fields["deviceId"] = ConfidentialJsonValue.Str(statement.deviceId)
                fields["backupEpoch"] = ConfidentialJsonValue.UInt64(statement.backupEpoch)
                fields["capsule"] = ConfidentialJsonValue.Str(base64Encoder.encodeToString(statement.capsule))
                ConfidentialRelayOperation.PUBLISH_KEY_BACKUP
            }
            is ConfidentialRelayStatement.PublishVerificationBundle -> {
                requireUuid(statement.deviceId)
                if (statement.revision !in 1L..CONFIDENTIAL_MAX_SAFE_INTEGER) {
                    failSigning(ConfidentialSigningError.INVALID_INPUT)
                }
                if (statement.masterKey.size != 32 || statement.selfSigningKey.size != 32 ||
                    statement.crossSigningSignature.size != 64 || statement.deviceSignature.size != 64) {
                    failSigning(ConfidentialSigningError.INVALID_INPUT)
                }
                if (statement.masterKey.contentEquals(statement.selfSigningKey) ||
                    statement.masterKey.contentEquals(signingKey) ||
                    statement.selfSigningKey.contentEquals(signingKey)) {
                    failSigning(ConfidentialSigningError.INVALID_INPUT)
                }
                val checks = listOf(
                    Triple(statement.masterKey, statement.crossSigningSignature, "self-signing-key"),
                    Triple(statement.selfSigningKey, statement.deviceSignature, "device-verification"),
                )
                for ((publicKey, signature, purpose) in checks) {
                    val verificationBytes = buildVerificationStatement(
                        scope = scope,
                        deviceId = statement.deviceId,
                        revision = statement.revision,
                        masterKey = statement.masterKey,
                        selfSigningKey = statement.selfSigningKey,
                        signingKey = signingKey,
                        purpose = purpose,
                    )
                    val ok = try {
                        verifier.verify(publicKey, verificationBytes, signature)
                    } catch (_: Exception) {
                        false
                    }
                    if (!ok) failSigning(ConfidentialSigningError.AUTHENTICATION_FAILED)
                }
                fields["deviceId"] = ConfidentialJsonValue.Str(statement.deviceId)
                fields["revision"] = ConfidentialJsonValue.UInt64(statement.revision)
                fields["masterKey"] = ConfidentialJsonValue.Str(base64Encoder.encodeToString(statement.masterKey))
                fields["selfSigningKey"] = ConfidentialJsonValue.Str(base64Encoder.encodeToString(statement.selfSigningKey))
                fields["crossSigningSignature"] = ConfidentialJsonValue.Str(base64Encoder.encodeToString(statement.crossSigningSignature))
                fields["deviceSignature"] = ConfidentialJsonValue.Str(base64Encoder.encodeToString(statement.deviceSignature))
                ConfidentialRelayOperation.PUBLISH_VERIFICATION_BUNDLE
            }
            is ConfidentialRelayStatement.CreateRoom -> {
                requireUuid(statement.deviceId)
                requireUuid(statement.channelId)
                fields["deviceId"] = ConfidentialJsonValue.Str(statement.deviceId)
                fields["channelId"] = ConfidentialJsonValue.Str(statement.channelId)
                fields["algorithm"] = ConfidentialJsonValue.Str(statement.algorithm.wireName)
                ConfidentialRelayOperation.CREATE_ROOM
            }
            is ConfidentialRelayStatement.ClaimKeyPackage -> {
                requireUuid(statement.deviceId)
                requireUuid(statement.roomId)
                requireUuid(statement.targetDeviceId)
                requireEpoch(statement.epoch)
                roomId = statement.roomId
                fields["deviceId"] = ConfidentialJsonValue.Str(statement.deviceId)
                fields["targetDeviceId"] = ConfidentialJsonValue.Str(statement.targetDeviceId)
                fields["epoch"] = ConfidentialJsonValue.UInt64(statement.epoch)
                ConfidentialRelayOperation.CLAIM_KEY_PACKAGE
            }
            is ConfidentialRelayStatement.SendApplication -> {
                requireUuid(statement.deviceId)
                requireUuid(statement.roomId)
                requireEpoch(statement.epoch)
                if (statement.ciphertext.size !in MIN_CIPHERTEXT_BYTES..MAX_APPLICATION_CIPHERTEXT_BYTES) {
                    failSigning(ConfidentialSigningError.INVALID_INPUT)
                }
                roomId = statement.roomId
                fields["deviceId"] = ConfidentialJsonValue.Str(statement.deviceId)
                fields["epoch"] = ConfidentialJsonValue.UInt64(statement.epoch)
                fields["ciphertext"] = ConfidentialJsonValue.Str(base64Encoder.encodeToString(statement.ciphertext))
                ConfidentialRelayOperation.SEND_APPLICATION
            }
            is ConfidentialRelayStatement.CommitEpoch -> {
                requireUuid(statement.deviceId)
                requireUuid(statement.roomId)
                requireEpoch(statement.epoch)
                if (statement.deviceIds.isEmpty() || statement.deviceIds.size > MAX_ROSTER_MEMBERS) {
                    failSigning(ConfidentialSigningError.INVALID_INPUT)
                }
                val seen = HashSet<String>(statement.deviceIds.size)
                for (member in statement.deviceIds) {
                    requireUuid(member)
                    if (!seen.add(member)) failSigning(ConfidentialSigningError.INVALID_INPUT)
                }
                if (statement.deviceId !in seen) failSigning(ConfidentialSigningError.INVALID_INPUT)
                if (statement.ciphertext.size !in MIN_CIPHERTEXT_BYTES..MAX_HANDSHAKE_CIPHERTEXT_BYTES) {
                    failSigning(ConfidentialSigningError.INVALID_INPUT)
                }
                val welcome = statement.welcome
                if (welcome != null && welcome.size !in MIN_CIPHERTEXT_BYTES..MAX_HANDSHAKE_CIPHERTEXT_BYTES) {
                    failSigning(ConfidentialSigningError.INVALID_INPUT)
                }
                roomId = statement.roomId
                fields["deviceId"] = ConfidentialJsonValue.Str(statement.deviceId)
                fields["epoch"] = ConfidentialJsonValue.UInt64(statement.epoch)
                fields["deviceIds"] = ConfidentialJsonValue.Arr(statement.deviceIds.map { ConfidentialJsonValue.Str(it) })
                fields["ciphertext"] = ConfidentialJsonValue.Str(base64Encoder.encodeToString(statement.ciphertext))
                if (welcome != null) {
                    fields["welcome"] = ConfidentialJsonValue.Str(base64Encoder.encodeToString(welcome))
                }
                ConfidentialRelayOperation.COMMIT_EPOCH
            }
            is ConfidentialRelayStatement.RetireRoomDevice -> {
                requireUuid(statement.deviceId)
                requireUuid(statement.roomId)
                requireUuid(statement.targetDeviceId)
                requireEpoch(statement.epoch)
                roomId = statement.roomId
                fields["deviceId"] = ConfidentialJsonValue.Str(statement.deviceId)
                fields["targetDeviceId"] = ConfidentialJsonValue.Str(statement.targetDeviceId)
                fields["epoch"] = ConfidentialJsonValue.UInt64(statement.epoch)
                ConfidentialRelayOperation.RETIRE_ROOM_DEVICE
            }
            is ConfidentialRelayStatement.RevokeDevice -> {
                requireUuid(statement.deviceId)
                requireUuid(statement.targetDeviceId)
                fields["deviceId"] = ConfidentialJsonValue.Str(statement.deviceId)
                fields["targetDeviceId"] = ConfidentialJsonValue.Str(statement.targetDeviceId)
                ConfidentialRelayOperation.REVOKE_DEVICE
            }
        }

        val unsignedBody = ConfidentialJsonValue.Obj(fields)
        val preimage = buildRelayPreimage(operation, scope, roomId, unsignedBody)
        val signature = signer.signRelayPreimage(preimage)
        if (signature.size != 64) failSigning(ConfidentialSigningError.AUTHENTICATION_FAILED)

        fields["signature"] = ConfidentialJsonValue.Str(base64Encoder.encodeToString(signature))
        val encoded = ConfidentialCanonicalJson.encode(ConfidentialJsonValue.Obj(fields))
        if (encoded.size > MAX_SIGNED_HTTP_BODY_BYTES) failSigning(ConfidentialSigningError.CAPACITY)
        return ConfidentialSignedRelayRequest(operation, roomId, encoded)
    }

    /**
     * Derives master and self-signing Ed25519 keys from 32-byte seeds, signs both domain-separated
     * cross-signing statements, verifies them, and produces the signed `publish-verification-bundle` request.
     */
    fun prepareVerificationBundle(
        scope: ConfidentialRelayScope,
        deviceId: String,
        revision: Long,
        masterSeed: ByteArray,
        selfSigningSeed: ByteArray,
        signer: ConfidentialRelaySigner,
        ed25519: Ed25519Primitive = PlatformOrBundledEd25519(),
    ): PreparedVerificationBundle {
        requireUuid(deviceId)
        if (revision !in 1L..CONFIDENTIAL_MAX_SAFE_INTEGER) failSigning(ConfidentialSigningError.INVALID_INPUT)
        if (masterSeed.size != 32 || selfSigningSeed.size != 32) failSigning(ConfidentialSigningError.INVALID_INPUT)
        val signingKey = signer.signingPublicKey
        if (signingKey.size != 32) failSigning(ConfidentialSigningError.INVALID_INPUT)

        val masterPk = BundledEd25519.publicKey(masterSeed)
        val selfSigningPk = BundledEd25519.publicKey(selfSigningSeed)
        if (masterPk.contentEquals(selfSigningPk) ||
            masterPk.contentEquals(signingKey) ||
            selfSigningPk.contentEquals(signingKey)) {
            failSigning(ConfidentialSigningError.INVALID_INPUT)
        }
        val crossStmt = buildVerificationStatement(
            scope, deviceId, revision, masterPk, selfSigningPk, signingKey, "self-signing-key"
        )
        val deviceStmt = buildVerificationStatement(
            scope, deviceId, revision, masterPk, selfSigningPk, signingKey, "device-verification"
        )
        val masterCopy = masterSeed.copyOf()
        val selfCopy = selfSigningSeed.copyOf()
        val crossSig: ByteArray
        val deviceSig: ByteArray
        try {
            crossSig = ed25519.sign(masterCopy, crossStmt)
            deviceSig = ed25519.sign(selfCopy, deviceStmt)
        } finally {
            masterCopy.fill(0)
            selfCopy.fill(0)
        }
        val request = sign(
            scope = scope,
            statement = ConfidentialRelayStatement.PublishVerificationBundle(
                deviceId = deviceId,
                revision = revision,
                masterKey = masterPk,
                selfSigningKey = selfSigningPk,
                crossSigningSignature = crossSig,
                deviceSignature = deviceSig,
            ),
            signer = signer,
            verifier = ed25519,
        )
        return PreparedVerificationBundle(masterPk, selfSigningPk, request)
    }

    private fun requireUuid(value: String) {
        if (!TrustPolicy.canonicalNonNilUUID(value)) failSigning(ConfidentialSigningError.INVALID_INPUT)
    }

    private fun requireEpoch(value: Long) {
        if (value !in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) failSigning(ConfidentialSigningError.INVALID_INPUT)
    }
}

/** Top-level entry point for deriving the byte-exact 8x4 cross-signing security code. */
fun crossSigningSecurityCode(
    organisationId: String,
    deviceId: String,
    masterKeyBase64: String,
): String = ConfidentialRelayRequestSigner.crossSigningSecurityCode(
    organisationId = organisationId,
    deviceId = deviceId,
    masterKeyBase64 = masterKeyBase64,
)
