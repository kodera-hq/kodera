package io.kodera.android.client.confidential

import io.kodera.android.client.JsonValue
import io.kodera.android.client.StrictJson
import io.kodera.android.client.arrayValue
import io.kodera.android.client.integerValue
import io.kodera.android.client.objectValue
import io.kodera.android.client.stringValue
import io.kodera.android.domain.TrustPolicy
import java.nio.charset.StandardCharsets

/**
 * Pure Kotlin confidential conversation boundary, protocol bounds, sealed attachment seam,
 * and surface state model.
 *
 * Strictly zero native crypto/FFI linkage: all cryptographic execution stays behind interfaces
 * (`ConfidentialRoomEngine`, `ConfidentialAttachmentSealer`).
 */
object ConfidentialProtocolConstants {
    const val CONFIDENTIAL_MARKER: String = "io.kodera.room.confidential"
    const val ROOM_ENCRYPTION_EVENT: String = "m.room.encryption"
    const val ALGORITHM_OPEN_MLS: String = "io.kodera.mls.v1"
    const val ALGORITHM_LEGACY_MEGOLM: String = "m.megolm.v1.aes-sha2"

    const val MAX_TEXT_UTF16_CODE_UNITS: Int = 4_000
    const val MAX_TEXT_UTF8_BYTES: Int = 65_472
    const val MAX_ATTACHMENTS_PER_MESSAGE: Int = 4
    /** `25 MiB - 16 B` plaintext cap so AEAD tag fits within 25 MiB ciphertext budget. */
    const val MAX_ATTACHMENT_PLAINTEXT_BYTES: Long = 26_214_384L
    const val MAX_ATTACHMENT_CIPHERTEXT_BYTES: Long = MAX_ATTACHMENT_PLAINTEXT_BYTES + 16L
    /** AES-256-GCM ciphertext is always `plaintext + 16 B` authentication tag (`16..=26_214_400`). */
    const val MIN_ATTACHMENT_CIPHERTEXT_BYTES: Long = 16L
    const val MAX_HISTORY_ITEMS: Int = 200
    const val MAX_FILENAME_CHARS: Int = 255
    const val MAX_MIME_CHARS: Int = 127

    const val SEALED_ATTACHMENT_VERSION: Int = 1
    const val SEALED_ATTACHMENT_ALGORITHM: String = "aes-256-gcm"
    const val SEALED_ATTACHMENT_STORAGE_MIME: String = "application/octet-stream"
    const val MESSAGE_SCHEMA_VERSION: Int = 1
}

enum class ConfidentialVerificationLevel {
    VERIFIED,
    UNVERIFIED,
}

enum class ConfidentialQuarantineReason {
    /** Channel was previously observed confidential/encrypted and the marker was removed or flipped false. */
    MARKER_REMOVED,
    /** Creation/encryption boundary metadata is malformed, untrusted, or claimed on a public community. */
    INVALID_BOUNDARY,
    /** Discovery or envelope stream bound to a different channel than expected. */
    CHANNEL_MISMATCH,
}

enum class ConfidentialUnsupportedReason {
    /** Legacy `m.megolm.v1.aes-sha2` or any non-OpenMLS algorithm is refused cleanly (never plaintext). */
    LEGACY_ENCRYPTION,
    /** D-G5: Voice and video calls are refused on confidential channels (never start an unencrypted call). */
    CONFIDENTIAL_CALLS,
    /** D-G5 / KDE1: Pages/Docs are refused on confidential channels (never open a plaintext Page). */
    CONFIDENTIAL_PAGES,
}

enum class ConfidentialRequestedFeature {
    MESSAGING,
    VOICE_OR_VIDEO_CALL,
    PAGES_DOCUMENT,
}

/**
 * Security boundary classification for a channel.
 *
 * [permitsPlaintext] is strictly `false` for all confidential, unknown, and quarantined states.
 */
sealed interface ConfidentialBoundaryState {
    val permitsPlaintext: Boolean
    val isConfidentialOrQuarantined: Boolean

    data object Unknown : ConfidentialBoundaryState {
        override val permitsPlaintext: Boolean = false
        override val isConfidentialOrQuarantined: Boolean = false
    }

    data object Ordinary : ConfidentialBoundaryState {
        override val permitsPlaintext: Boolean = true
        override val isConfidentialOrQuarantined: Boolean = false
    }

    data object Community : ConfidentialBoundaryState {
        override val permitsPlaintext: Boolean = true
        override val isConfidentialOrQuarantined: Boolean = false
    }

    data object ConfidentialUnavailable : ConfidentialBoundaryState {
        override val permitsPlaintext: Boolean = false
        override val isConfidentialOrQuarantined: Boolean = true
    }

    data object ConfidentialUnverified : ConfidentialBoundaryState {
        override val permitsPlaintext: Boolean = false
        override val isConfidentialOrQuarantined: Boolean = true
    }

    data object ConfidentialVerified : ConfidentialBoundaryState {
        override val permitsPlaintext: Boolean = false
        override val isConfidentialOrQuarantined: Boolean = true
    }

    data class Quarantined(val reason: ConfidentialQuarantineReason) : ConfidentialBoundaryState {
        override val permitsPlaintext: Boolean = false
        override val isConfidentialOrQuarantined: Boolean = true
    }
}

