package io.kodera.android.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTenantClientTests {
    private val organisation = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    private val headers = listOf("Content-Type" to "application/json", "Cache-Control" to "no-store")

    private fun tenant(slug: String, status: String = "active", url: String? = null, flag: Boolean = url != null,
        org: String? = organisation): String =
        """{"id":"2c9f0e7a-1b3d-4e5f-8a9b-0c1d2e3f4a5b",${org?.let { "\"organisation_id\":\"$it\"," } ?: ""}"slug":"$slug",""" +
            """"name":"N","status":"$status","pack_code":"p","capacity_tier_code":"S","apps":[],"region":"fr-par",""" +
            """"realm":null,"matrix_session_exchange":$flag,"matrix_session_exchange_url":${url?.let { "\"$it\"" } ?: "null"},""" +
            """"created_at":"2026-12-01T09:41:07Z"}"""

    private fun page(vararg tenants: String, next: String? = null) =
        WireReply(200, """{"data":[${tenants.joinToString(",")}],"has_more":${next != null},"next_cursor":${next?.let { "\"$it\"" } ?: "null"}}""".toByteArray(), headers)

    private fun resolve(reply: (RecordedRequest) -> WireReply): Pair<TenantResolution, List<RecordedRequest>> =
        WireFixture(reply = reply).use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                CoreTenantClient(requester).resolve(organisation) to wire.requests.toList()
            }
        }

    @Test fun theTenantSlugIsReturnedEvenWhenItDiffersFromTheOrganisationSlug() {
        val url = "https://atelier.kodera.test/_kodera/matrix/session"
        val (result, requests) = resolve { page(tenant("atelier", url = url)) }
        val resolved = (result as TenantResolution.Tenant).tenant
        assertEquals("atelier", resolved.slug)
        assertEquals("atelier.kodera.test", resolved.serverName("KODERA.test"))
        assertEquals(url, resolved.exchangeUrl)
        assertEquals("/api/v1/organisations/$organisation/tenants?limit=200", requests.single().target)
    }

    @Test fun aRowOfAnotherOrganisationOrWithoutOneRefusesThePage() {
        val url = "https://atelier.kodera.test/_kodera/matrix/session"
        val other = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
        for (row in listOf(tenant("atelier", url = url, org = other), tenant("atelier", url = url, org = null))) {
            val (result, requests) = resolve { page(row) }
            assertEquals(TenantResolution.Unavailable, result)
            assertEquals(1, requests.size)
        }
        // Even a deleted row of another organisation, or one on a later page, refuses its page.
        val (mixed, _) = resolve { page(tenant("gone", status = "deleted", org = other), tenant("atelier", url = url)) }
        assertEquals(TenantResolution.Unavailable, mixed)
        val (paged, _) = resolve { request ->
            if ("cursor=" in request.target) page(tenant("atelier", url = url, org = other))
            else page(tenant("gone", status = "deleted"), next = "c1")
        }
        assertEquals(TenantResolution.Unavailable, paged)
        // The organisation's own row, whatever the case of its identifier, is read.
        val (own, _) = resolve { page(tenant("atelier", url = url, org = organisation.uppercase())) }
        assertEquals("atelier", (own as TenantResolution.Tenant).tenant.slug)
    }

    @Test fun anAllDeletedFirstPageIsFollowedByItsCursorToTheActiveTenant() {
        val cursor = "eyJvcCI6Imxpc3RUZW5hbnRzIn0.0a1b2c3d"
        val (result, requests) = resolve { request ->
            if ("cursor=" in request.target) page(tenant("newer-live", url = null))
            else page(tenant("gone-one", status = "deleted", url = "https://gone-one.kodera.test/_kodera/matrix/session"),
                tenant("gone-two", status = "deleted"), next = cursor)
        }
        assertEquals("newer-live", ((result as TenantResolution.Tenant).tenant).slug)
        assertNull(result.tenant.exchangeUrl)
        assertEquals(2, requests.size)
        assertEquals("/api/v1/organisations/$organisation/tenants?cursor=$cursor&limit=200", requests[1].target)
    }

    @Test fun theFirstTenantThatIsNotDeletedIsTheNewestOneAndOnlyTheUrlFieldIsRead() {
        // The desired-state flag is Fleet's; a client acts only on the URL, so a flag without a URL offers nothing.
        val (result, _) = resolve { page(tenant("gone", status = "deleted"), tenant("newest", flag = true),
            tenant("older", url = "https://older.kodera.test/_kodera/matrix/session")) }
        val resolved = (result as TenantResolution.Tenant).tenant
        assertEquals("newest", resolved.slug)
        assertNull(resolved.exchangeUrl)
    }

    @Test fun noTenantOrOnlyDeletedOnesResolveToNone() {
        assertEquals(TenantResolution.None, resolve { page() }.first)
        assertEquals(TenantResolution.None, resolve { page(tenant("gone", status = "deleted")) }.first)
    }

    @Test fun failuresMalformedPagesAndThePageBoundAreUnavailable() {
        for (reply in listOf(WireReply(500, ByteArray(0)), WireReply(404, ByteArray(0)), WireReply(302, ByteArray(0)),
            WireReply(200, "{\"data\":[],\"has_more\":true}".toByteArray(), headers),
            WireReply(200, "{\"data\":[{\"slug\":\"Bad_Slug\",\"status\":\"active\"}],\"has_more\":false}".toByteArray(), headers),
            WireReply(200, "{\"data\":[],\"has_more\":\"no\"}".toByteArray(), headers),
            WireReply(403, ByteArray(0)))) {
            assertEquals(TenantResolution.Unavailable, resolve { reply }.first)
        }
        val (bounded, requests) = resolve { page(tenant("gone", status = "deleted"), next = "c${it.target.length}") }
        assertEquals(TenantResolution.Unavailable, bounded)
        assertEquals(CoreTenantClient.MAX_PAGES, requests.size)
    }

    @Test fun anInvalidOrganisationIsRefusedBeforeAnyRequest() {
        WireFixture { error("no request") }.use { wire ->
            CoreRequester("https://core.test", FakeTokens(), wire.route(), Fixtures.COLD_START_MILLIS).use { requester ->
                assertEquals(TenantResolution.Unavailable, CoreTenantClient(requester).resolve("../me"))
            }
            assertTrue(wire.requests.isEmpty())
        }
    }
}
