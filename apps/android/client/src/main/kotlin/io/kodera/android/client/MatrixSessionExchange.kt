package io.kodera.android.client

import com.google.gson.JsonObject
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.UnknownHostException
import java.security.MessageDigest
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
    /** A `3xx`, `404`, `405`, a second `409`, the `502`/`503`/`504` and network retries spent, or an answer outside the contract. */
    data object Unavailable : MatrixExchangeOutcome
    /** `400`, `413`, `415` or `431`: the service answered and refused the request itself. Never a fallback. */
    data object RequestRejected : MatrixExchangeOutcome
    /** `401` twice, or no fresh ID token: never a fallback, and never counted toward Core's repeated-`401` rule. */
    data object IdentityUnavailable : MatrixExchangeOutcome
    /** `403 access-ended`: terminal for this homeserver. */
    data object AccessEnded : MatrixExchangeOutcome
    /** `429` after its bounded retries; its `Retry-After` is still kept as the endpoint's deadline. */
    data object RateLimited : MatrixExchangeOutcome
    /** A `Retry-After` longer than the foreground wait is pending for this endpoint: nothing was sent. */
    data class Deferred(val notBeforeMillis: Long) : MatrixExchangeOutcome
    /**
     * Only for a caller that waits itself: the endpoint's deadline is recorded and nothing more was sent.
     * Wait [millis], outside any lock, then call again; the retry counts carry over.
     */
    data class Wait(val millis: Long) : MatrixExchangeOutcome
    /** The network failed through the back-off. Not a fallback. */
    data class Transport(val reason: TransportFailure) : MatrixExchangeOutcome
}

/**
 * One endpoint's exchange state that outlives a call, a client and the process: the `Retry-After` deadline,
 * the consecutive counts that bound the retries, and a terminal `access-ended`. Times are wall-clock
 * milliseconds; [recordedAtMillis] keeps a clock set back from stretching a deadline past its own length.
 */
data class MatrixExchangeHold(
    val notBeforeMillis: Long = 0L,
    val recordedAtMillis: Long = 0L,
    val serverErrors: Int = 0,
    val transportErrors: Int = 0,
    val conflicts: Int = 0,
    val rateLimited: Int = 0,
    val unauthorized: Int = 0,
    val attempts: Int = 0,
    val accessEnded: Boolean = false,
) {
    /** The whole wait as it was recorded. */
    val lengthMillis: Long get() = (notBeforeMillis - recordedAtMillis).coerceAtLeast(0L)

    /** How long the endpoint must still wait at [nowMillis]; zero when nothing is pending. */
    fun remainingMillis(nowMillis: Long): Long {
        if (notBeforeMillis <= recordedAtMillis) return 0L
        val remaining = notBeforeMillis - nowMillis
        val bounded = if (nowMillis < recordedAtMillis) minOf(remaining, notBeforeMillis - recordedAtMillis) else remaining
        return bounded.coerceAtLeast(0L)
    }

    internal fun encode(): String = listOf(FORMAT, notBeforeMillis, recordedAtMillis, serverErrors, transportErrors,
        conflicts, rateLimited, unauthorized, attempts, if (accessEnded) 1 else 0).joinToString(";")

    internal companion object {
        private const val FORMAT = "v1"

        fun decode(text: String): MatrixExchangeHold? {
            val parts = text.trim().split(';')
            if (parts.size != 10 || parts[0] != FORMAT) return null
            val longs = parts.drop(1).map { it.toLongOrNull() ?: return null }
            if (longs.drop(2).any { it !in 0..Int.MAX_VALUE.toLong() } || longs[8] !in 0..1) return null
            return MatrixExchangeHold(longs[0], longs[1], longs[2].toInt(), longs[3].toInt(), longs[4].toInt(),
                longs[5].toInt(), longs[6].toInt(), longs[7].toInt(), longs[8] == 1L)
        }
    }
}

/**
 * Where each `(issuer, endpoint)` keeps its [MatrixExchangeHold]. Shared by every exchange client of the
 * process; the app's is file-backed, so a deadline survives the process being recreated.
 */
