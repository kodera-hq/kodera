package io.kodera.android.client

import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList

class MatrixSessionExchangeTests {
    private val server = "atelier.kodera.test"
    private val user = "@sub-1:$server"
    private val installation = "AAAAAAAAAAAAAAAAAAAAAA"
    private val device = "KDR" + "A".repeat(26)
    private val endpoint = checkNotNull(MatrixSessionExchangeEndpoint.validate("https://$server/_kodera/matrix/session", server))

    private class Sent(val url: String, val authorization: String?, val body: String, val cacheControl: String?)

    /** One scripted exchange client on a virtual clock: every wait advances it instead of sleeping. */
    private inner class Harness(var jitter: Double = 0.0, private val script: (Int, Request) -> Response) {
        val sent = CopyOnWriteArrayList<Sent>()
        val waits = CopyOnWriteArrayList<Long>()
        val logouts = CopyOnWriteArrayList<String>()
        var now = 1_000_000L
        var tokensIssued = 0
        val fence = SessionFence()
        val client = MatrixSessionExchangeClient(Interceptor { chain ->
            val request = chain.request()
            if (request.url.encodedPath == "/_matrix/client/v3/logout") {
                logouts += request.header("Authorization").orEmpty()
                return@Interceptor reply(request, 200, "{}")
            }
            val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
            sent += Sent(request.url.toString(), request.header("Authorization"), body, request.header("Cache-Control"))
            script(sent.size, request)
        }, { now }, { millis, _ -> waits += millis; now += millis }, { jitter })

        fun exchange(idToken: () -> String? = { "idt-${++tokensIssued}" }): MatrixExchangeOutcome =
            client.exchange(endpoint, server, user, installation, idToken, fence)
    }

    private fun reply(request: Request, code: Int, body: String = "", headers: Map<String, String> = emptyMap(),
        contentType: String = "application/json"): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("x")
            .body(body.toByteArray().toResponseBody(contentType.toMediaType()))
            .apply { headers.forEach { (k, v) -> header(k, v) } }.build()

    private fun session(userId: String = user, deviceId: String = device, access: String = "syt_access",
        refresh: String = "syr_refresh", expires: String = "300000", extra: String = "") =
        """{"user_id":"$userId","device_id":"$deviceId","access_token":"$access","refresh_token":"$refresh","expires_in_ms":$expires$extra}"""

    private fun statuses(vararg codes: Int, retryAfter: String? = null): (Int, Request) -> Response = { n, request ->
        val code = codes[n - 1]
        if (code == 200) reply(request, 200, session())
        else reply(request, code, "{}", retryAfter?.let { mapOf("Retry-After" to it) } ?: emptyMap(), "application/problem+json")
    }

    @Test fun theSwitchIsCompiledOff() {
        assertFalse(MatrixSessionExchangeSwitch.isCompiledOn)
    }

    @Test fun everyUrlOutsideTheRuleIsRefusedBeforeAnyRequest() {
        val refused = listOf(null, "", "   ", "http://$server/_kodera/matrix/session", "HTTPS://$server/_kodera/matrix/session",
            "https://$server:443/_kodera/matrix/session", "https://$server:8448/_kodera/matrix/session",
            "https://user@$server/_kodera/matrix/session", "https://user:pw@$server/_kodera/matrix/session",
            "https://$server/_kodera/matrix/session?x=1", "https://$server/_kodera/matrix/session#f",
            "https://$server/_kodera/matrix/%73ession", "https://$server\\@evil.test/_kodera/matrix/session",
            "https://$server/_kodera/matrix/session/", "https://$server/_kodera/matrix/session/sign-out",
            "https://$server/", "https://$server", "https://evil.test/_kodera/matrix/session",
            "https://evilatelier.kodera.test/_kodera/matrix/session", "https://kodera.test/_kodera/matrix/session",
            "https://$server.evil.test/_kodera/matrix/session", "https://ATELIER.kodera.test/_kodera/matrix/session",
            "https://-x.$server/_kodera/matrix/session", "https://[::1]/_kodera/matrix/session",
            "https://a..$server/_kodera/matrix/session", "https://$server./_kodera/matrix/session",
            "https://$server/_kodera/matrix/session ", "https://é.$server/_kodera/matrix/session")
        for (raw in refused) assertNull(raw, MatrixSessionExchangeEndpoint.validate(raw, server))
        val same = MatrixSessionExchangeEndpoint.validate("https://$server/_kodera/matrix/session", server)
        assertEquals("https://$server/_kodera/matrix/session", same?.url)
        val under = checkNotNull(MatrixSessionExchangeEndpoint.validate("https://matrix.$server/_kodera/matrix/session", "ATELIER.kodera.test"))
        assertEquals("https://matrix.$server", under.homeserverOrigin)
        assertEquals("https://matrix.$server/_kodera/matrix/session/sign-out", under.signOutUrl)
    }

