package io.kodera.android.client

import io.kodera.android.domain.TrustPolicy
import okhttp3.Response

/**
 * The organisation's newest tenant that is not `deleted`, as Core's `listTenants` gave it. [slug] names the
 * workspace homeserver, `{slug}.{matrix domain}`; it can differ from the organisation's slug (ADR-0023).
 */
class ResolvedTenant(val slug: String, val exchangeUrl: String?) {
    /** `{slug}.{matrix domain}`, lower case. */
    fun serverName(matrixDomain: String): String = "$slug.${matrixDomain.lowercase()}"
    override fun toString(): String = "ResolvedTenant($slug)"
}

/** What Core's tenant read came to. */
sealed interface TenantResolution {
    data class Tenant(val tenant: ResolvedTenant) : TenantResolution
    /** The organisation has no tenant, or every one is `deleted`. */
    data object None : TenantResolution
    /** Core could not be read, a page was malformed, or the page bound was reached first. Nothing is sent. */
    data object Unavailable : TenantResolution
}

/**
 * Reads `GET /api/v1/organisations/{id}/tenants` through the session's [CoreRequester], following
 * `next_cursor` while `has_more` is true, and picks the newest tenant that is not `deleted`: Core lists
 * tenants newest first (`created_at` descending), so it is the first such row. Only `matrix_session_exchange_url` is
 * read: `matrix_session_exchange` is Fleet's desired state, never a client's. Blocks; call it off the main
 * thread.
 */
class CoreTenantClient(private val requester: CoreRequester) {
    fun resolve(organisationId: String): TenantResolution {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId)) return TenantResolution.Unavailable
        val path = "/api/v1/organisations/$organisationId/tenants"
        var cursor: String? = null
        repeat(MAX_PAGES) {
            val query = listOfNotNull(cursor?.let { "cursor" to it }, "limit" to PAGE_LIMIT.toString())
            val page = when (val reply = requester.get(path, query) { read(it, organisationId) }) {
                is CoreReply.Answered -> reply.value ?: return TenantResolution.Unavailable
                else -> return TenantResolution.Unavailable
            }
            page.newest?.let { return TenantResolution.Tenant(it) }
            if (!page.hasMore) return TenantResolution.None
            cursor = page.nextCursor ?: return TenantResolution.Unavailable
        }
        return TenantResolution.Unavailable
    }

    private class Page(val newest: ResolvedTenant?, val hasMore: Boolean, val nextCursor: String?)

    private fun read(response: Response, organisationId: String): Page? {
        if (response.code != 200) return null
        val body = CoreRequester.bounded(response.body.byteStream()) ?: return null
        return try { decode(body, organisationId) } catch (_: DiscoveryDecodingException) { null }
    }

    internal companion object {
        /**
         * The most pages one resolution reads: 20 pages of [PAGE_LIMIT] rows, 4,000 tenants. The first page
         * holding a tenant that is not `deleted` holds the newest one, so the read stops there; reaching the
         * bound first counts as [TenantResolution.Unavailable].
         */
        const val MAX_PAGES = 20
        const val PAGE_LIMIT = 200
        private val SLUG = Regex("[a-z0-9][a-z0-9-]{1,30}[a-z0-9]")

        /**
         * Every row must carry [organisationId] as its required `organisation_id`: a page holding another
         * organisation's tenant is refused whole, so a mis-scoped answer never names a homeserver.
         */
        private fun decode(data: ByteArray, organisationId: String): Page {
            val root = StrictJson.parse(data, CoreRequester.BODY_LIMIT).objectValue()
            val hasMore = (root["has_more"] as? JsonValue.BooleanValue)?.value ?: refused()
            val nextCursor = when (val raw = root["next_cursor"]) {
                null, JsonValue.NullValue -> null
                else -> raw.stringValue().also { if (it.isEmpty() || it.length > 512) refused() }
            }
            var newest: ResolvedTenant? = null
            for (item in (root["data"] ?: refused()).arrayValue()) {
                val tenant = item.objectValue()
                if (tenant["organisation_id"]?.stringValue()?.lowercase() != organisationId.lowercase()) refused()
                val slug = tenant["slug"]?.stringValue() ?: refused()
                if (!SLUG.matches(slug)) refused()
                val status = tenant["status"]?.stringValue() ?: refused()
                if (status == "deleted" || newest != null) continue
                val url = when (val raw = tenant["matrix_session_exchange_url"]) {
                    null, JsonValue.NullValue -> null
                    else -> raw.stringValue()
                }
                newest = ResolvedTenant(slug, url)
            }
            return Page(newest, hasMore, nextCursor)
        }
    }
}