interface MatrixSessionExchangeDeadlines {
    fun read(issuer: String, endpointUrl: String): MatrixExchangeHold?
    /** Null forgets the endpoint's state. */
    fun write(issuer: String, endpointUrl: String, hold: MatrixExchangeHold?)
    /** Forgets every endpoint of [issuer], when its realm session ends. */
    fun forget(issuer: String)

    /** Kept for the process only. */
    class InMemory : MatrixSessionExchangeDeadlines {
        private val holds = HashMap<String, MatrixExchangeHold>()
        override fun read(issuer: String, endpointUrl: String): MatrixExchangeHold? =
            synchronized(holds) { holds["$issuer\n$endpointUrl"] }
        override fun write(issuer: String, endpointUrl: String, hold: MatrixExchangeHold?) {
            synchronized(holds) { if (hold == null) holds.remove("$issuer\n$endpointUrl") else holds["$issuer\n$endpointUrl"] = hold }
        }
        override fun forget(issuer: String) {
            synchronized(holds) { holds.keys.removeAll { it.startsWith("$issuer\n") } }
        }
    }
}

/**
 * One small file per `(issuer, endpoint)` in [directory], named by digests (no identifier is written in a
 * file name), replaced atomically. A write that fails is kept in memory instead, so the process still
 * honours it; an unreadable file counts as absent.
 */
class FileMatrixSessionExchangeDeadlines(private val directory: File) : MatrixSessionExchangeDeadlines {
    private val unsaved = HashMap<String, MatrixExchangeHold?>()

    override fun read(issuer: String, endpointUrl: String): MatrixExchangeHold? = synchronized(this) {
        val name = fileName(issuer, endpointUrl)
        if (unsaved.containsKey(name)) return unsaved[name]
        val file = File(directory, name)
        try { if (file.isFile) MatrixExchangeHold.decode(file.readText(Charsets.UTF_8)) else null } catch (_: IOException) { null }
    }