/** Observed room-level encryption & confidentiality metadata. */
data class ConfidentialChannelObservation(
    val isConfidential: Boolean?,
    val hasEncryptionState: Boolean = false,
    val algorithm: String? = null,
    val isPublicCommunity: Boolean = false,
    val markerCreatorTrusted: Boolean = true,
    val encryptionCreatorTrusted: Boolean = true,
    val encryptionContentValid: Boolean = true,
)

enum class ConfidentialDeviceVerificationState {
    SIGNED,
    MISSING,
    INVALID,
}

data class ConfidentialDiscoveredDevice(
    val deviceId: String,
    val state: ConfidentialDeviceVerificationState,
    val signingKey: String?,
    val masterKey: String?,
    val revision: Long? = null,
    val securityCode: String? = null,
) {
    override fun toString(): String =
        "ConfidentialDiscoveredDevice(deviceId=$deviceId, state=$state, revision=$revision)"
}

/** Combined local verification + user pin trust classification rendered in UI. */
enum class ConfidentialDeviceTrustState {
    /** Pinned in [ConfidentialTrustStore] and matches current locally verified `SIGNED` master key. */
    VERIFIED,
    /** Pinned master key differs from current locally verified `SIGNED` bundle — explicit warning. */
    KEY_CHANGED,
    /** Locally verified `SIGNED` bundle, not yet pinned by the user. */
    UNVERIFIED_SIGNED,
    /** Verification bundle failed local Ed25519 signature or roster signing-key binding checks. */
    INVALID,
    /** No verification bundle published for this device. */
    MISSING,
}

/** UI-facing device summary for a confidential room (never logs key material or security codes). */
data class ConfidentialRoomDeviceInfo(
    val deviceId: String,
    val isOwn: Boolean,
    val signingKey: String?,
    val masterKey: String?,
    val revision: Long?,
    val securityCode: String?,
    val verificationState: ConfidentialDeviceVerificationState,
    val trustState: ConfidentialDeviceTrustState,
) {
    val canPin: Boolean
        get() = !isOwn &&
            verificationState == ConfidentialDeviceVerificationState.SIGNED &&
            masterKey != null &&
            signingKey != null &&
            (trustState == ConfidentialDeviceTrustState.UNVERIFIED_SIGNED ||
                trustState == ConfidentialDeviceTrustState.KEY_CHANGED)

    val isPinned: Boolean
        get() = !isOwn &&
            (trustState == ConfidentialDeviceTrustState.VERIFIED ||
                trustState == ConfidentialDeviceTrustState.KEY_CHANGED)

    override fun toString(): String =
        "ConfidentialRoomDeviceInfo(deviceId=$deviceId, own=$isOwn, verification=$verificationState, trust=$trustState)"
}

/** Snapshot of all room devices and own security code presented in `ConfidentialDevicesSheet`. */
data class ConfidentialRoomDevicesState(
    val ownDeviceId: String,
    val ownSecurityCode: String?,
    val ownBundleRevision: Long?,
    val rekeyRequired: Boolean,
    val devices: List<ConfidentialRoomDeviceInfo>,
) {
    override fun toString(): String =
        "ConfidentialRoomDevicesState(ownDeviceId=$ownDeviceId, rev=$ownBundleRevision, rekeyRequired=$rekeyRequired, count=${devices.size})"
}

data class ConfidentialOwnDeviceIdentity(
    val deviceId: String,
    val signingKey: String,
)

/** Public session evidence used to classify a live confidential room as Verified vs Unverified. */
data class ConfidentialSessionEvidence(
    val sessionReady: Boolean,
    val rekeyRequired: Boolean,
    val roster: List<ConfidentialRosterEntry>,
    val devices: List<ConfidentialDiscoveredDevice>,
    val trustedMasterKeys: Map<String, String>,
    val own: ConfidentialOwnDeviceIdentity?,
)

/**
 * Sticky per-session room boundary tracker.
 *
 * Once a channel is marked confidential (`isConfidential == true`) or encrypted, removing or
 * flipping the marker yields [ConfidentialBoundaryState.Quarantined] and NEVER permits plaintext.
 */
class ConfidentialBoundaryTracker {
    private val lock = Any()
    private val protectedChannels = HashSet<String>()
    private val quarantinedChannels = HashMap<String, ConfidentialQuarantineReason>()

    fun markProtected(channelKey: String) {
        synchronized(lock) {
            protectedChannels.add(channelKey)
        }
    }

    fun quarantine(channelKey: String, reason: ConfidentialQuarantineReason): ConfidentialBoundaryState.Quarantined =
        synchronized(lock) {
            protectedChannels.add(channelKey)
            val existing = quarantinedChannels[channelKey]
            if (existing != null) {
                ConfidentialBoundaryState.Quarantined(existing)
            } else {
                quarantinedChannels[channelKey] = reason
                ConfidentialBoundaryState.Quarantined(reason)
            }
        }

    fun isProtected(channelKey: String): Boolean = synchronized(lock) {
        channelKey in protectedChannels || channelKey in quarantinedChannels
    }

    fun quarantineReason(channelKey: String): ConfidentialQuarantineReason? = synchronized(lock) {
        quarantinedChannels[channelKey]
    }

