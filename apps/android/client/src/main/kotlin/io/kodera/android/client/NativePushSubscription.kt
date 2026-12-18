package io.kodera.android.client

import com.google.gson.JsonObject
import io.kodera.android.domain.DirectConversations
import io.kodera.android.domain.TrustPolicy
import java.net.URI
import java.util.Locale

/** Supported native Android push transports for Core `0.77.0` (`PUT /api/v1/push/subscriptions/{device_id}`). */
enum class NativePushTransport(val wireValue: String) {
    FCM("fcm"),
    UNIFIED_PUSH("unifiedpush");

    companion object {
        fun fromWire(raw: String): NativePushTransport? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

/**
 * Strict Core `0.77.0` native push subscription payload for Android.
 *
 * Wire JSON uses the exact key set enforced by Core `_parse_subscription_input` (HTTP 422 on any unknown key):
 * - `fcm`: `{"transport":"fcm","platform":"android","token":"...","appId":"io.kodera.app"}`
 * - `unifiedpush`: `{"transport":"unifiedpush","platform":"android","endpoint":"...","appId":"io.kodera.app"}`
 */
sealed interface NativePushSubscriptionPayload {
    val transport: NativePushTransport
    val appId: String
    /** Canonical pushkey matching what Core indexes in `pushkey_digest` and what Synapse stores in `/pushers/set`. */
    val canonicalPushkey: String

    fun toStrictJsonBytes(): ByteArray

    class Fcm(
        rawToken: String,
        rawAppId: String = NativePushValidation.DEFAULT_APP_ID,
    ) : NativePushSubscriptionPayload {
        override val transport: NativePushTransport = NativePushTransport.FCM
        override val appId: String = NativePushValidation.validateAppId(rawAppId)
            ?: throw PushWakeupException(PushWakeupError.INVALID_INPUT, "invalid-app-id")
        val token: String = NativePushValidation.validateFcmToken(rawToken)
            ?: throw PushWakeupException(PushWakeupError.INVALID_INPUT, "invalid-fcm-token")
        override val canonicalPushkey: String get() = token

        override fun toStrictJsonBytes(): ByteArray = JsonObject().apply {
            addProperty("transport", transport.wireValue)
            addProperty("platform", NativePushValidation.ANDROID_PLATFORM)
            addProperty("token", token)
            addProperty("appId", appId)
        }.toString().toByteArray(Charsets.UTF_8)

        override fun equals(other: Any?): Boolean =
            other is Fcm && token == other.token && appId == other.appId

        override fun hashCode(): Int = 31 * token.hashCode() + appId.hashCode()
        override fun toString(): String = "NativePushSubscriptionPayload.Fcm(appId=$appId, token=<redacted>)"
    }

    class UnifiedPush(
        rawEndpoint: String,
        rawAppId: String = NativePushValidation.DEFAULT_APP_ID,
    ) : NativePushSubscriptionPayload {
        override val transport: NativePushTransport = NativePushTransport.UNIFIED_PUSH
        override val appId: String = NativePushValidation.validateAppId(rawAppId)
            ?: throw PushWakeupException(PushWakeupError.INVALID_INPUT, "invalid-app-id")
        val endpoint: String = NativePushValidation.validateAndCanonicalizeUnifiedPushEndpoint(rawEndpoint)
            ?: throw PushWakeupException(PushWakeupError.INVALID_INPUT, "invalid-unifiedpush-endpoint")
        override val canonicalPushkey: String get() = endpoint

        override fun toStrictJsonBytes(): ByteArray = JsonObject().apply {
            addProperty("transport", transport.wireValue)
            addProperty("platform", NativePushValidation.ANDROID_PLATFORM)
            addProperty("endpoint", endpoint)
            addProperty("appId", appId)
        }.toString().toByteArray(Charsets.UTF_8)

        override fun equals(other: Any?): Boolean =
            other is UnifiedPush && endpoint == other.endpoint && appId == other.appId

        override fun hashCode(): Int = 31 * endpoint.hashCode() + appId.hashCode()
        override fun toString(): String = "NativePushSubscriptionPayload.UnifiedPush(appId=$appId, endpoint=<redacted>)"
    }
}

/**
 * Client-side validation & canonicalization matching Core `0.77.0` `apps/notifications/validation.py`
 * and `apps/media/outbound.py`.
 */
object NativePushValidation {
    const val DEFAULT_APP_ID: String = "io.kodera.app"
    const val ANDROID_PLATFORM: String = "android"
    const val MAX_ENDPOINT_LENGTH: Int = 2048
    const val MAX_PUSHKEY_LENGTH: Int = 2048
    /** Matrix Client-Server spec `/_matrix/client/v3/pushers/set` byte cap on `pushkey`. */
    const val MAX_MATRIX_PUSHKEY_BYTES: Int = 512
    /** Matrix Client-Server spec `/_matrix/client/v3/pushers/set` length cap on `app_id`. */
    const val MAX_MATRIX_APP_ID_LENGTH: Int = 64

    private val APP_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
    private val FCM_TOKEN_REGEX = Regex("^[!-~]{16,512}$")
    private val DNS_LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
    // ICANN/RFC 1123 TLD rule matching server `VALID_TLD_RE`: strictly alphabetic or punycode.
    // Automatically rejects dotted-decimal, octal, hex, and short IPv4 forms (`127.1`, `0177.0.0.1`, `0x7f000001`).
    private val VALID_TLD_REGEX = Regex("^(?:[a-z]{2,63}|xn--[a-z0-9-]{2,59})$")
    private val MALFORMED_PERCENT_REGEX = Regex("%(?![a-fA-F0-9]{2})")
    private val RESERVED_NON_PUBLIC_TLDS = setOf("localhost", "local", "internal", "invalid")

    fun validateAppId(raw: String?): String? {
        if (raw == null || !APP_ID_REGEX.matches(raw)) return null
        return raw
    }

    fun validateMatrixAppId(raw: String?): String? {
        val valid = validateAppId(raw) ?: return null
        return valid.takeIf { it.length <= MAX_MATRIX_APP_ID_LENGTH }
    }

    fun validateFcmToken(raw: String?): String? {
        if (raw == null || !FCM_TOKEN_REGEX.matches(raw)) return null
        return raw
    }

    fun validatePushkey(raw: String?): String? {
        if (raw == null || raw.length !in 1..MAX_PUSHKEY_LENGTH) return null
        if (raw.any { it.code < 0x20 || it.code == 0x7F }) return null
        return raw
    }

    fun validateMatrixPushkey(raw: String?): String? {
        val valid = validatePushkey(raw) ?: return null
        return valid.takeIf { it.toByteArray(Charsets.UTF_8).size in 1..MAX_MATRIX_PUSHKEY_BYTES }
    }

    /**
     * Validates a UnifiedPush endpoint against Core's SSRF & URL policy:
     * - HTTPS only, max 2048 chars, printable visible ASCII, no backslashes or malformed `%` escapes
     * - No userinfo (`@`) and no fragment (`#`)
     * - Port omitted or explicitly `443` (canonicalized by omitting `:443`)
     * - Rejects all IP literals (IPv4, IPv6, IPv4-mapped IPv6, octal/hex/short IPv4) and non-canonical hosts
     * - Requires at least 2 RFC 1123 labels and a valid alphabetic/punycode TLD (rejecting reserved local TLDs)
     * - Canonicalizes empty path to `/` so the stored pushkey matches Core's `pushkey_digest` lookup verbatim
     */
    fun validateAndCanonicalizeUnifiedPushEndpoint(raw: String?): String? {
        if (raw == null || raw.length !in 1..MAX_ENDPOINT_LENGTH) return null
        if (raw.any { it.code <= 0x20 || it.code >= 0x7F || it == '\\' }) return null
        if (MALFORMED_PERCENT_REGEX.containsMatchIn(raw)) return null
        val uri = try { URI(raw) } catch (_: Exception) { return null }
        if (uri.isOpaque) return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "https") return null
        if (uri.rawUserInfo != null || uri.rawFragment != null) return null
        val rawAuthority = uri.rawAuthority ?: return null
        if ('@' in rawAuthority || '[' in rawAuthority || ']' in rawAuthority) return null
        val port = uri.port
        if (port != -1 && port != 443) return null
        val rawHost = uri.host ?: return null
        val host = rawHost.lowercase(Locale.ROOT).removeSuffix(".")
        if (host.isEmpty() || host.length > 253 || '%' in host || ':' in host) return null
        val labels = host.split('.')
        if (labels.size < 2) return null
        if (labels.any { !DNS_LABEL_REGEX.matches(it) }) return null
        val tld = labels.last()
        if (!VALID_TLD_REGEX.matches(tld) || tld in RESERVED_NON_PUBLIC_TLDS) return null
        if (labels.size >= 2 && labels[labels.size - 2] == "home" && tld == "arpa") return null
        val rawPath = uri.rawPath.orEmpty().ifEmpty { "/" }
        if (!rawPath.startsWith("/")) return null
        val rawQuery = uri.rawQuery
        val canonical = buildString(raw.length + 1) {
            append("https://")
            append(host)
            append(rawPath)
            if (rawQuery != null) {
                append('?')
                append(rawQuery)
            }
        }
        return canonical.takeIf { it.length <= MAX_ENDPOINT_LENGTH }
    }
}

/**
 * Validated strict DEC-3 opaque push wakeup payload.
 * Never carries message plaintext, sender display names, room titles, or room aliases.
 */
data class Dec3WakeupPayload(
    val eventId: String?,
    val roomId: String?,
    val unreadCount: Int?,
    val source: Source,
) {
    enum class Source { FCM_DATA, UNIFIED_PUSH_JSON }

    /** True when this wakeup represents an alertable event/room wakeup rather than a silent badge-only tick. */
    val shouldNotifyUser: Boolean get() = eventId != null || roomId != null
}

/**
 * Strict fail-closed DEC-3 parser for Android FCM data-only maps and UnifiedPush JSON bodies.
 *
 * Any cleartext or non-allowlisted key (`sender`, `sender_display_name`, `room_name`, `room_alias`,
 * `content`, `body`, `title`, `message`, `alert`, `tweaks`, etc.), any FCM `notification` block,
 * any payload exceeding `16 KiB`, or any malformed identifier is rejected fail-closed (`null`).
 */
object Dec3PushWakeupParser {
    const val MAX_WAKEUP_BYTES: Int = 16 * 1024
    const val MAX_EVENT_ID_LENGTH: Int = 255
    const val MAX_ROOM_ID_LENGTH: Int = 255
    const val MAX_UNREAD_COUNT: Int = 1_000_000