    @Test fun theTransportUsesNoProxyRedirectCookieCacheOrRetry() {
        val policy = MatrixSessionExchangeClient().policy
        assertSame(Proxy.NO_PROXY, policy.proxy)
        assertFalse(policy.followRedirects)
        assertFalse(policy.followSslRedirects)
        assertFalse(policy.retryOnConnectionFailure)
        assertSame(CookieJar.NO_COOKIES, policy.cookieJar)
        assertNull(policy.cache)
    }

    @Test fun theRequestCarriesOnlyTheAppRoleAndAOneShotIdToken() {
        val h = Harness(script = statuses(200))
        val issued = h.exchange() as MatrixExchangeOutcome.Issued
        assertEquals(user, issued.session.userId)
        assertEquals(device, issued.session.deviceId)
        assertEquals("https://$server", issued.session.homeserverOrigin)
        val request = h.sent.single()
        assertEquals("https://$server/_kodera/matrix/session", request.url)
        assertEquals("Bearer idt-1", request.authorization)
        assertEquals("no-store", request.cacheControl)
        assertEquals("""{"installation_id":"$installation","role":"app"}""", request.body)
        assertFalse(request.body.contains("notifications"))
        assertEquals(1, h.tokensIssued)
    }

    @Test fun noIdTokenOrAnInvalidInstallationSendsNothing() {
        val h = Harness(script = statuses(200))
        assertEquals(MatrixExchangeOutcome.IdentityUnavailable, h.exchange { null })
        assertEquals(MatrixExchangeOutcome.IdentityUnavailable, h.exchange { "has space" })
        assertEquals(MatrixExchangeOutcome.Unavailable,
            h.client.exchange(endpoint, server, user, "short", { "idt" }, h.fence))
        assertTrue(h.sent.isEmpty())
    }

    @Test fun unauthorizedIsRetriedOnceWithAFreshTokenThenIdentityUnavailable() {
        val recovered = Harness(script = statuses(401, 200))
        assertTrue(recovered.exchange() is MatrixExchangeOutcome.Issued)
        assertEquals(listOf("Bearer idt-1", "Bearer idt-2"), recovered.sent.map { it.authorization })
        val refused = Harness(script = statuses(401, 401, 200))
        assertEquals(MatrixExchangeOutcome.IdentityUnavailable, refused.exchange())
        assertEquals(listOf("Bearer idt-1", "Bearer idt-2"), refused.sent.map { it.authorization })
        assertTrue(refused.waits.isEmpty())
    }

    @Test fun accessEndedIsTerminalAtOnce() {
        val h = Harness(script = statuses(403, 200))
        assertEquals(MatrixExchangeOutcome.AccessEnded, h.exchange())
        assertEquals(1, h.sent.size)
    }

    @Test fun conflictWaitsRetryAfterAndRetriesOnceWithAFreshTokenThenFallsBack() {
        val h = Harness(script = statuses(409, 409, 200, retryAfter = "31"))
        assertEquals(MatrixExchangeOutcome.Unavailable, h.exchange())
        assertEquals(listOf("Bearer idt-1", "Bearer idt-2"), h.sent.map { it.authorization })
        assertEquals(listOf(31_000L), h.waits)
        val defaulted = Harness(script = statuses(409, 200))
        assertTrue(defaulted.exchange() is MatrixExchangeOutcome.Issued)
        assertEquals(listOf(30_000L), defaulted.waits)
    }