    fun observeChannelFlag(
        channelKey: String,
        isConfidential: Boolean?,
        isPublicCommunity: Boolean = false,
    ): ConfidentialBoundaryState = synchronized(lock) {
        quarantinedChannels[channelKey]?.let { return ConfidentialBoundaryState.Quarantined(it) }
        when (isConfidential) {
            true -> {
                protectedChannels.add(channelKey)
                if (isPublicCommunity) {
                    quarantinedChannels[channelKey] = ConfidentialQuarantineReason.INVALID_BOUNDARY
                    ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.INVALID_BOUNDARY)
                } else {
                    ConfidentialBoundaryState.ConfidentialUnavailable
                }
            }
            false -> {
                if (channelKey in protectedChannels) {
                    quarantinedChannels[channelKey] = ConfidentialQuarantineReason.MARKER_REMOVED
                    ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED)
                } else if (isPublicCommunity) {
                    ConfidentialBoundaryState.Community
                } else {
                    ConfidentialBoundaryState.Ordinary
                }
            }
            null -> {
                if (channelKey in protectedChannels) {
                    quarantinedChannels[channelKey] = ConfidentialQuarantineReason.MARKER_REMOVED
                    ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED)
                } else {
                    ConfidentialBoundaryState.Unknown
                }
            }
        }
    }

    fun observeRoomState(
        channelKey: String,
        observation: ConfidentialChannelObservation,
    ): ConfidentialBoundaryState = synchronized(lock) {
        quarantinedChannels[channelKey]?.let { return ConfidentialBoundaryState.Quarantined(it) }
        val markerPresent = observation.isConfidential == true
        if (markerPresent || observation.hasEncryptionState) {
            protectedChannels.add(channelKey)
        }
        if (observation.isConfidential == null && !observation.hasEncryptionState) {
            return if (channelKey in protectedChannels) {
                quarantinedChannels[channelKey] = ConfidentialQuarantineReason.MARKER_REMOVED
                ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED)
            } else {
                ConfidentialBoundaryState.Unknown
            }
        }
        if (!markerPresent) {
            if (channelKey in protectedChannels) {
                quarantinedChannels[channelKey] = ConfidentialQuarantineReason.MARKER_REMOVED
                return ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED)
            }
            return if (observation.isPublicCommunity) {
                ConfidentialBoundaryState.Community
            } else {
                ConfidentialBoundaryState.Ordinary
            }
        }
        val knownAlgorithm = observation.algorithm == null ||
            observation.algorithm == ConfidentialProtocolConstants.ALGORITHM_OPEN_MLS ||
            observation.algorithm == ConfidentialProtocolConstants.ALGORITHM_LEGACY_MEGOLM
        if (observation.isPublicCommunity ||
            !observation.markerCreatorTrusted ||
            !observation.encryptionCreatorTrusted ||
            !observation.encryptionContentValid ||
            !knownAlgorithm
        ) {
            quarantinedChannels[channelKey] = ConfidentialQuarantineReason.INVALID_BOUNDARY
            return ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.INVALID_BOUNDARY)
        }
        ConfidentialBoundaryState.ConfidentialUnavailable
    }

    fun clear() {
        synchronized(lock) {
            protectedChannels.clear()
            quarantinedChannels.clear()
        }
    }

    companion object {
        /**
         * Classifies a live confidential session as [ConfidentialBoundaryState.ConfidentialVerified]
         * only when the session is ready, no rekey is required, the discovered device set matches the
         * roster exactly, this device appears with its own signing key, and every other device has a
         * locally signed proof matching its roster signing key and a user-pinned master key.
         *
         * No outcome ever permits plaintext.
         */
        fun classifySession(evidence: ConfidentialSessionEvidence): ConfidentialBoundaryState {
            if (!evidence.sessionReady || evidence.roster.isEmpty()) {
                return ConfidentialBoundaryState.ConfidentialUnavailable
            }
            val own = evidence.own ?: return ConfidentialBoundaryState.ConfidentialUnverified
            if (evidence.rekeyRequired) {
                return ConfidentialBoundaryState.ConfidentialUnverified
            }
            val byId = LinkedHashMap<String, ConfidentialDiscoveredDevice>(evidence.devices.size)
            for (device in evidence.devices) {
                if (byId.put(device.deviceId, device) != null) {
                    return ConfidentialBoundaryState.ConfidentialUnverified
                }
            }
            val rosterIds = HashSet<String>(evidence.roster.size)
            for (member in evidence.roster) {
                if (!rosterIds.add(member.deviceId)) {
                    return ConfidentialBoundaryState.ConfidentialUnverified
                }
            }
            if (byId.size != rosterIds.size) {
                return ConfidentialBoundaryState.ConfidentialUnverified
            }
            var sawOwn = false
            for (member in evidence.roster) {
                val discovered = byId[member.deviceId] ?: return ConfidentialBoundaryState.ConfidentialUnverified
                if (member.deviceId == own.deviceId) {
                    if (member.signingKey != own.signingKey) {
                        return ConfidentialBoundaryState.ConfidentialUnverified
                    }
                    sawOwn = true
                    continue
                }
                if (discovered.state != ConfidentialDeviceVerificationState.SIGNED ||
                    discovered.signingKey != member.signingKey ||
                    discovered.masterKey == null ||
                    evidence.trustedMasterKeys[member.deviceId] != discovered.masterKey
                ) {
                    return ConfidentialBoundaryState.ConfidentialUnverified
                }
            }
            return if (sawOwn) {
                ConfidentialBoundaryState.ConfidentialVerified
            } else {
                ConfidentialBoundaryState.ConfidentialUnverified
            }
        }

        /**
         * Explicit clean refusal check per D-G5 and FFI-ADR-0002 section 2.
         * Returns non-null when the requested feature must be refused without plaintext fallback.
         */
        fun checkFeatureSupport(
            isConfidentialOrQuarantined: Boolean,
            algorithm: String? = null,
            requestedFeature: ConfidentialRequestedFeature = ConfidentialRequestedFeature.MESSAGING,
        ): ConfidentialUnsupportedReason? {
            if (!isConfidentialOrQuarantined) return null
            return when (requestedFeature) {
                ConfidentialRequestedFeature.VOICE_OR_VIDEO_CALL -> ConfidentialUnsupportedReason.CONFIDENTIAL_CALLS
                ConfidentialRequestedFeature.PAGES_DOCUMENT -> ConfidentialUnsupportedReason.CONFIDENTIAL_PAGES
                ConfidentialRequestedFeature.MESSAGING -> {
                    if (algorithm != null && algorithm != ConfidentialProtocolConstants.ALGORITHM_OPEN_MLS) {
                        ConfidentialUnsupportedReason.LEGACY_ENCRYPTION
                    } else {
                        null
                    }
                }
            }
        }
    }
}

