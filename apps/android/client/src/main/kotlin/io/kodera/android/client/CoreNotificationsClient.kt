package io.kodera.android.client

import io.kodera.android.domain.TrustPolicy
import okhttp3.Response
import java.time.DateTimeException
import java.time.LocalDate

enum class CoreNotificationKind { Mention, Invitation, Moderation, Document, Reminder }

data class CoreNotificationItem(
    val id: String,
    val kind: CoreNotificationKind,
    val resourceId: String,
    val createdAt: String,
    val readAt: String?,
) {
    val isUnread: Boolean get() = readAt == null
}

data class CoreNotificationPage(val items: List<CoreNotificationItem>, val nextCursor: String?, val hasMore: Boolean)

sealed interface NotificationsFailure {
    data object Rejected : NotificationsFailure
    data object Forbidden : NotificationsFailure
    data object NotFound : NotificationsFailure
    data object Conflict : NotificationsFailure
    data object Unavailable : NotificationsFailure
    data object IdentityUnavailable : NotificationsFailure
    data class Transport(val reason: TransportFailure) : NotificationsFailure
    data object ProtocolViolation : NotificationsFailure

    val isRetryable: Boolean get() = this == Unavailable || this == IdentityUnavailable || this is Transport
}

sealed interface NotificationsOutcome<out T> {
    data class Accepted<T>(val value: T) : NotificationsOutcome<T>
    data class Refused(val failure: NotificationsFailure) : NotificationsOutcome<Nothing>
    data object SignedOut : NotificationsOutcome<Nothing>
}

/** Current-member inbox only. Blocks on the session's shared requester; call off the main thread. */
class CoreNotificationsClient(private val requester: CoreRequester) {
    fun listNotifications(limit: Int = 50, cursor: String? = null): NotificationsOutcome<CoreNotificationPage> {
        if (limit !in 1..200 || (cursor != null && !validCursor(cursor))) return NotificationsOutcome.Refused(NotificationsFailure.Rejected)
        val query = listOf("limit" to limit.toString()) + if (cursor == null) emptyList() else listOf("cursor" to cursor)
        return outcome(requester.get("/api/v1/notifications", query) { response ->
            if (response.code != 200) return@get NotificationsOutcome.Refused(statusFailure(response.code))
            decodeResponse(response) { NotificationsOutcome.Accepted(decode(it)) }
        })
    }

    /** The caller keeps this key and ordered ID batch across retries of the same intention. */
    fun markNotificationsRead(ids: List<String>, idempotencyKey: String): NotificationsOutcome<Unit> {
        val batch = ids.toList()
        if (batch.size !in 1..200 || batch.distinct().size != batch.size ||
            !batch.all(TrustPolicy::canonicalNonNilUUID) || !TrustPolicy.canonicalNonNilUUID(idempotencyKey)) {
            return NotificationsOutcome.Refused(NotificationsFailure.Rejected)
        }
        // Validated UUIDs need no JSON escaping. Build once, before the requester's refresh/replay loop.
        val body = batch.joinToString(prefix = "{\"ids\":[", postfix = "]}", separator = ",") { "\"$it\"" }.toByteArray(Charsets.UTF_8)
        return outcome(requester.post("/api/v1/notifications/read", body, idempotencyKey) { response ->
            if (response.code != 200 && response.code != 204) return@post NotificationsOutcome.Refused(statusFailure(response.code))
            decodeResponse(response) { bytes ->
                decodeReadBody(response.code, bytes)
                NotificationsOutcome.Accepted(Unit)
            }
        })
    }

    private fun <T> decodeResponse(response: Response, read: (ByteArray) -> NotificationsOutcome<T>): NotificationsOutcome<T> {
        val bytes = CoreRequester.bounded(response.body.byteStream())
            ?: return NotificationsOutcome.Refused(NotificationsFailure.ProtocolViolation)
        return try { read(bytes) }
        catch (_: DiscoveryDecodingException) { NotificationsOutcome.Refused(NotificationsFailure.ProtocolViolation) }
    }

