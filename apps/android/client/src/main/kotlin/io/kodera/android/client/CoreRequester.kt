package io.kodera.android.client

import io.kodera.android.domain.DomainFailure
import io.kodera.android.domain.IssuerAdmission
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.domain.TrustPolicy
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileLockInterruptionException
import java.util.Locale
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

/** Why an access token could not be supplied. */
enum class AccessTokenFailure {
    /** The grant is gone (refused refresh, revoked, never signed in). The stored state is already wiped. */
    SIGNED_OUT,
    /** The identity provider could not be reached; the stored state is kept. */
    UNAVAILABLE,
}

class AccessTokenException(val failure: AccessTokenFailure) : Exception(failure.name)

/** A currently valid access token, and the session (the sign-in generation) it was issued in. Secret. */
class AccessToken(val value: String, val session: Long) {
    override fun toString(): String = "AccessToken(<redacted>)"
}

/** The sign-in owner, seen from Core clients. Implementations never log or expose tokens otherwise. */
interface AccessTokenProvider {
    /**
     * A currently valid access token, refreshed first when it has expired or when [forceRefresh] is
     * set. Blocks; never call it on the main thread.
     * @throws AccessTokenException
     */
    fun accessToken(forceRefresh: Boolean): AccessToken
    /**
     * Core refused [token] even freshly refreshed: end the session it was issued in, wiped locally and
     * not revoked (only an explicit sign-out revokes). A no-op when that session has already ended or
     * been replaced. Blocks.
     */
    fun endSession(token: AccessToken)
}

/** What one authorised Core request came to. [Answered] carries what the caller's reader made of it. */
internal sealed interface CoreReply<out T> {
    /** Core answered with a status other than 401 or 403, and the caller's reader mapped the response. */
    data class Answered<T>(val value: T) : CoreReply<T>
    /** 403: no access. It is not retried, and the session is kept. */
    data object Forbidden : CoreReply<Nothing>
    /** The session ended: Core refused a freshly refreshed token, or the refresh itself was refused. */
    data object SignedOut : CoreReply<Nothing>
    /** The identity provider could not be reached for a token; nothing was sent to Core. */
    data object IdentityUnavailable : CoreReply<Nothing>
    /** The request could not be built (a token OkHttp refuses); nothing was sent. */
    data object Unsendable : CoreReply<Nothing>
    /**
     * The path could leave the Core origin ([CoreRequester.staysOnOrigin]). It was refused before any
     * token was asked for, and nothing was sent.
     */
    data object PathRefused : CoreReply<Nothing>
    /**
     * The exchange did not complete; or, as [TransportFailure.OTHER], the calling thread was interrupted
     * before a session end, or the requester was closed.
     */
    data class Transport(val reason: TransportFailure) : CoreReply<Nothing>
}

/** Closed HTTP methods permitted on `/confidential/` routes. */
internal enum class ConfidentialHttpMethod { GET, POST, DELETE }

/** Raw confidential HTTP response preserving status, headers, and bounded body bytes (including 403). */
internal class ConfidentialHttpResponse(
    val status: Int,
    val rawHeaders: List<Pair<String, String>>,
    body: ByteArray,
) {
    private val payload: ByteArray = body.copyOf()
    val body: ByteArray get() = payload.copyOf()

    fun headers(name: String): List<String> {
        val target = name.lowercase(Locale.ROOT)
        return rawHeaders.filter { it.first.lowercase(Locale.ROOT) == target }.map { it.second }
    }

    fun singleHeader(name: String): String? {
        val matches = headers(name)
        return if (matches.size == 1) matches[0] else null
    }

    override fun toString(): String = "ConfidentialHttpResponse(status=$status, bytes=${payload.size})"
}

/** Outcome of one confidential Core exchange. Preserves 403/409/410/429/503 problem bodies intact. */
internal sealed interface ConfidentialRequesterReply {
    data class Answered(val response: ConfidentialHttpResponse) : ConfidentialRequesterReply
    data object SignedOut : ConfidentialRequesterReply
    data object IdentityUnavailable : ConfidentialRequesterReply
    data object Unsendable : ConfidentialRequesterReply
    data object PathRefused : ConfidentialRequesterReply
    data object PayloadTooLarge : ConfidentialRequesterReply
    data object ResponseTooLarge : ConfidentialRequesterReply
    data class Transport(val reason: TransportFailure) : ConfidentialRequesterReply
}