enum class ConfidentialComposerValidationError {
    EMPTY_MESSAGE,
    TEXT_TOO_LONG_UTF16,
    TEXT_TOO_LONG_UTF8,
    LONE_SURROGATE,
    TOO_MANY_ATTACHMENTS,
    ATTACHMENT_EMPTY,
    ATTACHMENT_TOO_LARGE,
    INVALID_ATTACHMENT_METADATA,
}

/** Strict pre-sealing validator for confidential composer text and attachments. */
object ConfidentialComposerValidator {
    private val MIME_PATTERN = Regex("^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$")
    private val HEX64_PATTERN = Regex("^[0-9a-f]{64}$")

    fun hasLoneSurrogate(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val c = value[i++]
            if (Character.isHighSurrogate(c)) {
                if (i >= value.length || !Character.isLowSurrogate(value[i])) return true
                i++
            } else if (Character.isLowSurrogate(c)) {
                return true
            }
        }
        return false
    }

    fun utf8ByteLength(value: String): Int = value.toByteArray(StandardCharsets.UTF_8).size

    fun validateText(text: String, hasAttachments: Boolean = false): ConfidentialComposerValidationError? {
        if (hasLoneSurrogate(text)) return ConfidentialComposerValidationError.LONE_SURROGATE
        if (text.length > ConfidentialProtocolConstants.MAX_TEXT_UTF16_CODE_UNITS) {
            return ConfidentialComposerValidationError.TEXT_TOO_LONG_UTF16
        }
        if (utf8ByteLength(text) > ConfidentialProtocolConstants.MAX_TEXT_UTF8_BYTES) {
            return ConfidentialComposerValidationError.TEXT_TOO_LONG_UTF8
        }
        if (text.trim().isEmpty() && !hasAttachments) {
            return ConfidentialComposerValidationError.EMPTY_MESSAGE
        }
        return null
    }

    fun validateAttachmentSize(sizeBytes: Long): ConfidentialComposerValidationError? = when {
        sizeBytes <= 0L -> ConfidentialComposerValidationError.ATTACHMENT_EMPTY
        sizeBytes > ConfidentialProtocolConstants.MAX_ATTACHMENT_PLAINTEXT_BYTES ->
            ConfidentialComposerValidationError.ATTACHMENT_TOO_LARGE
        else -> null
    }

    fun validateMessage(
        text: String,
        attachmentSizes: List<Long> = emptyList(),
    ): ConfidentialComposerValidationError? {
        if (attachmentSizes.size > ConfidentialProtocolConstants.MAX_ATTACHMENTS_PER_MESSAGE) {
            return ConfidentialComposerValidationError.TOO_MANY_ATTACHMENTS
        }
        for (size in attachmentSizes) {
            validateAttachmentSize(size)?.let { return it }
        }
        return validateText(text, hasAttachments = attachmentSizes.isNotEmpty())
    }

    fun normaliseFileName(raw: String): String {
        val sb = StringBuilder(raw.length.coerceAtMost(ConfidentialProtocolConstants.MAX_FILENAME_CHARS))
        var i = 0
        while (i < raw.length && sb.length < ConfidentialProtocolConstants.MAX_FILENAME_CHARS) {
            val c = raw[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < raw.length && Character.isLowSurrogate(raw[i + 1])) {
                    if (sb.length + 2 <= ConfidentialProtocolConstants.MAX_FILENAME_CHARS) {
                        sb.append(c)
                        sb.append(raw[i + 1])
                    } else {
                        break
                    }
                    i += 2
                } else {
                    i += 1
                }
            } else if (Character.isLowSurrogate(c) || c.code < 32 || c.code == 127) {
                i += 1
            } else {
                sb.append(c)
                i += 1
            }
        }
        val cleaned = sb.toString().trim()
        return if (cleaned.isNotEmpty()) cleaned else "file"
    }

    fun normaliseMime(raw: String?): String {
        val trimmed = raw?.trim()?.lowercase().orEmpty()
        return if (trimmed.length <= ConfidentialProtocolConstants.MAX_MIME_CHARS && MIME_PATTERN.matches(trimmed)) {
            trimmed
        } else {
            ConfidentialProtocolConstants.SEALED_ATTACHMENT_STORAGE_MIME
        }
    }

    fun isValidSha256Hex(value: String): Boolean = HEX64_PATTERN.matches(value)
}

