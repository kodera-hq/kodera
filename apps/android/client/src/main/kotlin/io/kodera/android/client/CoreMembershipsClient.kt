package io.kodera.android.client

import io.kodera.android.domain.TrustPolicy
import okhttp3.Response

/** One member entry from Core's organisation memberships directory. */
data class WorkspaceMemberDirectoryEntry(
    val id: String,
    val organisationId: String,
    val displayName: String?,
    val role: String,
    val state: String,
    val email: String? = null,
)

/** One paginated page of organisation memberships. */
data class WorkspaceMembershipsPage(
    val members: List<WorkspaceMemberDirectoryEntry>,
    val hasMore: Boolean,
    val nextCursor: String?,
)

sealed interface MembershipsFailure {
    data object ProtocolViolation : MembershipsFailure
    data object Forbidden : MembershipsFailure
    data object NotFound : MembershipsFailure
    data object ServiceUnavailable : MembershipsFailure
    data object IdentityUnavailable : MembershipsFailure
    data class Transport(val reason: TransportFailure) : MembershipsFailure
}

sealed interface MembershipsOutcome {
    data class Loaded(val page: WorkspaceMembershipsPage) : MembershipsOutcome
    data object SignedOut : MembershipsOutcome
    data class Unavailable(val failure: MembershipsFailure) : MembershipsOutcome
}

/**
 * Uncached Core memberships directory client (`GET /api/v1/organisations/{org}/memberships`).
 * Blocks off the main thread; respects Core's directory privacy projection (email may be omitted).
 */
class CoreMembershipsClient(private val requester: CoreRequester) {
    fun fetch(
        organisationId: String,
        cursor: String? = null,
        limit: Int = 50,
    ): MembershipsOutcome {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId) || limit !in 1..200) {
            return unavailable(MembershipsFailure.ProtocolViolation)
        }
        val query = buildList {
            add("limit" to limit.toString())
            if (!cursor.isNullOrEmpty()) add("cursor" to cursor)
        }
        return when (val reply = requester.get("/api/v1/organisations/$organisationId/memberships", query) { read(it, organisationId) }) {
            is CoreReply.Answered -> reply.value
            CoreReply.Forbidden -> unavailable(MembershipsFailure.Forbidden)
            CoreReply.SignedOut -> MembershipsOutcome.SignedOut
            CoreReply.IdentityUnavailable -> unavailable(MembershipsFailure.IdentityUnavailable)
            CoreReply.Unsendable, CoreReply.PathRefused -> unavailable(MembershipsFailure.ProtocolViolation)
            is CoreReply.Transport -> unavailable(MembershipsFailure.Transport(reply.reason))
        }
    }

    private fun read(response: Response, organisationId: String): MembershipsOutcome = when (response.code) {
        200 -> {
            val body = CoreRequester.bounded(response.body.byteStream())
            if (body == null) unavailable(MembershipsFailure.ProtocolViolation)
            else try {
                MembershipsOutcome.Loaded(decode(body, organisationId))
            } catch (_: DiscoveryDecodingException) {
                unavailable(MembershipsFailure.ProtocolViolation)
            }
        }
        404 -> unavailable(MembershipsFailure.NotFound)
        429, in 500..599 -> unavailable(MembershipsFailure.ServiceUnavailable)
        else -> unavailable(MembershipsFailure.ProtocolViolation)
    }

    internal companion object {
        private fun unavailable(failure: MembershipsFailure) = MembershipsOutcome.Unavailable(failure)

        fun decode(data: ByteArray, expectedOrganisationId: String): WorkspaceMembershipsPage {
            val root = StrictJson.parse(data, CoreRequester.BODY_LIMIT).objectValue()
            val rawData = root["data"]?.arrayValue() ?: refused()
            val hasMore = (root["has_more"] as? JsonValue.BooleanValue)?.value ?: false
            val nextCursor = when (val raw = root["next_cursor"]) {
                null, JsonValue.NullValue -> null
                is JsonValue.StringValue -> raw.value.takeIf { it.isNotEmpty() && it.length <= 512 } ?: refused()
                else -> refused()
            }
            val members = rawData.map { entry ->
                val obj = entry.objectValue()
                val id = obj["id"]?.stringValue()?.takeIf(TrustPolicy::canonicalNonNilUUID) ?: refused()
                val orgId = obj["organisation_id"]?.stringValue()?.takeIf { it == expectedOrganisationId } ?: refused()
                val displayName = when (val rawName = obj["display_name"]) {
                    null, JsonValue.NullValue -> null
                    is JsonValue.StringValue -> rawName.value.takeIf { it.scalarCount() <= 200 } ?: refused()
                    else -> refused()
                }
                val role = obj["role"]?.stringValue()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: refused()
                val state = obj["state"]?.stringValue()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: refused()
                val email = when (val rawEmail = obj["email"]) {
                    null, JsonValue.NullValue -> null
                    is JsonValue.StringValue -> rawEmail.value.takeIf { it.length <= 320 } ?: refused()
                    else -> refused()
                }
                WorkspaceMemberDirectoryEntry(
                    id = id,
                    organisationId = orgId,
                    displayName = displayName,
                    role = role,
                    state = state,
                    email = email,
                )
            }
            return WorkspaceMembershipsPage(
                members = immutableCopy(members),
                hasMore = hasMore,
                nextCursor = nextCursor,
            )
        }
    }
}
