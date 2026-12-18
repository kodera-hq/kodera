package io.kodera.android.client

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.domain.TrustPolicy
import io.kodera.android.domain.UuidV7Identifier
import okhttp3.Response

data class WorkspaceInviteLinkCreator(
    val membershipId: String,
    val displayName: String?,
)

/** One server-issued workspace invite link record. */
data class WorkspaceInviteLink(
    val id: String,
    val expiresAt: String,
    val maxUses: Int,
    val usesCount: Int,
    val revokedAt: String?,
    val channelId: String?,
    val role: String,
    val createdBy: WorkspaceInviteLinkCreator? = null,
    val autoRoleIds: List<String> = emptyList(),
    val shareUrl: String? = null,
)

data class WorkspaceInviteLinksPage(
    val links: List<WorkspaceInviteLink>,
    val hasMore: Boolean,
    val nextCursor: String?,
)

/** Response from `POST /api/v1/organisations/{org}/workspace/invite-links`. */
data class CreatedWorkspaceInviteLink(
    val link: WorkspaceInviteLink,
    val code: String,
    val shareUrl: String? = null,
) {
    /** Server-issued HTTPS share link when provided by Core; `null` when only an opaque code was returned. */
    val resolvedShareUrl: String? get() = shareUrl ?: link.shareUrl
}

data class WorkspaceInvitePreview(
    val organisationId: String,
    val organisationName: String,
    val role: String,
    val expiresAt: String,
)

data class WorkspaceInviteRedemption(
    val organisationId: String,
    val membershipId: String,
)

data class OrgInvitation(
    val id: String,
    val organisationId: String,
    val email: String,
    val role: String,
    val state: String,
    val expiresAt: String?,
    val acceptedAt: String?,
    val lastSentAt: String?,
    val createdAt: String?,
    val sentCount: Int? = null,
)

data class OrgInvitationsPage(
    val invitations: List<OrgInvitation>,
    val hasMore: Boolean,
    val nextCursor: String?,
)

data class OrgInvitationDraft(
    val email: String,
    val role: String = "org_member",
    val displayName: String? = null,
)

data class OrgInvitationBatchItem(
    val email: String,
    val outcome: String,
    val invitation: OrgInvitation?,
    val detail: String?,
)

data class OrgInvitationBatchResult(
    val created: Int,
    val skipped: Int,
    val failed: Int,
    val results: List<OrgInvitationBatchItem>,
)

data class OrgInvitationPreview(
    val organisationName: String,
    val inviterDisplayName: String?,
    val role: String,
    val expiresAt: String?,
)

data class AcceptedOrgMembership(
    val id: String,
    val organisationId: String,
    val role: String,
    val state: String,
    val displayName: String?,
)

sealed interface InvitationsFailure {
    data object InvalidInput : InvitationsFailure
    data object ProtocolViolation : InvitationsFailure
    data object Forbidden : InvitationsFailure
    data object NotFound : InvitationsFailure
    data object Conflict : InvitationsFailure
    data object Gone : InvitationsFailure
    data object RateLimited : InvitationsFailure
    data object ServiceUnavailable : InvitationsFailure
    data object IdentityUnavailable : InvitationsFailure
    data class Transport(val reason: TransportFailure) : InvitationsFailure
}

sealed interface InvitationsOutcome<out T> {
    data class Success<T>(val value: T) : InvitationsOutcome<T>
    data object SignedOut : InvitationsOutcome<Nothing>
    data class Unavailable(val failure: InvitationsFailure) : InvitationsOutcome<Nothing>
}

/**
 * Production Core invitations client covering both:
 * - Workspace invite links (`/workspace/invite-links`, `/workspace-invites/{preview,redeem}`)
 * - Organisation email invitations (`/organisations/{org}/invitations`, `/invitations/...`)
 *
 * Never constructs invite URLs on client-guessed origins; surfaces only server-issued codes/URLs.
 */