/**
 * Opaque sealed-ciphertext upload descriptor handed to object storage.
 * Contains ZERO plaintext filename, ZERO plaintext MIME, and ZERO decryption key/IV.
 */
class ConfidentialSealedUploadDescriptor(
    val version: Int = ConfidentialProtocolConstants.SEALED_ATTACHMENT_VERSION,
    val algorithm: String = ConfidentialProtocolConstants.SEALED_ATTACHMENT_ALGORITHM,
    val ciphertextSha256: String,
    val ciphertextBytes: Long,
    ciphertext: ByteArray,
    val contentType: String = ConfidentialProtocolConstants.SEALED_ATTACHMENT_STORAGE_MIME,
) {
    private val rawCiphertext: ByteArray = ciphertext.copyOf()
    val ciphertext: ByteArray get() = rawCiphertext.copyOf()

    init {
        require(version == ConfidentialProtocolConstants.SEALED_ATTACHMENT_VERSION) { "Unsupported sealed version" }
        require(algorithm == ConfidentialProtocolConstants.SEALED_ATTACHMENT_ALGORITHM) { "Unsupported sealed algorithm" }
        require(contentType == ConfidentialProtocolConstants.SEALED_ATTACHMENT_STORAGE_MIME) {
            "Sealed storage upload must use application/octet-stream"
        }
        require(ConfidentialComposerValidator.isValidSha256Hex(ciphertextSha256)) { "Invalid ciphertextSha256" }
        require(ciphertextBytes == rawCiphertext.size.toLong()) { "ciphertextBytes mismatch" }
        require(
            ciphertextBytes in ConfidentialProtocolConstants.MIN_ATTACHMENT_CIPHERTEXT_BYTES..
                ConfidentialProtocolConstants.MAX_ATTACHMENT_CIPHERTEXT_BYTES
        ) { "Sealed ciphertext size out of bounds" }
    }

    override fun equals(other: Any?): Boolean =
        other is ConfidentialSealedUploadDescriptor &&
            version == other.version &&
            algorithm == other.algorithm &&
            ciphertextSha256 == other.ciphertextSha256 &&
            ciphertextBytes == other.ciphertextBytes &&
            contentType == other.contentType &&
            rawCiphertext.contentEquals(other.rawCiphertext)

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + algorithm.hashCode()
        result = 31 * result + ciphertextSha256.hashCode()
        result = 31 * result + ciphertextBytes.hashCode()
        result = 31 * result + contentType.hashCode()
        result = 31 * result + rawCiphertext.contentHashCode()
        return result
    }

    override fun toString(): String =
        "ConfidentialSealedUploadDescriptor(v=$version, bytes=$ciphertextBytes, [redacted])"
}

/**
 * Secret attachment descriptor transmitted strictly inside the encrypted MLS application message.
 * Never exposed to object storage metadata, logs, or external viewers.
 */
class ConfidentialAttachmentSecretDescriptor(
    val attachmentId: String,
    val attachmentRef: String,
    val keyBase64: String,
    val ivBase64: String,
    val originalName: String,
    val originalMime: String,
    val plaintextBytes: Long,
    val ciphertextSha256: String,
) {
    init {
        require(TrustPolicy.canonicalNonNilUUID(attachmentId)) { "Invalid attachmentId" }
        require(TrustPolicy.canonicalNonNilUUID(attachmentRef)) { "Invalid attachmentRef" }
        require(keyBase64.isNotBlank() && !ConfidentialComposerValidator.hasLoneSurrogate(keyBase64)) { "Invalid keyBase64" }
        require(ivBase64.isNotBlank() && !ConfidentialComposerValidator.hasLoneSurrogate(ivBase64)) { "Invalid ivBase64" }
        require(originalName.isNotEmpty() && originalName.length <= ConfidentialProtocolConstants.MAX_FILENAME_CHARS) {
            "Invalid originalName"
        }
        require(originalMime.isNotEmpty() && originalMime.length <= ConfidentialProtocolConstants.MAX_MIME_CHARS) {
            "Invalid originalMime"
        }
        require(plaintextBytes in 1L..ConfidentialProtocolConstants.MAX_ATTACHMENT_PLAINTEXT_BYTES) {
            "Invalid plaintextBytes"
        }
        require(ConfidentialComposerValidator.isValidSha256Hex(ciphertextSha256)) { "Invalid ciphertextSha256" }
    }

    fun toVisibleAttachment(): ConfidentialVisibleAttachment = ConfidentialVisibleAttachment(
        attachmentId = attachmentId,
        name = originalName,
        mime = originalMime,
        sizeBytes = plaintextBytes,
    )

    override fun equals(other: Any?): Boolean =
        other is ConfidentialAttachmentSecretDescriptor &&
            attachmentId == other.attachmentId &&
            attachmentRef == other.attachmentRef &&
            keyBase64 == other.keyBase64 &&
            ivBase64 == other.ivBase64 &&
            originalName == other.originalName &&
            originalMime == other.originalMime &&
            plaintextBytes == other.plaintextBytes &&
            ciphertextSha256 == other.ciphertextSha256

    override fun hashCode(): Int {
        var result = attachmentId.hashCode()
        result = 31 * result + attachmentRef.hashCode()
        result = 31 * result + ciphertextSha256.hashCode()
        result = 31 * result + plaintextBytes.hashCode()
        return result
    }

    override fun toString(): String =
        "ConfidentialAttachmentSecretDescriptor(id=$attachmentId, bytes=$plaintextBytes, [redacted])"
}