/** Test gates run outside the service lock; only client tests can install them. */
internal class SendAdmissionGates(val before: () -> Unit = {}, val after: () -> Unit = {})

/**
 * The one path every authorised Core request takes, so the refusal policy lives in one place.
 *
 * It is bound to one Core origin, validated once at construction with [IssuerAdmission.validateOrigin],
 * and a request names only a path on it: a path [staysOnOrigin] does not admit is refused before any
 * token is asked for. With no redirect followed, the bearer token goes to that origin and nowhere else.
 * The app builds one requester per signed-in session, so one OkHttp client and connection pool, hands
 * it to every Core client of that session, and closes it once when the session ends. A request started
 * after [close] asks for no token and sends nothing. One in flight stops at its next check: before the
 * forced refresh, before each send, and before a local session end. A request already sent is not
 * cancelled; its answer comes back, but nothing more is sent or ended for it.
 *
 * A real sign-in service is captured once as its exact accepted receipt; an absent or retired owner
 * never falls back to the service's latest token. R admits provider work after refresh serialization;
 * S admits each send with the same receipt and full token generation. Already-admitted work can finish
 * with its original grant/token after retirement. No network or observer runs under the service lock.
 *
 * The bearer comes from the sign-in owner. A 401 earns exactly one forced refresh and one retry; a
 * second 401 ends the session the refused token was issued in, locally and without revoking, and never
 * one that replaced it. A 403 is "no access", with no retry and no sign-out. Requests go out on the
 * shared bounded policy ([CoreDiscoveryClient.buildPolicy]): no cookie, cache, redirect, retry or
 * authenticator. Blocks; call it off the main thread.
 */
