package io.kodera.android.client

import com.google.gson.JsonObject
import io.kodera.android.domain.DomainFailure
import io.kodera.android.domain.IssuerAdmission
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.domain.MatrixServerName
import io.kodera.android.domain.TrustPolicy
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.TimeUnit

/**
 * Short-lived LiveKit grant returned by `{homeserverOrigin}/_kodera/rooms/token`.
 *
 * The [token] is a short-lived room secret: it is never persisted and is always redacted in [toString].
 */
class RoomGrant(
    val url: String,
    val token: String,
    val listenOnly: Boolean,
    val e2eeRequired: Boolean = false,
) {
    override fun equals(other: Any?): Boolean =
        other is RoomGrant &&
            url == other.url &&
            token == other.token &&
            listenOnly == other.listenOnly &&
            e2eeRequired == other.e2eeRequired

    override fun hashCode(): Int {
        var result = url.hashCode()
        result = 31 * result + token.hashCode()
        result = 31 * result + listenOnly.hashCode()
        result = 31 * result + e2eeRequired.hashCode()
        return result
    }

    override fun toString(): String =
        "RoomGrant(url=$url, token=<redacted>, listenOnly=$listenOnly, e2eeRequired=$e2eeRequired)"
}

/** Typed failures returned by [RoomAccessClient]. Never carries secrets or raw tokens. */
sealed interface RoomAccessFailure {
    /** Matrix token was refused (including after the single refresh retry) or session is signed out. */
    data object Unauthenticated : RoomAccessFailure

    /** Member is not joined to the audio room, room is archived, or access is denied (HTTP 403). */
    data object Forbidden : RoomAccessFailure

    /** Request or response shape / LiveKit URL failed validation (HTTP 400 or invalid payload). */
    data object Malformed : RoomAccessFailure

    /** Server enforces rate limiting (HTTP 429). */
    data class RateLimited(val retryAfterSeconds: Long?) : RoomAccessFailure

    /** Service or upstream media server is temporarily unavailable (HTTP 503 or other non-2xx). */
    data object Unavailable : RoomAccessFailure

    /** Transport/network error before a valid response arrived. */
    data object Network : RoomAccessFailure

    /**
     * Mandatory D-G5 / R2 fail-closed refusal: the room requires end-to-end media encryption
     * (`e2ee_required == true`), which is unsupported in Voice V1.
     */
    data object ConfidentialVoiceUnavailable : RoomAccessFailure
}

sealed interface RoomAccessOutcome {
    data class Granted(val grant: RoomGrant) : RoomAccessOutcome
    data class Failed(val failure: RoomAccessFailure) : RoomAccessOutcome
}

/** Supplies the current Matrix access token and performs at most one refresh on HTTP 401. */
interface MatrixAccessTokenProvider {
    fun currentAccessToken(): String

    /**
     * Attempts to refresh or re-exchange [staleToken] after a 401 response.
     * Returns a fresh access token, or `null` if the session cannot be refreshed.
     */
    fun refreshAccessToken(staleToken: String): String?
}

/**
 * Pure-JVM client for `POST {homeserverOrigin}/_kodera/rooms/token` (mirrors web `roomAccess.ts`).
 *
 * Security invariants:
 * - Zero redirects (`followRedirects = false`, `followSslRedirects = false`); any 3xx fails closed.
 * - `Cache-Control: no-store`, no cookies, strict JSON byte limit.
 * - Matrix token validated as printable ASCII `0x21..0x7E`, max 2048 chars; never logged or persisted.
 * - `room_id` validated to start with `!` and be `<= 255` chars (printable ASCII).
 * - Response LiveKit URL validated: `wss:` only (`ws:` only for loopback when [loopback] admits it),
 *   no explicit port on `wss:`, no userinfo/query/fragment, path `/` or empty, host equal to or
 *   subdomain of the session's Matrix `serverName`.
 * - Mandatory D-G5 / R2 fail-closed guard: `e2ee_required == true` aborts and returns
 *   [RoomAccessFailure.ConfidentialVoiceUnavailable].
 * - At most 1 Matrix token refresh retry on HTTP 401; a second 401 returns
 *   [RoomAccessFailure.Unauthenticated].
 */
