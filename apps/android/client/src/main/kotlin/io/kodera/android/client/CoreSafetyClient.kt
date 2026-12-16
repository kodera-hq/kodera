package io.kodera.android.client

import com.google.gson.JsonObject
import io.kodera.android.domain.TrustPolicy
import okhttp3.Response

enum class AccountDeletionStatus { Queued, Running, RetentionPending, Completed, Failed }
enum class AbuseReportStatus { Open, Resolved, Dismissed }

data class AccountDeletionReceipt(val id: String, val status: AccountDeletionStatus)
data class AbuseReportReceipt(val id: String, val membershipId: String, val reason: String, val status: AbuseReportStatus)

sealed interface SafetyFailure {
    data object Rejected : SafetyFailure
    data object Forbidden : SafetyFailure
    data object NotFound : SafetyFailure
    data object Conflict : SafetyFailure
    data object Unavailable : SafetyFailure
    data object IdentityUnavailable : SafetyFailure
    data class Transport(val reason: TransportFailure) : SafetyFailure
    data object ProtocolViolation : SafetyFailure

    val isRetryable: Boolean get() = when (this) {
        Unavailable, IdentityUnavailable, is Transport, ProtocolViolation -> true
        Rejected, Forbidden, NotFound, Conflict -> false
    }
}

sealed interface SafetyOutcome<out T> {
    data class Accepted<T>(val receipt: T) : SafetyOutcome<T>
    data class Refused(val error: SafetyFailure) : SafetyOutcome<Nothing>
    data object SignedOut : SafetyOutcome<Nothing>
}

/** Core's account privacy and workspace reporting contracts. All calls block off the main thread.
 * The caller owns an attempt's immutable body and key, including after an ambiguous response.
 */
class CoreSafetyClient(private val requester: CoreRequester) {
    fun requestAccountDeletion(reason: String? = null, idempotencyKey: String): SafetyOutcome<AccountDeletionReceipt> {
        val trimmed = reason?.trim()
        if (!uuid(idempotencyKey) || (reason != null && !reasonIsValid(reason))) return rejected()
        val body = JsonObject().apply {
            addProperty("confirmation", "delete")
            if (trimmed != null) addProperty("reason", trimmed)
        }
        return map(requester.post(DELETIONS, body.toString().toByteArray(Charsets.UTF_8), idempotencyKey) {
            read(it, setOf(202, 200), ::deletion)
        })
    }

    fun accountDeletionStatus(requestId: String): SafetyOutcome<AccountDeletionReceipt> {
        if (!uuid(requestId)) return rejected()
        return map(requester.get("$DELETIONS/$requestId") { response ->
            read(response, setOf(200)) { body -> deletion(body).also { if (it.id != requestId) refused() } }
        })
    }

    /** membershipId must come from verified Core membership data, never a Matrix sender identifier. */
    fun reportAbuse(
        organisationId: String,
        membershipId: String,
        reason: String,
        idempotencyKey: String,
        channelId: String? = null,
        eventId: String? = null,
    ): SafetyOutcome<AbuseReportReceipt> {
        val trimmedReason = reason.trim()
        val trimmedEvent = eventId?.trim()
        if (!uuid(organisationId) || !uuid(membershipId) || !uuid(idempotencyKey) ||
            (channelId != null && !uuid(channelId)) || !reasonIsValid(reason) ||
            (eventId != null && (eventId.codePoints().anyMatch { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() } ||
                !validText(trimmedEvent!!) || trimmedEvent.isEmpty() || eventId.scalarCount() > 512))) return rejected()
        val body = JsonObject().apply {
            addProperty("membershipId", membershipId)
            if (channelId != null) addProperty("channelId", channelId)
            if (trimmedEvent != null) addProperty("eventId", trimmedEvent)
            addProperty("reason", trimmedReason)
        }
        return map(requester.post("/api/v1/organisations/$organisationId/workspace/reports",
            body.toString().toByteArray(Charsets.UTF_8), idempotencyKey) { response ->
            read(response, setOf(201, 200)) { data -> report(data).also {
                if (it.membershipId != membershipId || it.reason != trimmedReason) refused()
            } }
        })
    }