class CoreInvitationsClient(
    private val requester: CoreRequester,
    private val loopback: LoopbackPolicy = LoopbackPolicy.REFUSE,
) {
    fun listInviteLinks(
        organisationId: String,
        cursor: String? = null,
        limit: Int = 50,
    ): InvitationsOutcome<WorkspaceInviteLinksPage> {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId) || limit !in 1..200) {
            return fail(InvitationsFailure.InvalidInput)
        }
        val query = buildList {
            add("limit" to limit.toString())
            if (!cursor.isNullOrEmpty()) add("cursor" to cursor)
        }
        return unwrap(
            requester.get("/api/v1/organisations/$organisationId/workspace/invite-links", query) { resp ->
                readJson(resp, setOf(200)) { bytes -> decodeInviteLinksPage(bytes, loopback) }
            }
        )
    }

    fun createInviteLink(
        organisationId: String,
        expiresAt: String,
        maxUses: Int,
        role: String = "org_member",
        channelId: String? = null,
        autoRoleIds: List<String> = emptyList(),
        idempotencyKey: String = UuidV7Identifier.mint().toString(),
    ): InvitationsOutcome<CreatedWorkspaceInviteLink> {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId) ||
            expiresAt.isBlank() || expiresAt.length > 64 ||
            maxUses !in 1..10_000 ||
            role !in setOf("org_member", "moderator") ||
            (channelId != null && !TrustPolicy.canonicalNonNilUUID(channelId)) ||
            autoRoleIds.any { !TrustPolicy.canonicalNonNilUUID(it) } ||
            !TrustPolicy.canonicalNonNilUUID(idempotencyKey)
        ) {
            return fail(InvitationsFailure.InvalidInput)
        }
        val body = JsonObject().apply {
            addProperty("expiresAt", expiresAt)
            addProperty("maxUses", maxUses)
            addProperty("role", role)
            if (channelId != null) addProperty("channelId", channelId)
            if (autoRoleIds.isNotEmpty()) {
                add("auto_role_ids", JsonArray().apply { autoRoleIds.forEach(::add) })
            }
        }.toString().toByteArray(Charsets.UTF_8)
        return unwrap(
            requester.post(
                path = "/api/v1/organisations/$organisationId/workspace/invite-links",
                jsonBody = body,
                idempotencyKey = idempotencyKey,
            ) { resp ->
                readJson(resp, setOf(201)) { bytes -> decodeCreatedInviteLink(bytes, loopback) }
            }
        )
    }

    fun revokeInviteLink(
        organisationId: String,
        inviteLinkId: String,
    ): InvitationsOutcome<Unit> {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId) || !TrustPolicy.canonicalNonNilUUID(inviteLinkId)) {
            return fail(InvitationsFailure.InvalidInput)
        }
        return unwrap(
            requester.delete("/api/v1/organisations/$organisationId/workspace/invite-links/$inviteLinkId") { resp ->
                readEmpty(resp, setOf(204, 200))
            }
        )
    }

    fun previewWorkspaceInvite(
        code: String,
        idempotencyKey: String = UuidV7Identifier.mint().toString(),
    ): InvitationsOutcome<WorkspaceInvitePreview> {
        if (!isValidInviteCode(code) || !TrustPolicy.canonicalNonNilUUID(idempotencyKey)) {
            return fail(InvitationsFailure.InvalidInput)
        }
        val body = JsonObject().apply { addProperty("code", code) }.toString().toByteArray(Charsets.UTF_8)
        return unwrap(
            requester.post("/api/v1/workspace-invites/preview", body, idempotencyKey) { resp ->
                readJson(resp, setOf(200), ::decodeWorkspaceInvitePreview)
            }
        )
    }

    fun redeemWorkspaceInvite(
        code: String,
        idempotencyKey: String = UuidV7Identifier.mint().toString(),
    ): InvitationsOutcome<WorkspaceInviteRedemption> {
        if (!isValidInviteCode(code) || !TrustPolicy.canonicalNonNilUUID(idempotencyKey)) {
            return fail(InvitationsFailure.InvalidInput)
        }
        val body = JsonObject().apply { addProperty("code", code) }.toString().toByteArray(Charsets.UTF_8)
        return unwrap(
            requester.post("/api/v1/workspace-invites/redeem", body, idempotencyKey) { resp ->
                readJson(resp, setOf(200), ::decodeWorkspaceInviteRedemption)
            }
        )
    }

    fun listOrgInvitations(
        organisationId: String,
        cursor: String? = null,
        limit: Int = 50,
    ): InvitationsOutcome<OrgInvitationsPage> {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId) || limit !in 1..200) {
            return fail(InvitationsFailure.InvalidInput)
        }
        val query = buildList {
            add("limit" to limit.toString())
            if (!cursor.isNullOrEmpty()) add("cursor" to cursor)
        }
        return unwrap(
            requester.get("/api/v1/organisations/$organisationId/invitations", query) { resp ->
                readJson(resp, setOf(200), ::decodeOrgInvitationsPage)
            }
        )
    }

    fun createOrgInvitation(
        organisationId: String,
        invitations: List<OrgInvitationDraft>,
        sendEmail: Boolean = true,
        locale: String? = null,
        idempotencyKey: String = UuidV7Identifier.mint().toString(),
    ): InvitationsOutcome<OrgInvitationBatchResult> {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId) ||
            invitations.isEmpty() || invitations.size > 50 ||
            (locale != null && locale !in setOf("en", "fr")) ||
            !TrustPolicy.canonicalNonNilUUID(idempotencyKey)
        ) {
            return fail(InvitationsFailure.InvalidInput)
        }
        val arr = JsonArray()
        for (draft in invitations) {
            val email = draft.email.trim()
            if (email.isEmpty() || email.length > 320 || '@' !in email ||
                draft.role !in setOf("org_member", "org_admin")
            ) {
                return fail(InvitationsFailure.InvalidInput)
            }
            arr.add(
                JsonObject().apply {
                    addProperty("email", email)
                    addProperty("role", draft.role)
                    if (!draft.displayName.isNullOrBlank()) {
                        addProperty("display_name", draft.displayName.trim())
                    }
                }
            )
        }
        val body = JsonObject().apply {
            add("invitations", arr)
            addProperty("send_email", sendEmail)
            if (locale != null) addProperty("locale", locale)
        }.toString().toByteArray(Charsets.UTF_8)
        return unwrap(
            requester.post("/api/v1/organisations/$organisationId/invitations", body, idempotencyKey) { resp ->
                readJson(resp, setOf(201, 200), ::decodeOrgInvitationBatch)
            }
        )
    }

    fun revokeOrgInvitation(invitationId: String): InvitationsOutcome<Unit> {
        if (!TrustPolicy.canonicalNonNilUUID(invitationId)) {
            return fail(InvitationsFailure.InvalidInput)
        }
        return unwrap(
            requester.delete("/api/v1/invitations/$invitationId") { resp ->
                readEmpty(resp, setOf(204, 200))
            }
        )
    }

    fun resendOrgInvitation(
        invitationId: String,
        idempotencyKey: String = UuidV7Identifier.mint().toString(),
    ): InvitationsOutcome<OrgInvitation> {
        if (!TrustPolicy.canonicalNonNilUUID(invitationId) || !TrustPolicy.canonicalNonNilUUID(idempotencyKey)) {
            return fail(InvitationsFailure.InvalidInput)
        }
        return unwrap(
            requester.post("/api/v1/invitations/$invitationId/actions/resend", "{}".toByteArray(Charsets.UTF_8), idempotencyKey) { resp ->
                readJson(resp, setOf(200)) { bytes ->
                    decodeOrgInvitation(StrictJson.parse(bytes, CoreRequester.BODY_LIMIT).objectValue())
                }
            }
        )
    }

    fun previewOrgInvitation(token: String): InvitationsOutcome<OrgInvitationPreview> {
        if (!isValidOrgInviteToken(token)) {
            return fail(InvitationsFailure.InvalidInput)
        }
        val body = JsonObject().apply { addProperty("token", token) }.toString().toByteArray(Charsets.UTF_8)
        return unwrap(
            requester.post("/api/v1/invitations/preview", body) { resp ->
                readJson(resp, setOf(200), ::decodeOrgInvitationPreview)
            }
        )
    }

    fun acceptOrgInvitation(
        token: String,
        displayName: String? = null,
        idempotencyKey: String = UuidV7Identifier.mint().toString(),
    ): InvitationsOutcome<AcceptedOrgMembership> {
        if (!isValidOrgInviteToken(token) || !TrustPolicy.canonicalNonNilUUID(idempotencyKey)) {
            return fail(InvitationsFailure.InvalidInput)
        }
        val body = JsonObject().apply {
            addProperty("token", token)
            if (!displayName.isNullOrBlank()) addProperty("display_name", displayName.trim())
        }.toString().toByteArray(Charsets.UTF_8)
        return unwrap(
            requester.post("/api/v1/invitations/accept", body, idempotencyKey) { resp ->
                readJson(resp, setOf(200), ::decodeAcceptedOrgMembership)
            }
        )
    }

    private fun <T> unwrap(reply: CoreReply<InvitationsOutcome<T>>): InvitationsOutcome<T> = when (reply) {
        is CoreReply.Answered -> reply.value
        CoreReply.Forbidden -> fail(InvitationsFailure.Forbidden)
        CoreReply.SignedOut -> InvitationsOutcome.SignedOut
        CoreReply.IdentityUnavailable -> fail(InvitationsFailure.IdentityUnavailable)
        CoreReply.Unsendable, CoreReply.PathRefused -> fail(InvitationsFailure.ProtocolViolation)
        is CoreReply.Transport -> fail(InvitationsFailure.Transport(reply.reason))
    }

    private fun <T> readJson(
        response: Response,
        expectedCodes: Set<Int>,
        decode: (ByteArray) -> T,
    ): InvitationsOutcome<T> = when (response.code) {
        in expectedCodes -> {
            val bytes = CoreRequester.bounded(response.body.byteStream())
            if (bytes == null) fail(InvitationsFailure.ProtocolViolation)
            else try {
                InvitationsOutcome.Success(decode(bytes))
            } catch (_: DiscoveryDecodingException) {
                fail(InvitationsFailure.ProtocolViolation)
            }
        }
        400, 422 -> fail(InvitationsFailure.InvalidInput)
        404 -> fail(InvitationsFailure.NotFound)
        409 -> fail(InvitationsFailure.Conflict)
        410 -> fail(InvitationsFailure.Gone)
        429 -> fail(InvitationsFailure.RateLimited)
        in 500..599 -> fail(InvitationsFailure.ServiceUnavailable)
        else -> fail(InvitationsFailure.ProtocolViolation)
    }

    private fun readEmpty(response: Response, expectedCodes: Set<Int>): InvitationsOutcome<Unit> = when (response.code) {
        in expectedCodes -> InvitationsOutcome.Success(Unit)
        400, 422 -> fail(InvitationsFailure.InvalidInput)
        404 -> fail(InvitationsFailure.NotFound)
        409 -> fail(InvitationsFailure.Conflict)
        410 -> fail(InvitationsFailure.Gone)
        429 -> fail(InvitationsFailure.RateLimited)
        in 500..599 -> fail(InvitationsFailure.ServiceUnavailable)
        else -> fail(InvitationsFailure.ProtocolViolation)
    }

    internal companion object {
        private fun fail(failure: InvitationsFailure) = InvitationsOutcome.Unavailable(failure)

        fun isValidInviteCode(code: String): Boolean =
            code.length in 8..128 && code.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

        fun isValidOrgInviteToken(token: String): Boolean =
            token.length in 32..256 && TrustPolicy.isVisibleASCII(token)

        private fun nullableString(obj: Map<String, JsonValue>, key: String, maxLen: Int = 2048): String? =
            when (val raw = obj[key]) {
                null, JsonValue.NullValue -> null
                is JsonValue.StringValue -> raw.value.takeIf { it.length <= maxLen } ?: refused()
                else -> refused()
            }

        private fun decodeInviteLink(obj: Map<String, JsonValue>, loopback: LoopbackPolicy): WorkspaceInviteLink {
            val id = obj["id"]?.stringValue()?.takeIf(TrustPolicy::canonicalNonNilUUID) ?: refused()
            val expiresAt = obj["expiresAt"]?.stringValue()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: refused()
            val maxUses = (obj["maxUses"]?.integerValue() ?: refused()).toInt()
            val usesCount = (obj["usesCount"]?.integerValue() ?: refused()).toInt()
            val revokedAt = nullableString(obj, "revokedAt", 64)
            val channelId = nullableString(obj, "channelId", 64)?.also {
                if (!TrustPolicy.canonicalNonNilUUID(it)) refused()
            }
            val role = obj["role"]?.stringValue()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: refused()
            val createdBy = when (val rawCreator = obj["createdBy"]) {
                null, JsonValue.NullValue -> null
                is JsonValue.ObjectValue -> {
                    val mId = rawCreator.fields["membershipId"]?.stringValue()
                        ?.takeIf(TrustPolicy::canonicalNonNilUUID) ?: refused()
                    val name = nullableString(rawCreator.fields, "displayName", 200)
                    WorkspaceInviteLinkCreator(mId, name)
                }
                else -> refused()
            }
            val autoRoleIds = when (val rawRoles = obj["auto_role_ids"]) {
                null, JsonValue.NullValue -> emptyList()
                is JsonValue.ArrayValue -> rawRoles.values.map { item ->
                    item.stringValue().takeIf(TrustPolicy::canonicalNonNilUUID) ?: refused()
                }
                else -> refused()
            }
            val rawShareUrl = nullableString(obj, "shareUrl", 2048) ?: nullableString(obj, "url", 2048)
            val shareUrl = rawShareUrl?.let { safeInviteShareUrl(it, loopback) ?: refused() }
            return WorkspaceInviteLink(
                id = id,
                expiresAt = expiresAt,
                maxUses = maxUses,
                usesCount = usesCount,
                revokedAt = revokedAt,
                channelId = channelId,
                role = role,
                createdBy = createdBy,
                autoRoleIds = immutableCopy(autoRoleIds),
                shareUrl = shareUrl,
            )
        }

        fun decodeInviteLinksPage(bytes: ByteArray, loopback: LoopbackPolicy): WorkspaceInviteLinksPage {
            val root = StrictJson.parse(bytes, CoreRequester.BODY_LIMIT).objectValue()
            val items = root["data"]?.arrayValue()?.map { decodeInviteLink(it.objectValue(), loopback) } ?: refused()
            val hasMore = (root["has_more"] as? JsonValue.BooleanValue)?.value ?: false
            val nextCursor = nullableString(root, "next_cursor", 512)
            return WorkspaceInviteLinksPage(immutableCopy(items), hasMore, nextCursor)
        }

        fun decodeCreatedInviteLink(bytes: ByteArray, loopback: LoopbackPolicy): CreatedWorkspaceInviteLink {
            val root = StrictJson.parse(bytes, CoreRequester.BODY_LIMIT).objectValue()
            val linkObj = root["link"]?.objectValue() ?: refused()
            val code = root["code"]?.stringValue()?.takeIf { it.isNotEmpty() && it.length <= 256 } ?: refused()
            val link = decodeInviteLink(linkObj, loopback)
            val rawShareUrl = nullableString(root, "shareUrl", 2048) ?: nullableString(root, "url", 2048)
            val shareUrl = rawShareUrl?.let { safeInviteShareUrl(it, loopback) ?: refused() }
            return CreatedWorkspaceInviteLink(link = link, code = code, shareUrl = shareUrl)
        }

        private fun safeInviteShareUrl(rawUrl: String, loopback: LoopbackPolicy): String? {
            if (rawUrl.isEmpty() || rawUrl.length > 2048) return null
            if (rawUrl.any { it.code <= 32 || it.code >= 127 || it == '\\' }) return null
            val withoutFragment = rawUrl.substringBefore('#')
            return if (MatrixRoomClient.safeDownloadUrl(withoutFragment, loopback) != null) rawUrl else null
        }

        fun decodeWorkspaceInvitePreview(bytes: ByteArray): WorkspaceInvitePreview {
            val root = StrictJson.parse(bytes, CoreRequester.BODY_LIMIT).objectValue()
            val orgId = root["organisationId"]?.stringValue()?.takeIf(TrustPolicy::canonicalNonNilUUID) ?: refused()
            val orgName = root["organisationName"]?.stringValue()?.takeIf { it.isNotBlank() && it.scalarCount() <= 200 } ?: refused()
            val role = root["role"]?.stringValue()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: refused()
            val expiresAt = root["expiresAt"]?.stringValue()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: refused()
            return WorkspaceInvitePreview(orgId, orgName, role, expiresAt)
        }

        fun decodeWorkspaceInviteRedemption(bytes: ByteArray): WorkspaceInviteRedemption {
            val root = StrictJson.parse(bytes, CoreRequester.BODY_LIMIT).objectValue()
            val orgId = root["organisationId"]?.stringValue()?.takeIf(TrustPolicy::canonicalNonNilUUID) ?: refused()
            val membershipId = root["membershipId"]?.stringValue()?.takeIf(TrustPolicy::canonicalNonNilUUID) ?: refused()
            return WorkspaceInviteRedemption(orgId, membershipId)
        }

        private fun decodeOrgInvitation(obj: Map<String, JsonValue>): OrgInvitation {
            val id = obj["id"]?.stringValue()?.takeIf(TrustPolicy::canonicalNonNilUUID) ?: refused()
            val orgId = obj["organisation_id"]?.stringValue()?.takeIf(TrustPolicy::canonicalNonNilUUID) ?: refused()
            val email = obj["email"]?.stringValue()?.takeIf { it.isNotEmpty() && it.length <= 320 } ?: refused()
            val role = obj["role"]?.stringValue()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: refused()
            val state = obj["state"]?.stringValue()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: refused()
            val sentCount = when (val raw = obj["sent_count"]) {
                null, JsonValue.NullValue -> null
                else -> raw.integerValue().toInt()
            }
            return OrgInvitation(
                id = id,
                organisationId = orgId,
                email = email,
                role = role,
                state = state,
                expiresAt = nullableString(obj, "expires_at", 64),
                acceptedAt = nullableString(obj, "accepted_at", 64),
                lastSentAt = nullableString(obj, "last_sent_at", 64),
                createdAt = nullableString(obj, "created_at", 64),
                sentCount = sentCount,
            )
        }

        fun decodeOrgInvitationsPage(bytes: ByteArray): OrgInvitationsPage {
            val root = StrictJson.parse(bytes, CoreRequester.BODY_LIMIT).objectValue()
            val data = root["data"]?.arrayValue()?.map { decodeOrgInvitation(it.objectValue()) } ?: refused()
            val hasMore = (root["has_more"] as? JsonValue.BooleanValue)?.value ?: false
            val nextCursor = nullableString(root, "next_cursor", 512)
            return OrgInvitationsPage(immutableCopy(data), hasMore, nextCursor)
        }

        fun decodeOrgInvitationBatch(bytes: ByteArray): OrgInvitationBatchResult {
            val root = StrictJson.parse(bytes, CoreRequester.BODY_LIMIT).objectValue()
            val created = (root["created"]?.integerValue() ?: refused()).toInt()
            val skipped = (root["skipped"]?.integerValue() ?: refused()).toInt()
            val failed = (root["failed"]?.integerValue() ?: refused()).toInt()
            val rows = root["results"]?.arrayValue()?.map { item ->
                val obj = item.objectValue()
                val email = obj["email"]?.stringValue() ?: refused()
                val outcome = obj["outcome"]?.stringValue() ?: refused()
                val inv = when (val raw = obj["invitation"]) {
                    null, JsonValue.NullValue -> null
                    is JsonValue.ObjectValue -> decodeOrgInvitation(raw.fields)
                    else -> refused()
                }
                val detail = nullableString(obj, "detail", 500)
                OrgInvitationBatchItem(email, outcome, inv, detail)
            } ?: refused()
            return OrgInvitationBatchResult(created, skipped, failed, immutableCopy(rows))
        }

        fun decodeOrgInvitationPreview(bytes: ByteArray): OrgInvitationPreview {
            val root = StrictJson.parse(bytes, CoreRequester.BODY_LIMIT).objectValue()
            val orgName = root["organisation_name"]?.stringValue()?.takeIf { it.isNotBlank() && it.scalarCount() <= 200 } ?: refused()
            val inviter = nullableString(root, "inviter_display_name", 200)
            val role = root["role"]?.stringValue()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: refused()
            val expiresAt = nullableString(root, "expires_at", 64)
            return OrgInvitationPreview(orgName, inviter, role, expiresAt)
        }

        fun decodeAcceptedOrgMembership(bytes: ByteArray): AcceptedOrgMembership {
            val root = StrictJson.parse(bytes, CoreRequester.BODY_LIMIT).objectValue()
            val id = root["id"]?.stringValue()?.takeIf(TrustPolicy::canonicalNonNilUUID) ?: refused()
            val orgId = root["organisation_id"]?.stringValue()?.takeIf(TrustPolicy::canonicalNonNilUUID) ?: refused()
            val role = root["role"]?.stringValue()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: refused()
            val state = root["state"]?.stringValue()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: refused()
            val displayName = nullableString(root, "display_name", 200)
            return AcceptedOrgMembership(id, orgId, role, state, displayName)
        }
    }
}
