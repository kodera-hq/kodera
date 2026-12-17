package io.kodera.android.client

import io.kodera.android.domain.LoopbackPolicy
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RoomAccessClientTests {

    @Test
    fun grantsValidRoomAccessAndRedactsTokenInToString() {
        var seenRequest: MatrixHttpInspection? = null
        var seenCacheControl: String? = null
        val client = RoomAccessClient(
            loopback = LoopbackPolicy.REFUSE,
            testInterceptor = { chain ->
                val req = chain.request()
                val buf = okio.Buffer()
                req.body?.writeTo(buf)
                seenRequest = MatrixHttpInspection(req.method, req.url.toString(), req.header("Authorization"), buf.readUtf8())
                seenCacheControl = req.header("Cache-Control")
                jsonResponse(
                    req,
                    200,
                    """{"url":"wss://livekit.team.kodera.io","token":"secret-jwt-token-xyz","listen_only":false}""",
                )
            },
        )
        client.use {
            val outcome = it.requestGrantOnce(
                homeserverOrigin = "https://team.kodera.io",
                accessToken = "syt_valid_matrix_token",
                roomId = "!audio123:team.kodera.io",
                serverName = "team.kodera.io",
            )
            val granted = outcome as RoomAccessOutcome.Granted
            assertEquals("wss://livekit.team.kodera.io", granted.grant.url)
            assertEquals("secret-jwt-token-xyz", granted.grant.token)
            assertFalse(granted.grant.listenOnly)
            assertFalse(granted.grant.e2eeRequired)
            assertFalse("Token must never appear in toString()", granted.grant.toString().contains("secret-jwt-token-xyz"))
            assertTrue(granted.grant.toString().contains("<redacted>"))

            assertEquals("POST", seenRequest?.method)
            assertEquals("https://team.kodera.io/_kodera/rooms/token", seenRequest?.url)
            assertEquals("Bearer syt_valid_matrix_token", seenRequest?.authorizationHeader)
            assertEquals("""{"room_id":"!audio123:team.kodera.io"}""", seenRequest?.bodyUtf8)
            assertEquals("no-store", seenCacheControl)
        }
    }

    @Test
    fun failsClosedWhenE2eeRequiredIsTrue() {
        val client = RoomAccessClient(
            httpStub = {
                MatrixHttpReply(
                    200,
                    """{"url":"wss://team.kodera.io","token":"secret-e2ee-jwt","listen_only":false,"e2ee_required":true}""".toByteArray(),
                )
            },
        )
        client.use {
            val outcome = it.requestGrantOnce(
                homeserverOrigin = "https://team.kodera.io",
                accessToken = "syt_token",
                roomId = "!secret:team.kodera.io",
                serverName = "team.kodera.io",
            )
            assertEquals(RoomAccessOutcome.Failed(RoomAccessFailure.ConfidentialVoiceUnavailable), outcome)
        }
    }

    @Test
    fun validatesLiveKitUrlsStrictly() {
        // Valid wss: on exact server name, subdomain, with optional trailing slash
        assertEquals(
            "wss://team.kodera.io",
            RoomAccessClient.validateLiveKitUrl("wss://team.kodera.io", "team.kodera.io"),
        )
        assertEquals(
            "wss://rtc.team.kodera.io/",
            RoomAccessClient.validateLiveKitUrl("wss://rtc.team.kodera.io/", "team.kodera.io"),
        )

        // Rejected: other tenant, suffix attack, explicit port, path, userinfo, query, fragment, ws in release
        val rejected = listOf(
            "wss://other.kodera.io",
            "wss://evilteam.kodera.io",
            "wss://team.kodera.io:443",
            "wss://team.kodera.io:7880",
            "wss://team.kodera.io/rtc",
            "wss://user@team.kodera.io",
            "wss://team.kodera.io/?foo=bar",
            "wss://team.kodera.io/#frag",
            "ws://team.kodera.io",
            "ws://localhost:7880",
            "https://team.kodera.io",
            "wss://127.0.0.1",
            "wss://TEAM.kodera.io",
        )
        for (url in rejected) {
            assertNull("Expected refusal for $url", RoomAccessClient.validateLiveKitUrl(url, "team.kodera.io", LoopbackPolicy.REFUSE))
        }

        // Loopback ws: permitted ONLY when LoopbackPolicy.ADMIT_FOR_DEVELOPMENT is passed
        assertEquals(
            "ws://localhost:7880",
            RoomAccessClient.validateLiveKitUrl("ws://localhost:7880", "localhost", LoopbackPolicy.ADMIT_FOR_DEVELOPMENT),
        )
        assertEquals(
            "ws://127.0.0.1:7880/",
            RoomAccessClient.validateLiveKitUrl("ws://127.0.0.1:7880/", "localhost", LoopbackPolicy.ADMIT_FOR_DEVELOPMENT),
        )
        assertNull(RoomAccessClient.validateLiveKitUrl("ws://team.kodera.io", "team.kodera.io", LoopbackPolicy.ADMIT_FOR_DEVELOPMENT))
        assertNull(RoomAccessClient.validateLiveKitUrl("ws://localhost:7880/path", "localhost", LoopbackPolicy.ADMIT_FOR_DEVELOPMENT))
    }

    @Test
    fun rejectsMalformedInputsBeforeNetworkCall() {
        var calls = 0
        val client = RoomAccessClient(httpStub = { calls++; MatrixHttpReply(200, "{}".toByteArray()) })
        client.use {
            // Invalid room id (missing '!' or > 255 chars)
            assertEquals(
                RoomAccessOutcome.Failed(RoomAccessFailure.Malformed),
                it.requestGrantOnce("https://team.kodera.io", "syt_tok", "room_without_bang", "team.kodera.io"),
            )
            assertEquals(
                RoomAccessOutcome.Failed(RoomAccessFailure.Malformed),
                it.requestGrantOnce("https://team.kodera.io", "syt_tok", "!" + "a".repeat(255), "team.kodera.io"),
            )
            // Invalid token (control char / space / > 2048)
            assertEquals(
                RoomAccessOutcome.Failed(RoomAccessFailure.Malformed),
                it.requestGrantOnce("https://team.kodera.io", "bad token", "!r:team.kodera.io", "team.kodera.io"),
            )
            assertEquals(
                RoomAccessOutcome.Failed(RoomAccessFailure.Malformed),
                it.requestGrantOnce("https://team.kodera.io", "a".repeat(2049), "!r:team.kodera.io", "team.kodera.io"),
            )
            // Non-HTTPS origin in release
            assertEquals(
                RoomAccessOutcome.Failed(RoomAccessFailure.Malformed),
                it.requestGrantOnce("http://localhost:8008", "syt_tok", "!r:team.kodera.io", "team.kodera.io"),
            )
            assertEquals(0, calls)
        }
    }

    @Test
    fun mapsHttpErrorsRedirectsAndRateLimit() {
        val cases = listOf(
            400 to RoomAccessFailure.Malformed,
            401 to RoomAccessFailure.Unauthenticated,
            403 to RoomAccessFailure.Forbidden,
            503 to RoomAccessFailure.Unavailable,
            500 to RoomAccessFailure.Unavailable,
            302 to RoomAccessFailure.Network,
        )
        for ((status, expected) in cases) {
            val client = RoomAccessClient(httpStub = { MatrixHttpReply(status, "{}".toByteArray()) })
            client.use {
                assertEquals(
                    "HTTP $status",
                    RoomAccessOutcome.Failed(expected),
                    it.requestGrantOnce("https://team.kodera.io", "syt_tok", "!r:team.kodera.io", "team.kodera.io"),
                )
            }
        }

        // 429 with retry_after_s in JSON body
        RoomAccessClient(httpStub = {
            MatrixHttpReply(429, """{"retry_after_s":17}""".toByteArray())
        }).use {
            assertEquals(
                RoomAccessOutcome.Failed(RoomAccessFailure.RateLimited(17)),
                it.requestGrantOnce("https://team.kodera.io", "syt_tok", "!r:team.kodera.io", "team.kodera.io"),
            )
        }

        // 429 with Retry-After header fallback
        RoomAccessClient(httpStub = {
            MatrixHttpReply(429, "".toByteArray(), headers = mapOf("Retry-After" to "42"))
        }).use {
            assertEquals(
                RoomAccessOutcome.Failed(RoomAccessFailure.RateLimited(42)),
                it.requestGrantOnce("https://team.kodera.io", "syt_tok", "!r:team.kodera.io", "team.kodera.io"),
            )
        }
    }

    @Test
    fun retriesOnceAfter401RefreshAndStopsOnSecond401() {
        val seenAuth = mutableListOf<String?>()
        var refreshCalls = 0
        val client = RoomAccessClient(httpStub = { req ->
            seenAuth += req.authorizationHeader
            if (req.authorizationHeader == "Bearer fresh_token") {
                MatrixHttpReply(200, """{"url":"wss://team.kodera.io","token":"lk-jwt","listen_only":true}""".toByteArray())
            } else {
                MatrixHttpReply(401, "{}".toByteArray())
            }
        })
        client.use {
            val outcome = it.fetchGrant(
                homeserverOrigin = "https://team.kodera.io",
                tokenProvider = object : MatrixAccessTokenProvider {
                    override fun currentAccessToken() = "stale_token"
                    override fun refreshAccessToken(staleToken: String): String {
                        refreshCalls++
                        assertEquals("stale_token", staleToken)
                        return "fresh_token"
                    }
                },
                roomId = "!r:team.kodera.io",
                serverName = "team.kodera.io",
            )
            val granted = outcome as RoomAccessOutcome.Granted
            assertTrue(granted.grant.listenOnly)
            assertEquals(1, refreshCalls)
            assertEquals(listOf("Bearer stale_token", "Bearer fresh_token"), seenAuth)
        }

        // Second 401 never triggers a second refresh
        var secondRefreshCalls = 0
        var requestCount = 0
        RoomAccessClient(httpStub = {
            requestCount++
            MatrixHttpReply(401, "{}".toByteArray())
        }).use {
            val outcome = it.fetchGrant(
                homeserverOrigin = "https://team.kodera.io",
                tokenProvider = object : MatrixAccessTokenProvider {
                    override fun currentAccessToken() = "tok1"
                    override fun refreshAccessToken(staleToken: String): String {
                        secondRefreshCalls++
                        return "tok2"
                    }
                },
                roomId = "!r:team.kodera.io",
                serverName = "team.kodera.io",
            )
            assertEquals(RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated), outcome)
            assertEquals(1, secondRefreshCalls)
            assertEquals(2, requestCount)
        }
    }

    @Test
    fun networkErrorsAndInvalidatedFenceFailClosed() {
        RoomAccessClient(testInterceptor = { throw IOException("offline") }).use {
            assertEquals(
                RoomAccessOutcome.Failed(RoomAccessFailure.Network),
                it.requestGrantOnce("https://team.kodera.io", "tok", "!r:team.kodera.io", "team.kodera.io"),
            )
        }

        val fence = SessionFence().apply { invalidate() }
        var requests = 0
        RoomAccessClient(fence = fence, httpStub = { requests++; MatrixHttpReply(200, "{}".toByteArray()) }).use {
            assertEquals(
                RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated),
                it.requestGrantOnce("https://team.kodera.io", "tok", "!r:team.kodera.io", "team.kodera.io"),
            )
            assertEquals(0, requests)
        }
    }

    private fun jsonResponse(request: okhttp3.Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("HTTP $code")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
}