    @Test fun rateLimitedWaitsAndNeverFallsBack() {
        val h = Harness(script = statuses(429, 429, 429, 429, 200, retryAfter = "7"))
        assertEquals(MatrixExchangeOutcome.RateLimited, h.exchange())
        assertEquals(4, h.sent.size)
        assertEquals(listOf(7_000L, 7_000L, 7_000L), h.waits)
        assertEquals(4, h.sent.map { it.authorization }.distinct().size)
    }

    @Test fun redirectsNotFoundAndMethodNotAllowedAreUnavailableAtOnce() {
        for (code in listOf(301, 302, 307, 308, 404, 405, 400, 500)) {
            val h = Harness(script = statuses(code, 200))
            assertEquals("$code", MatrixExchangeOutcome.Unavailable, h.exchange())
            assertEquals(1, h.sent.size)
        }
        // A 200 answered for another URL than the one sent is a redirect too.
        val moved = Harness { _, request ->
            reply(request.newBuilder().url("https://evil.test/_kodera/matrix/session").build(), 200, session())
        }
        assertEquals(MatrixExchangeOutcome.Unavailable, moved.exchange())
        assertTrue(moved.logouts.isEmpty())
    }

    @Test fun persistentServerErrorsBackOffAbout15_30_60SecondsThenFallBack() {
        for (code in listOf(502, 503, 504)) {
            val h = Harness(script = statuses(code, code, code, code, 200))
            assertEquals(MatrixExchangeOutcome.Unavailable, h.exchange())
            assertEquals(4, h.sent.size)
            assertEquals(listOf(15_000L, 30_000L, 60_000L), h.waits)
        }
        val jittered = Harness(jitter = 0.999, script = statuses(503, 503, 503, 503))
        assertEquals(MatrixExchangeOutcome.Unavailable, jittered.exchange())
        jittered.waits.zip(listOf(15_000L, 30_000L, 60_000L)).forEach { (wait, base) ->
            assertTrue("$wait", wait in base..(base * 6 / 5))
        }
        val longer = Harness(script = statuses(503, 200, retryAfter = "90"))
        assertTrue(longer.exchange() is MatrixExchangeOutcome.Issued)
        assertEquals(listOf(90_000L), longer.waits)
    }

    @Test fun onlyConsecutiveServerErrorsCountTowardTheFallback() {
        val recovered = Harness(script = statuses(503, 503, 429, 503, 503, 200, retryAfter = "1"))
        assertTrue(recovered.exchange() is MatrixExchangeOutcome.Issued)
        assertEquals(6, recovered.sent.size)
        val exhausted = Harness(script = statuses(503, 503, 429, 503, 503, 503, 503, 200, retryAfter = "1"))
        assertEquals(MatrixExchangeOutcome.Unavailable, exhausted.exchange())
        assertEquals(7, exhausted.sent.size)
    }

    @Test fun aLongRetryAfterIsKeptAsTheEndpointsDeadlineAcrossAttempts() {
        val h = Harness(script = statuses(503, 503, 200, retryAfter = "600"))
        val first = h.exchange()
        assertTrue("a first long 503 never falls back at once", first is MatrixExchangeOutcome.Deferred)
        assertEquals(h.now + 600_000L, (first as MatrixExchangeOutcome.Deferred).notBeforeMillis)
        assertTrue(h.waits.isEmpty())
        h.now += 300_000L
        assertTrue(h.exchange() is MatrixExchangeOutcome.Deferred)
        assertEquals("no token is fetched or sent before the deadline", 1, h.tokensIssued)
        assertEquals(1, h.sent.size)
        h.now += 300_000L
        assertTrue("resumed with a fresh token once due", h.exchange() is MatrixExchangeOutcome.Deferred)
        assertEquals(listOf("Bearer idt-1", "Bearer idt-2"), h.sent.map { it.authorization })

        val limited = Harness(script = statuses(429, 200, retryAfter = "3600"))
        assertTrue(limited.exchange() is MatrixExchangeOutcome.Deferred)
        limited.now += 3_599_000L
        assertTrue(limited.exchange() is MatrixExchangeOutcome.Deferred)
        assertEquals(1, limited.sent.size)
        limited.now += 1_000L
        assertTrue(limited.exchange() is MatrixExchangeOutcome.Issued)
        assertEquals(listOf("Bearer idt-1", "Bearer idt-2"), limited.sent.map { it.authorization })
    }