    private val ALLOWED_FCM_KEYS = setOf("event_id", "room_id", "unread")
    private val ALLOWED_UP_ROOT_KEYS = setOf("notification")
    private val ALLOWED_UP_NOTIFICATION_KEYS = setOf("event_id", "room_id", "counts")
    private val ALLOWED_UP_COUNTS_KEYS = setOf("unread")
    private val PLAIN_UNREAD_DIGITS = Regex("^(?:0|[1-9][0-9]{0,6})$")

    fun validEventId(value: String?): Boolean {
        if (value == null || value.length !in 2..MAX_EVENT_ID_LENGTH || value[0] != '$') return false
        return value.drop(1).all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "_-.~:+/="
        }
    }

    fun validRoomId(value: String?): Boolean =
        value != null && value.length in 2..MAX_ROOM_ID_LENGTH && DirectConversations.isMatrixRoomId(value)

    /**
     * Parses a strict DEC-3 FCM data-only map (`event_id`, `room_id`, `unread`).
     * Refuses any payload accompanied by an FCM `notification` block, any unknown/cleartext key,
     * or any data map whose UTF-8 footprint exceeds 16 KiB.
     */
    fun parseFcmData(
        data: Map<String, String>,
        hasNotificationBlock: Boolean = false,
    ): Dec3WakeupPayload? {
        if (hasNotificationBlock) return null
        var totalBytes = 0
        for ((key, value) in data) {
            if (key !in ALLOWED_FCM_KEYS) return null
            totalBytes += key.toByteArray(Charsets.UTF_8).size + value.toByteArray(Charsets.UTF_8).size
            if (totalBytes > MAX_WAKEUP_BYTES) return null
        }
        val eventId = data["event_id"]?.let { raw ->
            if (!validEventId(raw)) return null
            raw
        }
        val roomId = data["room_id"]?.let { raw ->
            if (!validRoomId(raw)) return null
            raw
        }
        val unread = data["unread"]?.let { raw ->
            if (!PLAIN_UNREAD_DIGITS.matches(raw)) return null
            val parsed = raw.toIntOrNull() ?: return null
            if (parsed !in 0..MAX_UNREAD_COUNT) return null
            parsed
        }
        return Dec3WakeupPayload(
            eventId = eventId,
            roomId = roomId,
            unreadCount = unread,
            source = Dec3WakeupPayload.Source.FCM_DATA,
        )
    }

