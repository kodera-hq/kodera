package io.kodera.android.client

import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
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
    private companion object {
        const val ISSUER = "https://id.kodera.test/realms/kodera"
    }

    private val server = "atelier.kodera.test"
    private val user = "@sub-1:$server"
    private val installation = "AAAAAAAAAAAAAAAAAAAAAA"
    private val device = "KDR" + "A".repeat(26)
    private val endpoint = checkNotNull(MatrixSessionExchangeEndpoint.validate("https://$server/_kodera/matrix/session", server))

    private class Sent(val url: String, val authorization: String?, val body: String, val cacheControl: String?,
        val atMillis: Long, val oneShot: Boolean?)

    /** A virtual clock several clients can share. */
    private class Clock(var now: Long = 1_000_000L)

    /** One scripted exchange client on a virtual clock: every wait advances it instead of sleeping. */
    private inner class Harness(
        var jitter: Double = 0.0,
        val store: MatrixSessionExchangeDeadlines = MatrixSessionExchangeDeadlines.InMemory(),
        val clock: Clock = Clock(),
        private val script: (Int, Request) -> Response,
    ) {
        val sent = CopyOnWriteArrayList<Sent>()
        val waits = CopyOnWriteArrayList<Long>()
        val logouts = CopyOnWriteArrayList<String>()
        var now: Long
            get() = clock.now
            set(value) { clock.now = value }
        var tokensIssued = 0
        var fence = SessionFence()
        var scope = store.beginSession(ISSUER, "sub-1")
        var sessionActive: () -> Boolean = { true }
        /** Runs in place of each wait; the default advances the clock by the whole wait. */
        var onSleep: (Long, SessionFence) -> Unit = { millis, _ -> now += millis }
        val client = MatrixSessionExchangeClient(Interceptor { chain ->
            val request = chain.request()
            if (request.url.encodedPath == "/_matrix/client/v3/logout") {
                logouts += request.header("Authorization").orEmpty()
                return@Interceptor reply(request, 200, "{}")
            }
            val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
            sent += Sent(request.url.toString(), request.header("Authorization"), body, request.header("Cache-Control"),
                now, request.body?.isOneShot())
            script(sent.size, request)
        }, { now }, { millis, fence -> waits += millis; onSleep(millis, fence) }, { jitter }, store)

        fun exchange(waitOutside: Boolean = false, idToken: () -> String? = { "idt-${++tokensIssued}" }): MatrixExchangeOutcome =
            client.exchange(endpoint, server, user, installation, idToken, fence, scope = scope, waitOutside = waitOutside,
                sessionActive = sessionActive)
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
        assertEquals(MatrixExchangeOutcome.IdentityUnavailable, h.exchange(idToken = { "has space" }))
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
        for (code in listOf(301, 302, 307, 308, 404, 405, 500)) {
            val h = Harness(script = statuses(code, 200))
            assertEquals("$code", MatrixExchangeOutcome.Unavailable, h.exchange())
            assertEquals(1, h.sent.size)
        }
        // The contract's request errors: the exchange is there and refused the request, so no fallback is offered.
        for (code in listOf(400, 413, 415, 431)) {
            val h = Harness(script = statuses(code, 200))
            assertEquals("$code", MatrixExchangeOutcome.RequestRejected, h.exchange())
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

    // ---- One-shot body ----

    /** A loopback HTTP/1.1 server answering [answers] in turn (the last one repeats); counts the requests it read. */
    private class LoopbackServer(private val answers: List<String>) : AutoCloseable {
        private val socket = java.net.ServerSocket(0, 8, java.net.InetAddress.getLoopbackAddress())
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val origin = "http://127.0.0.1:${socket.localPort}"
        val url = "$origin/_kodera/matrix/session"
        private val thread = Thread {
            try {
                while (!socket.isClosed) socket.accept().use { connection ->
                    connection.soTimeout = 5_000
                    val input = java.io.BufferedInputStream(connection.getInputStream())
                    while (true) {
                        val head = readHead(input) ?: break
                        val length = Regex("(?im)^content-length:\\s*(\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                        repeat(length) { input.read() }
                        val n = requests.incrementAndGet()
                        connection.getOutputStream().apply { write(answers[minOf(n, answers.size) - 1].toByteArray()); flush() }
                    }
                }
            } catch (_: IOException) { }
        }.apply { isDaemon = true; start() }

        private fun readHead(input: java.io.InputStream): String? {
            val bytes = java.io.ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return null
                bytes.write(b)
                if (bytes.size() >= 4 && bytes.toByteArray().takeLast(4) == listOf<Byte>(13, 10, 13, 10)) return bytes.toString("UTF-8")
            }
        }

        override fun close() { socket.close(); thread.join(5_000) }
    }

    private val unavailableNow = "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 0\r\nContent-Length: 0\r\n\r\n"
    private val ok = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}"

    /**
     * OkHttp's own follow-up logic repeats a request on `503` with `Retry-After: 0` when its body can be
     * replayed. The exchange's body is one-shot, so the same ID token is never sent twice by OkHttp.
     */
    @Test fun okHttpNeverReplaysTheExchangeBodyOnA503WithRetryAfterZero() {
        val policy = MatrixSessionExchangeClient().policy
        LoopbackServer(listOf(unavailableNow, ok)).use { server ->
            val body = MatrixSessionExchangeClient.oneShotBody("{}".toByteArray())
            assertTrue(body.isOneShot())
            policy.newCall(Request.Builder().url(server.url).header("Authorization", "Bearer idt-1").post(body).build())
                .execute().use { response ->
                    assertEquals(503, response.code)
                    assertNull(response.priorResponse)
                }
            assertEquals("the ID token went out once", 1, server.requests.get())
        }
        // The hazard is real for a replayable body on OkHttp's defaults.
        LoopbackServer(listOf(unavailableNow, ok)).use { server ->
            okhttp3.OkHttpClient().newCall(Request.Builder().url(server.url).post("{}".toByteArray().toRequestBody("application/json".toMediaType())).build())
                .execute().use { response ->
                    assertEquals(200, response.code)
                    assertNotNull(response.priorResponse)
                }
            assertEquals(2, server.requests.get())
        }
    }

    @Test fun everyExchangeRequestIsOneShotAndEachRetryCarriesAFreshIdToken() {
        val h = Harness(script = statuses(503, 200, retryAfter = "0"))
        assertTrue(h.exchange() is MatrixExchangeOutcome.Issued)
        assertEquals(listOf(true, true), h.sent.map { it.oneShot })
        assertEquals(listOf("Bearer idt-1", "Bearer idt-2"), h.sent.map { it.authorization })
        assertEquals("a zero Retry-After is no wait at all: the back-off applies", listOf(15_000L), h.waits)
    }

    // ---- Durable deadlines ----

    @Test fun aDeadlineSurvivesANewClientAndANewProcess() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-holds").toFile()
        val clock = Clock()
        val first = Harness(store = FileMatrixSessionExchangeDeadlines(directory), clock = clock, script = statuses(429, 200, retryAfter = "600"))
        val deferred = first.exchange() as MatrixExchangeOutcome.Deferred
        assertEquals(clock.now + 600_000L, deferred.notBeforeMillis)
        // The process is recreated: a new store over the same files, a new client.
        val second = Harness(store = FileMatrixSessionExchangeDeadlines(directory), clock = clock, script = statuses(200))
        clock.now += 599_000L
        assertEquals(deferred, second.exchange())
        assertTrue("nothing is sent before the deadline", second.sent.isEmpty())
        assertEquals(0, second.tokensIssued)
        clock.now += 1_000L
        assertTrue(second.exchange() is MatrixExchangeOutcome.Issued)
        val reopened = FileMatrixSessionExchangeDeadlines(directory)
        assertNull("an issued session clears the endpoint's state", reopened.read(reopened.beginSession(ISSUER, "sub-1"), endpoint.url))
        // Every name is a digest: no issuer or host on disk.
        assertTrue(directory.walk().none { "kodera" in it.name })
    }

    @Test fun aCancelledShortWaitStillHoldsTheNextAttempt() {
        val h = Harness(script = statuses(429, 200, retryAfter = "30"))
        val start = h.now
        h.onSleep = { millis, fence -> h.now += 10_000L; fence.invalidate(); assertEquals(30_000L, millis) }
        assertEquals(MatrixClientError.SIGNED_OUT, assertThrows(MatrixClientException::class.java) { h.exchange() }.reason)
        // The channel is reopened at once, with a new fence.
        h.fence = SessionFence()
        assertEquals(MatrixExchangeOutcome.Wait(20_000L), h.exchange(waitOutside = true))
        assertEquals(1, h.sent.size)
        h.onSleep = { millis, _ -> h.now += millis }
        assertTrue(h.exchange() is MatrixExchangeOutcome.Issued)
        assertEquals(2, h.sent.size)
        assertTrue("the retry waits the whole 30 s", h.sent[1].atMillis >= start + 30_000L)
    }

    @Test fun aWaitingCallerHonoursALongerDeadlineAnotherCallerRecorded() {
        val store = MatrixSessionExchangeDeadlines.InMemory()
        val clock = Clock()
        val other = Harness(store = store, clock = clock, script = statuses(429, retryAfter = "600"))
        val waiting = Harness(store = store, clock = clock, script = statuses(503, 200))
        var recorded: MatrixExchangeOutcome? = null
        // While the first caller sleeps out its 503 back-off, another one is answered 429 with 600 s.
        waiting.onSleep = { millis, _ ->
            recorded = other.exchange()
            clock.now += millis
        }
        val outcome = waiting.exchange()
        assertTrue("$recorded", recorded is MatrixExchangeOutcome.Deferred)
        assertEquals(recorded, outcome)
        assertTrue((outcome as MatrixExchangeOutcome.Deferred).notBeforeMillis >= 1_000_000L + 600_000L)
        assertEquals("no early request after the wake", 1, waiting.sent.size)
        assertEquals(1, other.sent.size)
    }

    // ---- Retry counts across deferred attempts ----

    @Test fun conflictCountsCarryAcrossLongWaits() {
        val h = Harness(script = statuses(409, 409, 200, retryAfter = "600"))
        assertTrue(h.exchange() is MatrixExchangeOutcome.Deferred)
        h.now += 600_000L
        assertEquals("the second 409 falls back, even after a long wait", MatrixExchangeOutcome.Unavailable, h.exchange())
        assertEquals(2, h.sent.size)
        h.now += 600_000L
        assertTrue("a fallback starts the next sequence afresh", h.exchange() is MatrixExchangeOutcome.Issued)
    }

    @Test fun rateLimitCountsCarryAcrossLongWaitsUntilTheBudgetIsSpent() {
        val h = Harness(script = statuses(429, 429, 429, 429, 200, retryAfter = "600"))
        repeat(3) {
            assertTrue(h.exchange() is MatrixExchangeOutcome.Deferred)
            h.now += 600_000L
        }
        assertEquals(MatrixExchangeOutcome.RateLimited, h.exchange())
        assertEquals(4, h.sent.size)
    }

    // ---- Retry-After ----

    @Test fun theLastRateLimitStillHoldsTheEndpointForItsRetryAfter() {
        val h = Harness(script = statuses(429, 429, 429, 429, 200, retryAfter = "30"))
        val start = h.now
        assertEquals(MatrixExchangeOutcome.RateLimited, h.exchange())
        assertEquals(start + 90_000L, h.now)
        assertEquals(4, h.sent.size)
        // Attempt 5 at t = 90 s: held until 120 s.
        assertEquals(MatrixExchangeOutcome.Wait(30_000L), h.exchange(waitOutside = true))
        assertEquals(4, h.sent.size)
        assertTrue(h.exchange() is MatrixExchangeOutcome.Issued)
        assertEquals(start + 120_000L, h.sent.last().atMillis)
    }

    @Test fun anyValidRetryAfterIsHonouredInFull() {
        val long = Harness(script = statuses(429, retryAfter = "172800"))
        assertEquals(MatrixExchangeOutcome.Deferred(long.now + 172_800_000L), long.exchange())
        val huge = Harness(script = statuses(429, retryAfter = "9".repeat(40)))
        val held = huge.exchange() as MatrixExchangeOutcome.Deferred
        assertTrue("an overflowing value is held, not wrapped", held.notBeforeMillis > huge.now + 100L * 365 * 86_400_000L)
        val dated = Harness { _, request ->
            val date = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
                .format(java.time.Instant.ofEpochMilli(1_000_000L + 172_800_000L).atZone(java.time.ZoneOffset.UTC))
            reply(request, 429, "{}", mapOf("Retry-After" to date), "application/problem+json")
        }
        assertEquals(MatrixExchangeOutcome.Deferred(dated.now + 172_800_000L), dated.exchange())
    }

    // ---- Network failures and 502–504 ----

    /** A scripted run: `"io"` fails on the network, a number is answered with that status. */
    private fun run(vararg answers: String): (Int, Request) -> Response = { n, request ->
        val answer = answers[n - 1]
        if (answer == "io") throw IOException("down") else reply(request, answer.toInt(), "{}", emptyMap(), "application/problem+json")
    }

    @Test fun alternatingNetworkFailuresAndServerErrorsEndWithinTheirCommonBoundAsANetworkFailure() {
        // Four failures in all end the sequence; with a network failure among them, never as the fallback.
        for (script in listOf(arrayOf("503", "io", "503", "io", "200"), arrayOf("io", "503", "io", "503", "200"),
                arrayOf("io", "io", "io", "503", "200"), arrayOf("503", "503", "503", "io", "200"))) {
            val h = Harness(script = run(*script))
            val outcome = h.exchange()
            assertEquals(script.joinToString(), MatrixExchangeOutcome.Transport(TransportFailure.OTHER), outcome)
            assertEquals(4, h.sent.size)
            assertEquals(listOf(15_000L, 30_000L, 60_000L), h.waits)
        }
    }

    @Test fun onlyFourConsecutiveServerAnswersLeadToTheFallback() {
        val h = Harness(script = run("503", "503", "503", "503", "200"))
        assertEquals(MatrixExchangeOutcome.Unavailable, h.exchange())
        assertEquals(4, h.sent.size)
        // A network failure resets the consecutive count, so the server answers after it start afresh.
        val reset = Harness(script = run("503", "io", "503", "503"))
        assertTrue(reset.exchange() is MatrixExchangeOutcome.Transport)
    }

    @Test fun aMixOfRetriedAnswersStopsAtTheAttemptBound() {
        // 503 and 429 alternating: each kind stays within its own budget, and the whole sequence is bounded.
        val h = Harness { n, request ->
            reply(request, if (n % 2 == 1) 503 else 429, "{}", mapOf("Retry-After" to "1"), "application/problem+json")
        }
        val outcome = h.exchange()
        assertEquals(MatrixExchangeOutcome.RateLimited, outcome)
        assertTrue(h.sent.size <= MatrixSessionExchangeClient.MAX_ATTEMPTS)
    }

    @Test fun aClockSetBackNeverStretchesADeadline() {
        val hold = MatrixExchangeHold(notBeforeMillis = 1_030_000L, recordedAtMillis = 1_000_000L)
        assertEquals(30_000L, hold.remainingMillis(0L))
        assertEquals(10_000L, hold.remainingMillis(1_020_000L))
        assertEquals(0L, hold.remainingMillis(1_030_001L))
        assertEquals(hold, MatrixExchangeHold.decode(hold.encode()))
        assertNull(MatrixExchangeHold.decode("v1;garbage"))
    }

    @Test fun signingOutForgetsOnlyThatIssuersState() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-forget").toFile()
        val store = FileMatrixSessionExchangeDeadlines(directory)
        val mine = store.beginSession(ISSUER, "sub-1")
        val other = store.beginSession("https://other.test/realms/x", "sub-1")
        store.write(mine, endpoint.url, MatrixExchangeHold(accessEnded = true))
        store.writeAccount(mine, server, MatrixExchangeAccountState(accessEnded = true, removalPending = true))
        store.writeTenant(mine, "org-1", "atelier")
        store.write(other, endpoint.url, MatrixExchangeHold(serverErrors = 1))
        store.beginRetirement(ISSUER).forget()
        val reopened = FileMatrixSessionExchangeDeadlines(directory)
        val again = reopened.beginSession(ISSUER, "sub-1")
        assertNull(reopened.read(again, endpoint.url))
        assertEquals(MatrixExchangeAccountState(), reopened.readAccount(again, server))
        assertNull(reopened.readTenant(again, "org-1"))
        assertEquals(1, reopened.read(reopened.beginSession("https://other.test/realms/x", "sub-1"), endpoint.url)?.serverErrors)
    }

    @Test fun accessEndedIsKeptAndNothingIsSentAgain() {
        val h = Harness(script = statuses(403, 200))
        assertEquals(MatrixExchangeOutcome.AccessEnded, h.exchange())
        assertEquals(MatrixExchangeOutcome.AccessEnded, h.exchange())
        assertEquals(1, h.sent.size)
    }

    // ---- Round 3 ----

    /** Another caller records an end, or a wait, while this one fetches its ID token: the token is never sent. */
    @Test fun whatAnotherCallerRecordedWhileTheIdTokenWasFetchedStillHolds() {
        val ended = Harness(script = statuses(200))
        assertEquals(MatrixExchangeOutcome.AccessEnded, ended.exchange(idToken = {
            ended.store.write(ended.scope, endpoint.url, MatrixExchangeHold(accessEnded = true)); "idt-1"
        }))
        assertTrue(ended.sent.isEmpty())

        val held = Harness(script = statuses(200))
        val outcome = held.exchange(idToken = {
            held.store.write(held.scope, endpoint.url, MatrixExchangeHold(notBeforeMillis = held.now + 600_000L, recordedAtMillis = held.now))
            "idt-${++held.tokensIssued}"
        })
        assertEquals(MatrixExchangeOutcome.Deferred(held.now + 600_000L), outcome)
        assertTrue("the fetched token is dropped, not sent", held.sent.isEmpty())

        // A short wait recorded meanwhile is waited out, then a fresh token goes out with the latest counts.
        val short = Harness(script = statuses(200))
        var first = true
        assertTrue(short.exchange(idToken = {
            if (first) {
                first = false
                short.store.write(short.scope, endpoint.url, MatrixExchangeHold(notBeforeMillis = short.now + 20_000L,
                    recordedAtMillis = short.now, rateLimited = 2, attempts = 2))
            }
            "idt-${++short.tokensIssued}"
        }) is MatrixExchangeOutcome.Issued)
        assertEquals(listOf(20_000L), short.waits)
        assertEquals(listOf("Bearer idt-2"), short.sent.map { it.authorization })
    }

    /** The attempt bound ends on a `429`: its `Retry-After` still holds the next attempt. */
    @Test fun aRateLimitThatSpendsTheAttemptBoundStillKeepsItsDeadline() {
        val codes = intArrayOf(503, 503, 503, 429, 503, 503, 503, 429, 503, 503, 503, 429, 200)
        val h = Harness(script = statuses(*codes, retryAfter = "30"))
        assertEquals(MatrixExchangeOutcome.RateLimited, h.exchange())
        assertEquals(MatrixSessionExchangeClient.MAX_ATTEMPTS, h.sent.size)
        val at = h.now
        assertEquals(MatrixExchangeOutcome.Wait(30_000L), h.exchange(waitOutside = true))
        assertEquals(MatrixSessionExchangeClient.MAX_ATTEMPTS, h.sent.size)
        assertTrue(h.exchange() is MatrixExchangeOutcome.Issued)
        assertEquals(at + 30_000L, h.sent.last().atMillis)
    }

    /** A clock set back mid-wait restarts the wait once: 30 s in all, not 30 s on every wake. */
    @Test fun aClockSetBackRebasesTheWaitOnce() {
        val h = Harness(script = statuses(429, 200, retryAfter = "30"))
        var first = true
        h.onSleep = { millis, _ -> if (first) { first = false; h.now = 900_000L } else h.now += millis }
        assertTrue(h.exchange() is MatrixExchangeOutcome.Issued)
        assertEquals(listOf(30_000L, 30_000L), h.waits)
        assertEquals(930_000L, h.sent.last().atMillis)
        assertNull(h.store.read(h.scope, endpoint.url))
    }

    @Test fun anUnreadableOrMalformedStateSendsNothing() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-corrupt").toFile()
        val store = FileMatrixSessionExchangeDeadlines(directory)
        store.write(store.beginSession(ISSUER, "sub-1"), endpoint.url, MatrixExchangeHold(serverErrors = 1))
        directory.listFiles()!!.single().writeText("v2;garbage")
        val h = Harness(store = FileMatrixSessionExchangeDeadlines(directory), script = statuses(200))
        assertEquals(MatrixExchangeOutcome.StorageUnavailable, h.exchange())
        assertTrue(h.sent.isEmpty())
        assertEquals("no ID token is even fetched", 0, h.tokensIssued)
        val reader = FileMatrixSessionExchangeDeadlines(directory)
        assertThrows(MatrixExchangeStorageException::class.java) { reader.read(reader.beginSession(ISSUER, "sub-1"), endpoint.url) }
        // A malformed account or tenant record fails closed too.
        directory.listFiles()!!.single().delete()
        val scope = reader.beginSession(ISSUER, "sub-1")
        reader.writeAccount(scope, server, MatrixExchangeAccountState(accessEnded = true))
        directory.listFiles()!!.single().writeText("a1;2;0")
        assertThrows(MatrixExchangeStorageException::class.java) { FileMatrixSessionExchangeDeadlines(directory).let { it.readAccount(it.beginSession(ISSUER, "sub-1"), server) } }
    }

    /** A store that cannot be written: the caller learns it, the process still honours it, and a `403` stays terminal. */
    @Test fun anUnwritableStoreFailsClosedButAccessEndedStillHolds() {
        val blocked = java.nio.file.Files.createTempFile("exchange-blocked", "").toFile()
        val store = FileMatrixSessionExchangeDeadlines(java.io.File(blocked, "holds"))
        val scope = store.beginSession(ISSUER, "sub-1")
        assertThrows(MatrixExchangeStorageException::class.java) { store.write(scope, endpoint.url, MatrixExchangeHold(serverErrors = 1)) }
        assertEquals("kept for the process", 1, store.read(scope, endpoint.url)?.serverErrors)

        // A path that can never hold the store (under a file) cannot even be read: nothing is sent at all.
        val unreadable = Harness(store = FileMatrixSessionExchangeDeadlines(java.io.File(blocked, "a")), script = statuses(503, 200))
        assertEquals(MatrixExchangeOutcome.StorageUnavailable, unreadable.exchange())
        assertTrue(unreadable.sent.isEmpty())

        // A directory that reads but refuses writes.
        val readOnly = listOf(java.nio.file.Files.createTempDirectory("exchange-ro-a").toFile(),
            java.nio.file.Files.createTempDirectory("exchange-ro-b").toFile())
        try {
            readOnly.forEach { check(it.setWritable(false, false)) }
            val retried = Harness(store = FileMatrixSessionExchangeDeadlines(readOnly[0]), script = statuses(503, 200))
            assertEquals(MatrixExchangeOutcome.StorageUnavailable, retried.exchange())
            assertEquals("the retry is never sent without its recorded wait", 1, retried.sent.size)

            val ended = Harness(store = FileMatrixSessionExchangeDeadlines(readOnly[1]), script = statuses(403, 200))
            assertEquals(MatrixExchangeOutcome.AccessEnded, ended.exchange())
            assertEquals(MatrixExchangeOutcome.AccessEnded, ended.exchange())
            assertEquals(1, ended.sent.size)
        } finally { readOnly.forEach { it.setWritable(true, false) } }
    }

    /** Two members of one issuer never share a record, and a retired session's late answers record nothing. */
    @Test fun recordsAreKeptPerMemberAndRetiredSessionsWriteNothing() {
        val store = MatrixSessionExchangeDeadlines.InMemory()
        val first = store.beginSession(ISSUER, "sub-1")
        val second = store.beginSession(ISSUER, "sub-2")
        store.write(first, endpoint.url, MatrixExchangeHold(accessEnded = true))
        assertNull(store.read(second, endpoint.url))

        // Signed out while a 403 is in flight: the ended session records nothing, and the next sign-in starts clean.
        lateinit var h: Harness
        val retirement = arrayOfNulls<MatrixExchangeRetirement>(1)
        h = Harness(store = store, script = { _, request -> retirement[0] = store.beginRetirement(ISSUER); reply(request, 403, "{}") })
        h.scope = store.beginSession(ISSUER, "sub-3")
        assertEquals(MatrixClientError.SIGNED_OUT, assertThrows(MatrixClientException::class.java) { h.exchange() }.reason)
        val next = store.beginSession(ISSUER, "sub-1")
        assertNull("old records read as absent once retired", store.read(next, endpoint.url))
        store.write(next, endpoint.url, MatrixExchangeHold(serverErrors = 2))
        assertFalse("the retired session's writes are refused", store.write(h.scope, endpoint.url, null))
        // The ended session's queued clean-up runs after the new sign-in recorded its own state: it stays.
        retirement[0]!!.forget()
        assertEquals(2, store.read(next, endpoint.url)?.serverErrors)

        // The realm session ended (not just the channel): a late 403 records nothing either.
        val inactive = Harness(script = statuses(403))
        inactive.sessionActive = { false }
        assertEquals(MatrixClientError.SIGNED_OUT, assertThrows(MatrixClientException::class.java) { inactive.exchange() }.reason)
        assertNull(inactive.store.read(inactive.scope, endpoint.url))
        // A session issued after the realm session ended is logged out, never left live.
        val late = Harness(script = statuses(200))
        late.sessionActive = { false }
        assertEquals(MatrixClientError.SIGNED_OUT, assertThrows(MatrixClientException::class.java) { late.exchange() }.reason)
        assertEquals(listOf("Bearer syt_access"), late.logouts.toList())
        // A closed channel (its fence) is not the realm session: the 403 is still recorded.
        lateinit var closed: Harness
        closed = Harness { _, request -> closed.fence.invalidate(); reply(request, 403, "{}") }
        assertEquals(MatrixExchangeOutcome.AccessEnded, closed.exchange())
        assertEquals(true, closed.store.read(closed.scope, endpoint.url)?.accessEnded)
    }

    @Test fun accountAndTenantRecordsSurviveANewProcess() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-account").toFile()
        val store = FileMatrixSessionExchangeDeadlines(directory)
        val scope = store.beginSession(ISSUER, "sub-1")
        store.writeAccount(scope, server, MatrixExchangeAccountState(accessEnded = true, removalPending = true))
        store.writeTenant(scope, "ORG-1", "atelier")
        val reopened = FileMatrixSessionExchangeDeadlines(directory)
        val again = reopened.beginSession(ISSUER, "sub-1")
        assertEquals(MatrixExchangeAccountState(accessEnded = true, removalPending = true), reopened.readAccount(again, server.uppercase()))
        assertEquals("atelier", reopened.readTenant(again, "org-1"))
        assertEquals(MatrixExchangeAccountState(), reopened.readAccount(reopened.beginSession(ISSUER, "sub-2"), server))
        assertTrue(directory.walk().none { "kodera" in it.name || "atelier" in it.name })
    }

    /**
     * A real `503` with a `Retry-After` past `Int.MAX_VALUE`: OkHttp's own follow-up logic never parses it (it
     * would throw), and the exchange keeps the whole wait as the endpoint's deadline.
     */
    @Test fun aRealServiceUnavailableWithAHugeRetryAfterIsKeptAsTheDeadline() {
        val huge = "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 9999999999\r\nContent-Length: 0\r\n\r\n"
        LoopbackServer(listOf(huge, ok)).use { loopback ->
            val clock = Clock()
            val sent = java.util.concurrent.atomic.AtomicInteger()
            // Only the address changes: the request leaves through the client's real OkHttp chain.
            val client = MatrixSessionExchangeClient(Interceptor { chain ->
                val original = chain.request()
                sent.incrementAndGet()
                chain.proceed(original.newBuilder().url(loopback.url).build()).newBuilder().request(original).build()
            }, { clock.now }, { _, _ -> error("no wait is slept") }, { 0.0 })
            val outcome = client.exchange(endpoint, server, user, installation, { "idt-1" }, SessionFence())
            assertEquals(MatrixExchangeOutcome.Deferred(clock.now + 9_999_999_999_000L), outcome)
            assertEquals(1, loopback.requests.get())
            assertEquals(1, sent.get())
        }
        // The stub seam reads the same header the same way.
        val stubbed = Harness(script = statuses(503, retryAfter = "9999999999"))
        assertEquals(MatrixExchangeOutcome.Deferred(stubbed.now + 9_999_999_999_000L), stubbed.exchange())
    }

    /** Matrix's `/refresh` body is one-shot: a `503` with `Retry-After: 0` never sends the single-use token twice. */
    @Test fun aRealRefreshIsNeverReplayedOnA503WithRetryAfterZero() {
        LoopbackServer(listOf(unavailableNow, ok)).use { loopback ->
            CoreRequester("https://core.test", io.kodera.android.domain.LoopbackPolicy.ADMIT_FOR_DEVELOPMENT, FakeTokens()).use { requester ->
                MatrixRoomClient(requester, io.kodera.android.domain.LoopbackPolicy.ADMIT_FOR_DEVELOPMENT).use { room ->
                    val failure = assertThrows(MatrixClientException::class.java) { room.refreshSession(loopback.origin, "syr-once") }
                    assertEquals(MatrixClientError.SERVICE_UNAVAILABLE, failure.reason)
                }
            }
            assertEquals("the refresh token went out once", 1, loopback.requests.get())
        }
    }

    // ---- Round 4 ----

    /** `403`: the account's end, with its removal pending, is written before the endpoint's hold, and survives a stop. */
    @Test fun accessEndedWritesTheAccountsEndFirstAndItSurvivesAStopBeforeTheCallerEndsIt() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-403-first").toFile()
        val files = FileMatrixSessionExchangeDeadlines(directory)
        val order = CopyOnWriteArrayList<String>()
        val store = object : MatrixSessionExchangeDeadlines by files {
            override fun store(scope: MatrixExchangeScope, record: String, value: String?): Boolean {
                order += record.substringBefore('\n')
                return files.store(scope, record, value)
            }
        }
        val h = Harness(store = store, script = statuses(403))
        assertEquals(MatrixExchangeOutcome.AccessEnded, h.exchange())
        assertEquals(listOf("account", "endpoint"), order.toList())
        // The process stops here, before any account is ended: the next one reads the end from disk.
        val reopened = FileMatrixSessionExchangeDeadlines(directory)
        assertEquals(MatrixExchangeAccountState(accessEnded = true, removalPending = true),
            reopened.readAccount(reopened.beginSession(ISSUER, "sub-1"), server))

        // A realm session that ended meanwhile records neither.
        val inactive = Harness(script = statuses(403))
        inactive.sessionActive = { false }
        assertEquals(MatrixClientError.SIGNED_OUT, assertThrows(MatrixClientException::class.java) { inactive.exchange() }.reason)
        assertEquals(MatrixExchangeAccountState(), inactive.store.readAccount(inactive.scope, server))
        assertNull(inactive.store.read(inactive.scope, endpoint.url))
    }

    /** A directory (or an ancestor) that cannot be searched is an outage, never an empty store. */
    @Test fun anUnsearchableDirectoryFailsClosedInsteadOfReadingAsEmpty() {
        val parent = java.nio.file.Files.createTempDirectory("exchange-perm").toFile()
        val directory = java.io.File(parent, "state")
        val store = FileMatrixSessionExchangeDeadlines(directory)
        val scope = store.beginSession(ISSUER, "sub-1")
        store.writeAccount(scope, server, MatrixExchangeAccountState(accessEnded = true, removalPending = true))
        store.write(scope, endpoint.url, MatrixExchangeHold(notBeforeMillis = 1_600_000L, recordedAtMillis = 1_000_000L))
        for (locked in listOf(directory, parent)) {
            try {
                check(locked.setReadable(false, false) && locked.setWritable(false, false) && locked.setExecutable(false, false))
                val reopened = FileMatrixSessionExchangeDeadlines(directory)
                val again = reopened.beginSession(ISSUER, "sub-1")
                assertThrows(MatrixExchangeStorageException::class.java) { reopened.readAccount(again, server) }
                assertThrows(MatrixExchangeStorageException::class.java) { reopened.read(again, endpoint.url) }
                assertThrows(MatrixExchangeStorageException::class.java) { reopened.readTenant(again, "org-1") }
                assertFalse("a clean-up that cannot list the records reports it",
                    FileMatrixSessionExchangeDeadlines(directory).beginRetirement(ISSUER).forget())
                val h = Harness(store = FileMatrixSessionExchangeDeadlines(directory), script = statuses(200))
                assertEquals(MatrixExchangeOutcome.StorageUnavailable, h.exchange())
                assertTrue("no ID token is sent", h.sent.isEmpty())
            } finally {
                locked.setReadable(true, false); locked.setWritable(true, false); locked.setExecutable(true, false)
            }
        }
        // Readable again: the records are there, and a directory never created still reads as empty.
        val reopened = FileMatrixSessionExchangeDeadlines(directory)
        assertEquals(MatrixExchangeAccountState(accessEnded = true, removalPending = true),
            reopened.readAccount(reopened.beginSession(ISSUER, "sub-1"), server))
        val fresh = FileMatrixSessionExchangeDeadlines(java.io.File(parent, "never-created"))
        assertNull(fresh.read(fresh.beginSession(ISSUER, "sub-1"), endpoint.url))
    }

    /** Twelve attempts with no four consecutive server answers among them: a transient end, never the fallback. */
    @Test fun spendingEveryAttemptIsNeverTheFallbacksUnavailable() {
        val codes = intArrayOf(503, 503, 503, 429, 503, 503, 503, 429, 503, 503, 429, 503)
        val h = Harness(script = statuses(*codes, retryAfter = "1"))
        val outcome = h.exchange()
        assertEquals(12, h.sent.size)
        assertEquals(MatrixExchangeOutcome.RateLimited, outcome)
        // Four in a row still lead on to the fallback.
        assertEquals(MatrixExchangeOutcome.Unavailable, Harness(script = statuses(503, 503, 503, 503)).exchange())
    }

    /** The store refused the late `200`'s write (its realm session retired): logged out, even with the default check. */
    @Test fun aLateSessionOfARetiredRealmSessionIsLoggedOutWithTheDefaultCheck() {
        lateinit var h: Harness
        h = Harness { _, request -> h.store.beginRetirement(ISSUER); reply(request, 200, session()) }
        val error = assertThrows(MatrixClientException::class.java) {
            h.client.exchange(endpoint, server, user, installation, { "idt-1" }, h.fence, scope = h.scope)
        }
        assertEquals(MatrixClientError.SIGNED_OUT, error.reason)
        assertEquals(listOf("Bearer syt_access"), h.logouts.toList())
        // A live realm session keeps its session.
        val live = Harness(script = statuses(200))
        assertTrue(live.client.exchange(endpoint, server, user, installation, { "idt-1" }, live.fence, scope = live.scope)
            is MatrixExchangeOutcome.Issued)
        assertTrue(live.logouts.isEmpty())
    }

    /** A clean-up that cannot remove every retired record says so; once storage recovers, it finishes. */
    @Test fun aRetirementThatCannotRemoveItsRecordsReportsIt() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-forget").toFile()
        val store = FileMatrixSessionExchangeDeadlines(directory)
        val scope = store.beginSession(ISSUER, "sub-1")
        store.writeAccount(scope, server, MatrixExchangeAccountState(accessEnded = true, removalPending = true))
        val retirement = store.beginRetirement(ISSUER)
        try {
            check(directory.setWritable(false, false))
            assertFalse(retirement.forget())
            assertEquals("still on disk for the next process", 1, directory.listFiles()!!.size)
        } finally { directory.setWritable(true, false) }
        assertTrue(FileMatrixSessionExchangeDeadlines(directory).beginRetirement(ISSUER).forget())
        assertTrue(directory.listFiles()!!.isEmpty())
        val reopened = FileMatrixSessionExchangeDeadlines(directory)
        assertEquals(MatrixExchangeAccountState(), reopened.readAccount(reopened.beginSession(ISSUER, "sub-1"), server))
    }

    // ---- Round 5 ----

    /**
     * `403` against a warm account: the end is published in memory before the account's record is written, so
     * a check made while that write runs (non-blocking or not) already sees it.
     */
    @Test fun accessEndedIsPublishedInMemoryBeforeItIsWritten() {
        val inner = MatrixSessionExchangeDeadlines.InMemory()
        val scope = inner.beginSession(ISSUER, "sub-1")
        val account = MatrixExchangeAccount(MatrixExchangeAccountRecord(
            read = { inner.readAccount(scope, server) },
            write = { state -> inner.writeAccount(scope, server, state) },
            remove = { true },
        ))
        account.checkNotEnded()
        account.checkNotEndedNow()
        val seenAtWrite = CopyOnWriteArrayList<String>()
        val store = object : MatrixSessionExchangeDeadlines by inner {
            override fun store(scope: MatrixExchangeScope, record: String, value: String?): Boolean {
                if (record.startsWith("account\n")) {
                    seenAtWrite += runCatching { account.checkNotEndedNow() }.exceptionOrNull()
                        ?.let { (it as MatrixClientException).reason.name } ?: "live"
                    seenAtWrite += runCatching { account.checkNotEnded() }.exceptionOrNull()
                        ?.let { (it as MatrixClientException).reason.name } ?: "live"
                }
                return inner.store(scope, record, value)
            }
        }
        val h = Harness(store = store, script = statuses(403))
        h.scope = scope
        val outcome = h.client.exchange(endpoint, server, user, installation, { "idt-1" }, h.fence, scope = scope,
            onAccessEnded = { account.markEndedNow() })
        assertEquals(MatrixExchangeOutcome.AccessEnded, outcome)
        assertEquals(listOf(MatrixClientError.ACCESS_ENDED.name, MatrixClientError.ACCESS_ENDED.name), seenAtWrite.toList())
        // A realm session that already ended publishes nothing.
        var published = 0
        val inactive = Harness(script = statuses(403))
        inactive.sessionActive = { false }
        assertThrows(MatrixClientException::class.java) {
            inactive.client.exchange(endpoint, server, user, installation, { "idt-1" }, inactive.fence, scope = inactive.scope,
                sessionActive = { false }, onAccessEnded = { published++ })
        }
        assertEquals(0, published)
    }

    /**
     * A store directory that lists but cannot be searched (mode `0400`): listing fails closed, a removal is never
     * taken as done, and the ended account's record stays on disk until the directory answers again.
     */
    @Test fun aListableButUnsearchableDirectoryNeverReportsAFinishedCleanUp() {
        val directory = java.nio.file.Files.createTempDirectory("exchange-0400").toFile()
        val store = FileMatrixSessionExchangeDeadlines(directory)
        val scope = store.beginSession(ISSUER, "sub-1")
        store.writeAccount(scope, server, MatrixExchangeAccountState(accessEnded = true, removalPending = true))
        val path = directory.toPath()
        val retirement = FileMatrixSessionExchangeDeadlines(directory).beginRetirement(ISSUER)
        try {
            java.nio.file.Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("r--------"))
            assertEquals("names are listable", 1, directory.list()?.size)
            val other = FileMatrixSessionExchangeDeadlines(directory)
            val again = other.beginSession(ISSUER, "sub-1")
            assertThrows(MatrixExchangeStorageException::class.java) { other.readAccount(again, server) }
            assertThrows("a removal is asked of the file system",
                MatrixExchangeStorageException::class.java) { other.writeAccount(again, server, MatrixExchangeAccountState()) }
            assertFalse("the clean-up is not done", retirement.forget())
            assertFalse(FileMatrixSessionExchangeDeadlines(directory).beginRetirement(ISSUER).forget())
        } finally {
            java.nio.file.Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        }
        assertEquals("the ended account's record is untouched", 1, directory.listFiles()!!.size)
        val reader = FileMatrixSessionExchangeDeadlines(directory)
        assertEquals(MatrixExchangeAccountState(accessEnded = true, removalPending = true),
            reader.readAccount(reader.beginSession(ISSUER, "sub-1"), server))
        // Searchable again: the owed clean-up finishes.
        assertTrue(retirement.forget())
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    private fun mixed(last: Int, lastRetryAfter: String): (Int, Request) -> Response = { n, request ->
        val codes = intArrayOf(503, 503, 503, 429, 503, 503, 503, 429, 503, 503, 429, last, 200)
        reply(request, codes[n - 1], if (codes[n - 1] == 200) session() else "{}",
            mapOf("Retry-After" to if (n == 12) lastRetryAfter else "1"),
            if (codes[n - 1] == 200) "application/json" else "application/problem+json")
    }

    /** The twelfth attempt answers `503` with `Retry-After: 600`: the attempts are spent, the wait still holds. */
    @Test fun aServerWaitOnTheLastAttemptIsKeptOnceTheAttemptsAreSpent() {
        val h = Harness(script = mixed(503, "600"))
        assertEquals(MatrixExchangeOutcome.RateLimited, h.exchange())
        assertEquals(MatrixSessionExchangeClient.MAX_ATTEMPTS, h.sent.size)
        val at = h.now
        assertEquals(MatrixExchangeOutcome.Deferred(at + 600_000L), h.exchange())
        assertEquals(MatrixExchangeOutcome.Deferred(at + 600_000L), h.exchange(waitOutside = true))
        h.now = at + 599_999L
        assertEquals(MatrixExchangeOutcome.Deferred(at + 600_000L), h.exchange())
        assertEquals("nothing goes out before the deadline", MatrixSessionExchangeClient.MAX_ATTEMPTS, h.sent.size)
        h.now = at + 600_000L
        assertTrue(h.exchange() is MatrixExchangeOutcome.Issued)
        assertEquals(at + 600_000L, h.sent.last().atMillis)
    }

    /** The twelfth attempt is the fourth consecutive `503`, with `Retry-After: 600`: the fallback's, and its wait holds. */
    @Test fun aFourthConsecutiveServerErrorOnTheLastAttemptKeepsItsRetryAfter() {
        val codes = intArrayOf(503, 503, 503, 429, 503, 503, 503, 429, 503, 503, 503, 503, 200)
        val h = Harness { n, request ->
            reply(request, codes[n - 1], if (codes[n - 1] == 200) session() else "{}",
                mapOf("Retry-After" to if (n == 12) "600" else "1"),
                if (codes[n - 1] == 200) "application/json" else "application/problem+json")
        }
        assertEquals(MatrixExchangeOutcome.Unavailable, h.exchange())
        assertEquals(MatrixSessionExchangeClient.MAX_ATTEMPTS, h.sent.size)
        val at = h.now
        assertEquals(MatrixExchangeOutcome.Deferred(at + 600_000L), h.exchange())
        assertEquals("nothing goes out before the deadline", MatrixSessionExchangeClient.MAX_ATTEMPTS, h.sent.size)
        // Without a Retry-After the spent run leaves nothing behind.
        val plain = Harness(script = statuses(503, 503, 503, 503, 200))
        assertEquals(MatrixExchangeOutcome.Unavailable, plain.exchange())
        assertTrue(plain.exchange() is MatrixExchangeOutcome.Issued)
    }

    /** The twelfth attempt is the first `409`, with `Retry-After: 600`: transient, never the fallback, and its wait holds. */
    @Test fun aFirstConflictOnTheLastAttemptIsNeverTheFallback() {
        val h = Harness(script = mixed(409, "600"))
        assertEquals(MatrixExchangeOutcome.RateLimited, h.exchange())
        assertEquals(MatrixSessionExchangeClient.MAX_ATTEMPTS, h.sent.size)
        val at = h.now
        assertEquals(MatrixExchangeOutcome.Deferred(at + 600_000L), h.exchange())
        assertEquals(MatrixSessionExchangeClient.MAX_ATTEMPTS, h.sent.size)
        // A second `409` in one sequence is still the fallback's.
        assertEquals(MatrixExchangeOutcome.Unavailable, Harness(script = statuses(409, 409, retryAfter = "1")).exchange())
    }

    // ---- Round 8 ----

    /**
     * Every write that creates the directory syncs the parent of each directory it created, outermost first; every
     * replacement and every removal syncs the directory itself. A removal of nothing syncs nothing.
     */
    @Test fun everyReplacementRemovalAndCreatedDirectoryIsSynced() {
        val root = java.nio.file.Files.createTempDirectory("exchange-sync").toFile()
        val directory = java.io.File(root, "a/b")
        val synced = CopyOnWriteArrayList<java.nio.file.Path>()
        val store = FileMatrixSessionExchangeDeadlines(directory) { synced.add(it) }
        val scope = store.beginSession("https://id.kodera.test/realms/kodera", "sub-1")
        assertTrue(store.writeTenant(scope, "org-1", "atelier"))
        assertEquals("the created directories' parents, then the directory",
            listOf(root, java.io.File(root, "a"), directory).map { it.toPath() }, synced.toList())
        synced.clear()
        assertTrue(store.writeTenant(scope, "org-1", "studio"))
        assertEquals(listOf(directory.toPath()), synced.toList())
        synced.clear()
        assertTrue(store.store(scope, "tenant\norg-1", null))
        assertEquals("a removal syncs the directory", listOf(directory.toPath()), synced.toList())
        synced.clear()
        assertTrue(store.store(scope, "tenant\norg-1", null))
        assertTrue("nothing removed, nothing synced", synced.isEmpty())
    }

    /** A directory sync that fails fails the write closed; the value still holds for the process, and the sync stays owed. */
    @Test fun aDirectorySyncThatFailsFailsTheWriteClosed() {
        val root = java.nio.file.Files.createTempDirectory("exchange-sync-fail").toFile()
        val directory = java.io.File(root, "holds")
        var failing = true
        val synced = CopyOnWriteArrayList<java.nio.file.Path>()
        val store = FileMatrixSessionExchangeDeadlines(directory) { path ->
            if (failing) throw IOException("sync refused")
            synced.add(path)
        }
        val scope = store.beginSession("https://id.kodera.test/realms/kodera", "sub-1")
        assertThrows(MatrixExchangeStorageException::class.java) { store.writeTenant(scope, "org-1", "atelier") }
        assertEquals("honoured in this process", "atelier", store.readTenant(scope, "org-1"))
        failing = false
        assertTrue(store.writeTenant(scope, "org-1", "atelier"))
        assertEquals("the parent's sync was still owed", listOf(root.toPath(), directory.toPath()), synced.toList())
        failing = true
        assertThrows(MatrixExchangeStorageException::class.java) { store.store(scope, "tenant\norg-1", null) }
        assertNull("a removal whose sync failed still reads as absent here", store.readTenant(scope, "org-1"))
        // The production sync flushes a real directory without failing.
        val real = FileMatrixSessionExchangeDeadlines(java.io.File(root, "real"))
        val realScope = real.beginSession("https://id.kodera.test/realms/kodera", "sub-1")
        assertTrue(real.writeTenant(realScope, "org-1", "atelier"))
        assertTrue(real.store(realScope, "tenant\norg-1", null))
    }

    // ---- Round 9 ----

    /**
     * A retirement's removal whose directory sync failed is not durable: the file is gone, but every retry runs the
     * sync again (never "nothing left to delete, done"), and the removal counts only once a sync succeeds.
     */
    @Test fun aRemovalWhoseDirectorySyncFailedStaysOwedAcrossRetries() {
        val root = java.nio.file.Files.createTempDirectory("exchange-delete-sync").toFile()
        val directory = java.io.File(root, "holds")
        val issuer = "https://id.kodera.test/realms/kodera"
        var failing = false
        val attempts = CopyOnWriteArrayList<java.nio.file.Path>()
        val store = FileMatrixSessionExchangeDeadlines(directory) { path ->
            attempts.add(path)
            if (failing) throw IOException("sync refused")
        }
        val scope = store.beginSession(issuer, "sub-1")
        assertTrue(store.writeTenant(scope, "org-1", "atelier"))
        val retirement = store.beginRetirement(issuer)
        failing = true
        attempts.clear()
        assertFalse("the delete landed but its sync failed", retirement.forget())
        assertEquals(listOf(directory.toPath()), attempts.toList())
        assertTrue("the file itself is gone", directory.listFiles().orEmpty().none { !it.name.endsWith(".tmp") })
        attempts.clear()
        assertFalse("nothing left to delete, but the sync is still owed", retirement.forget())
        assertEquals("the retry ran the sync again", listOf(directory.toPath()), attempts.toList())
        failing = false
        attempts.clear()
        assertTrue(retirement.forget())
        assertEquals("the owed sync ran once more, and succeeded", listOf(directory.toPath()), attempts.toList())
        attempts.clear()
        assertTrue("settled: nothing more is owed", retirement.forget())
        assertTrue(attempts.isEmpty())
    }

    /**
     * A removal lands but its directory sync fails, and the process stops. A fresh store over the same directory finds
     * nothing left to delete, yet still owes that sync: its retirement tries it (and fails closed while it fails), and
     * counts as done only once a sync succeeds.
     */
    @Test fun aRemovalWhoseDirectorySyncFailedStaysOwedAcrossARestart() {
        val root = java.nio.file.Files.createTempDirectory("exchange-delete-restart").toFile()
        val directory = java.io.File(root, "holds")
        val issuer = "https://id.kodera.test/realms/kodera"
        var failing = false
        val attempts = CopyOnWriteArrayList<java.nio.file.Path>()
        val sync: (java.nio.file.Path) -> Unit = { path ->
            attempts.add(path)
            if (failing) throw IOException("sync refused")
        }
        val before = FileMatrixSessionExchangeDeadlines(directory, sync)
        assertTrue(before.writeTenant(before.beginSession(issuer, "sub-1"), "org-1", "atelier"))
        failing = true
        assertFalse("the delete landed but its sync failed", before.beginRetirement(issuer).forget())
        assertTrue("the file itself is gone", directory.listFiles().orEmpty().none { !it.name.endsWith(".tmp") })

        val restarted = FileMatrixSessionExchangeDeadlines(directory, sync)
        attempts.clear()
        assertFalse("still owed after the restart", restarted.beginRetirement(issuer).forget())
        assertEquals("the restarted store tried the sync", listOf(directory.toPath()), attempts.toList())
        failing = false
        attempts.clear()
        assertTrue(restarted.beginRetirement(issuer).forget())
        assertEquals("the owed sync ran again, and succeeded", listOf(directory.toPath()), attempts.toList())
        attempts.clear()
        assertTrue("settled: nothing more is owed", restarted.beginRetirement(issuer).forget())
        assertTrue(attempts.isEmpty())
    }

    /** A store whose record write stalls until released, as a file and directory sync can. */
    private class StallingStore : EpochedMatrixExchangeStore() {
        val records = java.util.concurrent.ConcurrentHashMap<String, String>()
        @Volatile var stall: java.util.concurrent.CountDownLatch? = null
        val entered = java.util.concurrent.CountDownLatch(1)
        override fun readRaw(name: String): String? = records[name]
        override fun writeRaw(name: String, value: String?) {
            stall?.let { entered.countDown(); it.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            if (value == null) records.remove(name) else records[name] = value
        }
        override fun names(prefix: String): Collection<String> = records.keys.filter { it.startsWith(prefix) }
    }

    /**
     * A write is syncing when the member signs out: the retirement (and a new session's start) never waits for it,
     * and once the write returns, what it wrote is removed and never reaches the next session.
     */
    @Test fun aRetirementNeverWaitsForAStalledWriteAndTheWriteNeverOutlivesIt() {
        val issuer = "https://id.kodera.test/realms/kodera"
        val store = StallingStore()
        val scope = store.beginSession(issuer, "sub-1")
        val release = java.util.concurrent.CountDownLatch(1)
        store.stall = release
        val pool = java.util.concurrent.Executors.newCachedThreadPool()
        try {
            val writer = pool.submit<Boolean> { store.writeTenant(scope, "org-1", "atelier") }
            assertTrue(store.entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val retirement = pool.submit<MatrixExchangeRetirement> { store.beginRetirement(issuer) }
                .get(2, java.util.concurrent.TimeUnit.SECONDS)
            val next = pool.submit<MatrixExchangeScope> { store.beginSession(issuer, "sub-1") }
                .get(2, java.util.concurrent.TimeUnit.SECONDS)
            store.stall = null
            release.countDown()
            assertFalse("the overtaken write counts as refused", writer.get(10, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("removed again once it returned", store.records.isEmpty())
            assertNull(store.readTenant(next, "org-1"))
            assertTrue(retirement.forget())
            // The next session's own writes are kept.
            assertTrue(store.writeTenant(next, "org-1", "studio"))
            assertEquals("studio", store.readTenant(next, "org-1"))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }
}