/** Public-safe attachment summary rendered in the confidential timeline (never carries key/IV). */
data class ConfidentialVisibleAttachment(
    val attachmentId: String,
    val name: String,
    val mime: String,
    val sizeBytes: Long,
)

/** Staged local attachment awaiting sealing before send; zero-filled on clear/wipe. */
class ConfidentialStagedAttachment(
    val id: String,
    val fileName: String,
    val mimeType: String,
    plaintext: ByteArray,
) {
    private val rawPlaintext: ByteArray = plaintext.copyOf()
    val sizeBytes: Long get() = rawPlaintext.size.toLong()

    fun copyPlaintext(): ByteArray = rawPlaintext.copyOf()

    fun wipe() {
        rawPlaintext.fill(0)
    }

    override fun toString(): String = "ConfidentialStagedAttachment(id=$id, size=$sizeBytes)"
}

sealed interface ConfidentialAttachmentSealResult {
    data class Sealed(
        val upload: ConfidentialSealedUploadDescriptor,
        val secret: ConfidentialAttachmentSecretDescriptor,
    ) : ConfidentialAttachmentSealResult

    data class Refused(val error: ConfidentialComposerValidationError) : ConfidentialAttachmentSealResult
    data object SealerUnavailable : ConfidentialAttachmentSealResult
    data object UploadFailed : ConfidentialAttachmentSealResult
}

/**
 * Pure Kotlin seam for sealing and uploading opaque confidential attachments.
 * Implementations MUST NEVER fall back to ordinary plaintext attachment uploads.
 */
interface ConfidentialAttachmentSealer {
    fun seal(
        roomId: String,
        fileName: String,
        mimeType: String,
        plaintext: ByteArray,
    ): ConfidentialAttachmentSealResult

    /**
     * Uploads strictly the opaque sealed ciphertext descriptor (`application/octet-stream`).
     * Returns the canonical UUID `attachmentRef` assigned by storage, or `null` on failure.
     */
    fun uploadSealed(
        organisationId: String,
        channelId: String,
        descriptor: ConfidentialSealedUploadDescriptor,
    ): String?
}

/** Fail-closed attachment sealing coordinator enforcing bounds before sealing and zero plaintext fallback. */
object ConfidentialAttachmentPipeline {
    sealed interface PrepareOutcome {
        data class Ready(val descriptors: List<ConfidentialAttachmentSecretDescriptor>) : PrepareOutcome
        data class Failed(val error: ConfidentialComposerValidationError?, val unavailable: Boolean = false) : PrepareOutcome
    }

    fun sealAndUploadAll(
        organisationId: String,
        channelId: String,
        roomId: String,
        staged: List<ConfidentialStagedAttachment>,
        sealer: ConfidentialAttachmentSealer?,
        isCancelled: () -> Boolean = { false },
        registerBuffer: (ByteArray) -> Unit = {},
        unregisterBuffer: (ByteArray) -> Unit = {},
    ): PrepareOutcome {
        if (isCancelled()) return PrepareOutcome.Failed(error = null, unavailable = false)
        if (staged.isEmpty()) return PrepareOutcome.Ready(emptyList())
        if (staged.size > ConfidentialProtocolConstants.MAX_ATTACHMENTS_PER_MESSAGE) {
            return PrepareOutcome.Failed(ConfidentialComposerValidationError.TOO_MANY_ATTACHMENTS)
        }
        for (item in staged) {
            ConfidentialComposerValidator.validateAttachmentSize(item.sizeBytes)?.let {
                return PrepareOutcome.Failed(it)
            }
        }
        if (sealer == null) {
            return PrepareOutcome.Failed(error = null, unavailable = true)
        }
        val descriptors = ArrayList<ConfidentialAttachmentSecretDescriptor>(staged.size)
        for (item in staged) {
            if (isCancelled()) return PrepareOutcome.Failed(error = null, unavailable = false)
            val cleanName = ConfidentialComposerValidator.normaliseFileName(item.fileName)
            val cleanMime = ConfidentialComposerValidator.normaliseMime(item.mimeType)
            val plaintext = item.copyPlaintext()
            registerBuffer(plaintext)
            if (isCancelled()) {
                plaintext.fill(0)
                unregisterBuffer(plaintext)
                return PrepareOutcome.Failed(error = null, unavailable = false)
            }
            val sealed = try {
                sealer.seal(roomId, cleanName, cleanMime, plaintext)
            } finally {
                plaintext.fill(0)
                unregisterBuffer(plaintext)
            }
            if (isCancelled()) return PrepareOutcome.Failed(error = null, unavailable = false)
            when (sealed) {
                is ConfidentialAttachmentSealResult.Sealed -> {
                    val expectedCiphertextBytes = item.sizeBytes + 16L
                    if (sealed.upload.contentType != ConfidentialProtocolConstants.SEALED_ATTACHMENT_STORAGE_MIME ||
                        sealed.secret.plaintextBytes != item.sizeBytes ||
                        sealed.upload.ciphertextBytes != expectedCiphertextBytes ||
                        sealed.upload.ciphertextBytes !in ConfidentialProtocolConstants.MIN_ATTACHMENT_CIPHERTEXT_BYTES..
                            ConfidentialProtocolConstants.MAX_ATTACHMENT_CIPHERTEXT_BYTES ||
                        sealed.secret.ciphertextSha256 != sealed.upload.ciphertextSha256
                    ) {
                        return PrepareOutcome.Failed(ConfidentialComposerValidationError.INVALID_ATTACHMENT_METADATA)
                    }
                    if (isCancelled()) return PrepareOutcome.Failed(error = null, unavailable = false)
                    val uploadedRef = sealer.uploadSealed(organisationId, channelId, sealed.upload)
                        ?: return PrepareOutcome.Failed(error = null, unavailable = true)
                    if (isCancelled()) return PrepareOutcome.Failed(error = null, unavailable = false)
                    if (!TrustPolicy.canonicalNonNilUUID(uploadedRef)) {
                        return PrepareOutcome.Failed(ConfidentialComposerValidationError.INVALID_ATTACHMENT_METADATA)
                    }
                    descriptors.add(
                        ConfidentialAttachmentSecretDescriptor(
                            attachmentId = sealed.secret.attachmentId,
                            attachmentRef = uploadedRef,
                            keyBase64 = sealed.secret.keyBase64,
                            ivBase64 = sealed.secret.ivBase64,
                            originalName = cleanName,
                            originalMime = cleanMime,
                            plaintextBytes = item.sizeBytes,
                            ciphertextSha256 = sealed.upload.ciphertextSha256,
                        )
                    )
                }
                is ConfidentialAttachmentSealResult.Refused -> return PrepareOutcome.Failed(sealed.error)
                ConfidentialAttachmentSealResult.SealerUnavailable,
                ConfidentialAttachmentSealResult.UploadFailed -> return PrepareOutcome.Failed(error = null, unavailable = true)
            }
        }
        return PrepareOutcome.Ready(descriptors)
    }
}