    private fun <T> outcome(reply: CoreReply<NotificationsOutcome<T>>): NotificationsOutcome<T> = when (reply) {
        is CoreReply.Answered -> reply.value
        CoreReply.Forbidden -> NotificationsOutcome.Refused(NotificationsFailure.Forbidden)
        CoreReply.SignedOut -> NotificationsOutcome.SignedOut
        CoreReply.IdentityUnavailable -> NotificationsOutcome.Refused(NotificationsFailure.IdentityUnavailable)
        CoreReply.Unsendable, CoreReply.PathRefused -> NotificationsOutcome.Refused(NotificationsFailure.ProtocolViolation)
        is CoreReply.Transport -> NotificationsOutcome.Refused(NotificationsFailure.Transport(reply.reason))
    }

    internal companion object {
        private val cursorPattern = Regex("[A-Za-z0-9._~:-]+")
        private val timestamp = Regex("([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})(?:\\.[0-9]+)?(Z|[+-]([0-9]{2}):([0-9]{2}))")

        fun decodeReadBody(code: Int, bytes: ByteArray) {
            if (code !in listOf(200, 204) || bytes.size > CoreRequester.BODY_LIMIT || (code == 204 && bytes.isNotEmpty())) refused()
            if (code == 200 && bytes.isNotEmpty()) StrictJson.parse(bytes, CoreRequester.BODY_LIMIT)
        }

        fun validCursor(value: String): Boolean = value.toByteArray(Charsets.UTF_8).size in 1..512 && cursorPattern.matches(value)

        private fun validTimestamp(value: String): Boolean {
            val parts = timestamp.matchEntire(value)?.groupValues ?: return false
            return try {
                LocalDate.of(parts[1].toInt(), parts[2].toInt(), parts[3].toInt())
                parts[1].toInt() > 0 && parts[4].toInt() in 0..23 && parts[5].toInt() in 0..59 && parts[6].toInt() in 0..59 &&
                    (parts[7] == "Z" || (parts[8].toInt() in 0..23 && parts[9].toInt() in 0..59))
            } catch (_: DateTimeException) { false }
        }

        fun decode(bytes: ByteArray): CoreNotificationPage {
            val root = StrictJson.parse(bytes, CoreRequester.BODY_LIMIT).objectValue()
            val entries = root["data"]?.arrayValue() ?: refused()
            val more = (root["has_more"] as? JsonValue.BooleanValue)?.value ?: refused()
            val cursor = when (val value = root["next_cursor"] ?: refused()) {
                JsonValue.NullValue -> null
                else -> value.stringValue().also { if (!validCursor(it)) refused() }
            }
            val items = entries.mapNotNull { entry ->
                val item = entry.objectValue()
                val id = item["id"]?.stringValue() ?: refused()
                val resourceId = item["resourceId"]?.stringValue() ?: refused()
                val kind = item["kind"]?.stringValue() ?: refused()
                val createdAt = item["createdAt"]?.stringValue() ?: refused()
                val readAt = item["readAt"]?.takeUnless { it == JsonValue.NullValue }?.stringValue()
                if (!TrustPolicy.canonicalNonNilUUID(id) || !TrustPolicy.canonicalNonNilUUID(resourceId) || kind.isEmpty() ||
                    !validTimestamp(createdAt) || (readAt != null && !validTimestamp(readAt))) refused()
                val knownKind = when (kind) {
                    "mention" -> CoreNotificationKind.Mention
                    "invitation" -> CoreNotificationKind.Invitation
                    "moderation" -> CoreNotificationKind.Moderation
                    "document" -> CoreNotificationKind.Document
                    "reminder" -> CoreNotificationKind.Reminder
                    else -> return@mapNotNull null
                }
                CoreNotificationItem(id, knownKind, resourceId, createdAt, readAt)
            }
            return CoreNotificationPage(immutableCopy(items), cursor, more)
        }

        private fun statusFailure(code: Int): NotificationsFailure = when (code) {
            400, 422 -> NotificationsFailure.Rejected
            403 -> NotificationsFailure.Forbidden
            404 -> NotificationsFailure.NotFound
            409 -> NotificationsFailure.Conflict
            429, in 500..599 -> NotificationsFailure.Unavailable
            else -> NotificationsFailure.ProtocolViolation
        }
    }
}