class CoreRequester private constructor(coreApiOrigin: String, loopback: LoopbackPolicy,
    private val tokens: AccessTokenProvider, route: ClientTestRoute?, timeoutMillis: Long,
    private val owner: AcceptedOwner? = (tokens as? SignInService)?.captureAcceptedOwner(),
    private val ownerRequired: Boolean = tokens is SignInService,
    private val admissions: SendAdmissionGates = SendAdmissionGates()) : AutoCloseable {
    private val origin: String
    private val http: OkHttpClient
    @Volatile private var closed = false

    init {
        try { IssuerAdmission.validateOrigin(coreApiOrigin, loopback) }
        catch (error: DomainFailure) { throw IllegalArgumentException("Core origin refused", error) }
        origin = coreApiOrigin
        http = CoreDiscoveryClient.buildPolicy(route, timeoutMillis, false)
    }

    /** @throws IllegalArgumentException when [coreApiOrigin] is not admissible under [loopback]. */
    constructor(coreApiOrigin: String, loopback: LoopbackPolicy, tokens: AccessTokenProvider) :
        this(coreApiOrigin, loopback, tokens, null, 15000)

    /** Uses the exact acceptance returned by sign-in/restore, even if it retired before construction. */
    constructor(coreApiOrigin: String, loopback: LoopbackPolicy, owner: AcceptedOwner) :
        this(coreApiOrigin, loopback, owner.service, null, 15000, owner, true)

    // Internal test seam; production callers cannot supply a fixture route or admission gates.
    internal constructor(coreApiOrigin: String, tokens: AccessTokenProvider, route: ClientTestRoute, timeoutMillis: Long,
        admissions: SendAdmissionGates = SendAdmissionGates()) :
        this(coreApiOrigin, LoopbackPolicy.REFUSE, tokens, route, timeoutMillis, admissions = admissions)

    /** Whether [close] has run; a closed requester starts nothing more. */
    val isClosed: Boolean get() = closed

    /**
     * `GET` of [path] on the Core origin, such as `/api/v1/me`. [read] maps every answer but 401 and
     * 403, inside the response's lifetime; an [IOException] it throws (reading the body) is a transport
     * failure.
     */
    internal fun <T> get(path: String, read: (Response) -> T): CoreReply<T> {
        return get(path, emptyList(), read)
    }

    internal fun <T> get(path: String, query: List<Pair<String, String>>, read: (Response) -> T): CoreReply<T> {
        return send("GET", path, query, null, null, read)
    }

    /** Bounded JSON POST through the same accepted-owner and response policy as GET. */
    internal fun <T> post(path: String, jsonBody: ByteArray, read: (Response) -> T): CoreReply<T> {
        return post(path, jsonBody, null, read)
    }

    internal fun <T> post(
        path: String,
        jsonBody: ByteArray,
        idempotencyKey: String?,
        read: (Response) -> T,
    ): CoreReply<T> {
        if (jsonBody.size > REQUEST_BODY_LIMIT) return CoreReply.Unsendable
        return send("POST", path, emptyList(), jsonBody.copyOf(), idempotencyKey, read)
    }

    internal fun <T> postWithin(path: String, jsonBody: ByteArray, timeoutMillis: Long, read: (Response) -> T): CoreReply<T> {
        if (jsonBody.size > REQUEST_BODY_LIMIT || timeoutMillis !in 1..3000) return CoreReply.Unsendable
        return send("POST", path, emptyList(), jsonBody.copyOf(), null, read, timeoutMillis)
    }

    /** Bounded JSON PUT through the same accepted-owner and response policy as GET. */
    internal fun <T> put(path: String, jsonBody: ByteArray, read: (Response) -> T): CoreReply<T> {
        if (jsonBody.size > REQUEST_BODY_LIMIT) return CoreReply.Unsendable
        return send("PUT", path, emptyList(), jsonBody.copyOf(), null, read)
    }

    /** Authorised DELETE on the Core origin without request body. */
    internal fun <T> delete(path: String, read: (Response) -> T): CoreReply<T> {
        return send("DELETE", path, emptyList(), null, null, read)
    }

    /**
     * Dedicated confidential relay request path. Preserves strict path/query fencing, per-endpoint
     * request body caps (up to [CONFIDENTIAL_MAX_REQUEST_BODY_BYTES]), pre-parse 512 KiB response cap,
     * verbatim signed request bytes, and full non-401 responses including 403 problem payloads.
     */
    internal fun sendConfidential(
        method: ConfidentialHttpMethod,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        jsonBody: ByteArray? = null,
        idempotencyKey: String? = null,
        maxRequestBytes: Int = CONFIDENTIAL_MAX_REQUEST_BODY_BYTES,
    ): ConfidentialRequesterReply {
        if (!staysOnOrigin(path) || !isCanonicalConfidentialPath(path)) return ConfidentialRequesterReply.PathRefused
        val encodedQuery = encodeConfidentialQuery(path, query) ?: return ConfidentialRequesterReply.PathRefused
        if (idempotencyKey != null) {
            if (method != ConfidentialHttpMethod.POST || isConfidentialOperationReadPath(path) ||
                !TrustPolicy.canonicalNonNilUUID(idempotencyKey)) {
                return ConfidentialRequesterReply.PathRefused
            }
        }
        val bodyCopy = when (method) {
            ConfidentialHttpMethod.GET, ConfidentialHttpMethod.DELETE -> {
                if (jsonBody != null) return ConfidentialRequesterReply.Unsendable
                null
            }
            ConfidentialHttpMethod.POST -> {
                if (jsonBody == null || maxRequestBytes !in 1..CONFIDENTIAL_MAX_REQUEST_BODY_BYTES) {
                    return ConfidentialRequesterReply.Unsendable
                }
                if (jsonBody.size > maxRequestBytes) return ConfidentialRequesterReply.PayloadTooLarge
                jsonBody.copyOf()
            }
        }
        if (Thread.currentThread().isInterrupted) {
            throw CancellationException("Confidential request interrupted")
        }
        if (closed) {
            return ConfidentialRequesterReply.Transport(TransportFailure.OTHER)
        }
        val url = origin + path + encodedQuery
        val first = try { accessToken(false) } catch (error: AccessTokenException) { return confidentialReply(error) }
        when (val result = attemptConfidential(url, method, first, bodyCopy, idempotencyKey)) {
            is ConfidentialAttempt.Done -> return result.reply
            ConfidentialAttempt.Unauthorized -> Unit
        }
        if (Thread.currentThread().isInterrupted) {
            throw CancellationException("Confidential request interrupted")
        }
        if (closed) {
            return ConfidentialRequesterReply.Transport(TransportFailure.OTHER)
        }
        val second = try { accessToken(true) } catch (error: AccessTokenException) { return confidentialReply(error) }
        return when (val result = attemptConfidential(url, method, second, bodyCopy, idempotencyKey)) {
            is ConfidentialAttempt.Done -> result.reply
            ConfidentialAttempt.Unauthorized -> {
                when (endSession(second)) {
                    CoreReply.SignedOut -> ConfidentialRequesterReply.SignedOut
                    else -> ConfidentialRequesterReply.Transport(TransportFailure.OTHER)
                }
            }
        }
    }

    private fun confidentialReply(error: AccessTokenException): ConfidentialRequesterReply = when (error.failure) {
        AccessTokenFailure.SIGNED_OUT -> ConfidentialRequesterReply.SignedOut
        AccessTokenFailure.UNAVAILABLE -> ConfidentialRequesterReply.IdentityUnavailable
    }

    private sealed interface ConfidentialAttempt {
        data class Done(val reply: ConfidentialRequesterReply) : ConfidentialAttempt
        data object Unauthorized : ConfidentialAttempt
    }

    private fun attemptConfidential(
        url: String,
        method: ConfidentialHttpMethod,
        token: AccessToken,
        jsonBody: ByteArray?,
        idempotencyKey: String?,
    ): ConfidentialAttempt {
        if (Thread.currentThread().isInterrupted) {
            throw CancellationException("Confidential request interrupted")
        }
        if (closed) {
            return ConfidentialAttempt.Done(ConfidentialRequesterReply.Transport(TransportFailure.OTHER))
        }
        val request = try {
            Request.Builder().url(url).apply {
                when (method) {
                    ConfidentialHttpMethod.GET -> get()
                    ConfidentialHttpMethod.DELETE -> delete()
                    ConfidentialHttpMethod.POST -> post(
                        requireNotNull(jsonBody).toRequestBody("application/json".toMediaType())
                    )
                }
                if (idempotencyKey != null) {
                    header("Idempotency-Key", idempotencyKey)
                }
            }.header("Authorization", "Bearer ${token.value}")
                .header("Accept", "application/json, application/problem+json")
                .header("Accept-Encoding", "identity")
                .header("Cache-Control", "no-store")
                .build()
        } catch (_: IllegalArgumentException) {
            return ConfidentialAttempt.Done(ConfidentialRequesterReply.Unsendable)
        }
        admissions.before()
        if (Thread.currentThread().isInterrupted) {
            throw CancellationException("Confidential request interrupted")
        }
        if (closed) {
            return ConfidentialAttempt.Done(ConfidentialRequesterReply.Transport(TransportFailure.OTHER))
        }
        if (ownerRequired && (owner == null || !owner.service.admitSend(owner, token))) {
            return ConfidentialAttempt.Done(ConfidentialRequesterReply.SignedOut)
        }
        admissions.after()
        return try {
            val call = http.newCall(request)
            call.execute().use { response ->
                if (response.code == 401) return ConfidentialAttempt.Unauthorized
                val headers = (0 until response.headers.size).map {
                    response.headers.name(it) to response.headers.value(it)
                }
                val declaredLength = response.body.contentLength()
                if (declaredLength > CONFIDENTIAL_RESPONSE_BODY_LIMIT) {
                    call.cancel()
                    return ConfidentialAttempt.Done(ConfidentialRequesterReply.ResponseTooLarge)
                }
                val bodyBytes = readConfidentialBounded(response.body.byteStream(), call)
                    ?: return ConfidentialAttempt.Done(ConfidentialRequesterReply.ResponseTooLarge)
                if (Thread.currentThread().isInterrupted) {
                    throw CancellationException("Confidential request interrupted")
                }
                ConfidentialAttempt.Done(
                    ConfidentialRequesterReply.Answered(
                        ConfidentialHttpResponse(response.code, headers, bodyBytes)
                    )
                )
            }
        } catch (error: IOException) {
            if (isInterruptIoException(error) || Thread.currentThread().isInterrupted) {
                Thread.currentThread().interrupt()
                throw CancellationException("Confidential request interrupted").apply { initCause(error) }
            }
            ConfidentialAttempt.Done(ConfidentialRequesterReply.Transport(reason(error)))
        }
    }

    private fun readConfidentialBounded(input: InputStream, call: okhttp3.Call): ByteArray? = input.use {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            if (Thread.currentThread().isInterrupted) {
                call.cancel()
                throw CancellationException("Confidential request interrupted")
            }
            val maxRead = minOf(buffer.size, CONFIDENTIAL_RESPONSE_BODY_LIMIT - output.size() + 1)
            val n = it.read(buffer, 0, maxRead)
            if (n < 0) break
            if (output.size() + n > CONFIDENTIAL_RESPONSE_BODY_LIMIT) {
                call.cancel()
                return null
            }
            output.write(buffer, 0, n)
        }
        output.toByteArray()
    }

    private fun <T> send(
        method: String,
        path: String,
        query: List<Pair<String, String>>,
        jsonBody: ByteArray?,
        idempotencyKey: String?,
        read: (Response) -> T,
        timeoutMillis: Long? = null,
    ): CoreReply<T> {
        if (!staysOnOrigin(path) || isConfidentialPath(path)) return CoreReply.PathRefused
        val encodedQuery = encodeAdmittedQuery(query, path) ?: return CoreReply.PathRefused
        if (idempotencyKey != null && !TrustPolicy.canonicalNonNilUUID(idempotencyKey)) return CoreReply.PathRefused
        if (closed || Thread.currentThread().isInterrupted) return CoreReply.Transport(TransportFailure.OTHER)
        val url = origin + path + encodedQuery
        val first = try { accessToken(false) } catch (error: AccessTokenException) { return reply(error) }
        when (val result = attempt(url, method, first, jsonBody, idempotencyKey, read, timeoutMillis)) {
            is Attempt.Done -> return result.reply
            Attempt.Unauthorized -> Unit
        }
        // The refreshed grant may belong to a session that replaced this one: a closed requester asks for
        // nothing more.
        if (closed || Thread.currentThread().isInterrupted) return CoreReply.Transport(TransportFailure.OTHER)
        val second = try { accessToken(true) } catch (error: AccessTokenException) { return reply(error) }
        return when (val result = attempt(url, method, second, jsonBody, idempotencyKey, read, timeoutMillis)) {
            is Attempt.Done -> result.reply
            Attempt.Unauthorized -> endSession(second)
        }
    }

    /**
     * Core refused a freshly refreshed token: the session [token] was issued in ends locally. Fenced by
     * that session, so a sign-in that replaced it in the meantime is left alone; and a caller whose
     * thread was interrupted by then, or whose requester was closed, has moved on, so it ends nothing. A
     * late local end would otherwise wipe, without revoking, a session the member is signing out of.
     */
    internal fun endSession(token: AccessToken): CoreReply<Nothing> {
        if (Thread.currentThread().isInterrupted || closed) return CoreReply.Transport(TransportFailure.OTHER)
        if (ownerRequired) owner?.let { it.service.endSessionFor(it, token) } else tokens.endSession(token)
        return CoreReply.SignedOut
    }

    private fun accessToken(forceRefresh: Boolean): AccessToken {
        if (!ownerRequired) return tokens.accessToken(forceRefresh)
        val captured = owner ?: throw AccessTokenException(AccessTokenFailure.SIGNED_OUT)
        return captured.service.accessTokenFor(captured, forceRefresh)
    }

    override fun close() {
        closed = true
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
    }

    private fun reply(error: AccessTokenException): CoreReply<Nothing> = when (error.failure) {
        AccessTokenFailure.SIGNED_OUT -> CoreReply.SignedOut
        AccessTokenFailure.UNAVAILABLE -> CoreReply.IdentityUnavailable
    }

    private sealed interface Attempt<out T> {
        data class Done<T>(val reply: CoreReply<T>) : Attempt<T>
        data object Unauthorized : Attempt<Nothing>
    }

    private fun <T> attempt(
        url: String,
        method: String,
        token: AccessToken,
        jsonBody: ByteArray?,
        idempotencyKey: String?,
        read: (Response) -> T,
        timeoutMillis: Long?,
    ): Attempt<T> {
        // Checked before each send: the requester may have been closed while the token was fetched.
        if (closed || Thread.currentThread().isInterrupted) return Attempt.Done(CoreReply.Transport(TransportFailure.OTHER))
        val request = try {
            Request.Builder().url(url).apply {
                when (method) {
                    "GET" -> get()
                    "DELETE" -> delete()
                    "POST" -> post((jsonBody ?: ByteArray(0)).toRequestBody("application/json".toMediaType()))
                    "PUT" -> put((jsonBody ?: ByteArray(0)).toRequestBody("application/json".toMediaType()))
                    else -> throw IllegalArgumentException("Unsupported method")
                }
                if (idempotencyKey != null) {
                    header("Idempotency-Key", idempotencyKey)
                }
            }.header("Authorization", "Bearer ${token.value}")
                .header("Accept", "application/json, application/problem+json")
                .header("Accept-Encoding", "identity").header("Cache-Control", "no-store").build()
        } catch (_: IllegalArgumentException) { return Attempt.Done(CoreReply.Unsendable) }
        admissions.before()
        if (closed || Thread.currentThread().isInterrupted) return Attempt.Done(CoreReply.Transport(TransportFailure.OTHER))
        if (ownerRequired && (owner == null || !owner.service.admitSend(owner, token))) return Attempt.Done(CoreReply.SignedOut)
        // S has admitted exactly this token/attempt. Already-admitted work may finish after retirement.
        admissions.after()
        return try {
            val call = http.newCall(request)
            if (timeoutMillis != null) call.timeout().timeout(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
            call.execute().use { response ->
                when (response.code) {
                    401 -> Attempt.Unauthorized
                    403 -> Attempt.Done(CoreReply.Forbidden)
                    // A redirect is never followed: it reaches the reader as itself.
                    else -> Attempt.Done(CoreReply.Answered(read(response)))
                }
            }
        } catch (error: IOException) { Attempt.Done(CoreReply.Transport(reason(error))) }
    }

    private fun reason(error: IOException): TransportFailure = when (error) {
        is SSLException -> TransportFailure.TLS
        is InterruptedIOException -> TransportFailure.TIMEOUT
        is UnknownHostException, is ConnectException, is NoRouteToHostException -> TransportFailure.OFFLINE
        else -> TransportFailure.OTHER
    }

    internal companion object {
        internal fun isInterruptIoException(error: IOException): Boolean {
            if (error is SocketTimeoutException) return false
            if (error is InterruptedIOException) {
                if (error.message == "timeout" && !Thread.currentThread().isInterrupted) return false
                return true
            }
            return error is ClosedByInterruptException || error is FileLockInterruptionException
        }
        const val BODY_LIMIT = 4 * 1024 * 1024
        private const val REQUEST_BODY_LIMIT = 65536
        const val CONFIDENTIAL_MAX_REQUEST_BODY_BYTES = 787_456
        const val CONFIDENTIAL_RESPONSE_BODY_LIMIT = 524_288
        private const val CONFIDENTIAL_MAX_SAFE_INTEGER = 9_007_199_254_740_991L
        private val PLAIN_NON_NEGATIVE_DECIMAL = Regex("^(?:0|[1-9][0-9]{0,15})$")

        private val ANY_CASE_UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        /** Broad confidential-route fence blocking generic `send()` for 5+ segments and any-case route/UUIDs. */
        internal fun isConfidentialPath(path: String): Boolean {
            if (!staysOnOrigin(path)) return false
            val segments = path.substring(1).split('/')
            return segments.size >= 5 &&
                segments[0].lowercase(java.util.Locale.ROOT) == "api" &&
                segments[1].lowercase(java.util.Locale.ROOT) == "v1" &&
                segments[2].lowercase(java.util.Locale.ROOT) == "organisations" &&
                ANY_CASE_UUID.matches(segments[3]) &&
                segments[4].lowercase(java.util.Locale.ROOT) == "confidential"
        }

        /** Strict canonical confidential route accepted by `sendConfidential()`. */
        internal fun isCanonicalConfidentialPath(path: String): Boolean {
            if (!staysOnOrigin(path)) return false
            val segments = path.substring(1).split('/')
            return segments.size >= 6 &&
                segments[0] == "api" &&
                segments[1] == "v1" &&
                segments[2] == "organisations" &&
                TrustPolicy.canonicalNonNilUUID(segments[3]) &&
                segments[4] == "confidential"
        }

        internal fun isConfidentialEnvelopesPath(path: String): Boolean {
            if (!isCanonicalConfidentialPath(path)) return false
            val segments = path.substring(1).split('/')
            return segments.size == 8 &&
                segments[5] == "rooms" &&
                TrustPolicy.canonicalNonNilUUID(segments[6]) &&
                segments[7] == "envelopes"
        }

        internal fun isConfidentialDiscoveryPath(path: String): Boolean {
            if (!isCanonicalConfidentialPath(path)) return false
            val segments = path.substring(1).split('/')
            return segments.size == 8 &&
                segments[5] == "rooms" &&
                TrustPolicy.canonicalNonNilUUID(segments[6]) &&
                segments[7] == "discovery"
        }

        internal fun isConfidentialOperationReadPath(path: String): Boolean {
            if (!isCanonicalConfidentialPath(path)) return false
            val segments = path.substring(1).split('/')
            return segments.size == 9 &&
                segments[5] == "rooms" &&
                TrustPolicy.canonicalNonNilUUID(segments[6]) &&
                segments[7] == "operations" &&
                TrustPolicy.canonicalNonNilUUID(segments[8])
        }

        internal fun encodeConfidentialQuery(path: String, query: List<Pair<String, String>>): String? {
            if (!isCanonicalConfidentialPath(path)) return null
            if (query.isEmpty()) return ""
            val allowEnvelopes = isConfidentialEnvelopesPath(path)
            val allowDiscovery = isConfidentialDiscoveryPath(path)
            if (!allowEnvelopes && !allowDiscovery) return null
            val seen = HashSet<String>()
            val parts = ArrayList<String>(query.size)
            for ((name, value) in query) {
                if (!seen.add(name)) return null
                when (name) {
                    "deviceId" -> {
                        if (!TrustPolicy.canonicalNonNilUUID(value)) return null
                        parts.add("deviceId=$value")
                    }
                    "after" -> {
                        if (!allowEnvelopes) return null
                        if (!PLAIN_NON_NEGATIVE_DECIMAL.matches(value)) return null
                        val parsed = value.toLongOrNull() ?: return null
                        if (parsed !in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) return null
                        parts.add("after=$value")
                    }
                    else -> return null
                }
            }
            return "?" + parts.joinToString("&")
        }

        /**
         * A path is `/` and one or more segments of unreserved characters (RFC 3986: letters, digits,
         * `-`, `.`, `_`, `~`), with no empty, `.` or `..` segment. Everything else is refused: an absolute
         * URL or a path without its leading `/` (which would extend the host), `//host`, dot segments
         * (which OkHttp would resolve), and `@`, `\` (which OkHttp reads as `/`), `:`, `%` (every encoded
         * variant), `?`, `#`, whitespace and non-ASCII. A query, when a Core call needs one, is added here
         * with its own rule.
         */
        fun staysOnOrigin(path: String): Boolean {
            if (!path.startsWith("/")) return false
            for (segment in path.substring(1).split('/')) {
                if (segment.isEmpty()) return false
                if (segment == "." || segment == "..") return false
                if (!segment.all(::isUnreserved)) return false
            }
            return true
        }

        private fun isUnreserved(c: Char): Boolean =
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '.' || c == '_' || c == '~'

        fun encodeAdmittedQuery(query: List<Pair<String, String>>, path: String? = null): String? {
            if (query.isEmpty()) return ""
            if (path != null && isConfidentialPath(path)) return null
            val seen = HashSet<String>()
            val parts = ArrayList<String>(query.size)
            for ((name, value) in query) {
                if (!seen.add(name)) return null
                when (name) {
                    "workspace_id" -> {
                        if (path != "/api/v1/proximity/nearby" || !TrustPolicy.canonicalNonNilUUID(value)) return null
                        parts.add("workspace_id=$value")
                    }
                    "event_scope" -> {
                        if (path != "/api/v1/proximity/nearby" || value.length !in 1..32 ||
                            !(value.first() in 'a'..'z' || value.first() in '0'..'9') ||
                            !value.all { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }) return null
                        parts.add("event_scope=$value")
                    }
                    "cursor" -> {
                        if (path == "/api/v1/proximity/nearby") return null
                        if (value.isEmpty() || value.length > 512) return null
                        val encoded = StringBuilder(value.length + 8)
                        for (c in value) {
                            when {
                                isUnreserved(c) -> encoded.append(c)
                                c == ':' -> encoded.append("%3A")
                                else -> return null
                            }
                        }
                        parts.add("cursor=$encoded")
                    }
                    "limit" -> {
                        if (path == "/api/v1/proximity/nearby") return null
                        if (value.isEmpty() || value[0] == '0' || !value.all { it in '0'..'9' }) return null
                        val parsed = value.toIntOrNull() ?: return null
                        if (parsed !in 1..200) return null
                        parts.add("limit=$value")
                    }
                    else -> return null
                }
            }
            return "?" + parts.joinToString("&")
        }

        /** The whole body, or null past [BODY_LIMIT]. */
        fun bounded(input: InputStream): ByteArray? = input.use {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val n = it.read(buffer)
                if (n < 0) break
                if (output.size() + n > BODY_LIMIT) return null
                output.write(buffer, 0, n)
            }
            output.toByteArray()
        }
    }
}