enum class ConfidentialMessageDeliveryState {
    SENDING,
    DELIVERED,
    /** Delivered to the server, but local durable save has not finished yet. */
    UNSAVED,
    FAILED,
    /** Ciphertext could not be decrypted or decoded; never renders raw ciphertext. */
    UNDECRYPTABLE,
}

data class ConfidentialTimelineItem(
    val key: String,
    val sequence: Long?,
    val senderDeviceId: String,
    val isOwn: Boolean,
    val deliveryState: ConfidentialMessageDeliveryState,
    /** Always `null` when [deliveryState] is [ConfidentialMessageDeliveryState.UNDECRYPTABLE]. */
    val text: String?,
    val attachments: List<ConfidentialVisibleAttachment> = emptyList(),
    val timestampMs: Long? = null,
) {
    init {
        if (deliveryState == ConfidentialMessageDeliveryState.UNDECRYPTABLE) {
            require(text == null && attachments.isEmpty()) {
                "Undecryptable items must never carry plaintext or raw ciphertext"
            }
        }
    }

    override fun toString(): String =
        "ConfidentialTimelineItem(key=$key, seq=$sequence, own=$isOwn, state=$deliveryState, attachments=${attachments.size})"
}

/** Explicit surface state machine mirroring Web's `ConfidentialChannelPanel` plus Android Release clamp. */
sealed interface ConfidentialSurfaceState {
    /** Release build fail-closed clamp (`!BuildConfig.DEBUG`): zero plaintext fallback, zero composer. */
    data object ReleaseDisabled : ConfidentialSurfaceState
    /** Debug build with feature flag off: fail-closed non-plaintext notice, zero composer. */
    data object FeatureDisabled : ConfidentialSurfaceState
    data object DeviceLocked : ConfidentialSurfaceState
    data object DeviceSetupRequired : ConfidentialSurfaceState
    data object Resolving : ConfidentialSurfaceState
    data class RelayUnavailable(val retryAfterSeconds: Int? = null) : ConfidentialSurfaceState
    data class AwaitingKeys(val ownDeviceId: String, val roomExists: Boolean) : ConfidentialSurfaceState
    data class Quarantined(val reason: ConfidentialQuarantineReason) : ConfidentialSurfaceState
    data class TerminalStop(val stop: ConfidentialRoomStop) : ConfidentialSurfaceState
    data class UnsupportedFeature(val reason: ConfidentialUnsupportedReason) : ConfidentialSurfaceState
    data class Ready(
        val verification: ConfidentialVerificationLevel,
        val rekeyRequired: Boolean,
    ) : ConfidentialSurfaceState
    data class TransientFailure(val failure: ConfidentialRoomFailure) : ConfidentialSurfaceState

    val showsRetryAction: Boolean
        get() = when (this) {
            is RelayUnavailable, is TransientFailure -> true
            ReleaseDisabled,
            FeatureDisabled,
            DeviceLocked,
            DeviceSetupRequired,
            Resolving,
            is AwaitingKeys,
            is Quarantined,
            is TerminalStop,
            is UnsupportedFeature,
            is Ready -> false
        }

    val showsComposer: Boolean
        get() = this is Ready

    val canSendMessages: Boolean
        get() = this is Ready && !rekeyRequired