class RoomAccessClient private constructor(
    private val loopback: LoopbackPolicy,
    private val fence: SessionFence?,
    private val httpClient: OkHttpClient,
) : AutoCloseable {

    constructor(
        loopback: LoopbackPolicy = LoopbackPolicy.REFUSE,
        fence: SessionFence? = null,
        httpStub: MatrixHttpStub? = null,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    ) : this(
        loopback = loopback,
        fence = fence,
        httpClient = buildHttpClient(
            testInterceptor = httpStub?.let(::stubInterceptor),
            timeoutMillis = timeoutMillis,
        ),
    )

    internal constructor(
        loopback: LoopbackPolicy = LoopbackPolicy.REFUSE,
        fence: SessionFence? = null,
        testInterceptor: Interceptor,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    ) : this(
        loopback = loopback,
        fence = fence,
        httpClient = buildHttpClient(testInterceptor = testInterceptor, timeoutMillis = timeoutMillis),
    )

    /** Requests a room grant once, using [accessToken] directly (no automatic refresh). */
    fun requestGrantOnce(
        homeserverOrigin: String,
        accessToken: String,
        roomId: String,
        serverName: String,
    ): RoomAccessOutcome {
        if (fence?.isInvalidated == true) return RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)
        val normalizedOrigin = normalizeAndValidateOrigin(homeserverOrigin)
            ?: return RoomAccessOutcome.Failed(RoomAccessFailure.Malformed)
        if (!isValidAccessToken(accessToken) || !isValidRoomId(roomId)) {
            return RoomAccessOutcome.Failed(RoomAccessFailure.Malformed)
        }
        val normalizedServer = normalizeServerName(serverName)
            ?: return RoomAccessOutcome.Failed(RoomAccessFailure.Malformed)

        val payload = JsonObject().apply { addProperty("room_id", roomId) }.toString()
        val request = Request.Builder()
            .url("$normalizedOrigin$TOKEN_PATH")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .build()

        return executeFenced(request, normalizedServer)
    }

    /**
     * Requests a room grant using [tokenProvider], retrying at most once after refreshing the
     * Matrix token on HTTP 401.
     */
    fun fetchGrant(
        homeserverOrigin: String,
        tokenProvider: MatrixAccessTokenProvider,
        roomId: String,
        serverName: String,
    ): RoomAccessOutcome {
        if (fence?.isInvalidated == true) return RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)
        val firstToken = try {
            tokenProvider.currentAccessToken()
        } catch (_: Exception) {
            return RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)
        }
        val firstOutcome = requestGrantOnce(homeserverOrigin, firstToken, roomId, serverName)
        if (firstOutcome !is RoomAccessOutcome.Failed || firstOutcome.failure != RoomAccessFailure.Unauthenticated) {
            return firstOutcome
        }
        if (fence?.isInvalidated == true) return RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)

        val refreshedToken = try {
            tokenProvider.refreshAccessToken(firstToken)
        } catch (error: MatrixClientException) {
            return when (error.reason) {
                MatrixClientError.UNAUTHORIZED,
                MatrixClientError.ACCESS_ENDED,
                MatrixClientError.SIGNED_OUT,
                MatrixClientError.FORBIDDEN,
                -> RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)
                MatrixClientError.TRANSPORT,
                MatrixClientError.NETWORK,
                -> RoomAccessOutcome.Failed(RoomAccessFailure.Network)
                else -> RoomAccessOutcome.Failed(RoomAccessFailure.Unavailable)
            }
        } catch (_: IOException) {
            return RoomAccessOutcome.Failed(RoomAccessFailure.Network)
        } catch (_: Exception) {
            return RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)
        }

        if (refreshedToken.isNullOrEmpty() || !isValidAccessToken(refreshedToken)) {
            return RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)
        }
        if (fence?.isInvalidated == true) return RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)

        // Second attempt only; a second 401 returns Unauthenticated without further retries.
        return requestGrantOnce(homeserverOrigin, refreshedToken, roomId, serverName)
    }

    private fun executeFenced(request: Request, normalizedServerName: String): RoomAccessOutcome {
        val call: Call = httpClient.newCall(request)
        val cancelToken = fence?.registerCancellation { call.cancel() }
        return try {
            if (fence?.isInvalidated == true) {
                call.cancel()
                return RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)
            }
            call.execute().use { response ->
                if (fence?.isInvalidated == true) {
                    return RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)
                }
                parseResponse(response, normalizedServerName)
            }
        } catch (_: IOException) {
            if (fence?.isInvalidated == true) {
                RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)
            } else {
                RoomAccessOutcome.Failed(RoomAccessFailure.Network)
            }
        } finally {
            fence?.unregisterCancellation(cancelToken)
        }
    }

    private fun parseResponse(response: Response, normalizedServerName: String): RoomAccessOutcome {
        val code = response.code
        if (code in 300..399) {
            // Redirects are strictly refused (mirrors fetch redirect: 'error').
            return RoomAccessOutcome.Failed(RoomAccessFailure.Network)
        }
        if (code != 200) {
            return when (code) {
                400 -> RoomAccessOutcome.Failed(RoomAccessFailure.Malformed)
                401 -> RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)
                403 -> RoomAccessOutcome.Failed(RoomAccessFailure.Forbidden)
                429 -> RoomAccessOutcome.Failed(RoomAccessFailure.RateLimited(parseRetryAfterSeconds(response)))
                else -> RoomAccessOutcome.Failed(RoomAccessFailure.Unavailable)
            }
        }

        val bodyBytes = readBoundedBytes(response, RESPONSE_BYTE_LIMIT)
            ?: return RoomAccessOutcome.Failed(RoomAccessFailure.Malformed)
        val root = try {
            StrictJson.parse(bodyBytes, RESPONSE_BYTE_LIMIT).objectValue()
        } catch (_: Exception) {
            return RoomAccessOutcome.Failed(RoomAccessFailure.Malformed)
        }

        val rawE2ee = root["e2ee_required"]
        val e2eeRequired = when (rawE2ee) {
            null -> false
            is JsonValue.BooleanValue -> rawE2ee.value
            else -> return RoomAccessOutcome.Failed(RoomAccessFailure.Malformed)
        }
        if (e2eeRequired) {
            // Mandatory D-G5 / R2 fail-closed guard: never emit a grant or connect for E2EE rooms.
            return RoomAccessOutcome.Failed(RoomAccessFailure.ConfidentialVoiceUnavailable)
        }

        val rawUrl = (root["url"] as? JsonValue.StringValue)?.value
            ?: return RoomAccessOutcome.Failed(RoomAccessFailure.Malformed)
        val validatedUrl = validateLiveKitUrl(rawUrl, normalizedServerName, loopback)
            ?: return RoomAccessOutcome.Failed(RoomAccessFailure.Malformed)

        val token = (root["token"] as? JsonValue.StringValue)?.value
        if (token.isNullOrEmpty() || token.length > MAX_LIVEKIT_TOKEN_LENGTH || !TrustPolicy.isVisibleASCII(token)) {
            return RoomAccessOutcome.Failed(RoomAccessFailure.Malformed)
        }

        val listenOnly = (root["listen_only"] as? JsonValue.BooleanValue)?.value
            ?: return RoomAccessOutcome.Failed(RoomAccessFailure.Malformed)

        return RoomAccessOutcome.Granted(
            RoomGrant(
                url = validatedUrl,
                token = token,
                listenOnly = listenOnly,
                e2eeRequired = false,
            )
        )
    }

    private fun parseRetryAfterSeconds(response: Response): Long? {
        val bodyBytes = readBoundedBytes(response, RESPONSE_BYTE_LIMIT)
        if (bodyBytes != null && bodyBytes.isNotEmpty()) {
            val root = runCatching { StrictJson.parse(bodyBytes, RESPONSE_BYTE_LIMIT).objectValue() }.getOrNull()
            val retryField = root?.get("retry_after_s")
            val fromBody = when (retryField) {
                is JsonValue.NumberValue -> retryField.raw.toDoubleOrNull()?.let { kotlin.math.ceil(it).toLong() }
                else -> null
            }
            if (fromBody != null && fromBody > 0L) {
                return fromBody.coerceAtMost(MAX_RETRY_AFTER_SECONDS)
            }
        }
        val headerValue = response.header("Retry-After")?.trim()
        val fromHeader = headerValue?.toLongOrNull()
        if (fromHeader != null && fromHeader > 0L) {
            return fromHeader.coerceAtMost(MAX_RETRY_AFTER_SECONDS)
        }
        return null
    }

    private fun normalizeAndValidateOrigin(origin: String): String? {
        val trimmed = origin.removeSuffix("/")
        return try {
            IssuerAdmission.validateOrigin(trimmed, loopback)
            trimmed
        } catch (_: DomainFailure) {
            null
        }
    }

    override fun close() {
        httpClient.dispatcher.cancelAll()
        httpClient.connectionPool.evictAll()
        httpClient.dispatcher.executorService.shutdown()
    }

    companion object {
        const val TOKEN_PATH = "/_kodera/rooms/token"
        const val MAX_ACCESS_TOKEN_LENGTH = 2048
        const val MAX_ROOM_ID_LENGTH = 255
        const val MAX_LIVEKIT_TOKEN_LENGTH = 8192
        const val RESPONSE_BYTE_LIMIT = 16_384
        private const val DEFAULT_TIMEOUT_MILLIS = 15_000L
        private const val MAX_RETRY_AFTER_SECONDS = 3_600L
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()

        fun isValidAccessToken(token: String): Boolean =
            token.isNotEmpty() && token.length <= MAX_ACCESS_TOKEN_LENGTH && TrustPolicy.isVisibleASCII(token)

        fun isValidRoomId(roomId: String): Boolean =
            roomId.length in 2..MAX_ROOM_ID_LENGTH &&
                roomId.startsWith("!") &&
                TrustPolicy.isVisibleASCII(roomId)

        private fun normalizeServerName(serverName: String): String? {
            val trimmed = serverName.trim().lowercase()
            if (trimmed.isEmpty() || !TrustPolicy.isVisibleASCII(trimmed)) return null
            if (trimmed == "localhost" || trimmed == "127.0.0.1") return trimmed
            val hostPart = trimmed.substringBefore(':')
            return try {
                MatrixServerName.parse(hostPart)
                hostPart
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Validates a LiveKit server URL returned by room-access:
         * - `wss:` only (or `ws:` strictly for loopback `localhost` / `127.0.0.1` when [loopback] admits it).
         * - No userinfo, query, or fragment.
         * - Path must be empty or `/`.
         * - For `wss:`: no explicit port, valid DNS hostname equal to or a subdomain of [serverName].
         */
        fun validateLiveKitUrl(
            rawUrl: String,
            serverName: String,
            loopback: LoopbackPolicy = LoopbackPolicy.REFUSE,
        ): String? {
            if (rawUrl.isEmpty() || !TrustPolicy.isVisibleASCII(rawUrl) || '\\' in rawUrl || '@' in rawUrl ||
                '?' in rawUrl || '#' in rawUrl
            ) {
                return null
            }
            val uri = try {
                URI(rawUrl)
            } catch (_: URISyntaxException) {
                return null
            }
            val scheme = uri.scheme ?: return null
            if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
            val path = uri.rawPath ?: ""
            if (path.isNotEmpty() && path != "/") return null
            val authority = uri.rawAuthority ?: return null
            val host = uri.host ?: return null
            if (host.isEmpty() || host != host.lowercase()) return null

            return when (scheme) {
                "ws" -> {
                    if (!loopback.admitsLoopback) return null
                    if (host != "localhost" && host != "127.0.0.1") return null
                    if (uri.port != -1 && uri.port !in 1..65535) return null
                    // Ensure rawAuthority is strictly host or host:validPort (no empty/leading-zero port).
                    val validAuthority = if (':' in authority) {
                        val portPart = authority.substringAfter(':')
                        authority == "$host:$portPart" &&
                            portPart.length in 1..5 &&
                            portPart.all { it in '0'..'9' } &&
                            portPart.first() != '0' &&
                            portPart.toIntOrNull() in 1..65535
                    } else {
                        authority == host
                    }
                    if (!validAuthority) return null
                    rawUrl
                }
                "wss" -> {
                    // Reject any explicit port (including `:443`).
                    if (uri.port != -1 || ':' in authority || authority != host) return null
                    if (runCatching { TrustPolicy.validateOrigin("https://$host") }.isFailure) return null
                    val normalizedServer = normalizeServerName(serverName) ?: return null
                    if (normalizedServer == "localhost" || normalizedServer == "127.0.0.1") return null
                    if (host == normalizedServer || host.endsWith(".$normalizedServer")) {
                        rawUrl
                    } else {
                        null
                    }
                }
                else -> null
            }
        }

        private fun readBoundedBytes(response: Response, limit: Int): ByteArray? {
            val body = response.body
            val contentLength = body.contentLength()
            if (contentLength > limit) return null
            val input = body.byteStream()
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                total += read
                if (total > limit) return null
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }

        private fun buildHttpClient(testInterceptor: Interceptor?, timeoutMillis: Long): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .cookieJar(CookieJar.NO_COOKIES)
                .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            if (testInterceptor != null) {
                builder.addInterceptor(testInterceptor)
            }
            return builder.build()
        }

        private fun stubInterceptor(stub: MatrixHttpStub): Interceptor = Interceptor { chain ->
            val req = chain.request()
            val bodyUtf8 = req.body?.let { body ->
                val buffer = okio.Buffer()
                body.writeTo(buffer)
                buffer.readUtf8()
            }
            val reply = stub.handle(
                MatrixHttpInspection(
                    method = req.method,
                    url = req.url.toString(),
                    authorizationHeader = req.header("Authorization"),
                    bodyUtf8 = bodyUtf8,
                )
            )
            val builder = Response.Builder()
                .request(req)
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(reply.statusCode)
                .message("HTTP ${reply.statusCode}")
                .body(okhttp3.ResponseBody.Companion.let { with(it) { reply.bytes().toResponseBody(JSON_MEDIA_TYPE) } })
            for ((k, v) in reply.headers) {
                builder.header(k, v)
            }
            builder.build()
        }
    }
}