    /**
     * Parses a strict DEC-3 UnifiedPush JSON body:
     * `{"notification":{"event_id":"$...","room_id":"!...","counts":{"unread":3}}}`.
     *
     * Enforces the 16 KiB byte limit BEFORE parsing, rejects duplicate JSON keys via [StrictJson],
     * and fails closed on any non-allowlisted or cleartext key at any nesting level.
     */
    fun parseUnifiedPushBytes(rawBytes: ByteArray): Dec3WakeupPayload? {
        if (rawBytes.isEmpty() || rawBytes.size > MAX_WAKEUP_BYTES) return null
        val root = try {
            StrictJson.parse(rawBytes, MAX_WAKEUP_BYTES).objectValue()
        } catch (_: Exception) {
            return null
        }
        if (root.keys != ALLOWED_UP_ROOT_KEYS) return null
        val notification = (root["notification"] as? JsonValue.ObjectValue)?.fields ?: return null
        if (notification.keys.any { it !in ALLOWED_UP_NOTIFICATION_KEYS }) return null

        val eventId = when (val raw = notification["event_id"]) {
            null -> null
            is JsonValue.StringValue -> if (validEventId(raw.value)) raw.value else return null
            else -> return null
        }
        val roomId = when (val raw = notification["room_id"]) {
            null -> null
            is JsonValue.StringValue -> if (validRoomId(raw.value)) raw.value else return null
            else -> return null
        }
        val unread = when (val countsVal = notification["counts"]) {
            null -> null
            is JsonValue.ObjectValue -> {
                if (countsVal.fields.keys.any { it !in ALLOWED_UP_COUNTS_KEYS }) return null
                when (val rawUnread = countsVal.fields["unread"]) {
                    null -> null
                    is JsonValue.NumberValue -> {
                        val parsed = runCatching { rawUnread.integerValue() }.getOrNull() ?: return null
                        if (parsed !in 0L..MAX_UNREAD_COUNT.toLong()) return null
                        parsed.toInt()
                    }
                    else -> return null
                }
            }
            else -> return null
        }
        return Dec3WakeupPayload(
            eventId = eventId,
            roomId = roomId,
            unreadCount = unread,
            source = Dec3WakeupPayload.Source.UNIFIED_PUSH_JSON,
        )
    }
}