    val preservesReadOnlyHistory: Boolean
        get() = this is Ready || this is TerminalStop || this is TransientFailure

    val boundaryState: ConfidentialBoundaryState
        get() = when (this) {
            is Ready -> when {
                rekeyRequired -> ConfidentialBoundaryState.ConfidentialUnverified
                verification == ConfidentialVerificationLevel.VERIFIED -> ConfidentialBoundaryState.ConfidentialVerified
                else -> ConfidentialBoundaryState.ConfidentialUnverified
            }
            is Quarantined -> ConfidentialBoundaryState.Quarantined(reason)
            ReleaseDisabled,
            FeatureDisabled,
            DeviceLocked,
            DeviceSetupRequired,
            Resolving,
            is RelayUnavailable,
            is AwaitingKeys,
            is TerminalStop,
            is UnsupportedFeature,
            is TransientFailure -> ConfidentialBoundaryState.ConfidentialUnavailable
        }
}

/**
 * Pure Kotlin encoder/decoder for encrypted application message payloads.
 * Decodes safely and returns `null` on malformed/unrecognised bytes so callers mark the item
 * [ConfidentialMessageDeliveryState.UNDECRYPTABLE] without ever exposing raw bytes.
 */
object ConfidentialMessageCodec {
    data class DecodedMessage(
        val text: String,
        val attachments: List<ConfidentialVisibleAttachment>,
    )

    fun encode(
        text: String,
        attachments: List<ConfidentialAttachmentSecretDescriptor> = emptyList(),
    ): ByteArray {
        val validation = ConfidentialComposerValidator.validateMessage(
            text = text,
            attachmentSizes = attachments.map { it.plaintextBytes },
        )
        require(validation == null) { "Invalid confidential message payload: $validation" }
        val attachmentNodes = attachments.map { item ->
            ConfidentialJsonValue.Obj(
                linkedMapOf(
                    "attachmentId" to ConfidentialJsonValue.Str(item.attachmentId),
                    "attachmentRef" to ConfidentialJsonValue.Str(item.attachmentRef),
                    "keyBase64" to ConfidentialJsonValue.Str(item.keyBase64),
                    "ivBase64" to ConfidentialJsonValue.Str(item.ivBase64),
                    "name" to ConfidentialJsonValue.Str(item.originalName),
                    "mime" to ConfidentialJsonValue.Str(item.originalMime),
                    "size" to ConfidentialJsonValue.UInt64(item.plaintextBytes),
                    "ciphertextSha256" to ConfidentialJsonValue.Str(item.ciphertextSha256),
                )
            )
        }
        val root = ConfidentialJsonValue.Obj(
            linkedMapOf(
                "v" to ConfidentialJsonValue.UInt64(ConfidentialProtocolConstants.MESSAGE_SCHEMA_VERSION.toLong()),
                "text" to ConfidentialJsonValue.Str(text),
                "attachments" to ConfidentialJsonValue.Arr(attachmentNodes),
            )
        )
        return ConfidentialCanonicalJson.encode(root)
    }

    fun decode(payload: ByteArray): DecodedMessage? {
        if (payload.isEmpty() || payload.size > ConfidentialProtocolConstants.MAX_TEXT_UTF8_BYTES + 16_384) {
            return null
        }
        return runCatching {
            val root = StrictJson.parse(payload).objectValue()
            val version = root["v"]?.integerValue()
            if (version != null && version != ConfidentialProtocolConstants.MESSAGE_SCHEMA_VERSION.toLong()) {
                return null
            }
            val text = root["text"]?.stringValue() ?: ""
            if (ConfidentialComposerValidator.hasLoneSurrogate(text) ||
                text.length > ConfidentialProtocolConstants.MAX_TEXT_UTF16_CODE_UNITS ||
                ConfidentialComposerValidator.utf8ByteLength(text) > ConfidentialProtocolConstants.MAX_TEXT_UTF8_BYTES
            ) {
                return null
            }
            val rawAttachments = root["attachments"]?.arrayValue() ?: emptyList()
            if (rawAttachments.size > ConfidentialProtocolConstants.MAX_ATTACHMENTS_PER_MESSAGE) {
                return null
            }
            val visible = ArrayList<ConfidentialVisibleAttachment>(rawAttachments.size)
            val seenIds = HashSet<String>(rawAttachments.size)
            for (entry in rawAttachments) {
                val obj = entry.objectValue()
                val attachmentId = obj["attachmentId"]?.stringValue() ?: return null
                if (!TrustPolicy.canonicalNonNilUUID(attachmentId) || !seenIds.add(attachmentId)) return null
                val nameRaw = obj["name"]?.stringValue() ?: return null
                val mimeRaw = obj["mime"]?.stringValue() ?: return null
                val size = obj["size"]?.integerValue() ?: return null
                if (size !in 1L..ConfidentialProtocolConstants.MAX_ATTACHMENT_PLAINTEXT_BYTES) return null
                visible.add(
                    ConfidentialVisibleAttachment(
                        attachmentId = attachmentId,
                        name = ConfidentialComposerValidator.normaliseFileName(nameRaw),
                        mime = ConfidentialComposerValidator.normaliseMime(mimeRaw),
                        sizeBytes = size,
                    )
                )
            }
            if (text.isEmpty() && visible.isEmpty()) return null
            DecodedMessage(text = text, attachments = visible)
        }.getOrNull()
    }
}
