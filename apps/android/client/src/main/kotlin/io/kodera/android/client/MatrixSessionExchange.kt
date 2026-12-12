package io.kodera.android.client

import com.google.gson.JsonObject
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.UnknownHostException
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * The build-time switch of the Matrix session exchange (SRV-ADR-0027). Off in this build: no tenant read,
 * no forced ID-token refresh and no exchange request ever happens, and the Matrix sign-in works as before.
 * It is turned on together with the sign-out rule, so no exchanged session exists without it.
 */
object MatrixSessionExchangeSwitch {
    @JvmStatic val isCompiledOn: Boolean = false
}

/** An exchange URL Core advertised that passed the check; the URL is rebuilt from the checked host. */
class MatrixSessionExchangeEndpoint private constructor(val host: String) {
    val url: String get() = "https://$host$PATH"
    /** The homeserver's client-API origin: the exchange is served on it, and so is `/_matrix/client`. */
    val homeserverOrigin: String get() = "https://$host"
    val signOutUrl: String get() = "$url/sign-out"

    override fun equals(other: Any?): Boolean = other is MatrixSessionExchangeEndpoint && other.host == host
    override fun hashCode(): Int = host.hashCode()
    override fun toString(): String = "MatrixSessionExchangeEndpoint($host)"

    companion object {
        const val PATH = "/_kodera/matrix/session"

        /**
         * Null unless [raw] is exactly `https://{host}/_kodera/matrix/session`, where the host is [serverName] or
         * a DNS name under it: no port (`:443` included), user information, query, fragment, percent-encoding,
         * backslash, whitespace or other path. Runs before any network call.
         */
        fun validate(raw: String?, serverName: String): MatrixSessionExchangeEndpoint? {
            if (raw.isNullOrBlank() || raw.length > 512 || !raw.startsWith("https://")) return null
            if (raw.any { it.code !in 0x21..0x7E || it in "@?#%\\" }) return null
            val rest = raw.removePrefix("https://")
            val slash = rest.indexOf('/')
            if (slash <= 0 || rest.substring(slash) != PATH) return null
            val host = rest.substring(0, slash)
            val server = serverName.lowercase()
            if (host != host.lowercase() || !isDnsName(host) || !isDnsName(server)) return null
            if (host != server && !host.endsWith(".$server")) return null
            return MatrixSessionExchangeEndpoint(host)
        }

        private fun isDnsName(value: String): Boolean = value.length in 1..253 && value.split('.').let { labels ->
            labels.size >= 2 && labels.all { label ->
                label.length in 1..63 && label.first() != '-' && label.last() != '-' &&
                    label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
            }
        }
    }
}

/** What one exchange came to. Only [Unavailable] may lead to the interactive fallback, and only behind its gates. */
sealed interface MatrixExchangeOutcome {
    class Issued(val session: PersistedMatrixSession) : MatrixExchangeOutcome {
        override fun toString(): String = "Issued(<redacted>)"
    }
    /** A `3xx`, `404`, `405`, a second `409`, a fourth consecutive `502`/`503`/`504`, or an answer outside the contract. */
    data object Unavailable : MatrixExchangeOutcome
    /** `401` twice, or no fresh ID token: never a fallback, and never counted toward Core's repeated-`401` rule. */
    data object IdentityUnavailable : MatrixExchangeOutcome
    /** `403 access-ended`: terminal for this homeserver. */
    data object AccessEnded : MatrixExchangeOutcome
    /** `429` after its bounded retries. */
    data object RateLimited : MatrixExchangeOutcome
    /** A `Retry-After` longer than the foreground wait is pending for this endpoint: nothing was sent. */
    data class Deferred(val notBeforeMillis: Long) : MatrixExchangeOutcome
    /** The network failed through the back-off. Not a fallback. */
    data class Transport(val reason: TransportFailure) : MatrixExchangeOutcome
}

/**
 * The client side of `POST /_kodera/matrix/session` (SRV-ADR-0027). One instance per process keeps each
 * endpoint's `Retry-After` deadline, so a long wait is honoured across attempts, polls and taps.
 *
 * Every request goes out on its own OkHttp client: no proxy, no redirect, no cookie, no cache, no
 * authenticator, no connection retry. The body is exactly `{"installation_id", "role": "app"}`, and the
 * bearer is a fresh ID token taken once per request from [exchange]'s `idToken`. The status is decided
 * from the response line before any body is read; only a `200` body is read, capped at 64 KiB.
 */