    @Test fun theStatusDecidesBeforeAnyOversizedErrorBodyIsRead() {
        val big = "x".repeat(MatrixSessionExchangeClient.BODY_LIMIT + 1)
        for ((code, expected) in listOf(403 to MatrixExchangeOutcome.AccessEnded, 429 to MatrixExchangeOutcome.RateLimited)) {
            val declared = Harness { _, request ->
                reply(request, code, "", mapOf("Content-Length" to "${10L * MatrixSessionExchangeClient.BODY_LIMIT}", "Retry-After" to "1"), "text/html")
            }
            assertEquals("declared $code", expected, declared.exchange())
            val streamed = Harness { _, request -> reply(request, code, big, mapOf("Retry-After" to "1"), "text/html") }
            assertEquals("streamed $code", expected, streamed.exchange())
        }
        val oversizedSession = Harness { _, request -> reply(request, 200, session(extra = ",\"pad\":\"$big\"")) }
        assertEquals(MatrixExchangeOutcome.Unavailable, oversizedSession.exchange())
    }

    @Test fun aSessionOutsideTheContractIsLoggedOutAndUnavailable() {
        val bad = listOf(session(extra = ",\"extra\":1"), """{"user_id":"$user","device_id":"$device","access_token":"syt_access","refresh_token":"r"}""",
            session(deviceId = "KDR" + "a".repeat(26)), session(deviceId = "KDR" + "A".repeat(25)), session(deviceId = "ABCDEFGH"),
            session(refresh = "has space"), session(refresh = "r".repeat(4097)), session(expires = "0"), session(expires = "\"1\""),
            session(expires = "1.5"), session(userId = "@other:$server"), session(userId = "@sub-1:evil.test"),
            session(userId = "@sub-1:matrix.$server"))
        for (body in bad) {
            val h = Harness { _, request -> reply(request, 200, body) }
            assertEquals(body, MatrixExchangeOutcome.Unavailable, h.exchange())
            assertEquals(body, listOf("Bearer syt_access"), h.logouts.toList())
        }
        val unreadable = Harness { _, request -> reply(request, 200, "not json") }
        assertEquals(MatrixExchangeOutcome.Unavailable, unreadable.exchange())
        assertTrue(unreadable.logouts.isEmpty())
    }

    @Test fun aSessionIssuedAfterTheMemberLeftIsLoggedOutBeforeTheCancellationSurfaces() {
        lateinit var h: Harness
        h = Harness { _, request ->
            h.fence.invalidate()
            reply(request, 200, session())
        }
        val failure = assertThrows(MatrixClientException::class.java) { h.exchange() }
        assertEquals(MatrixClientError.SIGNED_OUT, failure.reason)
        assertEquals(listOf("Bearer syt_access"), h.logouts.toList())
    }

    @Test fun networkFailuresBackOffThenReportTransportNeverAFallback() {
        val h = Harness { _, _ -> throw IOException("down") }
        val outcome = h.exchange()
        assertTrue(outcome is MatrixExchangeOutcome.Transport)
        assertEquals(4, h.sent.size)
        assertEquals(listOf(15_000L, 30_000L, 60_000L), h.waits)
    }

    @Test fun theBackOffFormulaHonoursLongerRetryAfter() {
        assertEquals(15_000L, MatrixSessionExchangeClient.backoffMillis(1, null))
        assertEquals(30_000L, MatrixSessionExchangeClient.backoffMillis(2, null))
        assertEquals(60_000L, MatrixSessionExchangeClient.backoffMillis(3, null))
        assertEquals(60_000L, MatrixSessionExchangeClient.backoffMillis(3, 15))
        assertEquals(120_000L, MatrixSessionExchangeClient.backoffMillis(1, 120))
        assertNotNull(endpoint)
    }
}