    override fun write(issuer: String, endpointUrl: String, hold: MatrixExchangeHold?) = synchronized(this) {
        val name = fileName(issuer, endpointUrl)
        val file = File(directory, name)
        try {
            if (hold == null) {
                if (file.exists() && !file.delete()) throw IOException("not deleted")
            } else {
                if (!directory.isDirectory && !directory.mkdirs()) throw IOException("no directory")
                val temporary = File(directory, "$name.tmp")
                FileOutputStream(temporary).use { out ->
                    out.write(hold.encode().toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                if (!temporary.renameTo(file)) throw IOException("not replaced")
            }
            unsaved.remove(name)
        } catch (_: IOException) {
            unsaved[name] = hold
        }
        Unit
    }

    override fun forget(issuer: String) = synchronized(this) {
        val prefix = digest(issuer) + "-"
        unsaved.keys.removeAll { it.startsWith(prefix) }
        directory.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { it.delete() }
        Unit
    }

    private fun fileName(issuer: String, endpointUrl: String): String = digest(issuer) + "-" + digest(endpointUrl)

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).take(16).joinToString("") { "%02x".format(it) }
}

/**
 * The client side of `POST /_kodera/matrix/session` (SRV-ADR-0027). Each `(issuer, endpoint)`'s
 * `Retry-After` deadline and retry counts live in [deadlines], so a wait is honoured across attempts,
 * polls, taps, clients and (with the app's file-backed store) process restarts.
 *
 * Every request goes out on its own OkHttp client: no proxy, no redirect, no cookie, no cache, no
 * authenticator, no connection retry, and a one-shot body OkHttp can never send twice. The body is exactly
 * `{"installation_id", "role": "app"}`, and the bearer is a fresh ID token taken once per request from
 * [exchange]'s `idToken`. The status is decided from the response line before any body is read; only a `200`
 * body is read, capped at 64 KiB.
 */
class MatrixSessionExchangeClient internal constructor(
    private val http: OkHttpClient,
    private val clockMillis: () -> Long,
    private val sleep: (Long, SessionFence) -> Unit,
    private val jitter: () -> Double,
    private val deadlines: MatrixSessionExchangeDeadlines,
) {
    constructor(deadlines: MatrixSessionExchangeDeadlines = MatrixSessionExchangeDeadlines.InMemory()) :
        this(buildHttpClient(null), System::currentTimeMillis, ::fencedSleep, { RANDOM.nextDouble() }, deadlines)

    internal constructor(testInterceptor: Interceptor, clockMillis: () -> Long, sleep: (Long, SessionFence) -> Unit,
        jitter: () -> Double, deadlines: MatrixSessionExchangeDeadlines = MatrixSessionExchangeDeadlines.InMemory()) :
        this(buildHttpClient(testInterceptor), clockMillis, sleep, jitter, deadlines)

    /** Host tests: [httpStub] answers every request, as [MatrixRoomClient]'s does; time and jitter are the test's. */
    constructor(httpStub: MatrixHttpStub, clockMillis: () -> Long, sleep: (Long, SessionFence) -> Unit, jitter: () -> Double,
        deadlines: MatrixSessionExchangeDeadlines = MatrixSessionExchangeDeadlines.InMemory()) :
        this(buildHttpClient(MatrixRoomClient.stubToInterceptor(httpStub)), clockMillis, sleep, jitter, deadlines)

    /** The OkHttp policy, for tests. */
    internal val policy: OkHttpClient get() = http

    /**
     * Exchanges a fresh ID token for an `app` session of [expectedUserId] on [endpoint]'s homeserver.
     *
     * Before every request, this call's or another's, the endpoint's recorded deadline is read: one recorded
     * for longer than [FOREGROUND_WAIT_CAP_MILLIS] returns [MatrixExchangeOutcome.Deferred] with nothing sent
     * until it is due. Every
     * wait is recorded before it starts, so a wait cut short (the fence, the process) still holds the next
     * attempt. Unless [waitOutside], shorter waits are slept here, ended at once by [fence]; with it, they
     * return [MatrixExchangeOutcome.Wait] so the caller waits without holding its locks. [fence] never cuts a
     * request in flight.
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
        issuer: String = "",
        waitOutside: Boolean = false,
    ): MatrixExchangeOutcome {
        fence.checkActive()
        if (!INSTALLATION_ID.matches(installationId)) return MatrixExchangeOutcome.Unavailable
        val url = endpoint.url
        val body = JsonObject().apply {
            addProperty("installation_id", installationId)
            addProperty("role", "app")
        }.toString().toByteArray(Charsets.UTF_8)

        fun clear() = deadlines.write(issuer, url, null)
        /** Records [next] with a deadline [waitMillis] away, unless the attempts are spent. */
        fun retry(next: MatrixExchangeHold, waitMillis: Long, spent: MatrixExchangeOutcome): MatrixExchangeOutcome? {
            if (next.attempts >= MAX_ATTEMPTS) { clear(); return spent }
            val now = clockMillis()
            deadlines.write(issuer, url, if (waitMillis <= 0) next else next.copy(
                notBeforeMillis = deadline(now, waitMillis), recordedAtMillis = now))
            return null
        }

        while (true) {
            fence.checkActive()
            val hold = deadlines.read(issuer, url) ?: MatrixExchangeHold()
            if (hold.accessEnded) return MatrixExchangeOutcome.AccessEnded
            val remaining = hold.remainingMillis(clockMillis())
            if (remaining > 0) {
                // A long wait stays a deadline until it is due, however little of it is left: never slept.
                if (hold.lengthMillis > FOREGROUND_WAIT_CAP_MILLIS) return MatrixExchangeOutcome.Deferred(hold.notBeforeMillis)
                if (waitOutside) return MatrixExchangeOutcome.Wait(remaining)
                sleep(remaining, fence)
                continue
            }
            val token = idToken()?.takeIf { it.length in 1..8192 && it.all { c -> c.code in 0x21..0x7E } }
                ?: return MatrixExchangeOutcome.IdentityUnavailable
            fence.checkActive()
            val counted = hold.copy(notBeforeMillis = 0L, recordedAtMillis = 0L, attempts = hold.attempts + 1)
            val outcome: MatrixExchangeOutcome? = when (val answer = send(endpoint, token, body, fence)) {
                is Answer.Session -> { clear(); return issued(answer.body, endpoint, serverName, expectedUserId, fence) }
                is Answer.Failed -> {
                    // Counted apart from 502–504, neither resetting the other; together they are bounded.
                    val next = counted.copy(transportErrors = counted.transportErrors + 1)
                    val failures = next.transportErrors + next.serverErrors
                    if (failures > MAX_SERVER_RETRIES) { clear(); MatrixExchangeOutcome.Transport(answer.reason) }
                    else retry(next, withJitter(backoffMillis(failures, null)), MatrixExchangeOutcome.Transport(answer.reason))
                }
                is Answer.Status -> when (answer.code) {
                    401 -> {
                        val next = counted.copy(unauthorized = counted.unauthorized + 1, serverErrors = 0, transportErrors = 0)
                        if (next.unauthorized > 1) { clear(); MatrixExchangeOutcome.IdentityUnavailable }
                        else retry(next, 0L, MatrixExchangeOutcome.IdentityUnavailable)
                    }
                    403 -> {
                        deadlines.write(issuer, url, MatrixExchangeHold(accessEnded = true))
                        MatrixExchangeOutcome.AccessEnded
                    }
                    409 -> {
                        val next = counted.copy(conflicts = counted.conflicts + 1, serverErrors = 0, transportErrors = 0)
                        if (next.conflicts > 1) { clear(); MatrixExchangeOutcome.Unavailable }
                        else retry(next, seconds(answer.retryAfterSeconds ?: CONFLICT_DEFAULT_SECONDS), MatrixExchangeOutcome.Unavailable)
                    }
                    429 -> {
                        val next = counted.copy(rateLimited = counted.rateLimited + 1, serverErrors = 0, transportErrors = 0)
                        val wait = seconds(answer.retryAfterSeconds ?: SERVER_DEFAULT_SECONDS)
                        if (next.rateLimited > MAX_RATE_LIMIT_RETRIES) {
                            // The budget is spent, but the service's wait still holds the next attempt.
                            val now = clockMillis()
                            deadlines.write(issuer, url, MatrixExchangeHold(notBeforeMillis = deadline(now, wait), recordedAtMillis = now))
                            MatrixExchangeOutcome.RateLimited
                        } else retry(next, wait, MatrixExchangeOutcome.RateLimited)
                    }
                    502, 503, 504 -> {
                        val next = counted.copy(serverErrors = counted.serverErrors + 1)
                        val failures = next.transportErrors + next.serverErrors
                        if (failures > MAX_SERVER_RETRIES) { clear(); MatrixExchangeOutcome.Unavailable }
                        else retry(next, withJitter(backoffMillis(failures, answer.retryAfterSeconds)), MatrixExchangeOutcome.Unavailable)
                    }
                    // The contract's request errors: the service is there and refused this request.
                    400, 413, 415, 431 -> { clear(); MatrixExchangeOutcome.RequestRejected }
                    // 3xx (never followed), 404, 405, and every other answer outside the contract.
                    else -> { clear(); MatrixExchangeOutcome.Unavailable }
                }
            }
            if (outcome != null) return outcome
        }
    }

