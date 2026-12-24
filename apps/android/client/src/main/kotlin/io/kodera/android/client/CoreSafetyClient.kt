package io.kodera.android.client

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.kodera.android.domain.TrustPolicy
import okhttp3.Response

enum class AccountDeletionStatus { Queued, Running, RetentionPending, Completed, Failed }
enum class AbuseReportStatus { Open, Resolved, Dismissed }

data class AccountDeletionReceipt(val id: String, val status: AccountDeletionStatus)
data class AbuseReportReceipt(val id: String, val membershipId: String, val reason: String, val status: AbuseReportStatus)

/** One member the signed-in person has blocked. [matrixUserId] is null until Core knows their messaging identity. */
data class BlockedMemberRecord(
    val id: String,
    val membershipId: String,
    val matrixUserId: String?,
    val createdAt: String,
)

data class BlockedMembersPage(val items: List<BlockedMemberRecord>, val hasMore: Boolean, val nextCursor: String?)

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

    /** Resolves Matrix sender IDs in a visible channel to verified Core membership UUIDs. Not idempotent. */
    fun resolveReportSenders(
        organisationId: String,
        channelId: String,
        matrixUserIds: List<String>,
    ): SafetyOutcome<Map<String, String>> {
        if (!uuid(organisationId) || !uuid(channelId) || matrixUserIds.isEmpty()) return rejected()
        val unique = LinkedHashSet<String>(minOf(matrixUserIds.size, MAX_RESOLVE_REPORT_SENDERS_BATCH_SIZE))
        for (userId in matrixUserIds) {
            if (!isValidMatrixUserId(userId)) return rejected()
            unique.add(userId)
            if (unique.size > MAX_RESOLVE_REPORT_SENDERS_BATCH_SIZE) return rejected()
        }
        val body = JsonObject().apply {
            addProperty("channelId", channelId)
            add("matrixUserIds", JsonArray().apply { unique.forEach(::add) })
        }
        return map(
            requester.post(
                "/api/v1/organisations/$organisationId/workspace/reports/resolve-senders",
                body.toString().toByteArray(Charsets.UTF_8),
            ) { response ->
                read(response, setOf(200)) { data -> resolvedSenders(data, channelId, unique) }
            },
        )
    }

    /** One page of the members this person has blocked in the organisation, exactly as Core ordered them. */
    fun listBlockedMembers(
        organisationId: String,
        cursor: String? = null,
        limit: Int = DEFAULT_BLOCKS_PAGE_SIZE,
    ): SafetyOutcome<BlockedMembersPage> {
        if (!uuid(organisationId) || limit !in 1..MAX_BLOCKS_PAGE_SIZE ||
            (cursor != null && !CoreNotificationsClient.validCursor(cursor))) return rejected()
        val query = listOf("limit" to limit.toString()) + if (cursor == null) emptyList() else listOf("cursor" to cursor)
        return map(requester.get(blocksPath(organisationId), query) { response ->
            read(response, setOf(200)) { data -> blockedPage(data, limit) }
        })
    }

    /** membershipId must come from verified Core membership data. A replay or an existing block answers the same record. */
    fun blockMember(
        organisationId: String,
        membershipId: String,
        idempotencyKey: String,
    ): SafetyOutcome<BlockedMemberRecord> {
        if (!uuid(organisationId) || !uuid(membershipId) || !uuid(idempotencyKey)) return rejected()
        val body = JsonObject().apply { addProperty("membershipId", membershipId) }
        return map(requester.post(blocksPath(organisationId), body.toString().toByteArray(Charsets.UTF_8), idempotencyKey) { response ->
            read(response, setOf(201, 200)) { data ->
                blockedRecord(StrictJson.parse(data, CoreRequester.BODY_LIMIT)).also {
                    if (it.membershipId != membershipId) refused()
                }
            }
        })
    }

    /** NotFound means the member was not blocked; the caller decides whether that already satisfies the intention. */
    fun unblockMember(organisationId: String, membershipId: String): SafetyOutcome<Unit> {
        if (!uuid(organisationId) || !uuid(membershipId)) return rejected()
        return map(requester.delete("${blocksPath(organisationId)}/$membershipId") { response ->
            read(response, setOf(204)) { data -> if (data.isNotEmpty()) refused() }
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

    companion object {
        const val MAX_RESOLVE_REPORT_SENDERS_BATCH_SIZE = 50
        const val DEFAULT_BLOCKS_PAGE_SIZE = 50
        const val MAX_BLOCKS_PAGE_SIZE = 200
        private const val DELETIONS = "/api/v1/me/privacy/deletions"
        private val BLOCK_FIELDS = setOf("id", "membershipId", "matrixUserId", "createdAt")
        private fun blocksPath(organisationId: String) = "/api/v1/organisations/$organisationId/workspace/blocks"

        fun isValidMatrixUserId(value: String): Boolean {
            if (value.length !in 4..255 || !value.startsWith("@")) return false
            val colon = value.indexOf(':')
            if (colon <= 1 || colon >= value.length - 1) return false
            return value.all { it.code in 0x21..0x7E }
        }

        private fun uuid(value: String) = TrustPolicy.canonicalNonNilUUID(value)
        private fun rejected() = SafetyOutcome.Refused(SafetyFailure.Rejected)
        private fun validText(value: String): Boolean {
            var index = 0
            while (index < value.length) {
                val c = value[index++]
                if (Character.isHighSurrogate(c)) {
                    if (index >= value.length || !Character.isLowSurrogate(value[index++])) return false
                } else if (Character.isLowSurrogate(c)) return false
            }
            return true
        }
        private fun reasonIsValid(value: String) = validText(value) && value.trim().scalarCount() in 1..500 && value.isNotBlank() &&
            value.codePoints().noneMatch {
                (Character.isISOControl(it) && it != '\n'.code && it != '\r'.code && it != '\t'.code) ||
                    Character.getType(it) == Character.FORMAT.toInt()
            }
        private fun required(root: Map<String, JsonValue>, name: String) = root[name]?.stringValue() ?: refused()
        private fun requiredUuid(root: Map<String, JsonValue>, name: String) = required(root, name).also { if (!uuid(it)) refused() }
        private fun deletion(data: ByteArray): AccountDeletionReceipt {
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
        private fun report(data: ByteArray): AbuseReportReceipt {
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
        private fun blockedRecord(value: JsonValue): BlockedMemberRecord {
            val root = value.objectValue()
            // The contract closes this record to exactly these four fields: none missing, none unknown.
            if (root.size != 4 || root.keys != BLOCK_FIELDS) refused()
            val id = requiredUuid(root, "id")
            val membershipId = requiredUuid(root, "membershipId")
            val matrixUserId = when (val sender = root["matrixUserId"] ?: refused()) {
                JsonValue.NullValue -> null
                else -> sender.stringValue().also { if (!isValidMatrixUserId(it)) refused() }
            }
            val createdAt = required(root, "createdAt").also { if (!CoreNotificationsClient.validTimestamp(it)) refused() }
            return BlockedMemberRecord(id, membershipId, matrixUserId, createdAt)
        }
        private fun blockedPage(data: ByteArray, limit: Int): BlockedMembersPage {
            val root = StrictJson.parse(data, CoreRequester.BODY_LIMIT).objectValue()
            val items = (root["data"]?.arrayValue() ?: refused()).map(::blockedRecord)
            if (items.size > limit || items.distinctBy { it.membershipId }.size != items.size) refused()
            val hasMore = root["has_more"]?.booleanValue() ?: refused()
            val nextCursor = when (val value = root["next_cursor"] ?: refused()) {
                JsonValue.NullValue -> null
                else -> value.stringValue().also { if (!CoreNotificationsClient.validCursor(it)) refused() }
            }
            // A page that promises more without saying where, or the reverse, cannot be read as a complete list.
            if (hasMore != (nextCursor != null)) refused()
            return BlockedMembersPage(immutableCopy(items), hasMore, nextCursor)
        }
        private fun resolvedSenders(
            data: ByteArray,
            expectedChannelId: String,
            requestedSenders: Set<String>,
        ): Map<String, String> {
            val root = StrictJson.parse(data, CoreRequester.BODY_LIMIT).objectValue()
            if (root.size != 2) refused()
            val channelId = requiredUuid(root, "channelId")
            if (channelId != expectedChannelId) refused()
            val members = root["members"]?.objectValue() ?: refused()
            if (members.size > requestedSenders.size) refused()
            val resolved = LinkedHashMap<String, String>(members.size)
            for ((sender, value) in members) {
                if (!isValidMatrixUserId(sender) || !requestedSenders.contains(sender)) refused()
                val membershipId = value.stringValue()
                if (!uuid(membershipId)) refused()
                resolved[sender] = membershipId
            }
            return resolved
        }
    }
}