    private fun <T> read(response: Response, statuses: Set<Int>, decode: (ByteArray) -> T): SafetyOutcome<T> {
        if (response.code in statuses) {
            val body = CoreRequester.bounded(response.body.byteStream())
                ?: return SafetyOutcome.Refused(SafetyFailure.ProtocolViolation)
            return try { SafetyOutcome.Accepted(decode(body)) }
            catch (_: DiscoveryDecodingException) { SafetyOutcome.Refused(SafetyFailure.ProtocolViolation) }
        }
        return SafetyOutcome.Refused(when (response.code) {
            400, 422 -> SafetyFailure.Rejected
            403 -> SafetyFailure.Forbidden
            404 -> SafetyFailure.NotFound
            409 -> SafetyFailure.Conflict
            429, in 500..599 -> SafetyFailure.Unavailable
            else -> SafetyFailure.ProtocolViolation
        })
    }

    private fun <T> map(reply: CoreReply<SafetyOutcome<T>>): SafetyOutcome<T> = when (reply) {
        is CoreReply.Answered -> reply.value
        CoreReply.Forbidden -> SafetyOutcome.Refused(SafetyFailure.Forbidden)
        CoreReply.SignedOut -> SafetyOutcome.SignedOut
        CoreReply.IdentityUnavailable -> SafetyOutcome.Refused(SafetyFailure.IdentityUnavailable)
        CoreReply.Unsendable, CoreReply.PathRefused -> SafetyOutcome.Refused(SafetyFailure.ProtocolViolation)
        is CoreReply.Transport -> SafetyOutcome.Refused(SafetyFailure.Transport(reply.reason))
    }

    private companion object {
        const val DELETIONS = "/api/v1/me/privacy/deletions"
        fun uuid(value: String) = TrustPolicy.canonicalNonNilUUID(value)
        fun rejected() = SafetyOutcome.Refused(SafetyFailure.Rejected)
        fun validText(value: String): Boolean {
            var index = 0
            while (index < value.length) {
                val c = value[index++]
                if (Character.isHighSurrogate(c)) {
                    if (index >= value.length || !Character.isLowSurrogate(value[index++])) return false
                } else if (Character.isLowSurrogate(c)) return false
            }
            return true
        }
        fun reasonIsValid(value: String) = validText(value) && value.trim().scalarCount() in 1..500 && value.isNotBlank() &&
            value.codePoints().noneMatch {
                (Character.isISOControl(it) && it != '\n'.code && it != '\r'.code && it != '\t'.code) ||
                    Character.getType(it) == Character.FORMAT.toInt()
            }
        fun required(root: Map<String, JsonValue>, name: String) = root[name]?.stringValue() ?: refused()
        fun requiredUuid(root: Map<String, JsonValue>, name: String) = required(root, name).also { if (!uuid(it)) refused() }
        fun deletion(data: ByteArray): AccountDeletionReceipt {
            val root = StrictJson.parse(data, CoreRequester.BODY_LIMIT).objectValue()
            val id = requiredUuid(root, "id")
            if (required(root, "scope") != "account" || required(root, "kind") != "deletion") refused()
            val status = when (required(root, "status")) {
                "queued" -> AccountDeletionStatus.Queued
                "running" -> AccountDeletionStatus.Running
                "retention_pending" -> AccountDeletionStatus.RetentionPending
                "completed" -> AccountDeletionStatus.Completed
                "failed" -> AccountDeletionStatus.Failed
                else -> refused()
            }
            return AccountDeletionReceipt(id, status)
        }
        fun report(data: ByteArray): AbuseReportReceipt {
            val root = StrictJson.parse(data, CoreRequester.BODY_LIMIT).objectValue()
            val id = requiredUuid(root, "id")
            val membershipId = requiredUuid(root, "membershipId")
            val reason = required(root, "reason")
            if (reason != reason.trim() || !reasonIsValid(reason)) refused()
            val status = when (required(root, "status")) {
                "open" -> AbuseReportStatus.Open
                "resolved" -> AbuseReportStatus.Resolved
                "dismissed" -> AbuseReportStatus.Dismissed
                else -> refused()
            }
            return AbuseReportReceipt(id, membershipId, reason, status)
        }
    }
}