class MatrixSessionExchangeClient internal constructor(
    private val http: OkHttpClient,
    private val clockMillis: () -> Long,
    private val sleep: (Long, SessionFence) -> Unit,
    private val jitter: () -> Double,
) {
    constructor() : this(buildHttpClient(null), System::currentTimeMillis, ::fencedSleep, { RANDOM.nextDouble() })

    internal constructor(testInterceptor: Interceptor, clockMillis: () -> Long, sleep: (Long, SessionFence) -> Unit,
        jitter: () -> Double) : this(buildHttpClient(testInterceptor), clockMillis, sleep, jitter)

    /** Host tests: [httpStub] answers every request, as [MatrixRoomClient]'s does; time and jitter are the test's. */
    constructor(httpStub: MatrixHttpStub, clockMillis: () -> Long, sleep: (Long, SessionFence) -> Unit, jitter: () -> Double) :
        this(buildHttpClient(MatrixRoomClient.stubToInterceptor(httpStub)), clockMillis, sleep, jitter)

    /** The OkHttp policy, for tests. */
    internal val policy: OkHttpClient get() = http

    private class Hold(val notBeforeMillis: Long, val serverErrors: Int)
    private val holds = HashMap<String, Hold>()

    /**
     * Exchanges a fresh ID token for an `app` session of [expectedUserId] on [endpoint]'s homeserver.
     * Blocks, back-off included (each wait at most [FOREGROUND_WAIT_CAP_MILLIS]); [fence] ends a wait at
     * once and stops before the next request, but never cuts a request in flight.
     *
     * A `200` that arrives after [fence] was invalidated, or that fails the contract, is logged out at once
     * with its own token before this returns or throws.
     *
     * @throws MatrixClientException [MatrixClientError.SIGNED_OUT] when [fence] was invalidated.
     */
    fun exchange(
        endpoint: MatrixSessionExchangeEndpoint,
        serverName: String,
        expectedUserId: String,
        installationId: String,
        idToken: () -> String?,
        fence: SessionFence,
    ): MatrixExchangeOutcome {
        fence.checkActive()
        if (!INSTALLATION_ID.matches(installationId)) return MatrixExchangeOutcome.Unavailable
        val key = endpoint.url
        var serverErrors = synchronized(holds) {
            val hold = holds[key]
            if (hold != null && clockMillis() < hold.notBeforeMillis) {
                return MatrixExchangeOutcome.Deferred(hold.notBeforeMillis)
            }
            holds.remove(key)
            hold?.serverErrors ?: 0
        }
        var unauthorized = 0
        var conflicts = 0
        var rateLimited = 0
        var transportErrors = 0
        val body = JsonObject().apply {
            addProperty("installation_id", installationId)
            addProperty("role", "app")
        }.toString().toByteArray(Charsets.UTF_8)
        while (true) {
            fence.checkActive()
            val token = idToken()?.takeIf { it.length in 1..8192 && it.all { c -> c.code in 0x21..0x7E } }
                ?: return MatrixExchangeOutcome.IdentityUnavailable
            fence.checkActive()
            when (val answer = send(endpoint, token, body, fence)) {
                is Answer.Session -> return issued(answer.body, endpoint, serverName, expectedUserId, fence)
                is Answer.Failed -> {
                    serverErrors = 0
                    if (++transportErrors > MAX_SERVER_RETRIES) return MatrixExchangeOutcome.Transport(answer.reason)
                    val wait = withJitter(backoffMillis(transportErrors, null))
                    if (!waitOrHold(key, wait, 0, fence)) return MatrixExchangeOutcome.Transport(answer.reason)
                }
                is Answer.Status -> when (answer.code) {
                    401 -> {
                        serverErrors = 0
                        if (++unauthorized > 1) return MatrixExchangeOutcome.IdentityUnavailable
                    }
                    403 -> return MatrixExchangeOutcome.AccessEnded
                    409 -> {
                        serverErrors = 0
                        if (++conflicts > 1) return MatrixExchangeOutcome.Unavailable
                        val wait = (answer.retryAfterSeconds ?: CONFLICT_DEFAULT_SECONDS) * 1000L
                        waitOrHold(key, wait, 0, fence).let { if (!it) return deferred(key) }
                    }
                    429 -> {
                        serverErrors = 0
                        if (++rateLimited > MAX_RATE_LIMIT_RETRIES) return MatrixExchangeOutcome.RateLimited
                        val wait = (answer.retryAfterSeconds ?: SERVER_DEFAULT_SECONDS) * 1000L
                        waitOrHold(key, wait, 0, fence).let { if (!it) return deferred(key) }
                    }
                    502, 503, 504 -> {
                        transportErrors = 0
                        if (++serverErrors > MAX_SERVER_RETRIES) return MatrixExchangeOutcome.Unavailable
                        val wait = withJitter(backoffMillis(serverErrors, answer.retryAfterSeconds))
                        waitOrHold(key, wait, serverErrors, fence).let { if (!it) return deferred(key) }
                    }
                    // 3xx (never followed), 404, 405, and every other answer outside the contract.
                    else -> return MatrixExchangeOutcome.Unavailable
                }
            }
        }
    }

    /** Best effort `/logout` of a session the exchange issued, with its own token, on the exchange's client. */
    fun logout(session: PersistedMatrixSession) = logout(session.homeserverOrigin, session.accessToken)

    private fun logout(homeserverOrigin: String, accessToken: String) {
        if (accessToken.isEmpty() || accessToken.length > 4096 || accessToken.any { it.code !in 0x21..0x7E }) return
        val request = try {
            Request.Builder().url("$homeserverOrigin/_matrix/client/v3/logout")
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json").header("Cache-Control", "no-store")
                .post("{}".toByteArray(Charsets.UTF_8).toRequestBody(JSON))
                .build()
        } catch (_: IllegalArgumentException) { return }
        try { http.newCall(request).execute().close() } catch (_: IOException) { }
    }

    private fun issued(body: ByteArray?, endpoint: MatrixSessionExchangeEndpoint, serverName: String,
        expectedUserId: String, fence: SessionFence): MatrixExchangeOutcome {
        val root = body?.let { runCatching { StrictJson.parse(it, BODY_LIMIT).objectValue() }.getOrNull() }
            ?: return MatrixExchangeOutcome.Unavailable
        val access = (root["access_token"] as? JsonValue.StringValue)?.value
        fun refuse(): MatrixExchangeOutcome {
            access?.let { logout(endpoint.homeserverOrigin, it) }
            return MatrixExchangeOutcome.Unavailable
        }
        if (root.keys != RESPONSE_KEYS) return refuse()
        val userId = (root["user_id"] as? JsonValue.StringValue)?.value
        val deviceId = (root["device_id"] as? JsonValue.StringValue)?.value
        val refresh = (root["refresh_token"] as? JsonValue.StringValue)?.value
        val expires = runCatching { root.getValue("expires_in_ms").integerValue() }.getOrNull()
        if (userId == null || userId != expectedUserId || !userId.endsWith(":${serverName.lowercase()}") ||
            deviceId == null || !DEVICE_ID.matches(deviceId) || access == null || !validToken(access) ||
            refresh == null || !validToken(refresh) || expires == null || expires < 1) return refuse()
        val session = try {
            PersistedMatrixSession(endpoint.homeserverOrigin, serverName.lowercase(), userId, deviceId, access, refresh)
        } catch (_: MatrixClientException) { return refuse() }
        // Issued after the member left: logged out before the cancellation surfaces.
        if (fence.isInvalidated) {
            logout(session)
            throw MatrixClientException(MatrixClientError.SIGNED_OUT)
        }
        return MatrixExchangeOutcome.Issued(session)
    }

    private fun deferred(key: String): MatrixExchangeOutcome =
        MatrixExchangeOutcome.Deferred(synchronized(holds) { holds[key]?.notBeforeMillis ?: clockMillis() })

    /** Sleeps [millis] when it fits the foreground cap; otherwise records the endpoint's deadline and returns false. */
    private fun waitOrHold(key: String, millis: Long, serverErrors: Int, fence: SessionFence): Boolean {
        if (millis > FOREGROUND_WAIT_CAP_MILLIS) {
            synchronized(holds) { holds[key] = Hold(clockMillis() + millis, serverErrors) }
            return false
        }
        sleep(millis, fence)
        fence.checkActive()
        return true
    }

    private fun withJitter(millis: Long): Long = millis + (millis * MAX_JITTER * jitter().coerceIn(0.0, 1.0)).toLong()

    private sealed interface Answer {
        class Session(val body: ByteArray?) : Answer
        class Status(val code: Int, val retryAfterSeconds: Long?) : Answer
        class Failed(val reason: TransportFailure) : Answer
    }

    private fun send(endpoint: MatrixSessionExchangeEndpoint, idToken: String, body: ByteArray, fence: SessionFence): Answer {
        val request = try {
            Request.Builder().url(endpoint.url)
                .header("Authorization", "Bearer $idToken")
                .header("Accept", "application/json, application/problem+json")
                .header("Accept-Encoding", "identity")
                .header("Cache-Control", "no-store")
                .post(body.toRequestBody(JSON))
                .build()
        } catch (_: IllegalArgumentException) { return Answer.Status(0, null) }
        // Never cancelled by [fence]: a session the service already issued must reach [issued], which logs it
        // out when the member has left. The call is bounded by its own timeouts.
        return try {
            http.newCall(request).execute().use { response ->
                val redirected = response.code in 300..399 || response.priorResponse != null ||
                    response.request.url.toString() != endpoint.url
                // The status decides first; an error body is never read, whatever its size.
                if (redirected) Answer.Status(response.code.coerceIn(300, 399), null)
                else if (response.code == 200) Answer.Session(readBounded(response))
                else Answer.Status(response.code, retryAfterSeconds(response))
            }
        } catch (error: IOException) {
            fence.checkActive()
            Answer.Failed(reason(error))
        }
    }

    internal companion object {
        /** A wait longer than this is not slept in the foreground: the endpoint's deadline is kept instead. */
        const val FOREGROUND_WAIT_CAP_MILLIS = 360_000L
        const val BODY_LIMIT = 64 * 1024
        const val MAX_SERVER_RETRIES = 3
        const val MAX_RATE_LIMIT_RETRIES = 3
        const val CONFLICT_DEFAULT_SECONDS = 30L
        const val SERVER_DEFAULT_SECONDS = 15L
        private const val MAX_BACKOFF_SECONDS = 60L
        private const val MAX_RETRY_AFTER_SECONDS = 86_400L
        private const val MAX_JITTER = 0.2
        private val JSON = "application/json".toMediaType()
        private val RANDOM = SecureRandom()
        private val INSTALLATION_ID = Regex("[A-Za-z0-9_-]{22,43}")
        private val DEVICE_ID = Regex("KDR[A-Z2-7]{26}")
        private val RESPONSE_KEYS = setOf("user_id", "device_id", "access_token", "refresh_token", "expires_in_ms")

        /** The n-th consecutive retry: `max(R, min(60, 15 × 2^(n−1)))` seconds, `R` being `Retry-After` (15 without one). */
        fun backoffMillis(retry: Int, retryAfterSeconds: Long?): Long {
            val exponential = minOf(MAX_BACKOFF_SECONDS, SERVER_DEFAULT_SECONDS shl (retry - 1).coerceIn(0, 8))
            return maxOf(retryAfterSeconds ?: SERVER_DEFAULT_SECONDS, exponential) * 1000L
        }

        private fun validToken(value: String): Boolean =
            value.toByteArray(Charsets.UTF_8).size in 1..4096 && value.all { it.code in 0x21..0x7E }

        /** Delta-seconds only; an HTTP date or anything else counts as absent. */
        private fun retryAfterSeconds(response: Response): Long? {
            val raw = response.header("Retry-After")?.trim() ?: return null
            if (raw.isEmpty() || raw.length > 10 || !raw.all { it in '0'..'9' }) return null
            return raw.toLong().takeIf { it >= 1 }?.coerceAtMost(MAX_RETRY_AFTER_SECONDS)
        }

        /** Declared length first, then the stream: null past [BODY_LIMIT]. */
        private fun readBounded(response: Response): ByteArray? = MatrixRoomClient.readBounded(response, BODY_LIMIT)

        private fun reason(error: IOException): TransportFailure = when (error) {
            is SSLException -> TransportFailure.TLS
            is InterruptedIOException -> TransportFailure.TIMEOUT
            is UnknownHostException, is ConnectException, is NoRouteToHostException -> TransportFailure.OFFLINE
            else -> TransportFailure.OTHER
        }

        fun buildHttpClient(testInterceptor: Interceptor?): OkHttpClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .apply { if (testInterceptor != null) addInterceptor(testInterceptor) }
            .build()

        /** Waits [millis], woken early by [fence]'s invalidation. */
        fun fencedSleep(millis: Long, fence: SessionFence) {
            val woken = CountDownLatch(1)
            val registration = fence.registerCancellation { woken.countDown() }
            try { woken.await(millis, TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw MatrixClientException(MatrixClientError.SIGNED_OUT)
            } finally { fence.unregisterCancellation(registration) }
        }
    }
}
