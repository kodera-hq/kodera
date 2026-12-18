package io.kodera.android.push

import android.content.Context
import android.content.Intent
import android.os.Build
import io.kodera.android.client.Dec3PushWakeupParser
import io.kodera.android.domain.TrustPolicy
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Validated, HMAC-SHA256-authenticated notification tap target delivered via explicit intent
 * to `MainActivity`.
 *
 * Security invariants:
 * - Uses internal action [ACTION_OPEN_PUSH_TARGET] and explicit component targeting.
 * - Binds multi-space routing to composite `(canonicalIssuer, organisationId)` (`F7`).
 * - Signs every extra with a per-install 256-bit HMAC-SHA256 key sealed in [PushStateStore]
 *   and verifies the tag in constant time so exported `MainActivity` refuses forged intents
 *   from arbitrary third-party apps.
 * - Sets [Intent.setIdentifier] on API 29+ to prevent `PendingIntent` collisions across rooms.
 */
data class PushTapTarget(
    val roomId: String,
    val eventId: String? = null,
    val canonicalIssuer: String? = null,
    val organisationId: String? = null,
    val channelId: String? = null,
) {
    init {
        require(Dec3PushWakeupParser.validRoomId(roomId)) { "invalid roomId" }
        require(eventId == null || Dec3PushWakeupParser.validEventId(eventId)) { "invalid eventId" }
        require(canonicalIssuer == null || (canonicalIssuer.length in 1..2048 && TrustPolicy.isVisibleASCII(canonicalIssuer))) {
            "invalid canonicalIssuer"
        }
        require(organisationId == null || TrustPolicy.canonicalNonNilUUID(organisationId)) { "invalid organisationId" }
        require(channelId == null || TrustPolicy.canonicalNonNilUUID(channelId)) { "invalid channelId" }
    }

    /** Builds an explicit, HMAC-authenticated Activity intent targeting [activityClass]. */
    fun toActivityIntent(
        context: Context,
        activityClass: Class<*>,
        hmacKey: ByteArray,
    ): Intent {
        require(hmacKey.size == HMAC_KEY_BYTES) { "invalid hmac key size" }
        val tag = computeHmac(
            key = hmacKey,
            action = ACTION_OPEN_PUSH_TARGET,
            canonicalIssuer = canonicalIssuer,
            organisationId = organisationId,
            roomId = roomId,
            channelId = channelId,
            eventId = eventId,
        )
        return Intent(context, activityClass).apply {
            action = ACTION_OPEN_PUSH_TARGET
            setPackage(context.packageName)
            if (Build.VERSION.SDK_INT >= 29) {
                identifier = listOfNotNull(canonicalIssuer, organisationId, roomId).joinToString("|")
            }
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_ROOM_ID, roomId)
            if (eventId != null) putExtra(EXTRA_EVENT_ID, eventId)
            if (canonicalIssuer != null) putExtra(EXTRA_CANONICAL_ISSUER, canonicalIssuer)
            if (organisationId != null) putExtra(EXTRA_ORGANISATION_ID, organisationId)
            if (channelId != null) putExtra(EXTRA_CHANNEL_ID, channelId)
            putExtra(EXTRA_AUTH_TAG, tag)
        }
    }

    companion object {
        const val ACTION_OPEN_PUSH_TARGET: String = "io.kodera.android.action.OPEN_PUSH_TARGET"
        const val EXTRA_ROOM_ID: String = "io.kodera.android.extra.PUSH_ROOM_ID"
        const val EXTRA_EVENT_ID: String = "io.kodera.android.extra.PUSH_EVENT_ID"
        const val EXTRA_CANONICAL_ISSUER: String = "io.kodera.android.extra.PUSH_CANONICAL_ISSUER"
        const val EXTRA_ORGANISATION_ID: String = "io.kodera.android.extra.PUSH_ORGANISATION_ID"
        const val EXTRA_CHANNEL_ID: String = "io.kodera.android.extra.PUSH_CHANNEL_ID"
        const val EXTRA_AUTH_TAG: String = "io.kodera.android.extra.PUSH_AUTH_TAG"
        const val HMAC_KEY_BYTES: Int = 32
        private val HEX_64 = Regex("^[0-9a-f]{64}$")

        fun computeHmac(
            key: ByteArray,
            action: String,
            canonicalIssuer: String?,
            organisationId: String?,
            roomId: String,
            channelId: String?,
            eventId: String?,
        ): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            val fields = listOf(
                "kodera-push-tap-v1",
                action,
                canonicalIssuer.orEmpty(),
                organisationId.orEmpty(),
                roomId,
                channelId.orEmpty(),
                eventId.orEmpty(),
            )
            for (field in fields) {
                val utf8 = field.toByteArray(Charsets.UTF_8)
                mac.update((utf8.size.toString() + ":").toByteArray(Charsets.US_ASCII))
                mac.update(utf8)
                mac.update(0.toByte())
            }
            return mac.doFinal().joinToString("") { "%02x".format(it) }
        }

        /**
         * Parses, validates, and constant-time-verifies the HMAC-SHA256 authentication tag on an
         * incoming push tap [intent]. Returns `null` on wrong action, history replay, missing/wrong
         * HMAC tag, unavailable key, or any malformed field.
         */
        fun fromIntent(intent: Intent?, expectedHmacKey: ByteArray?): PushTapTarget? {
            if (intent == null || intent.action != ACTION_OPEN_PUSH_TARGET) return null
            if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
            if (expectedHmacKey == null || expectedHmacKey.size != HMAC_KEY_BYTES) return null

            val roomId = intent.getStringExtra(EXTRA_ROOM_ID)
            if (!Dec3PushWakeupParser.validRoomId(roomId)) return null
            val rawEventId = intent.getStringExtra(EXTRA_EVENT_ID)
            if (rawEventId != null && !Dec3PushWakeupParser.validEventId(rawEventId)) return null
            val rawIssuer = intent.getStringExtra(EXTRA_CANONICAL_ISSUER)
            if (rawIssuer != null && (rawIssuer.length !in 1..2048 || !TrustPolicy.isVisibleASCII(rawIssuer))) {
                return null
            }
            val rawOrgId = intent.getStringExtra(EXTRA_ORGANISATION_ID)
            if (rawOrgId != null && !TrustPolicy.canonicalNonNilUUID(rawOrgId)) return null
            val rawChannelId = intent.getStringExtra(EXTRA_CHANNEL_ID)
            if (rawChannelId != null && !TrustPolicy.canonicalNonNilUUID(rawChannelId)) return null

            val suppliedTag = intent.getStringExtra(EXTRA_AUTH_TAG)
            if (suppliedTag == null || !HEX_64.matches(suppliedTag)) return null
            val expectedTag = computeHmac(
                key = expectedHmacKey,
                action = ACTION_OPEN_PUSH_TARGET,
                canonicalIssuer = rawIssuer,
                organisationId = rawOrgId,
                roomId = checkNotNull(roomId),
                channelId = rawChannelId,
                eventId = rawEventId,
            )
            if (!MessageDigest.isEqual(
                    expectedTag.toByteArray(Charsets.US_ASCII),
                    suppliedTag.toByteArray(Charsets.US_ASCII),
                )
            ) {
                return null
            }
            return PushTapTarget(
                roomId = roomId,
                eventId = rawEventId,
                canonicalIssuer = rawIssuer,
                organisationId = rawOrgId,
                channelId = rawChannelId,
            )
        }
    }
}