    /** Waits [millis] as this client waits, ended at once by [fence]. For a caller of `waitOutside`. */
    fun pause(millis: Long, fence: SessionFence) {
        if (millis > 0) sleep(millis, fence)
        fence.checkActive()
    }

    /** Forgets every endpoint state of [issuer], when its realm session ends. */
    fun forget(issuer: String) = deadlines.forget(issuer)

    /** Best effort `/logout` of a session the exchange issued, with its own token, on the exchange's client. */
    fun logout(session: PersistedMatrixSession) = logout(session.homeserverOrigin, session.accessToken)

    private fun logout(homeserverOrigin: String, accessToken: String) {
        if (accessToken.isEmpty() || accessToken.length > 4096 || accessToken.any { it.code !in 0x21..0x7E }) return
        val request = try {
            Request.Builder().url("$homeserverOrigin/_matrix/client/v3/logout")
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json").header("Cache-Control", "no-store")
                .post(oneShotBody("{}".toByteArray(Charsets.UTF_8)))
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
                .post(oneShotBody(body))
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
                else Answer.Status(response.code, retryAfterSeconds(response, clockMillis()))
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
        /** Every request of one sequence, whatever its answers: the last bound on a mix of retried answers. */
        const val MAX_ATTEMPTS = 12
        const val CONFLICT_DEFAULT_SECONDS = 30L
        const val SERVER_DEFAULT_SECONDS = 15L
        private const val MAX_BACKOFF_SECONDS = 60L
        /** Only an overflow guard: the contract sets `minimum: 1` and no maximum, so any real value is kept. */
        private const val MAX_RETRY_AFTER_SECONDS = Long.MAX_VALUE / 4_000L
        private const val MAX_JITTER = 0.2
        private val JSON = "application/json".toMediaType()
        private val RANDOM = SecureRandom()
        private val INSTALLATION_ID = Regex("[A-Za-z0-9_-]{22,43}")
        private val DEVICE_ID = Regex("KDR[A-Z2-7]{26}")
        private val RESPONSE_KEYS = setOf("user_id", "device_id", "access_token", "refresh_token", "expires_in_ms")

        /** The n-th consecutive retry: `max(R, min(60, 15 × 2^(n−1)))` seconds, `R` being `Retry-After` (15 without one). */
        fun backoffMillis(retry: Int, retryAfterSeconds: Long?): Long {
            val exponential = minOf(MAX_BACKOFF_SECONDS, SERVER_DEFAULT_SECONDS shl (retry - 1).coerceIn(0, 8))
            return seconds(maxOf(retryAfterSeconds ?: SERVER_DEFAULT_SECONDS, exponential))
        }

        private fun seconds(value: Long): Long = value.coerceIn(0L, MAX_RETRY_AFTER_SECONDS) * 1000L

        private fun deadline(now: Long, waitMillis: Long): Long =
            if (waitMillis > Long.MAX_VALUE - now) Long.MAX_VALUE else now + waitMillis

        /**
         * A JSON body OkHttp marks one-shot: its follow-up logic (a `503` with `Retry-After: 0`, a `408`) never
         * resends it, so each ID token goes out at most once and every retry is this client's, with a fresh one.
         */
        internal fun oneShotBody(bytes: ByteArray): RequestBody = object : RequestBody() {
            override fun contentType() = JSON
            override fun contentLength(): Long = bytes.size.toLong()
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
        }

        private fun validToken(value: String): Boolean =
            value.toByteArray(Charsets.UTF_8).size in 1..4096 && value.all { it.code in 0x21..0x7E }

        /**
         * Delta-seconds of any length (at least 1, held to the overflow guard), or an HTTP date still ahead;
         * anything else counts as absent.
         */
        internal fun retryAfterSeconds(response: Response, nowMillis: Long): Long? {
            val raw = response.header("Retry-After")?.trim() ?: return null
            if (raw.isNotEmpty() && raw.all { it in '0'..'9' }) {
                val value = raw.trimStart('0')
                if (value.isEmpty()) return null
                return if (value.length > 18) MAX_RETRY_AFTER_SECONDS
                    else value.toLong().coerceAtMost(MAX_RETRY_AFTER_SECONDS)
            }
            val date = response.headers.getDate("Retry-After") ?: return null
            val ahead = date.time - nowMillis
            return if (ahead <= 0) null else ((ahead + 999) / 1000).coerceIn(1L, MAX_RETRY_AFTER_SECONDS)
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
