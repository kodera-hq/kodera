package io.kodera.android.client

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.kodera.android.domain.AttachmentMetadataRef
import io.kodera.android.domain.AttachmentMimeType
import io.kodera.android.domain.DirectConversations
import io.kodera.android.domain.DirectMap
import io.kodera.android.domain.DirectSummary
import io.kodera.android.domain.DomainFailure
import io.kodera.android.domain.IssuerAdmission
import io.kodera.android.domain.Kdv1SessionVaultCodec
import io.kodera.android.domain.KoderaMobileFfiBridge
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.domain.MatrixSsoCallback
import io.kodera.android.domain.MatrixRoomAlias
import io.kodera.android.domain.MatrixRoomId
import io.kodera.android.domain.MatrixServerName
import io.kodera.android.domain.MatrixUserId
import io.kodera.android.domain.PendingDirectInvite
import io.kodera.android.domain.ReactionKeyValidator
import io.kodera.android.domain.TrustPolicy
import io.kodera.android.domain.UuidV7Identifier
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import javax.net.ssl.SSLException

enum class MatrixClientError {
    INVALID_INPUT,
    PLAINTEXT_FORBIDDEN,
    PROTOCOL_VIOLATION,
    UNAUTHORIZED,
    FORBIDDEN,
    NOT_FOUND,
    RATE_LIMITED,
    PAYLOAD_TOO_LARGE,
    SERVICE_UNAVAILABLE,
    SIGNED_OUT,
    IDENTITY_UNAVAILABLE,
    SSO_CALLBACK_UNAVAILABLE,
    TRANSPORT,
    NETWORK,
    /** The exchange answered `access-ended`: this homeserver's session and pushers are gone. Terminal. */
    ACCESS_ENDED,
    /** No exchanged session, and the interactive fallback does not work on this device: Retry tries again. */
    MESSAGES_UNAVAILABLE,
    /** No exchanged session; the interactive fallback works, but opens only behind the member's "Open messages". */
    OPEN_MESSAGES_REQUIRED,
    /** The exchange asked to wait, or no fresh identity was at hand: try again in a moment. Never a fallback. */
    TRY_LATER,
    SIGN_OUT_FINISHING,
}

class MatrixClientException(
    val reason: MatrixClientError,
    val transportFailure: TransportFailure? = null,
) : Exception(reason.name)

/**
 * Thread-safe session/owner generation fence checked before and after every Matrix HTTP exchange,
 * cancelling active OkHttp calls immediately on sign-out, organisation switch, or conversation teardown.
 */
class SessionFence {
    val generation: Long = NEXT_GENERATION.incrementAndGet()
    private val lock = Any()
    private var invalidated = false
    private var nextToken = 0L
    private val cancelHandlers = LinkedHashMap<Long, () -> Unit>()

    val isInvalidated: Boolean
        get() = synchronized(lock) { invalidated }

    /** How many cancellations are registered and not yet unregistered or run: for leak checks. */
    val pendingCancellations: Int
        get() = synchronized(lock) { cancelHandlers.size }

    fun checkActive() {
        if (isInvalidated) {
            throw MatrixClientException(MatrixClientError.SIGNED_OUT)
        }
    }

    /**
     * Runs [block] holding this fence's lock, refusing with `SIGNED_OUT` once it is invalidated: [invalidate] never
     * returns while [block] runs, so whatever [block] publishes is in place before the sign-out it races with ends.
     * [block] must never invalidate a fence itself.
     */
    fun <T> runIfActive(block: () -> T): T = synchronized(lock) {
        if (invalidated) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
        block()
    }

    fun registerCancellation(handler: () -> Unit): Long? {
        var runImmediately = false
        val token = synchronized(lock) {
            if (invalidated) {
                runImmediately = true
                null
            } else {
                val id = ++nextToken
                cancelHandlers[id] = handler
                id
            }
        }
        if (runImmediately) handler()
        return token
    }

    fun unregisterCancellation(token: Long?) {
        if (token != null) {
            synchronized(lock) { cancelHandlers.remove(token) }
        }
    }

    fun invalidate() {
        val handlers = synchronized(lock) {
            if (invalidated) return
            invalidated = true
            val list = cancelHandlers.values.toList()
            cancelHandlers.clear()
            list
        }
        for (h in handlers) {
            runCatching { h() }
        }
    }

    companion object {
        private val NEXT_GENERATION = AtomicLong(0L)
    }
}

/** Synapse OIDC SSO redirect request targeting `{homeserverOrigin}/_matrix/client/v3/login/sso/redirect?redirectUrl=...`. */
data class MatrixSsoRedirectRequest(
    val homeserverOrigin: String,
    val ssoRedirectUrl: String,
    val callbackUri: String,
    val state: String,
)

/** Verified single-use `loginToken` extracted from the Synapse SSO callback with `loginToken` and `state` stripped. */
data class MatrixSsoTokenGrant(
    val loginToken: String,
    val redactedCallbackUri: String,
)

/** Injectable Synapse SSO authorizer seam (backed in production by `AppAuthBackend` Custom Tabs callback handling). */
fun interface MatrixSsoAuthorizer {
    fun authorize(request: MatrixSsoRedirectRequest): MatrixSsoTokenGrant

    /**
     * [authorize], with [beforePresent] run immediately before the browser is shown, on the thread that shows
     * it; a throw from it stops the sign-in with nothing shown. It must not block. An authorizer that presents
     * nothing itself runs it first.
     */
    fun authorize(request: MatrixSsoRedirectRequest, beforePresent: () -> Unit): MatrixSsoTokenGrant {
        beforePresent()
        return authorize(request)
    }
}

/** Pure-JVM HTTP inspection seam allowing `:app` host tests to assert real OkHttp Matrix calls without importing OkHttp. */
data class MatrixHttpInspection(
    val method: String,
    val url: String,
    val authorizationHeader: String?,
    val bodyUtf8: String?,
)

class MatrixHttpReply(
    val statusCode: Int,
    bodyBytes: ByteArray = "{}".toByteArray(Charsets.UTF_8),
    val headers: Map<String, String> = mapOf("Content-Type" to "application/json"),
) {
    private val ownedBytes = bodyBytes.copyOf()
    fun bytes(): ByteArray = ownedBytes.copyOf()
}

fun interface MatrixHttpStub {
    fun handle(request: MatrixHttpInspection): MatrixHttpReply
}

/** Matrix device session credentials sealed inside `RustSessionVault` (`KDV1`). */
data class PersistedMatrixSession(
    val homeserverOrigin: String,
    val serverName: String,
    val userId: String,
    val deviceId: String,
    val accessToken: String,
    val refreshToken: String?,
) {
    init {
        if (homeserverOrigin.isEmpty() ||
            runCatching { MatrixServerName.parse(serverName) }.isFailure ||
            runCatching { MatrixUserId.parse(userId) }.isFailure ||
            !Kdv1SessionVaultCodec.isValidVaultDeviceId(deviceId) ||
            accessToken.isEmpty() ||
            accessToken.length > 4096 ||
            !TrustPolicy.isVisibleASCII(accessToken) ||
            (refreshToken != null && (refreshToken.isEmpty() || refreshToken.length > 4096 || !TrustPolicy.isVisibleASCII(refreshToken)))
        ) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
    }

    fun encodeVaultBytes(): ByteArray {
        val obj = JsonObject().apply {
            addProperty("version", 1)
            addProperty("homeserver_origin", homeserverOrigin)
            addProperty("server_name", serverName)
            addProperty("user_id", userId)
            addProperty("device_id", deviceId)
            addProperty("access_token", accessToken)
            if (refreshToken != null) {
                addProperty("refresh_token", refreshToken)
            }
        }
        return obj.toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        fun decodeVaultBytes(bytes: ByteArray): PersistedMatrixSession {
            val root = try {
                StrictJson.parse(bytes, MatrixRoomClient.JSON_BYTE_LIMIT).objectValue()
            } catch (_: Exception) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            val version = try { root["version"]?.integerValue() } catch (_: Exception) { null }
            val homeserverOrigin = (root["homeserver_origin"] as? JsonValue.StringValue)?.value
            val serverName = (root["server_name"] as? JsonValue.StringValue)?.value
            val userId = (root["user_id"] as? JsonValue.StringValue)?.value
            val deviceId = (root["device_id"] as? JsonValue.StringValue)?.value
            val accessToken = (root["access_token"] as? JsonValue.StringValue)?.value
            if (version != 1L || homeserverOrigin == null || serverName == null ||
                userId == null || deviceId == null || accessToken == null
            ) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            val refreshToken = when (val rawRef = root["refresh_token"]) {
                null, JsonValue.NullValue -> null
                is JsonValue.StringValue -> rawRef.value
                else -> throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            return PersistedMatrixSession(
                homeserverOrigin = homeserverOrigin,
                serverName = serverName,
                userId = userId,
                deviceId = deviceId,
                accessToken = accessToken,
                refreshToken = refreshToken,
            )
        }
    }
}

/** Matrix `/_matrix/client/v3/capabilities` snapshot with fail-closed defaults when fields are omitted. */
data class MatrixServerCapabilities(
    val changePasswordEnabled: Boolean = false,
    val defaultRoomVersion: String? = null,
    val availableRoomVersions: Map<String, String> = emptyMap(),
    val setDisplayNameEnabled: Boolean = false,
    val setAvatarUrlEnabled: Boolean = false,
)

/** Resolved Core attachment metadata and short-lived credential-free download address. */
data class AttachmentDownloadMetadata(
    val id: String,
    val filename: String,
    val contentType: AttachmentMimeType,
    val sizeBytes: Int,
    val sha256: String,
    val downloadUrl: String,
    val expiresAt: String?,
    val disposition: String? = null,
)

/** Directory user returned by `POST /_matrix/client/v3/user_directory/search`. */
data class MatrixDirectoryUser(
    val userId: String,
    val displayName: String? = null,
    val avatarUrl: String? = null,
)

/** Snapshot of `m.direct` account data, pending DM invitations, and joined DM summaries from `/sync`. */
data class MatrixDirectSyncSnapshot(
    val nextBatch: String,
    val directMap: DirectMap?,
    val pendingInvites: List<PendingDirectInvite>,
    val joinedDirects: List<DirectSummary>,
    val leftRoomIds: Set<String> = emptySet(),
    val encryptedRoomIds: Set<String> = emptySet(),
)

data class MatrixSyncBatch(
    val nextBatch: String,
    val roomEvents: Map<String, List<MatrixRawTimelineEvent>>,
    val roomDeltas: Map<String, MatrixRoomSyncDelta> = roomEvents.mapValues { MatrixRoomSyncDelta(it.value) },
    val plaintextAllowedRooms: Set<String> = emptySet(),
    val authorityLostRooms: Set<String> = emptySet(),
    val encryptedRooms: Set<String> = emptySet(),
    val roomEncryptionAlgorithms: Map<String, String> = emptyMap(),
    val directAccountData: DirectMap? = null,
    val invitedRooms: List<PendingDirectInvite> = emptyList(),
    val roomUnreadCounts: Map<String, Int> = emptyMap(),
) {
    companion object {
        fun fromDeltas(nextBatch: String, deltas: Map<String, MatrixRoomSyncDelta>): MatrixSyncBatch =
            MatrixSyncBatch(
                nextBatch = nextBatch,
                roomEvents = deltas.mapValues { it.value.events },
                roomDeltas = deltas,
            )
    }
}

data class MatrixTimelinePage(val events: List<MatrixRawTimelineEvent>, val endToken: String?)

class AttachmentUploadPayload(
    rawFilename: String,
    val contentType: AttachmentMimeType,
    rawBytes: ByteArray,
) {
    val filename: String
    private val bytes: ByteArray

    init {
        if (rawBytes.isEmpty() || rawBytes.size > AttachmentMetadataRef.MAX_SIZE_BYTES) {
            throw MatrixClientException(MatrixClientError.PAYLOAD_TOO_LARGE)
        }
        val cleaned = AttachmentMetadataRef.cleanFilename(rawFilename)
        if (cleaned.isEmpty() || cleaned.length > AttachmentMetadataRef.MAX_FILENAME_LENGTH) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        filename = cleaned
        bytes = rawBytes.copyOf()
    }

    val sizeBytes: Int get() = bytes.size
    fun dataBytes(): ByteArray = bytes.copyOf()
}

data class BootstrappedMatrixRoom(
    val roomId: String,
    val initialBatch: MatrixSyncBatch,
)

/** High-level conversation transport consumed by `:app` without exposing raw URLs in `:app`. */
interface ChannelConversationTransport {
    /**
     * Runs [block] as the member's own action ("Open messages", Retry): only then may the exchange's
     * interactive fallback open. Polls, start-up and the return to the foreground never run through it.
     */
    fun <T> asMemberAction(block: () -> T): T = block()
    val ownUserId: String
    fun updateChannelSecurity(organisationId: String, channelId: String, isConfidential: Boolean?) {}
    fun bootstrapRoom(organisationId: String, channelId: String): BootstrappedMatrixRoom
    fun bootstrapRoom(
        organisationId: String,
        channelId: String,
        syncFence: SessionFence?,
    ): BootstrappedMatrixRoom = bootstrapRoom(organisationId, channelId)

    fun syncRoom(roomId: String, since: String?): MatrixSyncBatch
    fun syncRoom(
        roomId: String,
        since: String?,
        syncFence: SessionFence?,
    ): MatrixSyncBatch = syncRoom(roomId, since)

    fun sendMessage(
        roomId: String,
        transactionId: String,
        body: String,
        replyToEventId: String?,
        attachments: List<AttachmentMetadataRef>,
    ): String
    fun editMessage(roomId: String, transactionId: String, targetEventId: String, newBody: String): String
    fun redactEvent(roomId: String, transactionId: String, targetEventId: String): String
    fun sendReaction(roomId: String, transactionId: String, targetEventId: String, emojiKey: String): String
    fun uploadAttachment(
        organisationId: String,
        channelId: String,
        payload: AttachmentUploadPayload,
    ): AttachmentMetadataRef
    fun uploadAttachment(
        organisationId: String,
        channelId: String,
        payload: AttachmentUploadPayload,
        uploadFence: SessionFence?,
    ): AttachmentMetadataRef = uploadAttachment(organisationId, channelId, payload)
    fun uploadRoomAttachment(
        organisationId: String,
        roomId: String,
        payload: AttachmentUploadPayload,
    ): AttachmentMetadataRef = throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
    fun uploadRoomAttachment(
        organisationId: String,
        roomId: String,
        payload: AttachmentUploadPayload,
        uploadFence: SessionFence?,
    ): AttachmentMetadataRef = uploadRoomAttachment(organisationId, roomId, payload)
    fun resolveAttachmentDownload(
        organisationId: String,
        attachmentId: String,
    ): AttachmentDownloadMetadata = throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
    fun downloadAttachmentBytes(
        downloadUrl: String,
        expectedSha256: String,
        maxBytes: Int = AttachmentMetadataRef.MAX_SIZE_BYTES,
        expectedSizeBytes: Int? = null,
        downloadFence: SessionFence? = null,
    ): ByteArray = throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
    fun cancelAttachmentUpload(
        organisationId: String,
        attachmentId: String,
    ) {}
    fun fetchCapabilities(): MatrixServerCapabilities = MatrixServerCapabilities()
    fun bootstrapDirectRoom(
        organisationId: String,
        roomId: String,
        syncFence: SessionFence? = null,
    ): BootstrappedMatrixRoom = throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
    fun inviteToRoom(roomId: String, recipientUserId: String) {
        throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
    }
    fun leaveRoom(roomId: String) {
        throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
    }
    fun joinRoom(roomId: String) {
        throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
    }
    fun getDirectAccountData(): DirectMap = emptyMap()
    fun setDirectAccountData(map: DirectMap) {
        throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
    }
    fun updateDirectAccountData(transform: (DirectMap) -> DirectMap): DirectMap {
        val updated = DirectConversations.directMap(transform(getDirectAccountData()))
        setDirectAccountData(updated)
        return updated
    }
    fun searchUserDirectory(
        searchTerm: String,
        limit: Int = 30,
    ): List<MatrixDirectoryUser> = emptyList()
    fun createDirectRoom(inviteUserIds: List<String>): String =
        throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
    fun syncDirectOverview(
        since: String?,
        existingDirectMap: DirectMap,
        syncFence: SessionFence? = null,
        onEncryptedRoomsObserved: ((Set<String>) -> Unit)? = null,
    ): MatrixDirectSyncSnapshot = throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
    fun backfillRoomPage(roomId: String, fromToken: String, toToken: String?, limit: Int): MatrixTimelinePage =
        MatrixTimelinePage(backfillRoomMessages(roomId, fromToken, limit), null)
    fun backfillRoomMessages(
        roomId: String,
        fromToken: String,
        limit: Int = MatrixRoomClient.SYNC_TIMELINE_LIMIT,
    ): List<MatrixRawTimelineEvent> = emptyList()
    fun backfillRoomMessages(
        roomId: String,
        fromToken: String,
        limit: Int = MatrixRoomClient.SYNC_TIMELINE_LIMIT,
        syncFence: SessionFence?,
    ): List<MatrixRawTimelineEvent> = backfillRoomMessages(roomId, fromToken, limit)
}

/**
 * Matrix Client-Server v3 room transport + Core-scoped 3-step attachment uploader.
 * Enforces origin validation, zero redirects, credential-free presigned `PUT`, and bounded JSON responses.
 */
class MatrixRoomClient private constructor(
    private val coreRequester: CoreRequester,
    private val loopback: LoopbackPolicy,
    private val fence: SessionFence,
    private val httpClient: OkHttpClient,
    private val ssoCallbackUri: String,
) : AutoCloseable {

    // Serialize HTTP and room-knowledge updates across UI and companion readers.
    private val syncLock = Any()
    // Serialize m.direct read-modify-write sequences so concurrent create/accept calls never clobber each other.
    private val directAccountDataLock = Any()
    private data class RoomSecurity(val corePublic: Boolean, var matrixKnown: Boolean = false, var blocked: Boolean = false)
    private val securityLock = Any()
    private val security = HashMap<String, RoomSecurity>()
    private val channelRooms = HashMap<String, String>()
    private fun securityKey(origin: String, roomId: String) = "$origin/$roomId"

    internal fun bindChannelSecurity(organisationId: String, channelId: String, origin: String, roomId: String, isConfidential: Boolean?) {
        synchronized(securityLock) {
            val key = securityKey(origin, roomId)
            val previous = security[key]
            security[key] = RoomSecurity(isConfidential == false, matrixKnown = previous?.matrixKnown == true, blocked = previous?.blocked == true || isConfidential == true)
            channelRooms["$organisationId:$channelId"] = key
        }
    }

    internal fun bindDirectRoomSecurity(origin: String, roomId: String) {
        synchronized(securityLock) {
            val key = securityKey(origin, roomId)
            val previous = security[key]
            security[key] = RoomSecurity(
                corePublic = true,
                matrixKnown = previous?.matrixKnown == true,
                blocked = previous?.blocked == true,
            )
        }
    }

    internal fun updateChannelSecurity(organisationId: String, channelId: String, isConfidential: Boolean?) {
        synchronized(securityLock) {
            val key = channelRooms["$organisationId:$channelId"] ?: return
            security[key]?.let { state ->
                security[key] = state.copy(corePublic = isConfidential == false, blocked = state.blocked || isConfidential == true)
            }
        }
    }

    fun requirePlaintextAllowed(origin: String, roomId: String) {
        fence.checkActive()
        synchronized(securityLock) {
            val state = security[securityKey(origin, roomId)]
            if (state == null || !state.corePublic || !state.matrixKnown || state.blocked) {
                throw MatrixClientException(MatrixClientError.PLAINTEXT_FORBIDDEN)
            }
        }
    }

    private fun requireUploadAllowed(organisationId: String, channelId: String) {
        fence.checkActive()
        synchronized(securityLock) {
            val state = channelRooms["$organisationId:$channelId"]?.let { security[it] }
            if (state == null || !state.corePublic || !state.matrixKnown || state.blocked) {
                throw MatrixClientException(MatrixClientError.PLAINTEXT_FORBIDDEN)
            }
        }
    }

    internal fun channelConfidentiality(organisationId: String, channelId: String): Boolean? {
        val result = CoreWorkspaceClient(coreRequester).fetch(organisationId)
        return workspaceChannelConfidentiality(result, channelId)
    }


    fun joinRoom(homeserverOrigin: String, matrixAccessToken: String, roomId: String, beforeDispatch: (() -> Unit)? = null) {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (runCatching { MatrixRoomId.parse(roomId) }.isFailure) throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        val root = matrixJsonRequest("$homeserverOrigin/_matrix/client/v3/rooms/${percentEncodeSegment(roomId)}/join", "POST", matrixAccessToken,
            "{}".toByteArray(), beforeDispatch = beforeDispatch)
        if ((root["room_id"] as? JsonValue.StringValue)?.value != roomId) throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
    }

    /** Leaves a room or declines a pending room invitation (`POST /_matrix/client/v3/rooms/{roomId}/leave`). */
    fun leaveRoom(homeserverOrigin: String, matrixAccessToken: String, roomId: String, beforeDispatch: (() -> Unit)? = null) {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (!DirectConversations.isMatrixRoomId(roomId)) throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        matrixJsonRequest(
            url = "$homeserverOrigin/_matrix/client/v3/rooms/${percentEncodeSegment(roomId)}/leave",
            method = "POST",
            matrixAccessToken = matrixAccessToken,
            jsonBody = "{}".toByteArray(Charsets.UTF_8),
            beforeDispatch = beforeDispatch,
        )
    }

    /** Declines a pending room/DM invite via Matrix `/leave`. */
    fun declineInvite(homeserverOrigin: String, matrixAccessToken: String, roomId: String, beforeDispatch: (() -> Unit)? = null) =
        leaveRoom(homeserverOrigin, matrixAccessToken, roomId, beforeDispatch)

    /** Invites a Matrix user ID to a room (`POST /_matrix/client/v3/rooms/{roomId}/invite`). */
    fun inviteToRoom(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        recipientUserId: String,
        beforeDispatch: (() -> Unit)? = null,
    ) {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (!DirectConversations.isMatrixRoomId(roomId) || runCatching { MatrixUserId.parse(recipientUserId) }.isFailure) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val body = JsonObject().apply { addProperty("user_id", recipientUserId) }.toString().toByteArray(Charsets.UTF_8)
        matrixJsonRequest(
            url = "$homeserverOrigin/_matrix/client/v3/rooms/${percentEncodeSegment(roomId)}/invite",
            method = "POST",
            matrixAccessToken = matrixAccessToken,
            jsonBody = body,
            beforeDispatch = beforeDispatch,
        )
    }

    /** Fetches Matrix homeserver capabilities (`GET /_matrix/client/v3/capabilities`) with fail-closed defaults. */
    fun fetchCapabilities(
        homeserverOrigin: String,
        matrixAccessToken: String,
        extraFence: SessionFence? = null,
        beforeDispatch: (() -> Unit)? = null,
    ): MatrixServerCapabilities {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        val root = matrixJsonRequest(
            url = "$homeserverOrigin/_matrix/client/v3/capabilities",
            method = "GET",
            matrixAccessToken = matrixAccessToken,
            jsonBody = null,
            extraFence = extraFence,
            beforeDispatch = beforeDispatch,
        )
        val caps = (root["capabilities"] as? JsonValue.ObjectValue)?.fields ?: return MatrixServerCapabilities()
        fun boolCapability(key: String): Boolean =
            ((caps[key] as? JsonValue.ObjectValue)?.fields?.get("enabled") as? JsonValue.BooleanValue)?.value ?: false
        val roomVersionsObj = (caps["m.room_versions"] as? JsonValue.ObjectValue)?.fields
        val defaultVersion = (roomVersionsObj?.get("default") as? JsonValue.StringValue)?.value
            ?.takeIf { it.isNotEmpty() && it.length <= 32 }
        val availableVersions = (roomVersionsObj?.get("available") as? JsonValue.ObjectValue)?.fields
            ?.mapNotNull { (k, v) ->
                val status = (v as? JsonValue.StringValue)?.value ?: return@mapNotNull null
                if (k.length <= 32 && status.length <= 32) k to status else null
            }?.toMap().orEmpty()
        return MatrixServerCapabilities(
            changePasswordEnabled = boolCapability("m.change_password"),
            defaultRoomVersion = defaultVersion,
            availableRoomVersions = availableVersions,
            setDisplayNameEnabled = boolCapability("m.set_displayname"),
            setAvatarUrlEnabled = boolCapability("m.set_avatar_url"),
        )
    }

    /** Reads the caller's `m.direct` account data (serialized; HTTP 404 yields an empty map). */
    fun getDirectAccountData(
        homeserverOrigin: String,
        matrixAccessToken: String,
        userId: String,
        extraFence: SessionFence? = null,
        beforeDispatch: (() -> Unit)? = null,
    ): DirectMap = synchronized(directAccountDataLock) {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (runCatching { MatrixUserId.parse(userId) }.isFailure) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val encodedUser = percentEncodeSegment(userId)
        val root = try {
            matrixJsonRequest(
                url = "$homeserverOrigin/_matrix/client/v3/user/$encodedUser/account_data/m.direct",
                method = "GET",
                matrixAccessToken = matrixAccessToken,
                jsonBody = null,
                extraFence = extraFence,
                beforeDispatch = beforeDispatch,
            )
        } catch (err: MatrixClientException) {
            if (err.reason == MatrixClientError.NOT_FOUND) return@synchronized emptyMap()
            throw err
        }
        parseDirectMapFromObject(root)
    }

    /** Writes the caller's `m.direct` account data (serialized). */
    fun setDirectAccountData(
        homeserverOrigin: String,
        matrixAccessToken: String,
        userId: String,
        directMap: DirectMap,
        beforeDispatch: (() -> Unit)? = null,
    ): DirectMap = synchronized(directAccountDataLock) {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (runCatching { MatrixUserId.parse(userId) }.isFailure) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val cleaned = DirectConversations.directMap(directMap)
        val payload = JsonObject().apply {
            for ((peerId, roomIds) in cleaned) {
                add(peerId, JsonArray().apply { roomIds.forEach(::add) })
            }
        }
        val bodyBytes = payload.toString().toByteArray(Charsets.UTF_8)
        if (bodyBytes.size > JSON_BYTE_LIMIT) {
            throw MatrixClientException(MatrixClientError.PAYLOAD_TOO_LARGE)
        }
        val encodedUser = percentEncodeSegment(userId)
        matrixJsonRequest(
            url = "$homeserverOrigin/_matrix/client/v3/user/$encodedUser/account_data/m.direct",
            method = "PUT",
            matrixAccessToken = matrixAccessToken,
            jsonBody = bodyBytes,
            beforeDispatch = beforeDispatch,
        )
        cleaned
    }

    /**
     * Atomically reads, transforms, and writes `m.direct` under [directAccountDataLock].
     * Only HTTP 404 on GET is treated as an empty map; any other read error aborts the write
     * so existing DM mappings are never clobbered.
     */
    fun updateDirectAccountData(
        homeserverOrigin: String,
        matrixAccessToken: String,
        userId: String,
        extraFence: SessionFence? = null,
        beforeDispatch: (() -> Unit)? = null,
        transform: (DirectMap) -> DirectMap,
    ): DirectMap = synchronized(directAccountDataLock) {
        val current = getDirectAccountData(
            homeserverOrigin = homeserverOrigin,
            matrixAccessToken = matrixAccessToken,
            userId = userId,
            extraFence = extraFence,
            beforeDispatch = beforeDispatch,
        )
        val updated = DirectConversations.directMap(transform(current))
        setDirectAccountData(
            homeserverOrigin = homeserverOrigin,
            matrixAccessToken = matrixAccessToken,
            userId = userId,
            directMap = updated,
            beforeDispatch = beforeDispatch,
        )
    }

    /**
     * Searches the Matrix user directory (`POST /_matrix/client/v3/user_directory/search`),
     * filtering out invalid IDs, the caller's own ID, and service accounts.
     */
    fun searchUserDirectory(
        homeserverOrigin: String,
        matrixAccessToken: String,
        searchTerm: String,
        ownUserId: String,
        limit: Int = 30,
        extraFence: SessionFence? = null,
        beforeDispatch: (() -> Unit)? = null,
    ): List<MatrixDirectoryUser> {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (runCatching { MatrixUserId.parse(ownUserId) }.isFailure) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val trimmed = searchTerm.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.length > 128) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val clampedLimit = limit.coerceIn(1, 50)
        val payload = JsonObject().apply {
            addProperty("search_term", trimmed)
            addProperty("limit", clampedLimit)
        }
        val root = matrixJsonRequest(
            url = "$homeserverOrigin/_matrix/client/v3/user_directory/search",
            method = "POST",
            matrixAccessToken = matrixAccessToken,
            jsonBody = payload.toString().toByteArray(Charsets.UTF_8),
            extraFence = extraFence,
            beforeDispatch = beforeDispatch,
        )
        val rawResults = (root["results"] as? JsonValue.ArrayValue)?.values.orEmpty()
        val seen = HashSet<String>()
        val results = ArrayList<MatrixDirectoryUser>()
        for (item in rawResults) {
            val obj = (item as? JsonValue.ObjectValue)?.fields ?: continue
            val userId = (obj["user_id"] as? JsonValue.StringValue)?.value?.trim() ?: continue
            if (!DirectConversations.isMatrixUserId(userId) || userId.length > 255) continue
            if (userId == ownUserId || isServiceAccountUserId(userId)) continue
            if (!seen.add(userId)) continue
            val displayName = (obj["display_name"] as? JsonValue.StringValue)?.value
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.take(120)
            val avatarUrl = (obj["avatar_url"] as? JsonValue.StringValue)?.value
                ?.trim()
                ?.takeIf { it.startsWith("mxc://") && it.length <= 512 }
            results.add(MatrixDirectoryUser(userId = userId, displayName = displayName, avatarUrl = avatarUrl))
        }
        return results
    }

    /**
     * Creates a direct conversation room compliant with Kodera's Synapse policy:
     * `POST /_matrix/client/v3/createRoom` with `preset: "private_chat"`, `visibility: "private"`,
     * `is_direct: true` (and NO `initial_state`). When [setHistoryVisibility] is true, also issues
     * `PUT /_matrix/client/v3/rooms/{roomId}/state/m.room.history_visibility/` (`"invited"`).
     * Authenticated-retry callers should pass `setHistoryVisibility = false` and invoke
     * [setRoomHistoryVisibility] in its own retry block so a 401 on the PUT never recreates the room.
     */
    fun createDirectRoom(
        homeserverOrigin: String,
        matrixAccessToken: String,
        inviteUserIds: List<String>,
        setHistoryVisibility: Boolean = true,
        beforeDispatch: (() -> Unit)? = null,
    ): String {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        val uniquePeers = inviteUserIds.map { it.trim() }.distinct()
        if (uniquePeers.isEmpty() || uniquePeers.size > DirectConversations.MAX_DIRECT_PEOPLE ||
            uniquePeers.any { !DirectConversations.isMatrixUserId(it) }
        ) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val payload = JsonObject().apply {
            addProperty("is_direct", true)
            addProperty("visibility", "private")
            addProperty("preset", "private_chat")
            add("invite", JsonArray().apply { uniquePeers.forEach(::add) })
        }
        val root = matrixJsonRequest(
            url = "$homeserverOrigin/_matrix/client/v3/createRoom",
            method = "POST",
            matrixAccessToken = matrixAccessToken,
            jsonBody = payload.toString().toByteArray(Charsets.UTF_8),
            beforeDispatch = beforeDispatch,
        )
        val roomId = (root["room_id"] as? JsonValue.StringValue)?.value
        if (roomId == null || !DirectConversations.isMatrixRoomId(roomId)) {
            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        }
        if (setHistoryVisibility) {
            setRoomHistoryVisibility(
                homeserverOrigin = homeserverOrigin,
                matrixAccessToken = matrixAccessToken,
                roomId = roomId,
                historyVisibility = "invited",
                beforeDispatch = beforeDispatch,
            )
        }
        return roomId
    }

    /** Sets `m.room.history_visibility` on [roomId] via `PUT /_matrix/client/v3/rooms/{roomId}/state/m.room.history_visibility/`. */
    fun setRoomHistoryVisibility(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        historyVisibility: String = "invited",
        beforeDispatch: (() -> Unit)? = null,
    ) {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (!DirectConversations.isMatrixRoomId(roomId) ||
            historyVisibility !in setOf("invited", "joined", "shared", "world_readable")
        ) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val historyPayload = JsonObject().apply {
            addProperty("history_visibility", historyVisibility)
        }
        val encodedRoom = percentEncodeSegment(roomId)
        matrixJsonRequest(
            url = "$homeserverOrigin/_matrix/client/v3/rooms/$encodedRoom/state/m.room.history_visibility/",
            method = "PUT",
            matrixAccessToken = matrixAccessToken,
            jsonBody = historyPayload.toString().toByteArray(Charsets.UTF_8),
            beforeDispatch = beforeDispatch,
        )
    }

    /**
     * Runs a scalable, bounded `/sync` for the Messages / Directs overview:
     * 1. Control sync (`timeline.limit = 0`, `state.not_types = ["*"]`) reads `m.direct` account data,
     *    pending `is_direct: true` invitations (`rooms.invite`), and left rooms without pulling channel
     *    timelines or member rosters.
     * 2. If `m.direct` has rooms, a DM-scoped sync filtered strictly to those room IDs with
     *    `lazy_load_members: true` and `timeline.limit: 1` retrieves display names, last previews,
     *    unread counts, and encryption/confidentiality flags without exceeding the 262 KiB sync cap.
     */
    fun syncDirectOverview(
        homeserverOrigin: String,
        matrixAccessToken: String,
        ownUserId: String,
        since: String? = null,
        existingDirectMap: DirectMap = emptyMap(),
        extraFence: SessionFence? = null,
        beforeDispatch: (() -> Unit)? = null,
        onEncryptedRoomsObserved: ((Set<String>) -> Unit)? = null,
    ): MatrixDirectSyncSnapshot = synchronized(syncLock) {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (runCatching { MatrixUserId.parse(ownUserId) }.isFailure) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        if (since != null && (since.isEmpty() || since.length > 256 || !TrustPolicy.isVisibleASCII(since))) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val controlFilter = percentEncodeSegment(DIRECT_CONTROL_SYNC_FILTER)
        val controlQuery = buildString {
            append("filter=").append(controlFilter).append("&timeout=0")
            if (since != null) append("&since=").append(percentEncodeSegment(since))
        }
        val controlRoot = matrixJsonRequest(
            url = "$homeserverOrigin/_matrix/client/v3/sync?$controlQuery",
            method = "GET",
            matrixAccessToken = matrixAccessToken,
            jsonBody = null,
            extraFence = extraFence,
            responseByteLimit = SYNC_RESPONSE_BYTE_LIMIT,
            beforeDispatch = beforeDispatch,
        )
        val nextBatch = (controlRoot["next_batch"] as? JsonValue.StringValue)?.value
        if (nextBatch.isNullOrEmpty() || nextBatch.length > 256 || !TrustPolicy.isVisibleASCII(nextBatch)) {
            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        }
        val parsedDirectMap = extractDirectAccountData(controlRoot)
        val effectiveDirectMap = parsedDirectMap ?: existingDirectMap
        val directRoomPeers = DirectConversations.directRooms(effectiveDirectMap)

        val controlRoomsObj = (controlRoot["rooms"] as? JsonValue.ObjectValue)?.fields
        val pendingInvites = parsePendingInvites(controlRoomsObj, ownUserId)
        val leftRooms = ((controlRoomsObj?.get("leave") as? JsonValue.ObjectValue)?.fields?.keys ?: emptySet())
            .filter(DirectConversations::isMatrixRoomId)
            .toSet()

        val activeDirectRoomIds = directRoomPeers.keys
            .filter { it !in leftRooms }

        val summariesByRoom = LinkedHashMap<String, DirectSummary>()
        val encryptedRoomIds = HashSet<String>()
        for (roomBatch in activeDirectRoomIds.chunked(DIRECT_OVERVIEW_ROOM_BATCH_SIZE)) {
            fence.checkActive()
            extraFence?.checkActive()
            val roomsFilter = percentEncodeSegment(directRoomsSyncFilterJson(roomBatch))
            val roomsRoot = matrixJsonRequest(
                url = "$homeserverOrigin/_matrix/client/v3/sync?filter=$roomsFilter&timeout=0",
                method = "GET",
                matrixAccessToken = matrixAccessToken,
                jsonBody = null,
                extraFence = extraFence,
                responseByteLimit = SYNC_RESPONSE_BYTE_LIMIT,
                beforeDispatch = beforeDispatch,
            )
            val roomsObj = (roomsRoot["rooms"] as? JsonValue.ObjectValue)?.fields
            val batchJoined = (roomsObj?.get("join") as? JsonValue.ObjectValue)?.fields.orEmpty()
            val batchEncrypted = HashSet<String>()
            for ((roomKey, roomVal) in batchJoined) {
                if (!DirectConversations.isMatrixRoomId(roomKey)) continue
                val peersFromDirect = directRoomPeers[roomKey] ?: continue
                val roomObj = (roomVal as? JsonValue.ObjectValue)?.fields ?: continue
                val stateEvents = ((roomObj["state"] as? JsonValue.ObjectValue)?.fields?.get("events") as? JsonValue.ArrayValue)?.values.orEmpty()
                val timelineEvents = ((roomObj["timeline"] as? JsonValue.ObjectValue)?.fields?.get("events") as? JsonValue.ArrayValue)?.values.orEmpty()
                var explicitName: String? = null
                var isEncrypted = false
                val displayNames = LinkedHashMap<String, String>()
                val avatars = LinkedHashMap<String, String>()
                for (raw in stateEvents + timelineEvents) {
                    val obj = (raw as? JsonValue.ObjectValue)?.fields ?: continue
                    val type = (obj["type"] as? JsonValue.StringValue)?.value ?: continue
                    val content = (obj["content"] as? JsonValue.ObjectValue)?.fields ?: continue
                    when (type) {
                        "m.room.encryption", "io.kodera.room.confidential", "io.kodera.room.security", "m.room.encrypted" -> {
                            isEncrypted = true
                        }
                        "m.room.name" -> {
                            val candidate = (content["name"] as? JsonValue.StringValue)?.value?.trim()
                            if (!candidate.isNullOrEmpty()) explicitName = candidate
                        }
                        "m.room.member" -> {
                            val stateKey = (obj["state_key"] as? JsonValue.StringValue)?.value ?: continue
                            val display = (content["displayname"] as? JsonValue.StringValue)?.value?.trim()
                            if (!display.isNullOrEmpty()) displayNames[stateKey] = display
                            val avatar = (content["avatar_url"] as? JsonValue.StringValue)?.value?.trim()
                            if (!avatar.isNullOrEmpty() && avatar.startsWith("mxc://")) avatars[stateKey] = avatar
                        }
                    }
                }
                if (isEncrypted) {
                    encryptedRoomIds.add(roomKey)
                    batchEncrypted.add(roomKey)
                    synchronized(securityLock) {
                        val state = security.getOrPut(securityKey(homeserverOrigin, roomKey)) { RoomSecurity(false) }
                        state.blocked = true
                    }
                }
                val displayTitle = explicitName ?: peersFromDirect.joinToString(", ") { peerId ->
                    displayNames[peerId] ?: peerId.removePrefix("@").substringBefore(":")
                }
                val unread = try {
                    ((roomObj["unread_notifications"] as? JsonValue.ObjectValue)?.fields
                        ?.get("notification_count")?.integerValue()?.toInt() ?: 0).coerceAtLeast(0)
                } catch (_: Exception) {
                    0
                }
                val lastMessage = if (isEncrypted) {
                    null
                } else {
                    timelineEvents.mapNotNull(::decodeTimelineEvent).lastOrNull {
                        it.type == "m.room.message" && !it.isRedactedUnsigned
                    }
                }
                // A reply repeats the words it answers, whose author this person may have blocked.
                val lastBody = lastMessage?.let(MatrixTimelineReducer::previewBody)?.trim()
                val lastPreview = when {
                    isEncrypted || lastMessage == null -> null
                    !lastBody.isNullOrEmpty() -> lastBody.take(140)
                    lastMessage.attachments.isNotEmpty() -> lastMessage.attachments.first().filename
                    else -> null
                }
                val singleAvatar = if (peersFromDirect.size == 1) avatars[peersFromDirect[0]] else null
                summariesByRoom[roomKey] = DirectSummary(
                    roomId = roomKey,
                    userIds = peersFromDirect,
                    name = displayTitle,
                    unread = unread,
                    avatarMxc = singleAvatar,
                    lastPreview = lastPreview,
                    lastTimestampMs = lastMessage?.originServerTs,
                    lastPreviewSender = if (lastPreview == null) null else lastMessage?.sender,
                )
            }
            if (batchEncrypted.isNotEmpty()) {
                onEncryptedRoomsObserved?.invoke(batchEncrypted.toSet())
            }
        }
        MatrixDirectSyncSnapshot(
            nextBatch = nextBatch,
            directMap = parsedDirectMap,
            pendingInvites = pendingInvites,
            joinedDirects = summariesByRoom.values.sortedByDescending { it.lastTimestampMs ?: 0L },
            leftRoomIds = leftRooms,
            encryptedRoomIds = encryptedRoomIds.toSet(),
        )
    }

    constructor(
        coreRequester: CoreRequester,
        loopback: LoopbackPolicy,
        fence: SessionFence = SessionFence(),
        httpStub: MatrixHttpStub? = null,
        ssoCallbackUri: String = DEFAULT_SSO_CALLBACK_URI,
    ) : this(
        coreRequester = coreRequester,
        loopback = loopback,
        fence = fence,
        ssoCallbackUri = ssoCallbackUri,
        httpClient = buildHardenedHttpClient(
            testInterceptor = httpStub?.let(::stubToInterceptor),
            timeoutMillis = 15_000L,
        ),
    )

    internal constructor(
        coreRequester: CoreRequester,
        loopback: LoopbackPolicy,
        testInterceptor: Interceptor,
        fence: SessionFence = SessionFence(),
        timeoutMillis: Long = 5_000L,
    ) : this(
        coreRequester = coreRequester,
        loopback = loopback,
        fence = fence,
        httpClient = buildHardenedHttpClient(testInterceptor = testInterceptor, timeoutMillis = timeoutMillis),
        ssoCallbackUri = DEFAULT_SSO_CALLBACK_URI,
    )

    internal val isFenceInvalidated: Boolean get() = fence.isInvalidated

    /**
     * Runs [block] while this client's fence (and [extra], when given) is still active, holding both fence locks.
     * Locks are always taken by ascending immutable [SessionFence.generation], so two callers never deadlock.
     */
    internal fun <T> runIfFenceActive(extra: SessionFence? = null, block: () -> T): T {
        val other = extra?.takeIf { it !== fence } ?: return fence.runIfActive(block)
        val (first, second) = if (fence.generation <= other.generation) fence to other else other to fence
        return first.runIfActive { second.runIfActive(block) }
    }

    override fun close() {
        fence.invalidate()
        httpClient.dispatcher.cancelAll()
        httpClient.connectionPool.evictAll()
        httpClient.dispatcher.executorService.shutdown()
    }

    /**
     * Discovers the Matrix homeserver origin via `/.well-known/matrix/client` on `{organisationSlug}.{matrixDomain}`,
     * falling back to `https://{organisationSlug}.{matrixDomain}` on HTTP `404`.
     */
    fun discoverHomeserverOrigin(
        organisationSlug: String,
        matrixDomain: String,
        extraFence: SessionFence? = null,
    ): String {
        if (!isValidDnsLabel(organisationSlug) || runCatching { MatrixServerName.parse(matrixDomain.lowercase()) }.isFailure) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val defaultOrigin = "https://${organisationSlug.lowercase()}.${matrixDomain.lowercase()}"
        try {
            IssuerAdmission.validateOrigin(defaultOrigin, loopback)
        } catch (_: DomainFailure) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }

        val request = Request.Builder()
            .url("$defaultOrigin/.well-known/matrix/client")
            .get()
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .build()

        return try {
            executeFencedCall(request, extraFence) { response ->
                if (response.code in 300..399) {
                    throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                }
                when (response.code) {
                    200 -> {
                        val bodyBytes = readBounded(response, JSON_BYTE_LIMIT)
                            ?: throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                        val root = try {
                            StrictJson.parse(bodyBytes, JSON_BYTE_LIMIT).objectValue()
                        } catch (_: Exception) {
                            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                        }
                        val rawBase = (root["m.homeserver"] as? JsonValue.ObjectValue)
                            ?.fields?.get("base_url")
                            ?.let { (it as? JsonValue.StringValue)?.value }
                            ?: throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                        val normalized = if (rawBase.endsWith("/")) rawBase.dropLast(1) else rawBase
                        try {
                            IssuerAdmission.validateOrigin(normalized, loopback)
                        } catch (_: DomainFailure) {
                            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                        }
                        normalized
                    }
                    404 -> defaultOrigin
                    429 -> throw MatrixClientException(MatrixClientError.RATE_LIMITED)
                    in 500..599 -> throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                    else -> throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                }
            }
        } catch (err: MatrixClientException) {
            throw err
        } catch (io: IOException) {
            throw MatrixClientException(MatrixClientError.TRANSPORT, mapIoException(io))
        }
    }

    /** Resolves canonical `#kodera-ch-{channelId}:{serverName}` via Matrix directory API. */
    fun resolveChannelRoomId(
        homeserverOrigin: String,
        matrixAccessToken: String,
        channelId: String,
        serverName: String,
        extraFence: SessionFence? = null,
        beforeDispatch: (() -> Unit)? = null,
    ): MatrixRoomId {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (!TrustPolicy.canonicalNonNilUUID(channelId)) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val validatedServer = try {
            MatrixServerName.parse(serverName)
        } catch (_: Exception) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val alias = try {
            MatrixRoomAlias.parse("#kodera-ch-$channelId:${validatedServer.rawValue}")
        } catch (_: Exception) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val encodedAlias = percentEncodeSegment(alias.rawValue)
        val root = matrixJsonRequest(
            url = "$homeserverOrigin/_matrix/client/v3/directory/room/$encodedAlias",
            method = "GET",
            matrixAccessToken = matrixAccessToken,
            jsonBody = null,
            extraFence = extraFence,
            beforeDispatch = beforeDispatch,
        )
        val rawRoomId = (root["room_id"] as? JsonValue.StringValue)?.value
            ?: throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        return try {
            MatrixRoomId.parse(rawRoomId)
        } catch (_: Exception) {
            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        }
    }

    /**
     * Runs a bounded Matrix `/sync` (`timeline.limit: 25`, security state limit 16, `<= 262,144` bytes).
     * [beforeDispatch] runs inside the sync lock, immediately before the request is sent; a throw sends nothing.
     */
    fun sync(
        homeserverOrigin: String,
        matrixAccessToken: String,
        since: String? = null,
        roomId: String,
        extraFence: SessionFence? = null,
        beforeDispatch: (() -> Unit)? = null,
    ): MatrixSyncBatch = synchronized(syncLock) {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (since != null && (since.isEmpty() || since.length > 256 || !TrustPolicy.isVisibleASCII(since))) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        if (runCatching { MatrixRoomId.parse(roomId) }.isFailure) throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        // A queued reader's cursor may predate another reader's transport failure.
        val effectiveSince = synchronized(securityLock) {
            if (security[securityKey(homeserverOrigin, roomId)]?.matrixKnown == true) since else null
        }
        var completed = false
        try {
            if (effectiveSince == null) synchronized(securityLock) { security[securityKey(homeserverOrigin, roomId)]?.matrixKnown = false }
            val encodedFilter = percentEncodeSegment(boundedSyncFilterJson(roomId))
            val query = buildString {
                append("filter=").append(encodedFilter).append("&timeout=0")
                if (effectiveSince != null) {
                    append("&since=").append(percentEncodeSegment(effectiveSince))
                }
            }
            val root = matrixJsonRequest(
                url = "$homeserverOrigin/_matrix/client/v3/sync?$query",
                method = "GET",
                matrixAccessToken = matrixAccessToken,
                jsonBody = null,
                extraFence = extraFence,
                responseByteLimit = SYNC_RESPONSE_BYTE_LIMIT,
                beforeDispatch = beforeDispatch,
            )
            val nextBatch = (root["next_batch"] as? JsonValue.StringValue)?.value
            if (nextBatch.isNullOrEmpty()) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            val roomDeltas = LinkedHashMap<String, MatrixRoomSyncDelta>()
            if (root.containsKey("rooms")) {
                val roomsObj = (root["rooms"] as? JsonValue.ObjectValue)?.fields
                    ?: throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                if (roomsObj.containsKey("leave")) {
                    val leaveObj = (roomsObj["leave"] as? JsonValue.ObjectValue)?.fields
                        ?: throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                    if (leaveObj.containsKey(roomId)) {
                        synchronized(securityLock) {
                            security[securityKey(homeserverOrigin, roomId)]?.matrixKnown = false
                        }
                    }
                }
                if (roomsObj.containsKey("join") && roomsObj["join"] !is JsonValue.ObjectValue) {
                    throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                }
            }
            val batchEncryptedRooms = HashSet<String>()
            val batchEncryptionAlgorithms = LinkedHashMap<String, String>()
            val joined = ((root["rooms"] as? JsonValue.ObjectValue)?.fields?.get("join") as? JsonValue.ObjectValue)?.fields
            if (joined != null) {
                for ((roomKey, roomVal) in joined) {
                    val roomObject = (roomVal as? JsonValue.ObjectValue)?.fields
                        ?: throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                    if (roomKey != roomId) throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                    if (((root["rooms"] as? JsonValue.ObjectValue)?.fields?.get("leave") as? JsonValue.ObjectValue)?.fields?.containsKey(roomId) == true) {
                        throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                    }
                    if (roomObject.containsKey("timeline")) {
                        val tlObject = (roomObject["timeline"] as? JsonValue.ObjectValue)?.fields
                        if (tlObject == null || (tlObject.containsKey("events") && tlObject["events"] !is JsonValue.ArrayValue)) {
                            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                        }
                    }
                    val timelineObj = (roomObject["timeline"] as? JsonValue.ObjectValue)?.fields
                    val rawEvents = (timelineObj?.get("events") as? JsonValue.ArrayValue)?.values ?: emptyList()
                    if (roomObject.containsKey("state")) {
                        val stateObject = (roomObject["state"] as? JsonValue.ObjectValue)?.fields
                        if (stateObject == null || (stateObject.containsKey("events") && stateObject["events"] !is JsonValue.ArrayValue)) {
                            synchronized(securityLock) {
                                val state = security.getOrPut(securityKey(homeserverOrigin, roomId)) { RoomSecurity(false) }
                                state.matrixKnown = false
                                state.blocked = true
                            }
                            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                        }
                    }
                    val stateEvents = ((roomObject["state"] as? JsonValue.ObjectValue)?.fields?.get("events") as? JsonValue.ArrayValue)?.values
                    if (rawEvents.size > SYNC_TIMELINE_LIMIT || (stateEvents?.size ?: 0) >= 16) throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                    for (event in (stateEvents ?: emptyList()) + rawEvents) {
                        val eventObj = (event as? JsonValue.ObjectValue)?.fields
                            ?: throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                        if (eventObj.containsKey("type") && eventObj["type"] !is JsonValue.StringValue) {
                            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                        }
                    }
                    val observedEncrypted = HashSet<String>()
                    val observedAlgorithms = LinkedHashMap<String, String>()
                    synchronized(securityLock) {
                        val state = security.getOrPut(securityKey(homeserverOrigin, roomId)) { RoomSecurity(false) }
                        if (effectiveSince == null) state.matrixKnown = stateEvents != null
                        // Only security types are requested; unclassified entries also block plaintext.
                        if (!stateEvents.isNullOrEmpty()) state.blocked = true
                        for (event in (stateEvents ?: emptyList()) + rawEvents) {
                            val fields = (event as? JsonValue.ObjectValue)?.fields
                            val type = (fields?.get("type") as? JsonValue.StringValue)?.value
                            if (type in setOf("m.room.encryption", "io.kodera.room.security", "io.kodera.room.confidential")) {
                                state.blocked = true
                                observedEncrypted.add(roomKey)
                                val content = (fields?.get("content") as? JsonValue.ObjectValue)?.fields
                                val alg = when (type) {
                                    "m.room.encryption" -> (content?.get("algorithm") as? JsonValue.StringValue)?.value
                                    "io.kodera.room.confidential" -> (content?.get("io.kodera.room.confidential") as? JsonValue.StringValue)?.value
                                    else -> null
                                }
                                if (!alg.isNullOrBlank()) {
                                    observedAlgorithms[roomKey] = alg
                                }
                            }
                        }
                    }
                    val limited = (timelineObj?.get("limited") as? JsonValue.BooleanValue)?.value ?: false
                    val prevBatch = (timelineObj?.get("prev_batch") as? JsonValue.StringValue)?.value
                    roomDeltas[roomKey] = MatrixRoomSyncDelta(
                        events = rawEvents.mapNotNull(::decodeTimelineEvent),
                        limited = limited,
                        prevBatch = prevBatch,
                    )
                    batchEncryptedRooms.addAll(observedEncrypted)
                    batchEncryptionAlgorithms.putAll(observedAlgorithms)
                }
            }
            val allowed = runCatching { requirePlaintextAllowed(homeserverOrigin, roomId) }.isSuccess
            completed = true
            val authorityLost = !allowed
            return MatrixSyncBatch.fromDeltas(nextBatch = nextBatch, deltas = roomDeltas).copy(
                plaintextAllowedRooms = if (allowed) setOf(roomId) else emptySet(),
                authorityLostRooms = if (authorityLost) setOf(roomId) else emptySet(),
                encryptedRooms = batchEncryptedRooms.toSet(),
                roomEncryptionAlgorithms = batchEncryptionAlgorithms.toMap(),
            )
        } finally {
            if (!completed) synchronized(securityLock) { security[securityKey(homeserverOrigin, roomId)]?.matrixKnown = false }
        }
    }


    /** Backfills timeline messages prior to `fromToken` (`dir=b`) when an incremental `/sync` reports `limited: true`. */
    fun fetchRoomMessages(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        fromToken: String,
        limit: Int = SYNC_TIMELINE_LIMIT,
        extraFence: SessionFence? = null,
        beforeDispatch: (() -> Unit)? = null,
    ): List<MatrixRawTimelineEvent> {
        return fetchRoomMessagePage(homeserverOrigin, matrixAccessToken, roomId, fromToken, null, limit, extraFence, beforeDispatch).events
    }

    fun fetchRoomMessagePage(
        homeserverOrigin: String, matrixAccessToken: String, roomId: String,
        fromToken: String, toToken: String?, limit: Int, extraFence: SessionFence? = null,
        beforeDispatch: (() -> Unit)? = null,
    ): MatrixTimelinePage {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        fun validToken(value: String) = value.isNotEmpty() && value.length <= 256 && TrustPolicy.isVisibleASCII(value)
        if (runCatching { MatrixRoomId.parse(roomId) }.isFailure || !validToken(fromToken) ||
            (toToken != null && !validToken(toToken)) || limit !in 1..50
        ) throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        val encodedRoom = percentEncodeSegment(roomId)
        val query = "from=${percentEncodeSegment(fromToken)}&dir=b&limit=$limit" +
            (toToken?.let { "&to=${percentEncodeSegment(it)}" } ?: "")
        val root = matrixJsonRequest(
            url = "$homeserverOrigin/_matrix/client/v3/rooms/$encodedRoom/messages?$query",
            method = "GET", matrixAccessToken = matrixAccessToken, jsonBody = null,
            extraFence = extraFence, responseByteLimit = SYNC_RESPONSE_BYTE_LIMIT, beforeDispatch = beforeDispatch,
        )
        val chunk = (root["chunk"] as? JsonValue.ArrayValue)?.values
            ?: throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        if (chunk.size > limit) throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        val end = (root["end"] as? JsonValue.StringValue)?.value
        if (root.containsKey("end") && (end == null || !validToken(end))) throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        return MatrixTimelinePage(chunk.mapNotNull(::decodeTimelineEvent).asReversed(), end)
    }

    /**
     * Authenticates with Synapse via OIDC SSO (`/_matrix/client/v3/login/sso/redirect` -> single-use `loginToken`
     * -> `POST /_matrix/client/v3/login` with `m.login.token` and `refresh_token: true`), validating
     * `@<expectedSubject>:<serverName>` against the OIDC `sub` identity and revoking any issued Matrix token
     * via `/_matrix/client/v3/logout` immediately if validation or session fencing fails.
     *
     * Bound strictly to [fence] (session/conversation lifetime), never a foreground-only `/sync` cycle fence,
     * because opening the SSO Custom Tab backgrounds the host Activity before returning the callback URI.
     *
     * [beforeLogin] is the caller's last check once the browser returned, before the single-use `loginToken` is
     * redeemed: when it throws, no `/login` is sent, so no session is issued that would then need a `/logout`.
     */
    fun authenticateWithSso(
        homeserverOrigin: String,
        serverName: String,
        deviceId: String,
        expectedSubject: String,
        ssoAuthorizer: MatrixSsoAuthorizer,
        callbackBaseUri: String = ssoCallbackUri,
        beforeLogin: (() -> Unit)? = null,
    ): PersistedMatrixSession {
        fence.checkActive()
        if (runCatching { MatrixServerName.parse(serverName) }.isFailure ||
            !Kdv1SessionVaultCodec.isValidVaultDeviceId(deviceId) ||
            !isValidExpectedOidcSubject(expectedSubject)
        ) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val redirectRequest = buildSsoRedirectRequest(
            homeserverOrigin = homeserverOrigin,
            callbackBaseUri = callbackBaseUri,
            explicitState = null,
            loopback = loopback,
        )
        val grant = ssoAuthorizer.authorize(redirectRequest)
        fence.checkActive()
        beforeLogin?.invoke()
        if (grant.loginToken.isEmpty() || grant.loginToken.length > 4096 || !TrustPolicy.isVisibleASCII(grant.loginToken)) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }

        val loginBody = JsonObject().apply {
            addProperty("type", "m.login.token")
            addProperty("token", grant.loginToken)
            addProperty("refresh_token", true)
            addProperty("initial_device_display_name", "Kodera")
            addProperty("device_id", deviceId)
        }.toString().toByteArray(Charsets.UTF_8)

        val request = Request.Builder()
            .url("$homeserverOrigin/_matrix/client/v3/login")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .post(loginBody.toRequestBody("application/json".toMediaType()))
            .build()

        val call: Call = httpClient.newCall(request)
        val token1 = fence.registerCancellation { call.cancel() }
        try {
            call.execute().use { response ->
                if (response.code in 300..399) {
                    if (fence.isInvalidated) {
                        throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                    }
                    throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                }
                when (response.code) {
                    200 -> {
                        val bytes = readBounded(response, JSON_BYTE_LIMIT)
                        if (bytes == null) {
                            if (fence.isInvalidated) {
                                throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                            }
                            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                        }
                        val root = try {
                            StrictJson.parse(bytes, JSON_BYTE_LIMIT).objectValue()
                        } catch (_: Exception) {
                            if (fence.isInvalidated) {
                                throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                            }
                            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                        }
                        val rawAccessToken = (root["access_token"] as? JsonValue.StringValue)?.value
                        fun refuseAndLogout(reason: MatrixClientError): Nothing {
                            if (!rawAccessToken.isNullOrEmpty()) {
                                logout(homeserverOrigin, rawAccessToken)
                            }
                            throw MatrixClientException(reason)
                        }

                        if (fence.isInvalidated) {
                            refuseAndLogout(MatrixClientError.SIGNED_OUT)
                        }
                        val userId = (root["user_id"] as? JsonValue.StringValue)?.value
                        val accessToken = rawAccessToken
                        val returnedDevice = (root["device_id"] as? JsonValue.StringValue)?.value
                        if (userId == null || accessToken.isNullOrEmpty() || returnedDevice == null) {
                            refuseAndLogout(MatrixClientError.PROTOCOL_VIOLATION)
                        }
                        val colon = userId.indexOf(':')
                        if (!userId.startsWith("@") || colon <= 1) {
                            refuseAndLogout(MatrixClientError.FORBIDDEN)
                        }
                        val localpart = userId.substring(1, colon)
                        val hsPart = userId.substring(colon + 1)
                        if (localpart != expectedSubject || hsPart != serverName) {
                            refuseAndLogout(MatrixClientError.FORBIDDEN)
                        }
                        val refreshToken = (root["refresh_token"] as? JsonValue.StringValue)?.value
                        if (refreshToken.isNullOrEmpty()) {
                            refuseAndLogout(MatrixClientError.PROTOCOL_VIOLATION)
                        }
                        return try {
                            PersistedMatrixSession(
                                homeserverOrigin = homeserverOrigin,
                                serverName = serverName,
                                userId = userId,
                                deviceId = returnedDevice,
                                accessToken = accessToken,
                                refreshToken = refreshToken,
                            )
                        } catch (_: Exception) {
                            refuseAndLogout(MatrixClientError.PROTOCOL_VIOLATION)
                        }
                    }
                    401 -> {
                        if (fence.isInvalidated) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                        throw MatrixClientException(MatrixClientError.UNAUTHORIZED)
                    }
                    403 -> {
                        if (fence.isInvalidated) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                        throw MatrixClientException(MatrixClientError.FORBIDDEN)
                    }
                    404 -> {
                        if (fence.isInvalidated) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                        throw MatrixClientException(MatrixClientError.NOT_FOUND)
                    }
                    413 -> {
                        if (fence.isInvalidated) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                        throw MatrixClientException(MatrixClientError.PAYLOAD_TOO_LARGE)
                    }
                    429 -> {
                        if (fence.isInvalidated) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                        throw MatrixClientException(MatrixClientError.RATE_LIMITED)
                    }
                    in 500..599 -> {
                        if (fence.isInvalidated) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                        throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                    }
                    else -> {
                        if (fence.isInvalidated) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                        throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                    }
                }
            }
        } catch (err: MatrixClientException) {
            throw err
        } catch (io: IOException) {
            if (fence.isInvalidated) {
                throw MatrixClientException(MatrixClientError.SIGNED_OUT)
            }
            throw MatrixClientException(MatrixClientError.TRANSPORT, mapIoException(io))
        } finally {
            fence.unregisterCancellation(token1)
        }
    }

    /**
     * One workspace-wide `/sync` with a minimal filter (no timeline, state, presence or account data), so
     * the session is proven on the homeserver before any channel opens. Returns `next_batch`.
     */
    fun syncWorkspace(homeserverOrigin: String, matrixAccessToken: String, beforeDispatch: (() -> Unit)? = null): String = synchronized(syncLock) {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        val query = "filter=" + percentEncodeSegment(WORKSPACE_SYNC_FILTER) + "&timeout=0"
        val root = matrixJsonRequest("$homeserverOrigin/_matrix/client/v3/sync?$query", "GET", matrixAccessToken, null,
            beforeDispatch = beforeDispatch)
        val next = (root["next_batch"] as? JsonValue.StringValue)?.value
        if (next.isNullOrEmpty() || next.length > 256 || !TrustPolicy.isVisibleASCII(next)) {
            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        }
        next
    }

    /**
     * Rotates an expired Matrix access token via `/_matrix/client/v3/refresh`. [onResponseReceived] runs once
     * Matrix answered `200`, before its body is read or checked: the single-use refresh token is spent from
     * then on, whatever the body turns out to be. A rotation whose refresh token is unusable is logged out here,
     * or handed to [discardRotation] (its access token) for a caller that holds locks and logs it out later.
     */
    fun refreshSession(
        homeserverOrigin: String,
        refreshToken: String,
        discardRotation: ((String) -> Unit)? = null,
        onResponseReceived: (() -> Unit)? = null,
    ): Pair<String, String?> {
        fence.checkActive()
        try {
            IssuerAdmission.validateOrigin(homeserverOrigin, loopback)
        } catch (_: DomainFailure) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        if (refreshToken.isEmpty() || refreshToken.length > 4096 || !TrustPolicy.isVisibleASCII(refreshToken)) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val bodyBytes = JsonObject().apply {
            addProperty("refresh_token", refreshToken)
        }.toString().toByteArray(Charsets.UTF_8)
        // A rotation Matrix issued in a `200` that arrived as the fence closed: logged out, never left live.
        var fencedRotation: String? = null
        val root = try {
            matrixJsonRequestInternal(
                url = "$homeserverOrigin/_matrix/client/v3/refresh",
                method = "POST",
                bearerToken = null,
                jsonBody = bodyBytes,
                // The refresh token is single-use: OkHttp's follow-up logic must never send it a second time.
                oneShot = true,
                onResponseReceived = onResponseReceived,
                onAnsweredAfterFence = { answered ->
                    fencedRotation = (answered["access_token"] as? JsonValue.StringValue)?.value?.takeIf(::isValidMatrixToken)
                },
            )
        } catch (error: MatrixClientException) {
            fencedRotation?.let { issued -> if (discardRotation != null) discardRotation(issued) else logout(homeserverOrigin, issued) }
            throw error
        }
        val newAccess = (root["access_token"] as? JsonValue.StringValue)?.value
        if (newAccess.isNullOrEmpty() || !isValidMatrixToken(newAccess)) {
            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        }
        // Only an omitted (or `null`) refresh token keeps the current one; any other non-token value is a
        // violation, never a reason to keep the spent token. The rotated access is logged out with it.
        val newRefresh = when (val value = root["refresh_token"]) {
            null, JsonValue.NullValue -> null
            is JsonValue.StringValue -> value.value.takeIf(::isValidMatrixToken)
            else -> null
        }
        if (newRefresh == null && root["refresh_token"].let { it != null && it != JsonValue.NullValue }) {
            if (discardRotation != null) discardRotation(newAccess) else logout(homeserverOrigin, newAccess)
            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        }
        return newAccess to newRefresh
    }

    private fun isValidMatrixToken(value: String): Boolean =
        value.isNotEmpty() && value.length <= 4096 && TrustPolicy.isVisibleASCII(value)

    /** Best-effort Matrix device logout (`/logout`) on explicit sign-out. */
    fun logout(homeserverOrigin: String, matrixAccessToken: String) {
        if (runCatching { IssuerAdmission.validateOrigin(homeserverOrigin, loopback) }.isFailure ||
            matrixAccessToken.isEmpty() ||
            !TrustPolicy.isVisibleASCII(matrixAccessToken)
        ) {
            return
        }
        val req = Request.Builder()
            .url("$homeserverOrigin/_matrix/client/v3/logout")
            .header("Authorization", "Bearer $matrixAccessToken")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .post("{}".toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
            .build()
        runCatching {
            httpClient.newCall(req).execute().close()
        }
    }

    fun sendTextMessage(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        transactionId: String,
        body: String,
        replyToEventId: String? = null,
        attachments: List<AttachmentMetadataRef> = emptyList(),
        beforeDispatch: (() -> Unit)? = null,
    ): String {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (runCatching { MatrixRoomId.parse(roomId) }.isFailure ||
            runCatching { UuidV7Identifier.parse(transactionId) }.isFailure ||
            attachments.size > AttachmentMetadataRef.MAX_REFS_PER_MESSAGE
        ) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val trimmedBody = body.trim()
        if (trimmedBody.isEmpty() && attachments.isEmpty()) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        if (replyToEventId != null && !isValidMatrixEventId(replyToEventId)) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }

        val effectiveBody = when {
            attachments.isEmpty() -> body
            trimmedBody.isEmpty() -> AttachmentMetadataRef.fallbackBody(attachments)
            else -> "$body\n\n${AttachmentMetadataRef.fallbackBody(attachments)}"
        }

        val payload = JsonObject().apply {
            addProperty("msgtype", "m.text")
            addProperty("body", effectiveBody)
            if (replyToEventId != null) {
                add(
                    "m.relates_to",
                    JsonObject().apply {
                        add("m.in_reply_to", JsonObject().apply { addProperty("event_id", replyToEventId) })
                    },
                )
            }
            if (attachments.isNotEmpty()) {
                val arr = JsonArray()
                for (ref in attachments) {
                    arr.add(
                        JsonObject().apply {
                            addProperty("id", ref.id)
                            addProperty("filename", ref.filename)
                            addProperty("contentType", ref.contentType.wireValue)
                            addProperty("sizeBytes", ref.sizeBytes)
                        },
                    )
                }
                add(AttachmentMetadataRef.MATRIX_FIELD_NAME, arr)
            }
        }
        return putRoomEvent(homeserverOrigin, matrixAccessToken, roomId, "m.room.message", transactionId, payload, beforeDispatch)
    }

    fun editMessage(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        transactionId: String,
        targetEventId: String,
        newBody: String,
        beforeDispatch: (() -> Unit)? = null,
    ): String {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (runCatching { MatrixRoomId.parse(roomId) }.isFailure ||
            runCatching { UuidV7Identifier.parse(transactionId) }.isFailure ||
            !isValidMatrixEventId(targetEventId) ||
            newBody.trim().isEmpty()
        ) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val payload = JsonObject().apply {
            addProperty("msgtype", "m.text")
            addProperty("body", "* $newBody")
            add(
                "m.new_content",
                JsonObject().apply {
                    addProperty("msgtype", "m.text")
                    addProperty("body", newBody)
                },
            )
            add(
                "m.relates_to",
                JsonObject().apply {
                    addProperty("rel_type", "m.replace")
                    addProperty("event_id", targetEventId)
                },
            )
        }
        return putRoomEvent(homeserverOrigin, matrixAccessToken, roomId, "m.room.message", transactionId, payload, beforeDispatch)
    }

    fun redactEvent(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        transactionId: String,
        targetEventId: String,
        reason: String? = null,
        beforeDispatch: (() -> Unit)? = null,
    ): String {
        requirePlaintextAllowed(homeserverOrigin, roomId)
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (runCatching { MatrixRoomId.parse(roomId) }.isFailure ||
            runCatching { UuidV7Identifier.parse(transactionId) }.isFailure ||
            !isValidMatrixEventId(targetEventId)
        ) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val payload = JsonObject().apply {
            if (!reason.isNullOrEmpty()) {
                if (reason.length > 255) throw MatrixClientException(MatrixClientError.INVALID_INPUT)
                addProperty("reason", reason)
            }
        }
        val bodyBytes = payload.toString().toByteArray(Charsets.UTF_8)
        if (bodyBytes.size > JSON_BYTE_LIMIT) {
            throw MatrixClientException(MatrixClientError.PAYLOAD_TOO_LARGE)
        }
        val encodedRoom = percentEncodeSegment(roomId)
        val encodedTarget = percentEncodeSegment(targetEventId)
        val root = matrixJsonRequest(
            url = "$homeserverOrigin/_matrix/client/v3/rooms/$encodedRoom/redact/$encodedTarget/$transactionId",
            method = "PUT",
            matrixAccessToken = matrixAccessToken,
            jsonBody = bodyBytes,
            beforeDispatch = beforeDispatch,
        )
        val eventId = (root["event_id"] as? JsonValue.StringValue)?.value
        if (eventId == null || !isValidMatrixEventId(eventId)) {
            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        }
        return eventId
    }

    fun sendReaction(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        transactionId: String,
        targetEventId: String,
        emojiKey: String,
        beforeDispatch: (() -> Unit)? = null,
    ): String {
        validateHomeserverOriginAndToken(homeserverOrigin, matrixAccessToken)
        if (runCatching { MatrixRoomId.parse(roomId) }.isFailure ||
            runCatching { UuidV7Identifier.parse(transactionId) }.isFailure ||
            !isValidMatrixEventId(targetEventId) ||
            !ReactionKeyValidator.isValid(emojiKey)
        ) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val payload = JsonObject().apply {
            add(
                "m.relates_to",
                JsonObject().apply {
                    addProperty("rel_type", "m.annotation")
                    addProperty("event_id", targetEventId)
                    addProperty("key", emojiKey)
                },
            )
        }
        return putRoomEvent(homeserverOrigin, matrixAccessToken, roomId, "m.reaction", transactionId, payload, beforeDispatch)
    }

    /** Executes the 3-step Core-scoped attachment upload (`POST .../uploads` -> credential-free `PUT` -> `POST .../complete`). */
    fun uploadChannelAttachment(
        organisationId: String,
        channelId: String,
        payload: AttachmentUploadPayload,
        extraFence: SessionFence? = null,
    ): AttachmentMetadataRef = uploadAttachment(
        organisationId = organisationId,
        channelId = channelId,
        roomId = null,
        payload = payload,
        extraFence = extraFence,
    )

    /** Executes the 3-step Core-scoped attachment upload for a DM room (`roomId`). Fail-closed when [homeserverOrigin] is missing or the room is confidential/unverified. */
    fun uploadRoomAttachment(
        organisationId: String,
        roomId: String,
        payload: AttachmentUploadPayload,
        homeserverOrigin: String? = null,
        extraFence: SessionFence? = null,
    ): AttachmentMetadataRef = uploadAttachment(
        organisationId = organisationId,
        channelId = null,
        roomId = roomId,
        payload = payload,
        homeserverOrigin = homeserverOrigin,
        extraFence = extraFence,
    )

    fun uploadAttachment(
        organisationId: String,
        channelId: String? = null,
        roomId: String? = null,
        payload: AttachmentUploadPayload,
        homeserverOrigin: String? = null,
        extraFence: SessionFence? = null,
    ): AttachmentMetadataRef {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId)) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val hasChannel = channelId != null
        val hasRoom = roomId != null
        if (hasChannel == hasRoom) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        if (channelId != null) {
            requireUploadAllowed(organisationId, channelId)
            if (!TrustPolicy.canonicalNonNilUUID(channelId)) {
                throw MatrixClientException(MatrixClientError.INVALID_INPUT)
            }
        } else if (roomId != null) {
            if (!DirectConversations.isMatrixRoomId(roomId)) {
                throw MatrixClientException(MatrixClientError.INVALID_INPUT)
            }
            val origin = homeserverOrigin
                ?: throw MatrixClientException(MatrixClientError.PLAINTEXT_FORBIDDEN)
            requirePlaintextAllowed(origin, roomId)
        }
        extraFence?.checkActive()
        val rawBytes = payload.dataBytes()
        val sha256Hex = sha256LowercaseHex(rawBytes)
        val createIdempotency = UuidV7Identifier.mint().toString()
        val completeIdempotency = UuidV7Identifier.mint().toString()

        val createReqJson = JsonObject().apply {
            addProperty("filename", payload.filename)
            addProperty("contentType", payload.contentType.wireValue)
            addProperty("sizeBytes", rawBytes.size)
            addProperty("sha256", sha256Hex)
            if (channelId != null) addProperty("channelId", channelId)
            if (roomId != null) addProperty("roomId", roomId)
        }.toString().toByteArray(Charsets.UTF_8)

        fence.checkActive()
        extraFence?.checkActive()
        val createReply = coreRequester.post(
            path = "/api/v1/organisations/$organisationId/workspace/attachments/uploads",
            jsonBody = createReqJson,
            idempotencyKey = createIdempotency,
        ) { resp ->
            resp.code to readBounded(resp, JSON_BYTE_LIMIT)
        }
        val ticketBytes = unwrapCoreReply(createReply, setOf(201))
        val ticket = decodeUploadTicket(ticketBytes, loopback)

        fun cleanupPendingTicket() {
            if (!fence.isInvalidated) {
                runCatching { cancelAttachmentUpload(organisationId, ticket.attachmentId) }
            }
        }

        // Step 2: Credential-free presigned PUT (ZERO Authorization, Cookie, or redirect following).
        try {
            if (channelId != null) requireUploadAllowed(organisationId, channelId)
            else requirePlaintextAllowed(homeserverOrigin!!, roomId!!)
            extraFence?.checkActive()
            val putBuilder = Request.Builder()
                .url(ticket.uploadUrl)
                .put(rawBytes.toRequestBody(null))
            for ((headerName, headerVal) in ticket.headers) {
                putBuilder.header(headerName, headerVal)
            }
            executeFencedCall(putBuilder.build(), extraFence) { putResp ->
                if (putResp.code in 300..399) {
                    throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                }
                when (putResp.code) {
                    200, 201, 204 -> Unit
                    413 -> throw MatrixClientException(MatrixClientError.PAYLOAD_TOO_LARGE)
                    429 -> throw MatrixClientException(MatrixClientError.RATE_LIMITED)
                    in 500..599 -> throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                    else -> throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                }
            }
        } catch (err: MatrixClientException) {
            cleanupPendingTicket()
            throw err
        } catch (io: IOException) {
            cleanupPendingTicket()
            if (fence.isInvalidated || extraFence?.isInvalidated == true) {
                throw MatrixClientException(MatrixClientError.SIGNED_OUT)
            }
            throw MatrixClientException(MatrixClientError.TRANSPORT, mapIoException(io))
        }

        // Step 3: Complete upload on Core and verify server-confirmed SHA-256 & byte size.
        if (channelId != null) requireUploadAllowed(organisationId, channelId)
        else requirePlaintextAllowed(homeserverOrigin!!, roomId!!)
        if (extraFence?.isInvalidated == true) {
            cleanupPendingTicket()
            throw MatrixClientException(MatrixClientError.SIGNED_OUT)
        }
        val completeReply = coreRequester.post(
            path = "/api/v1/organisations/$organisationId/workspace/attachments/${ticket.attachmentId}/complete",
            jsonBody = "{}".toByteArray(Charsets.UTF_8),
            idempotencyKey = completeIdempotency,
        ) { resp ->
            resp.code to readBounded(resp, JSON_BYTE_LIMIT)
        }
        val completeBytes = unwrapCoreReply(completeReply, setOf(200))
        return decodeCompletedAttachment(completeBytes, ticket.attachmentId, sha256Hex, rawBytes.size)
    }

    /**
     * Resolves an ordinary attachment's metadata and short-lived credential-free download URL
     * (`GET /api/v1/organisations/{org}/workspace/attachments/{attachment_id}`).
     */
    fun resolveAttachmentDownload(
        organisationId: String,
        attachmentId: String,
    ): AttachmentDownloadMetadata {
        fence.checkActive()
        if (!TrustPolicy.canonicalNonNilUUID(organisationId) || !TrustPolicy.canonicalNonNilUUID(attachmentId)) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val reply = coreRequester.get(
            path = "/api/v1/organisations/$organisationId/workspace/attachments/$attachmentId",
        ) { resp ->
            resp.code to readBounded(resp, JSON_BYTE_LIMIT)
        }
        val bytes = unwrapCoreReply(reply, setOf(200))
        return decodeAttachmentDownload(bytes, attachmentId, loopback)
    }

    /**
     * Downloads attachment bytes from a validated HTTPS presigned URL with strict byte cap,
     * zero Authorization/Cookie headers, zero redirect following, and mandatory Core-confirmed
     * SHA-256 integrity verification (plus optional byte-length verification).
     */
    fun downloadAttachmentBytes(
        downloadUrl: String,
        expectedSha256: String,
        maxBytes: Int = AttachmentMetadataRef.MAX_SIZE_BYTES,
        expectedSizeBytes: Int? = null,
        extraFence: SessionFence? = null,
    ): ByteArray {
        fence.checkActive()
        extraFence?.checkActive()
        if (maxBytes !in 1..AttachmentMetadataRef.MAX_SIZE_BYTES) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        if (expectedSizeBytes != null && expectedSizeBytes !in 1..AttachmentMetadataRef.MAX_SIZE_BYTES) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val normalizedSha = normalizeSha256Hex(expectedSha256)
            ?: throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        val effectiveMaxBytes = if (expectedSizeBytes != null) minOf(maxBytes, expectedSizeBytes) else maxBytes
        val validatedUrl = safeDownloadUrl(downloadUrl, loopback)
            ?: throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        val request = Request.Builder()
            .url(validatedUrl)
            .get()
            .header("Cache-Control", "no-store")
            .build()
        val bytes = try {
            executeFencedCall(request, extraFence) { response ->
                if (response.code in 300..399) {
                    throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                }
                when (response.code) {
                    200 -> {
                        val declared = response.header("Content-Length")?.toLongOrNull()
                        if (declared != null && declared > effectiveMaxBytes) {
                            throw MatrixClientException(MatrixClientError.PAYLOAD_TOO_LARGE)
                        }
                        readBounded(response, effectiveMaxBytes)
                            ?: throw MatrixClientException(MatrixClientError.PAYLOAD_TOO_LARGE)
                    }
                    404 -> throw MatrixClientException(MatrixClientError.NOT_FOUND)
                    403 -> throw MatrixClientException(MatrixClientError.FORBIDDEN)
                    413 -> throw MatrixClientException(MatrixClientError.PAYLOAD_TOO_LARGE)
                    429 -> throw MatrixClientException(MatrixClientError.RATE_LIMITED)
                    in 500..599 -> throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                    else -> throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                }
            }
        } catch (err: MatrixClientException) {
            throw err
        } catch (io: IOException) {
            if (fence.isInvalidated || extraFence?.isInvalidated == true) {
                throw MatrixClientException(MatrixClientError.SIGNED_OUT)
            }
            throw MatrixClientException(MatrixClientError.TRANSPORT, mapIoException(io))
        }
        if (expectedSizeBytes != null && bytes.size != expectedSizeBytes) {
            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        }
        if (sha256LowercaseHex(bytes) != normalizedSha) {
            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        }
        return bytes
    }

    /** Cancels a pending attachment upload (`DELETE /api/v1/organisations/{org}/workspace/attachments/{attachment_id}`). */
    fun cancelAttachmentUpload(
        organisationId: String,
        attachmentId: String,
    ) {
        fence.checkActive()
        if (!TrustPolicy.canonicalNonNilUUID(organisationId) || !TrustPolicy.canonicalNonNilUUID(attachmentId)) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        val reply = coreRequester.delete(
            path = "/api/v1/organisations/$organisationId/workspace/attachments/$attachmentId",
        ) { resp ->
            resp.code to ByteArray(0)
        }
        unwrapCoreReply(reply, setOf(204, 200))
    }

    private fun putRoomEvent(
        homeserverOrigin: String,
        matrixAccessToken: String,
        roomId: String,
        eventType: String,
        transactionId: String,
        payload: JsonObject,
        beforeDispatch: (() -> Unit)?,
    ): String {
        requirePlaintextAllowed(homeserverOrigin, roomId)
        val bodyBytes = payload.toString().toByteArray(Charsets.UTF_8)
        if (bodyBytes.size > JSON_BYTE_LIMIT) {
            throw MatrixClientException(MatrixClientError.PAYLOAD_TOO_LARGE)
        }
        val encodedRoom = percentEncodeSegment(roomId)
        val encodedType = percentEncodeSegment(eventType)
        val root = matrixJsonRequest(
            url = "$homeserverOrigin/_matrix/client/v3/rooms/$encodedRoom/send/$encodedType/$transactionId",
            method = "PUT",
            matrixAccessToken = matrixAccessToken,
            jsonBody = bodyBytes,
            beforeDispatch = beforeDispatch,
        )
        val eventId = (root["event_id"] as? JsonValue.StringValue)?.value
        if (eventId == null || !isValidMatrixEventId(eventId)) {
            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        }
        return eventId
    }

    private fun matrixJsonRequest(
        url: String,
        method: String,
        matrixAccessToken: String,
        jsonBody: ByteArray?,
        extraFence: SessionFence? = null,
        responseByteLimit: Int = JSON_BYTE_LIMIT,
        oneShot: Boolean = false,
        beforeDispatch: (() -> Unit)? = null,
    ): Map<String, JsonValue> = matrixJsonRequestInternal(
        url = url,
        method = method,
        bearerToken = matrixAccessToken,
        jsonBody = jsonBody,
        extraFence = extraFence,
        responseByteLimit = responseByteLimit,
        oneShot = oneShot,
        beforeDispatch = beforeDispatch,
    )

    private fun matrixJsonRequestInternal(
        url: String,
        method: String,
        bearerToken: String?,
        jsonBody: ByteArray?,
        extraFence: SessionFence? = null,
        responseByteLimit: Int = JSON_BYTE_LIMIT,
        /** A body OkHttp may never replay (a `503` with `Retry-After: 0`, a `408`): for single-use credentials. */
        oneShot: Boolean = false,
        /** The caller's last check, run immediately before the request is sent (inside any lock the caller holds). */
        beforeDispatch: (() -> Unit)? = null,
        /** Runs on a `200`, before its body is read or parsed. */
        onResponseReceived: (() -> Unit)? = null,
        /**
         * Set: a `200` whose fence closed as it arrived is still read, and its parsed body handed here before
         * [MatrixClientError.SIGNED_OUT] is thrown, so a credential Matrix issued in it is never left live.
         */
        onAnsweredAfterFence: ((Map<String, JsonValue>) -> Unit)? = null,
    ): Map<String, JsonValue> {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer $bearerToken")
        }
        when (method) {
            "GET" -> builder.get()
            "PUT" -> builder.put((jsonBody ?: ByteArray(0)).toRequestBody("application/json".toMediaType()))
            "POST" -> builder.post(if (oneShot) MatrixSessionExchangeClient.oneShotBody(jsonBody ?: ByteArray(0))
                else (jsonBody ?: ByteArray(0)).toRequestBody("application/json".toMediaType()))
            else -> throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }

        val request = builder.build()
        beforeDispatch?.invoke()
        return try {
            // A `200` is recorded before the fences are checked: a single-use credential it spent stays spent
            // even when the member leaves as the answer arrives.
            // Only a readable `200` reaches [onAnsweredAfterFence]: every other answer throws in the reader below.
            executeFencedCall(request, extraFence, onResponse = { if (it.code == 200) onResponseReceived?.invoke() },
                onFenceLost = onAnsweredAfterFence) { response ->
                if (response.code in 300..399) {
                    throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                }
                when (response.code) {
                    200 -> {
                        val bytes = readBounded(response, responseByteLimit)
                            ?: throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                        try {
                            StrictJson.parse(bytes, responseByteLimit).objectValue()
                        } catch (_: Exception) {
                            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                        }
                    }
                    401 -> throw MatrixClientException(MatrixClientError.UNAUTHORIZED)
                    403 -> throw MatrixClientException(MatrixClientError.FORBIDDEN)
                    404 -> throw MatrixClientException(MatrixClientError.NOT_FOUND)
                    413 -> throw MatrixClientException(MatrixClientError.PAYLOAD_TOO_LARGE)
                    429 -> throw MatrixClientException(MatrixClientError.RATE_LIMITED)
                    in 500..599 -> throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                    else -> throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                }
            }
        } catch (err: MatrixClientException) {
            throw err
        } catch (io: IOException) {
            if (fence.isInvalidated || extraFence?.isInvalidated == true) {
                throw MatrixClientException(MatrixClientError.SIGNED_OUT)
            }
            throw MatrixClientException(MatrixClientError.TRANSPORT, mapIoException(io))
        }
    }

    private inline fun <T> executeFencedCall(
        request: Request,
        extraFence: SessionFence? = null,
        /** Runs as soon as the answer arrives, before the fences are checked again. */
        onResponse: (Response) -> Unit = {},
        /**
         * Null for every ordinary call. Otherwise the answer, once it arrived, is no longer cancelled by the fences
         * and is read exactly once, with no fence check between [onResponse] and [reader]: when a fence has closed
         * by the time it is read (in [onResponse], before or after it), what [reader] returned is handed here
         * before [MatrixClientError.SIGNED_OUT] is thrown, so what Matrix issued in it can be logged out. A reader
         * failure on a closed fence is [MatrixClientError.SIGNED_OUT] too.
         */
        noinline onFenceLost: ((T) -> Unit)? = null,
        reader: (Response) -> T,
    ): T {
        fence.checkActive()
        extraFence?.checkActive()
        val call: Call = httpClient.newCall(request)
        val token1 = fence.registerCancellation { call.cancel() }
        val token2 = extraFence?.registerCancellation { call.cancel() }
        try {
            call.execute().use { response ->
                if (onFenceLost == null) {
                    onResponse(response)
                    fence.checkActive()
                    extraFence?.checkActive()
                    return reader(response)
                }
                fence.unregisterCancellation(token1)
                extraFence?.unregisterCancellation(token2)
                onResponse(response)
                val parsed = try {
                    reader(response)
                } catch (error: Exception) {
                    if (fence.isInvalidated || extraFence?.isInvalidated == true) {
                        throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                    }
                    throw error
                }
                if (fence.isInvalidated || extraFence?.isInvalidated == true) {
                    runCatching { onFenceLost(parsed) }
                    throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                }
                return parsed
            }
        } finally {
            fence.unregisterCancellation(token1)
            extraFence?.unregisterCancellation(token2)
        }
    }

    private fun validateHomeserverOriginAndToken(homeserverOrigin: String, matrixAccessToken: String) {
        try {
            IssuerAdmission.validateOrigin(homeserverOrigin, loopback)
        } catch (_: DomainFailure) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        if (matrixAccessToken.isEmpty() || matrixAccessToken.length > 4096 || !TrustPolicy.isVisibleASCII(matrixAccessToken)) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
    }

    private fun unwrapCoreReply(
        reply: CoreReply<Pair<Int, ByteArray?>>,
        expectedStatuses: Set<Int>,
    ): ByteArray = when (reply) {
        is CoreReply.Answered -> {
            val (code, bytes) = reply.value
            when {
                code in expectedStatuses -> bytes ?: throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                code == 404 -> throw MatrixClientException(MatrixClientError.NOT_FOUND)
                code == 413 -> throw MatrixClientException(MatrixClientError.PAYLOAD_TOO_LARGE)
                code == 429 -> throw MatrixClientException(MatrixClientError.RATE_LIMITED)
                code in 500..599 -> throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                else -> throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
        }
        CoreReply.Forbidden -> throw MatrixClientException(MatrixClientError.FORBIDDEN)
        CoreReply.SignedOut -> throw MatrixClientException(MatrixClientError.SIGNED_OUT)
        CoreReply.IdentityUnavailable -> throw MatrixClientException(MatrixClientError.IDENTITY_UNAVAILABLE)
        CoreReply.PathRefused, CoreReply.Unsendable -> throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        is CoreReply.Transport -> throw MatrixClientException(MatrixClientError.TRANSPORT, reply.reason)
    }

    private data class UploadTicket(
        val attachmentId: String,
        val uploadUrl: String,
        val headers: Map<String, String>,
    )

    companion object {
        const val SYNC_TIMELINE_LIMIT: Int = 25
        const val JSON_BYTE_LIMIT: Int = 65_536
        const val DEFAULT_SSO_CALLBACK_URI: String = MatrixSsoCallback.APP_LINK_URI
        internal const val WORKSPACE_SYNC_FILTER: String = "{\"presence\":{\"not_types\":[\"*\"]}," +
            "\"account_data\":{\"not_types\":[\"*\"]},\"room\":{\"timeline\":{\"limit\":0}," +
            "\"state\":{\"not_types\":[\"*\"]},\"ephemeral\":{\"not_types\":[\"*\"]}," +
            "\"account_data\":{\"not_types\":[\"*\"]}}}"
        internal const val DIRECT_CONTROL_SYNC_FILTER: String = "{\"presence\":{\"not_types\":[\"*\"]}," +
            "\"account_data\":{\"types\":[\"m.direct\"]}," +
            "\"room\":{\"timeline\":{\"limit\":0,\"lazy_load_members\":true}," +
            "\"state\":{\"not_types\":[\"*\"]},\"ephemeral\":{\"not_types\":[\"*\"]}," +
            "\"account_data\":{\"not_types\":[\"*\"]}}}"
        internal const val DIRECT_OVERVIEW_ROOM_BATCH_SIZE: Int = 50
        internal fun directRoomsSyncFilterJson(roomIds: List<String>): String = JsonObject().apply {
            add("presence", JsonObject().apply { add("not_types", JsonArray().apply { add("*") }) })
            add("account_data", JsonObject().apply { add("not_types", JsonArray().apply { add("*") }) })
            add("room", JsonObject().apply {
                add("rooms", JsonArray().apply { roomIds.forEach(::add) })
                add("timeline", JsonObject().apply {
                    addProperty("limit", 1)
                    addProperty("lazy_load_members", true)
                })
                add("state", JsonObject().apply {
                    addProperty("lazy_load_members", true)
                    add("types", JsonArray().apply {
                        add("m.room.member")
                        add("m.room.name")
                        add("m.room.encryption")
                        add("io.kodera.room.confidential")
                        add("io.kodera.room.security")
                    })
                })
                add("ephemeral", JsonObject().apply { add("not_types", JsonArray().apply { add("*") }) })
                add("account_data", JsonObject().apply { add("not_types", JsonArray().apply { add("*") }) })
            })
        }.toString()
        internal fun isServiceAccountUserId(userId: String): Boolean =
            userId.startsWith("@kodera-agent:") || userId.startsWith("@room-access:")
        const val SYNC_RESPONSE_BYTE_LIMIT = 262_144
        fun boundedSyncFilterJson(roomId: String): String = JsonObject().apply {
            add("room", JsonObject().apply {
                add("rooms", JsonArray().apply { add(roomId) })
                add("state", JsonObject().apply {
                    addProperty("limit", 16)
                    add("types", JsonArray().apply { add("m.room.encryption"); add("io.kodera.room.security"); add("io.kodera.room.confidential") })
                })
                add("timeline", JsonObject().apply { addProperty("limit", SYNC_TIMELINE_LIMIT) })
                for (section in listOf("ephemeral", "account_data")) add(section, JsonObject().apply { add("types", JsonArray()) })
            })
            for (section in listOf("presence", "account_data")) add(section, JsonObject().apply { add("types", JsonArray()) })
        }.toString()
        private val SSO_CSPRNG = SecureRandom()

        /** Builds `{homeserverOrigin}/_matrix/client/v3/login/sso/redirect?redirectUrl=...` with a 32-byte cryptographic `state`. */
        fun buildSsoRedirectRequest(
            homeserverOrigin: String,
            callbackBaseUri: String = DEFAULT_SSO_CALLBACK_URI,
            explicitState: String? = null,
            loopback: LoopbackPolicy,
        ): MatrixSsoRedirectRequest {
            try {
                IssuerAdmission.validateOrigin(homeserverOrigin, loopback)
            } catch (_: DomainFailure) {
                throw MatrixClientException(MatrixClientError.INVALID_INPUT)
            }
            val parsedCallback = validatedSsoCallback(callbackBaseUri, MatrixClientError.INVALID_INPUT, loopback)
            val state = if (explicitState != null) {
                if (!isValidSsoState(explicitState)) throw MatrixClientException(MatrixClientError.INVALID_INPUT)
                explicitState
            } else {
                val rand = ByteArray(32).also(SSO_CSPRNG::nextBytes)
                KoderaMobileFfiBridge.encodeHex(rand)
            }
            val keptPairs = parseRawQueryPairs(parsedCallback.rawQuery)
                .filter { (k, _) -> k != "state" && k != "loginToken" }
                .toMutableList()
            keptPairs.add("state" to state)
            val callbackQuery = keptPairs.joinToString("&") { (k, v) ->
                "${percentEncodeSegment(k)}=${percentEncodeSegment(v)}"
            }
            val callbackUri = "${callbackBase(parsedCallback)}?$callbackQuery"
            val ssoRedirectUrl =
                "$homeserverOrigin/_matrix/client/v3/login/sso/redirect?redirectUrl=${percentEncodeSegment(callbackUri)}"
            return MatrixSsoRedirectRequest(
                homeserverOrigin = homeserverOrigin,
                ssoRedirectUrl = ssoRedirectUrl,
                callbackUri = callbackUri,
                state = state,
            )
        }

        // A bearer loginToken has no PKCE binding. Release requests use only the exact HTTPS
        // App Link: Android verifies domain ownership against the installed signing certificate.
        // The Android adapter refuses to open sign-in unless this package is the default handler;
        // Android 12+ additionally requires verified domain ownership and enabled link handling.
        // Never retry via a private scheme. The dedicated path leaves web sign-in in the browser.
        private fun validatedSsoCallback(value: String, error: MatrixClientError, loopback: LoopbackPolicy): URI {
            if (value.length > 4096) throw MatrixClientException(error)
            try {
                val uri = URI(value)
                if (uri.rawUserInfo != null || uri.rawFragment != null) throw MatrixClientException(error)
                val base = value.substringBefore('?')
                if (loopback.admitsLoopback && base == SignInConfiguration.REDIRECT_URI) return uri
                if (uri.scheme != "https" || base != DEFAULT_SSO_CALLBACK_URI ||
                    uri.rawPath != "/espace/callback/android" || uri.host != "app.kodera.io"
                ) throw MatrixClientException(error)
                IssuerAdmission.validateOrigin("${uri.scheme}://${uri.rawAuthority}", LoopbackPolicy.REFUSE)
                return uri
            } catch (_: Exception) {
                throw MatrixClientException(error)
            }
        }

        private fun callbackBase(uri: URI): String =
            if (uri.rawAuthority == null) "${uri.scheme}:${uri.rawPath}"
            else "${uri.scheme}://${uri.rawAuthority}${uri.rawPath}"

        /**
         * Strips `loginToken` and `state` from [rawCallbackUri] immediately, verifies `state == expectedState`
         * in constant time, and returns the single-use [MatrixSsoTokenGrant].
         */
        fun consumeSsoCallbackUri(
            rawCallbackUri: String,
            expectedState: String,
            loopback: LoopbackPolicy = LoopbackPolicy.REFUSE,
        ): MatrixSsoTokenGrant {
            if (!isValidSsoState(expectedState) || rawCallbackUri.length > 4096) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            val parsed = validatedSsoCallback(rawCallbackUri, MatrixClientError.PROTOCOL_VIOLATION, loopback)
            val pairs = parseRawQueryPairs(parsed.rawQuery)
            val loginToken = pairs.firstOrNull { it.first == "loginToken" }?.second
            val returnedState = pairs.firstOrNull { it.first == "state" }?.second

            // Immediately strip both `loginToken` and `state` before any further validation.
            val remaining = pairs.filter { it.first != "loginToken" && it.first != "state" }
            val callbackBase = callbackBase(parsed)
            val redactedUri = if (remaining.isEmpty()) {
                callbackBase
            } else {
                val q = remaining.joinToString("&") { (k, v) ->
                    "${percentEncodeSegment(k)}=${percentEncodeSegment(v)}"
                }
                "$callbackBase?$q"
            }

            if (pairs.count { it.first == "state" } != 1 || pairs.count { it.first == "loginToken" } != 1 ||
                returnedState == null ||
                !MessageDigest.isEqual(
                    returnedState.toByteArray(Charsets.UTF_8),
                    expectedState.toByteArray(Charsets.UTF_8),
                ) ||
                loginToken.isNullOrEmpty() ||
                loginToken.length > 4096 ||
                !TrustPolicy.isVisibleASCII(loginToken)
            ) {
                throw MatrixClientException(MatrixClientError.FORBIDDEN)
            }
            return MatrixSsoTokenGrant(loginToken = loginToken, redactedCallbackUri = redactedUri)
        }

        /** Standalone Matrix `POST /_matrix/client/v3/pushers/set` registration usable outside exchange mode. */
        fun setPusherStandalone(
            homeserverOrigin: String,
            matrixAccessToken: String,
            registration: MatrixPusherRegistration,
            loopback: LoopbackPolicy,
            httpStub: MatrixHttpStub? = null,
            timeoutMillis: Long = 5_000L,
        ): Boolean {
            if (runCatching { IssuerAdmission.validateOrigin(homeserverOrigin, loopback) }.isFailure ||
                matrixAccessToken.isEmpty() ||
                !TrustPolicy.isVisibleASCII(matrixAccessToken)
            ) {
                return false
            }
            val client = buildHardenedHttpClient(
                testInterceptor = httpStub?.let(::stubToInterceptor),
                timeoutMillis = timeoutMillis,
            )
            return try {
                val req = Request.Builder()
                    .url("$homeserverOrigin/_matrix/client/v3/pushers/set")
                    .header("Authorization", "Bearer $matrixAccessToken")
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-store")
                    .post(registration.json().toRequestBody("application/json".toMediaType()))
                    .build()
                runCatching { client.newCall(req).execute().use { it.code == 200 } }.getOrDefault(false)
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }

        /**
         * Standalone Matrix `POST /_matrix/client/v3/pushers/set` unregistration (`kind: null`)
         * usable during sign-out, space switch, and durable pending-cleanup replay.
         * Returns `true` on HTTP 200 or `401 M_UNKNOWN_TOKEN` (not soft_logout).
         */
        fun deletePusherStandalone(
            homeserverOrigin: String,
            matrixAccessToken: String,
            pushkey: String,
            appId: String = NativePushValidation.DEFAULT_APP_ID,
            loopback: LoopbackPolicy,
            httpStub: MatrixHttpStub? = null,
            timeoutMillis: Long = 5_000L,
        ): Boolean {
            if (runCatching { IssuerAdmission.validateOrigin(homeserverOrigin, loopback) }.isFailure ||
                matrixAccessToken.isEmpty() ||
                !TrustPolicy.isVisibleASCII(matrixAccessToken) ||
                NativePushValidation.validateMatrixAppId(appId) == null ||
                NativePushValidation.validateMatrixPushkey(pushkey) == null
            ) {
                return false
            }
            val client = buildHardenedHttpClient(
                testInterceptor = httpStub?.let(::stubToInterceptor),
                timeoutMillis = timeoutMillis,
            )
            return try {
                val req = Request.Builder()
                    .url("$homeserverOrigin/_matrix/client/v3/pushers/set")
                    .header("Authorization", "Bearer $matrixAccessToken")
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-store")
                    .post(MatrixPusherRegistration.deleteJson(pushkey, appId).toRequestBody("application/json".toMediaType()))
                    .build()
                runCatching {
                    client.newCall(req).execute().use { response ->
                        when (response.code) {
                            200, 403, 404, 410 -> true
                            401 -> {
                                val bytes = readBounded(response, JSON_BYTE_LIMIT)
                                val root = bytes?.let { runCatching { StrictJson.parse(it, JSON_BYTE_LIMIT).objectValue() }.getOrNull() }
                                root?.get("errcode") == JsonValue.StringValue("M_UNKNOWN_TOKEN") &&
                                    (root["soft_logout"] == null || root["soft_logout"] == JsonValue.BooleanValue(false))
                            }
                            else -> false
                        }
                    }
                }.getOrDefault(false)
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }

        /** Standalone best-effort Matrix `/logout` usable during sign-out even after a channel screen closed. */
        fun logoutStandalone(
            homeserverOrigin: String,
            matrixAccessToken: String,
            loopback: LoopbackPolicy,
            httpStub: MatrixHttpStub? = null,
            timeoutMillis: Long = 3_000L,
        ) {
            if (runCatching { IssuerAdmission.validateOrigin(homeserverOrigin, loopback) }.isFailure ||
                matrixAccessToken.isEmpty() ||
                !TrustPolicy.isVisibleASCII(matrixAccessToken)
            ) {
                return
            }
            val client = buildHardenedHttpClient(
                testInterceptor = httpStub?.let(::stubToInterceptor),
                timeoutMillis = timeoutMillis,
            )
            try {
                val req = Request.Builder()
                    .url("$homeserverOrigin/_matrix/client/v3/logout")
                    .header("Authorization", "Bearer $matrixAccessToken")
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-store")
                    .post("{}".toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
                    .build()
                runCatching { client.newCall(req).execute().close() }
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }

        internal fun stubToInterceptor(stub: MatrixHttpStub): Interceptor = Interceptor { chain ->
            val req = chain.request()
            val bodyUtf8 = req.body?.let { body ->
                val buffer = Buffer()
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
            val contentType = (reply.headers["Content-Type"] ?: "application/json").toMediaType()
            val builder = Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(reply.statusCode)
                .message("stub")
                .body(reply.bytes().toResponseBody(contentType))
            for ((k, v) in reply.headers) {
                builder.header(k, v)
            }
            builder.build()
        }

        private fun parseRawQueryPairs(rawQuery: String?): List<Pair<String, String>> {
            if (rawQuery.isNullOrEmpty()) return emptyList()
            return rawQuery.split('&').mapNotNull { part ->
                if (part.isEmpty()) return@mapNotNull null
                val eq = part.indexOf('=')
                if (eq < 0) {
                    URLDecoder.decode(part, Charsets.UTF_8) to ""
                } else {
                    URLDecoder.decode(part.substring(0, eq), Charsets.UTF_8) to
                        URLDecoder.decode(part.substring(eq + 1), Charsets.UTF_8)
                }
            }
        }

        private fun isValidSsoState(value: String): Boolean {
            if (value.length !in 16..128) return false
            return value.all { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' || it == '-' || it == '_' }
        }

        internal fun isValidExpectedOidcSubject(value: String): Boolean {
            if (value.length !in 1..255) return false
            return value.all { it.code in 0x21..0x7E && it != ':' }
        }

        /** Extracts the `"sub"` claim from a 3-segment JWT payload without depending on `android.jar` stubs. */
        fun extractOidcJwtSubject(idToken: String?): String? {
            if (idToken.isNullOrEmpty()) return null
            val parts = idToken.split('.')
            if (parts.size != 3 || parts[1].isEmpty()) return null
            return try {
                val decoded = java.util.Base64.getUrlDecoder().decode(parts[1])
                if (decoded.size > 16_384) return null
                val obj = StrictJson.parse(decoded, 16_384).objectValue()
                val sub = (obj["sub"] as? JsonValue.StringValue)?.value ?: return null
                sub.takeIf { it.length in 1..255 && TrustPolicy.isVisibleASCII(it) }
            } catch (_: Exception) {
                null
            }
        }

        private val FORBIDDEN_PRESIGNED_HEADERS = setOf(
            "authorization", "cookie", "set-cookie", "host", "origin", "referer",
            "content-length", "transfer-encoding", "connection",
        )

        private fun buildHardenedHttpClient(testInterceptor: Interceptor?, timeoutMillis: Long): OkHttpClient =
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .cookieJar(CookieJar.NO_COOKIES)
                .cache(null)
                .authenticator(Authenticator.NONE)
                .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .apply {
                    if (testInterceptor != null) addInterceptor(testInterceptor)
                }
                .build()

        internal fun readBounded(response: Response, limit: Int): ByteArray? {
            val declared = response.header("Content-Length")?.toLongOrNull()
            if (declared != null && declared > limit) return null
            val stream: InputStream = response.body.byteStream()
            return stream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > limit) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }

        /** Validates a server-issued download or share URL: HTTPS only (or loopback in dev), no userinfo, no fragment. */
        fun safeDownloadUrl(rawUrl: String?, loopback: LoopbackPolicy = LoopbackPolicy.REFUSE): String? {
            if (rawUrl == null || rawUrl.isEmpty() || rawUrl.length > 2048) return null
            if (rawUrl.any { it.code <= 32 || it.code >= 127 || it == '\\' }) return null
            val uri = try { URI(rawUrl) } catch (_: Exception) { return null }
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host?.lowercase() ?: return null
            if (uri.rawUserInfo != null || uri.rawFragment != null || host.isEmpty()) return null
            val isLoopback = host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
            return when {
                scheme == "https" -> rawUrl
                scheme == "http" && loopback == LoopbackPolicy.ADMIT_FOR_DEVELOPMENT && isLoopback -> rawUrl
                else -> null
            }
        }

        private fun decodeAttachmentDownload(
            bytes: ByteArray,
            expectedId: String,
            loopback: LoopbackPolicy,
        ): AttachmentDownloadMetadata {
            val root = try {
                StrictJson.parse(bytes, JSON_BYTE_LIMIT).objectValue()
            } catch (_: Exception) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            val id = (root["id"] as? JsonValue.StringValue)?.value
            val filename = (root["filename"] as? JsonValue.StringValue)?.value
            val rawMime = (root["contentType"] as? JsonValue.StringValue)?.value
            val mime = rawMime?.let(AttachmentMimeType::fromWire)
            val sizeLong = try { root["sizeBytes"]?.integerValue() } catch (_: Exception) { null }
            val rawSha256 = (root["sha256"] as? JsonValue.StringValue)?.value
            val normalizedSha256 = rawSha256?.let(::normalizeSha256Hex)
            val rawDownloadUrl = (root["downloadUrl"] as? JsonValue.StringValue)?.value
            val safeUrl = safeDownloadUrl(rawDownloadUrl, loopback)
            val expiresAt = (root["expiresAt"] as? JsonValue.StringValue)?.value
            val disposition = (root["disposition"] as? JsonValue.StringValue)?.value
            if (id != expectedId || filename == null || mime == null ||
                sizeLong == null || sizeLong !in 1L..AttachmentMetadataRef.MAX_SIZE_BYTES.toLong() ||
                normalizedSha256 == null || safeUrl == null
            ) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            val cleanedName = AttachmentMetadataRef.cleanFilename(filename)
            if (cleanedName.isEmpty() || cleanedName.length > AttachmentMetadataRef.MAX_FILENAME_LENGTH) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            return AttachmentDownloadMetadata(
                id = id,
                filename = cleanedName,
                contentType = mime,
                sizeBytes = sizeLong.toInt(),
                sha256 = normalizedSha256,
                downloadUrl = safeUrl,
                expiresAt = expiresAt,
                disposition = disposition,
            )
        }

        private fun normalizeSha256Hex(raw: String): String? {
            val trimmed = raw.trim().lowercase()
            return if (trimmed.length == 64 && trimmed.all { it in '0'..'9' || it in 'a'..'f' }) trimmed else null
        }

        private fun parseDirectMapFromObject(obj: Map<String, JsonValue>): DirectMap {
            val raw = LinkedHashMap<String, List<String>>()
            for ((userId, value) in obj) {
                val arr = (value as? JsonValue.ArrayValue)?.values ?: continue
                val roomIds = arr.mapNotNull { (it as? JsonValue.StringValue)?.value }
                if (roomIds.isNotEmpty()) raw[userId] = roomIds
            }
            return DirectConversations.directMap(raw)
        }

        private fun extractDirectAccountData(root: Map<String, JsonValue>): DirectMap? {
            val events = ((root["account_data"] as? JsonValue.ObjectValue)?.fields
                ?.get("events") as? JsonValue.ArrayValue)?.values ?: return null
            var latest: DirectMap? = null
            for (item in events) {
                val obj = (item as? JsonValue.ObjectValue)?.fields ?: continue
                if ((obj["type"] as? JsonValue.StringValue)?.value != "m.direct") continue
                val content = (obj["content"] as? JsonValue.ObjectValue)?.fields ?: continue
                latest = parseDirectMapFromObject(content)
            }
            return latest
        }

        private fun parsePendingInvites(
            roomsObj: Map<String, JsonValue>?,
            ownUserId: String,
        ): List<PendingDirectInvite> {
            val invited = (roomsObj?.get("invite") as? JsonValue.ObjectValue)?.fields ?: return emptyList()
            val results = ArrayList<PendingDirectInvite>()
            for ((roomKey, roomVal) in invited) {
                if (!DirectConversations.isMatrixRoomId(roomKey)) continue
                val roomObj = (roomVal as? JsonValue.ObjectValue)?.fields ?: continue
                val events = ((roomObj["invite_state"] as? JsonValue.ObjectValue)?.fields
                    ?.get("events") as? JsonValue.ArrayValue)?.values.orEmpty()
                var inviter: String? = null
                var isDirect = false
                var roomName: String? = null
                val names = HashMap<String, String>()
                for (raw in events) {
                    val obj = (raw as? JsonValue.ObjectValue)?.fields ?: continue
                    val type = (obj["type"] as? JsonValue.StringValue)?.value ?: continue
                    val content = (obj["content"] as? JsonValue.ObjectValue)?.fields ?: continue
                    when (type) {
                        "m.room.name" -> {
                            val name = (content["name"] as? JsonValue.StringValue)?.value?.trim()
                            if (!name.isNullOrEmpty()) roomName = name
                        }
                        "m.room.member" -> {
                            val stateKey = (obj["state_key"] as? JsonValue.StringValue)?.value
                            val sender = (obj["sender"] as? JsonValue.StringValue)?.value
                            val display = (content["displayname"] as? JsonValue.StringValue)?.value?.trim()
                            if (stateKey != null && !display.isNullOrEmpty()) names[stateKey] = display
                            if (stateKey == ownUserId && (content["membership"] as? JsonValue.StringValue)?.value == "invite") {
                                inviter = sender
                                isDirect = (content["is_direct"] as? JsonValue.BooleanValue)?.value == true
                            }
                        }
                    }
                }
                if (!isDirect) continue
                val validInviter = inviter?.takeIf(DirectConversations::isMatrixUserId) ?: continue
                results.add(
                    PendingDirectInvite(
                        roomId = roomKey,
                        inviterUserId = validInviter,
                        inviterDisplayName = names[validInviter],
                        roomName = roomName,
                        isDirect = true,
                    )
                )
            }
            return results
        }

        private fun decodeUploadTicket(bytes: ByteArray, loopback: LoopbackPolicy): UploadTicket {
            val root = try {
                StrictJson.parse(bytes, JSON_BYTE_LIMIT).objectValue()
            } catch (_: Exception) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            val attachmentId = (root["attachmentId"] as? JsonValue.StringValue)?.value
            val rawUrl = (root["uploadUrl"] as? JsonValue.StringValue)?.value
            val method = (root["method"] as? JsonValue.StringValue)?.value
            val rawHeaders = (root["headers"] as? JsonValue.ObjectValue)?.fields
            val expiresAt = (root["expiresAt"] as? JsonValue.StringValue)?.value
            if (attachmentId == null || !TrustPolicy.canonicalNonNilUUID(attachmentId) ||
                rawUrl == null || rawUrl.length > 2048 ||
                method != "PUT" || rawHeaders == null || expiresAt.isNullOrEmpty()
            ) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            val uri = try { URI(rawUrl) } catch (_: Exception) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            if (uri.rawUserInfo != null || uri.rawFragment != null || host.isNullOrEmpty()) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            val isLoopback = host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
            if (scheme == "https") {
                // Admitted
            } else if (scheme == "http" && loopback == LoopbackPolicy.ADMIT_FOR_DEVELOPMENT && isLoopback) {
                // Admitted in explicit development policy
            } else {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }

            if (rawHeaders.size > 16) throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            val validatedHeaders = LinkedHashMap<String, String>(rawHeaders.size)
            for ((name, value) in rawHeaders) {
                val lower = name.lowercase()
                val text = (value as? JsonValue.StringValue)?.value
                if (name.isEmpty() || name.length > 128 ||
                    lower in FORBIDDEN_PRESIGNED_HEADERS ||
                    lower.startsWith("proxy-") || lower.startsWith("sec-") ||
                    name.any { it.code !in 0x21..0x7E || it == ':' } ||
                    text == null || text.length > 1024 ||
                    '\r' in text || '\n' in text
                ) {
                    throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                }
                validatedHeaders[name] = text
            }
            return UploadTicket(attachmentId, rawUrl, validatedHeaders)
        }

        private fun decodeCompletedAttachment(
            bytes: ByteArray,
            expectedId: String,
            expectedSha256: String,
            expectedSizeBytes: Int,
        ): AttachmentMetadataRef {
            val root = try {
                StrictJson.parse(bytes, JSON_BYTE_LIMIT).objectValue()
            } catch (_: Exception) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            val id = (root["id"] as? JsonValue.StringValue)?.value
            val filename = (root["filename"] as? JsonValue.StringValue)?.value
            val rawMime = (root["contentType"] as? JsonValue.StringValue)?.value
            val mime = rawMime?.let(AttachmentMimeType::fromWire)
            val sizeLong = try { root["sizeBytes"]?.integerValue() } catch (_: Exception) { null }
            val sha256 = (root["sha256"] as? JsonValue.StringValue)?.value
            if (id != expectedId || filename == null || mime == null ||
                sizeLong != expectedSizeBytes.toLong() || sha256 != expectedSha256
            ) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
            return try {
                AttachmentMetadataRef.create(id, filename, mime, expectedSizeBytes)
            } catch (_: Exception) {
                throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            }
        }

        internal fun decodeTimelineEvent(value: JsonValue): MatrixRawTimelineEvent? {
            val obj = (value as? JsonValue.ObjectValue)?.fields ?: return null
            val type = (obj["type"] as? JsonValue.StringValue)?.value ?: return null
            val eventId = (obj["event_id"] as? JsonValue.StringValue)?.value ?: return null
            if (!isValidMatrixEventId(eventId)) return null
            val sender = (obj["sender"] as? JsonValue.StringValue)?.value ?: return null
            if (runCatching { MatrixUserId.parse(sender) }.isFailure) return null
            val originServerTs = try { obj["origin_server_ts"]?.integerValue() } catch (_: Exception) { null } ?: return null

            val content = (obj["content"] as? JsonValue.ObjectValue)?.fields
            val unsigned = (obj["unsigned"] as? JsonValue.ObjectValue)?.fields
            val isRedactedUnsigned = unsigned?.get("redacted_because") is JsonValue.ObjectValue
            val transactionId = (unsigned?.get("transaction_id") as? JsonValue.StringValue)?.value

            val msgtype = (content?.get("msgtype") as? JsonValue.StringValue)?.value
            val body = (content?.get("body") as? JsonValue.StringValue)?.value
            val newContentBody = ((content?.get("m.new_content") as? JsonValue.ObjectValue)
                ?.fields?.get("body") as? JsonValue.StringValue)?.value

            val relates = (content?.get("m.relates_to") as? JsonValue.ObjectValue)?.fields
            val relationType = (relates?.get("rel_type") as? JsonValue.StringValue)?.value
            val relatesToEventId = (relates?.get("event_id") as? JsonValue.StringValue)?.value
            val reactionKey = (relates?.get("key") as? JsonValue.StringValue)?.value
            val replyToEventId = ((relates?.get("m.in_reply_to") as? JsonValue.ObjectValue)
                ?.fields?.get("event_id") as? JsonValue.StringValue)?.value
            val redactsEventId = (obj["redacts"] as? JsonValue.StringValue)?.value
                ?: (content?.get("redacts") as? JsonValue.StringValue)?.value

            val attachments = ArrayList<AttachmentMetadataRef>()
            val rawRefs = (content?.get(AttachmentMetadataRef.MATRIX_FIELD_NAME) as? JsonValue.ArrayValue)?.values
            if (rawRefs != null) {
                for (item in rawRefs.take(AttachmentMetadataRef.MAX_REFS_PER_MESSAGE)) {
                    val refObj = (item as? JsonValue.ObjectValue)?.fields ?: continue
                    val id = (refObj["id"] as? JsonValue.StringValue)?.value ?: continue
                    val fname = (refObj["filename"] as? JsonValue.StringValue)?.value ?: continue
                    val mime = (refObj["contentType"] as? JsonValue.StringValue)?.value?.let(AttachmentMimeType::fromWire) ?: continue
                    val size = try { refObj["sizeBytes"]?.integerValue() } catch (_: Exception) { null } ?: continue
                    if (size !in 1L..AttachmentMetadataRef.MAX_SIZE_BYTES.toLong()) continue
                    val validated = runCatching { AttachmentMetadataRef.create(id, fname, mime, size.toInt()) }.getOrNull() ?: continue
                    attachments.add(validated)
                }
            }

            return MatrixRawTimelineEvent(
                type = type,
                eventId = eventId,
                sender = sender,
                originServerTs = originServerTs,
                msgtype = msgtype,
                body = body,
                newContentBody = newContentBody,
                relationType = relationType,
                relatesToEventId = relatesToEventId,
                reactionKey = reactionKey,
                replyToEventId = replyToEventId,
                redactsEventId = redactsEventId,
                transactionId = transactionId,
                isRedactedUnsigned = isRedactedUnsigned,
                attachments = attachments,
                callId = (content?.get("call_id") as? JsonValue.StringValue)?.value,
                callPartyId = (content?.get("party_id") as? JsonValue.StringValue)?.value,
            )
        }

        /** Derives the deployment Matrix base domain from a validated `coreApiOrigin` (`api.kodera.io` -> `kodera.io`). */
        fun deriveMatrixDomain(coreApiOrigin: String, loopback: LoopbackPolicy): String? {
            val uri = try { URI(coreApiOrigin) } catch (_: Exception) { return null }
            val rawHost = uri.host?.lowercase() ?: return null
            if (rawHost == "localhost" || rawHost == "127.0.0.1" || rawHost == "::1" || rawHost == "[::1]") {
                return if (loopback.admitsLoopback) "kodera.test" else null
            }
            for (prefix in listOf("api.", "core.")) {
                if (rawHost.startsWith(prefix)) {
                    val candidate = rawHost.removePrefix(prefix)
                    if ('.' in candidate && runCatching { MatrixServerName.parse(candidate) }.isSuccess) {
                        return candidate
                    }
                }
            }
            return if ('.' in rawHost && runCatching { MatrixServerName.parse(rawHost) }.isSuccess) rawHost else null
        }

        internal fun sha256LowercaseHex(bytes: ByteArray): String =
            KoderaMobileFfiBridge.encodeHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        private fun isValidMatrixEventId(value: String): Boolean =
            value.startsWith("$") && value.length in 2..255 && TrustPolicy.isVisibleASCII(value)

        private fun isValidDnsLabel(slug: String): Boolean {
            val lower = slug.lowercase()
            if (lower.length !in 1..63 || lower.first() == '-' || lower.last() == '-') return false
            return lower.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
        }

        private fun percentEncodeSegment(raw: String): String =
            URLEncoder.encode(raw, Charsets.UTF_8).replace("+", "%20")

        private fun mapIoException(error: IOException): TransportFailure = when (error) {
            is SSLException -> TransportFailure.TLS
            is InterruptedIOException -> TransportFailure.TIMEOUT
            is UnknownHostException, is ConnectException, is NoRouteToHostException -> TransportFailure.OFFLINE
            else -> TransportFailure.OTHER
        }
    }
}

/** Why the transport asks for an exchanged session. */
enum class MatrixExchangeReason {
    /** Nothing usable is stored for this homeserver. */
    NO_SESSION,
    /** Matrix refused the stored session's refresh, or it has no refresh token: a silent re-exchange. */
    REFRESH_REFUSED,
}

/**
 * Where one [MatrixExchangeAccount] keeps its terminal state beyond the process, and how it removes its stored
 * session when an earlier process left that removal pending (no tenant binding is needed for it).
 * [read] and [write] throw [MatrixExchangeStorageException]; [write] is refused (false) once the realm
 * session ended.
 */
class MatrixExchangeAccountRecord(
    val read: () -> MatrixExchangeAccountState,
    val write: (MatrixExchangeAccountState) -> Boolean,
    val remove: () -> Boolean,
    /** The refused access tokens' digests kept for this account, oldest first; throws like [read]. */
    val readRefused: () -> List<String> = { emptyList() },
    /** Keeps the refused digests; false once the realm session ended. Throws like [write]. */
    val writeRefused: (List<String>) -> Boolean = { true },
)

/**
 * One homeserver account's state (the realm's issuer, its subject and the homeserver), shared by every
 * transport on it: the lock that serialises their vault read, exchange, Matrix refresh and seal, and the
 * terminal `access-ended` that every one of them observes. With a [record], `access-ended` and a pending
 * removal are also kept on disk, written before the removal starts, and read before the first use in a
 * process, so no restart or rebuild restores or sends a session whose access ended.
 */
class MatrixExchangeAccount(private val record: MatrixExchangeAccountRecord? = null) {
    /** Held around each step of the account's sequences, never across a back-off wait. */
    val lock = ReentrantLock()

    @Volatile private var ended = false
    @Volatile private var loaded = record == null
    private var pendingRemoval: (() -> Boolean)? = null
    private val refusedTokens = LinkedHashSet<String>()

    /**
     * Set by the first `403 access-ended`, here or in an earlier process: no transport uses, restores,
     * exchanges or signs in again.
     * @throws MatrixClientException [MatrixClientError.SERVICE_UNAVAILABLE] when the kept state cannot be read.
     */
    val isAccessEnded: Boolean get() { load(); return ended }

    /** Whether the vault removal of an ended account still has to succeed; true when that cannot be read. */
    val isRemovalPending: Boolean get() = try {
        load(); synchronized(this) { pendingRemoval != null }
    } catch (_: MatrixClientException) { true }

    /**
     * Ends the account and removes its session with [remove], true once the vault no longer holds it. The
     * end and the pending removal are recorded first; a removal that throws or returns false stays pending and
     * is tried again by every later use, in this process or the next.
     */
    fun endAccess(remove: () -> Boolean) = lock.withLock {
        ended = true
        synchronized(this) { pendingRemoval = remove }
        persist(MatrixExchangeAccountState(accessEnded = true, removalPending = true))
        retryRemoval()
    }

    /**
     * Publishes the end in memory at once, before anything about it is written: every check, the non-blocking
     * [checkNotEndedNow] included, sees it from now on. [endAccess] still records it and removes the session.
     */
    fun markEndedNow() { ended = true }

    /**
     * The end as this process already knows it, without reading the record, taking a lock or retrying the
     * removal: for a check that must not block (the main thread, just before the browser shows).
     * @throws MatrixClientException [MatrixClientError.ACCESS_ENDED] once ended.
     */
    fun checkNotEndedNow() {
        if (ended) throw MatrixClientException(MatrixClientError.ACCESS_ENDED)
    }

    /**
     * @throws MatrixClientException [MatrixClientError.ACCESS_ENDED] once ended, after retrying a pending removal.
     * An end already published with no removal pending throws at once, never waiting for [lock]: a writer
     * holding it (the exchange that saw the `403`) does not hold this check back.
     */
    fun checkNotEnded() {
        if (ended) {
            // A removal an earlier process left pending is still found; an unreadable record changes nothing here.
            try { load() } catch (_: MatrixClientException) { }
        } else if (!isAccessEnded) return
        if (synchronized(this) { pendingRemoval } != null) retryRemoval()
        throw MatrixClientException(MatrixClientError.ACCESS_ENDED)
    }

    /**
     * Matrix refused this access token and its refresh, or its refresh token was spent: no transport restores
     * it, in this process or (with a [record]) a later one. Known in memory at once, then kept on disk.
     * @throws MatrixClientException [MatrixClientError.SERVICE_UNAVAILABLE] when the kept state cannot be read
     * or the refusal cannot be written (it still holds for this process: the caller must make sure no later
     * process finds the refused session usable), [MatrixClientError.SIGNED_OUT] once the realm session ended.
     */
    fun markRefused(accessToken: String) {
        load()
        val kept = synchronized(this) {
            refusedTokens += digest(accessToken)
            while (refusedTokens.size > MAX_REFUSED) refusedTokens.remove(refusedTokens.first())
            refusedTokens.toList()
        }
        val source = record ?: return
        val written = try { source.writeRefused(kept) } catch (_: MatrixExchangeStorageException) {
            throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
        }
        if (!written) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
    }

    /** @throws MatrixClientException [MatrixClientError.SERVICE_UNAVAILABLE] when the kept state cannot be read. */
    fun isRefused(accessToken: String): Boolean {
        load()
        return synchronized(this) { digest(accessToken) in refusedTokens }
    }

    private fun load() {
        if (loaded) return
        val source = record ?: return
        val (state, refused) = try { source.read() to source.readRefused() } catch (_: MatrixExchangeStorageException) {
            // Fail closed: nothing is restored or sent while the account's state cannot be read.
            throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
        }
        synchronized(this) {
            if (loaded) return
            if (state.isEnded) ended = true
            if (state.removalPending && pendingRemoval == null) pendingRemoval = source.remove
            // What an earlier process refused comes first; what this one refused meanwhile stays the newest.
            val merged = LinkedHashSet(refused).apply { addAll(refusedTokens) }
            refusedTokens.clear()
            refusedTokens.addAll(merged.toList().takeLast(MAX_REFUSED))
            loaded = true
        }
    }

    private fun persist(state: MatrixExchangeAccountState) {
        // A write that fails is still honoured by the record's store for the process.
        try { record?.write?.invoke(state) } catch (_: MatrixExchangeStorageException) { }
    }

    private fun retryRemoval() = lock.withLock {
        val remove = synchronized(this) { pendingRemoval } ?: return@withLock
        val removed = try { remove() } catch (_: Exception) { false }
        if (removed) {
            synchronized(this) { if (pendingRemoval === remove) pendingRemoval = null }
            persist(MatrixExchangeAccountState(accessEnded = true, removalPending = false))
        }
    }

    private companion object {
        const val MAX_REFUSED = MAX_REFUSED_TOKEN_DIGESTS
        fun digest(token: String): String = MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

/**
 * The process's [MatrixExchangeAccount]s, one per key, and the tenant slug each organisation last resolved to.
 *
 * [tenantPublishLock] orders a tenant's publication (or the whole clear) against a seal: a writer remembers or
 * clears under its write lock, and a transport holds its read lock from the moment it compares the accounts it
 * locked with the tenants remembered now until its seal is committed, so no tenant appears (or ends unseen)
 * in between. The order is fixed: the app's per-owner tenant lock, then the accounts' locks (by server name),
 * then [tenantPublishLock], then the app's own state lock. Its read lock is never held across a network call.
 */
class MatrixExchangeAccounts {
    val tenantPublishLock = java.util.concurrent.locks.ReentrantReadWriteLock()
    fun <T> withTenantPublishReadLock(block: () -> T): T = tenantPublishLock.readLock().withLock(block)
    private val accounts = java.util.concurrent.ConcurrentHashMap<String, MatrixExchangeAccount>()
    /** Per key: the slug, or [KNOWN_ABSENT] once a read found none; no entry while nothing was read from disk. */
    private val tenants = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun account(key: String, create: () -> MatrixExchangeAccount = { MatrixExchangeAccount() }): MatrixExchangeAccount =
        accounts.computeIfAbsent(key) { create() }
    fun rememberTenant(key: String, slug: String) {
        require(slug != KNOWN_ABSENT)
        tenants[key] = slug
    }
    /** The slug this process holds for [key]; null when none is known (absent, or not read yet). */
    fun tenant(key: String): String? = tenants[key]?.takeIf { it != KNOWN_ABSENT }

    /** What this process holds for [key]: a slug, a read that found none, or nothing read from disk yet. */
    fun tenantLookup(key: String): MatrixTenantLookup = when (val held = tenants[key]) {
        null -> MatrixTenantLookup.Unloaded
        KNOWN_ABSENT -> MatrixTenantLookup.KnownAbsent
        else -> MatrixTenantLookup.Found(held)
    }

    /**
     * Records what a disk read found for [key] ([slug], or none), only while nothing is held for it yet, and
     * returns what is held now: a slug published meanwhile wins over the read. From then on every lookup answers
     * from memory, so a slug written to disk but not yet published (under the publication write lock) stays
     * unseen until it is.
     */
    fun cacheTenantIfUnloaded(key: String, slug: String?): String? {
        val held = tenants.putIfAbsent(key, slug ?: KNOWN_ABSENT) ?: return slug
        return held.takeIf { it != KNOWN_ABSENT }
    }
    /** The account of [key] if this process has one: a map lookup only, never a read, a lock or a creation. */
    fun existingAccount(key: String): MatrixExchangeAccount? = accounts[key]
    fun clear() { accounts.clear(); tenants.clear() }

    private companion object {
        /** No slug is empty: an empty value stands for a read that found none. */
        const val KNOWN_ABSENT = ""
    }
}

/** What [MatrixExchangeAccounts] holds for one organisation's remembered tenant. */
sealed interface MatrixTenantLookup {
    data class Found(val slug: String) : MatrixTenantLookup
    /** Read from disk, and none was kept. */
    data object KnownAbsent : MatrixTenantLookup
    /** Not read from disk yet in this process. */
    data object Unloaded : MatrixTenantLookup
}

/**
 * Without exchange mode: the access tokens whose single-use refresh token Matrix already answered for, shared by
 * every transport of one realm session. A transport built (a channel reopened) while a sibling's clean-up of the
 * stored row is still running, or blocked, never refreshes with the spent token it reads back from that row.
 * Memory only, digests only, thread-safe.
 */
class MatrixSpentRefreshTokens {
    private val digests = LinkedHashSet<String>()

    fun markSpent(accessToken: String) = synchronized(this) {
        digests += digest(accessToken)
        while (digests.size > MAX_KEPT) digests.remove(digests.first())
    }

    fun isSpent(accessToken: String): Boolean = synchronized(this) { digest(accessToken) in digests }

    private companion object {
        const val MAX_KEPT = 256
        fun digest(token: String): String = MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

/**
 * The workspace homeserver as Core's tenant read resolved it, with everything the transport needs there.
 * Built by the app on a worker; every closure is fenced by the app's own session checks.
 */
class MatrixExchangeBinding(
    /** The tenant's slug: the homeserver is `{serverSlug}.{matrix domain}`, never the organisation's slug. */
    val serverSlug: String,
    /**
     * Null when Core advertises no URL, or one that failed the check: no credential is sent anywhere. Its second
     * argument publishes a `403 access-ended` in memory; it runs before anything about the end is written. Its
     * third collects the logouts of issued sessions that cannot be kept: the caller runs them once its locks are
     * released, never inside the exchange.
     */
    val exchange: ((MatrixExchangeReason, onAccessEnded: () -> Unit, owedLogouts: MutableList<() -> Unit>) -> MatrixExchangeOutcome)?,
    /**
     * The `PersistedMatrixSession` bytes stored for this homeserver's account, or null when none is.
     * Throws [MatrixClientException] [MatrixClientError.SERVICE_UNAVAILABLE] when the vault cannot be read.
     */
    val loadVault: () -> ByteArray?,
    /** Seals the session; false when the session it belongs to has ended. May throw [MatrixClientException]. */
    val saveVault: (ByteArray) -> Boolean,
    /**
     * `403 access-ended`: forgets this homeserver's session and pushers, in memory and in the vault. True once
     * the vault no longer holds it; false or a throw leaves the removal pending (see [MatrixExchangeAccount]).
     */
    val endAccess: () -> Boolean,
    /** Logs an issued session out with its own token, outside any fence. */
    val logout: (PersistedMatrixSession) -> Unit,
    /** A back-off wait the exchange asked for, taken with no lock held; ends early (throwing) with the fence. */
    val pause: (Long) -> Unit = { millis -> Thread.sleep(millis) },
    val renewalDue: (PersistedMatrixSession) -> Boolean = { false },
    val saveExchangedVault: (ByteArray) -> Boolean = saveVault,
)

/**
 * Exchange mode of [MatrixChannelConversationTransport]. [resolve] reads Core's tenant on a worker and is
 * null when that read failed; the interactive fallback then keeps today's homeserver, behind both gates,
 * unless the tenant this organisation last resolved to ([rememberedTenant]) has ended the member's access.
 * The fallback opens only where [fallbackAvailable] (the device's handler for the Matrix callback) holds and
 * the member asked. [accountFor] gives the process's one [MatrixExchangeAccount] of a homeserver (by server
 * name) for this member: every transport of the session shares it. [rememberTenant] keeps each slug [resolve]
 * gave before the transport uses it: false once the realm session ended, and a [MatrixExchangeStorageException]
 * when it could not be made durable (neither is used then). [rememberedTenant] may throw [MatrixClientException]
 * or [MatrixExchangeStorageException] when the kept slug cannot be read.
 */
class MatrixExchangeMode(
    val resolve: () -> MatrixExchangeBinding?,
    val fallbackAvailable: () -> Boolean,
    val accountFor: (String) -> MatrixExchangeAccount = MatrixExchangeAccounts().let { accounts -> { accounts.account(it) } },
    val rememberTenant: (String) -> Boolean = { true },
    val rememberedTenant: () -> String? = { null },
    /**
     * The remembered tenant's account as this process already holds it, or null: never reads, locks or creates
     * anything, so the main thread may ask it just before the browser shows.
     */
    val rememberedTenantNow: () -> MatrixExchangeAccount? = { null },
    /**
     * The read side of [MatrixExchangeAccounts.tenantPublishLock] where tenants are remembered: held from the
     * comparison of the locked accounts with the remembered tenants to the commit of the seal. Null: tenants are
     * never published concurrently (a transport on its own).
     */
    val tenantPublishReadLock: java.util.concurrent.locks.Lock? = null,
)

/**
 * Live `ChannelConversationTransport` backed by `MatrixRoomClient`, supporting both pre-authenticated
 * tokens and production Synapse OIDC SSO (`m.login.token`) sessions sealed in `RustSessionVault`.
 */
class MatrixChannelConversationTransport private constructor(
    initialOwnUserId: String,
    private val roomClient: MatrixRoomClient,
    organisationSlug: String,
    private val matrixDomain: String,
    matrixServerName: String,
    private val authStrategy: AuthStrategy,
    private val fetchWorkspace: ((String) -> WorkspaceOutcome)?,
) : ChannelConversationTransport, AutoCloseable {

    private sealed interface AuthStrategy {
        data class StaticToken(val accessToken: String) : AuthStrategy
        data class SsoVault(
            val organisationId: String,
            val vaultDeviceId: String,
            val expectedSubjectProvider: () -> String,
            val ssoAuthorizer: MatrixSsoAuthorizer,
            val loadVault: (String, String) -> ByteArray?,
            val saveVault: (String, String, ByteArray) -> Boolean,
            val onSessionEstablished: ((PersistedMatrixSession) -> Unit)?,
            val exchange: MatrixExchangeMode? = null,
            /**
             * Drops the stored refresh token of the session whose access token is the third argument, only while
             * the realm session holds (never bound to one channel) and only while the stored row is still that
             * session; true once no such refresh token is stored. Null: a load and compare-and-save stands in.
             */
            val stripSpentRefreshToken: ((String, String, String) -> Boolean)? = null,
            /** Spent refresh tokens known to every transport of the realm session; null: this transport's only. */
            val spentRefreshTokens: MatrixSpentRefreshTokens? = null,
        ) : AuthStrategy
    }

    /** The organisation's slug, until exchange mode resolves the tenant's. */
    @Volatile private var organisationSlug: String = organisationSlug
    @Volatile private var matrixServerName: String = matrixServerName
    @Volatile private var exchangeBinding: MatrixExchangeBinding? = null
    /** The last exchange was unavailable: only the member's action leads on, to the fallback or a new try. */
    @Volatile private var exchangeFallbackPending = false
    private val memberAction = ThreadLocal<Boolean>()

    private val stateLock = Any()
    @Volatile private var currentOwnUserId: String = initialOwnUserId
    private var cachedHomeserverOrigin: String? = null
    private var cachedSession: PersistedMatrixSession? = null
    /**
     * Without exchange mode: access tokens whose single-use refresh token Matrix answered for but the answer was
     * unusable. A session read back with one of them (a row the clean-up has not reached yet) never refreshes.
     * Guarded by [stateLock].
     */
    private val refusedLegacyTokens = HashSet<String>()

    /** [session] without its refresh token when that token was already spent, here or by a sibling transport. */
    private fun withoutSpentRefresh(session: PersistedMatrixSession): PersistedMatrixSession = synchronized(stateLock) {
        val shared = (authStrategy as? AuthStrategy.SsoVault)?.spentRefreshTokens
        val spent = session.accessToken in refusedLegacyTokens || shared?.isSpent(session.accessToken) == true
        if (session.refreshToken != null && spent) session.copy(refreshToken = null) else session
    }

    override val ownUserId: String
        get() = currentOwnUserId

    constructor(
        ownUserId: String,
        roomClient: MatrixRoomClient,
        organisationSlug: String,
        matrixDomain: String,
        matrixServerName: String,
        matrixAccessToken: String,
        fetchWorkspace: ((String) -> WorkspaceOutcome)? = null,
    ) : this(
        initialOwnUserId = ownUserId,
        roomClient = roomClient,
        organisationSlug = organisationSlug.lowercase(),
        matrixDomain = matrixDomain.lowercase(),
        matrixServerName = matrixServerName,
        authStrategy = AuthStrategy.StaticToken(matrixAccessToken),
        fetchWorkspace = fetchWorkspace,
    )

    constructor(
        roomClient: MatrixRoomClient,
        organisationId: String,
        organisationSlug: String,
        matrixDomain: String,
        vaultDeviceId: String,
        initialExpectedSubject: String? = null,
        expectedSubjectProvider: () -> String,
        ssoAuthorizer: MatrixSsoAuthorizer,
        loadVault: (String, String) -> ByteArray?,
        saveVault: (String, String, ByteArray) -> Boolean,
        onSessionEstablished: ((PersistedMatrixSession) -> Unit)? = null,
        fetchWorkspace: ((String) -> WorkspaceOutcome)? = null,
        exchange: MatrixExchangeMode? = null,
        stripSpentRefreshToken: ((String, String, String) -> Boolean)? = null,
        spentRefreshTokens: MatrixSpentRefreshTokens? = null,
    ) : this(
        initialOwnUserId = "@${initialExpectedSubject ?: "member"}:${organisationSlug.lowercase()}.${matrixDomain.lowercase()}",
        roomClient = roomClient,
        organisationSlug = organisationSlug.lowercase(),
        matrixDomain = matrixDomain.lowercase(),
        matrixServerName = "${organisationSlug.lowercase()}.${matrixDomain.lowercase()}",
        authStrategy = AuthStrategy.SsoVault(
            organisationId = organisationId,
            vaultDeviceId = vaultDeviceId,
            expectedSubjectProvider = expectedSubjectProvider,
            ssoAuthorizer = ssoAuthorizer,
            loadVault = loadVault,
            saveVault = saveVault,
            onSessionEstablished = onSessionEstablished,
            exchange = exchange,
            stripSpentRefreshToken = stripSpentRefreshToken,
            spentRefreshTokens = spentRefreshTokens,
        ),
        fetchWorkspace = fetchWorkspace,
    )

    constructor(
        roomClient: MatrixRoomClient,
        organisationId: String,
        organisationSlug: String,
        matrixDomain: String,
        vaultDeviceId: String,
        owner: AcceptedOwner,
        ssoAuthorizer: MatrixSsoAuthorizer,
        loadVault: (String, String) -> ByteArray?,
        saveVault: (String, String, ByteArray) -> Boolean,
        onSessionEstablished: ((PersistedMatrixSession) -> Unit)? = null,
        fetchWorkspace: ((String) -> WorkspaceOutcome)? = null,
        exchange: MatrixExchangeMode? = null,
        stripSpentRefreshToken: ((String, String, String) -> Boolean)? = null,
        spentRefreshTokens: MatrixSpentRefreshTokens? = null,
    ) : this(
        roomClient = roomClient,
        organisationId = organisationId,
        organisationSlug = organisationSlug,
        matrixDomain = matrixDomain,
        vaultDeviceId = vaultDeviceId,
        initialExpectedSubject = owner.authenticatedSubject(),
        expectedSubjectProvider = {
            if (owner.isRetired) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
            owner.authenticatedSubject()?.takeIf { MatrixRoomClient.isValidExpectedOidcSubject(it) }
                ?: throw MatrixClientException(MatrixClientError.FORBIDDEN)
        },
        ssoAuthorizer = ssoAuthorizer,
        loadVault = loadVault,
        saveVault = saveVault,
        onSessionEstablished = onSessionEstablished,
        fetchWorkspace = fetchWorkspace,
        exchange = exchange,
        stripSpentRefreshToken = stripSpentRefreshToken,
        spentRefreshTokens = spentRefreshTokens,
    )

    fun logoutIfAuthenticated(): Boolean {
        val session = synchronized(stateLock) {
            val existing = cachedSession
            cachedSession = null
            existing
        } ?: return false
        roomClient.logout(session.homeserverOrigin, session.accessToken)
        return true
    }

    override fun close() {
        roomClient.close()
    }

    private fun resolveAuthenticatedContext(): Pair<String, String> = when (val strategy = authStrategy) {
        is AuthStrategy.StaticToken -> {
            val existing = synchronized(stateLock) { cachedHomeserverOrigin }
            if (existing != null) {
                existing to strategy.accessToken
            } else {
                val discovered = roomClient.discoverHomeserverOrigin(organisationSlug, matrixDomain)
                synchronized(stateLock) { cachedHomeserverOrigin = discovered }
                discovered to strategy.accessToken
            }
        }
        is AuthStrategy.SsoVault -> {
            val inMem = synchronized(stateLock) { cachedSession }
            if (strategy.exchange != null) {
                exchangedContext(strategy, strategy.exchange, inMem)
            } else if (inMem != null) {
                inMem.homeserverOrigin to inMem.accessToken
            } else {
                val expectedSub = strategy.expectedSubjectProvider()
                val restored = runCatching {
                    strategy.loadVault(strategy.organisationId, strategy.vaultDeviceId)
                        ?.let(PersistedMatrixSession::decodeVaultBytes)
                }.getOrNull()?.let(::withoutSpentRefresh)
                if (restored != null &&
                    restored.serverName == matrixServerName &&
                    restored.userId == "@$expectedSub:$matrixServerName"
                ) {
                    synchronized(stateLock) {
                        cachedSession = restored
                        cachedHomeserverOrigin = restored.homeserverOrigin
                        currentOwnUserId = restored.userId
                    }
                    strategy.onSessionEstablished?.invoke(restored)
                    restored.homeserverOrigin to restored.accessToken
                } else {
                    val discovered = roomClient.discoverHomeserverOrigin(organisationSlug, matrixDomain)
                    val authenticated = roomClient.authenticateWithSso(
                        homeserverOrigin = discovered,
                        serverName = matrixServerName,
                        deviceId = strategy.vaultDeviceId,
                        expectedSubject = expectedSub,
                        ssoAuthorizer = strategy.ssoAuthorizer,
                    )
                    keepSignInOrLogOut(strategy, authenticated)
                    synchronized(stateLock) {
                        cachedSession = authenticated
                        cachedHomeserverOrigin = authenticated.homeserverOrigin
                        currentOwnUserId = authenticated.userId
                    }
                    strategy.onSessionEstablished?.invoke(authenticated)
                    authenticated.homeserverOrigin to authenticated.accessToken
                }
            }
        }
    }

    /**
     * Exchange mode: the session this transport holds, unless its homeserver ended the member's access (here,
     * in a sibling or in an earlier process) or Matrix refused it to a sibling; otherwise one established on
     * the tenant's homeserver. The access is checked on the held session's own homeserver: before the tenant
     * is known, the organisation slug's homeserver is never checked in its place.
     */
    private fun exchangedContext(
        strategy: AuthStrategy.SsoVault,
        mode: MatrixExchangeMode,
        inMem: PersistedMatrixSession?,
    ): Pair<String, String> {
        if (inMem != null) {
            // A session restored without the tenant read still answers to the tenant last resolved.
            rememberedGuard(mode)?.let { checkAccount(it) }
            val account = mode.accountFor(inMem.serverName)
            checkAccount(account)
            val binding = resolvedBinding(mode)
            if (binding == null || "${binding.serverSlug}.$matrixDomain" == inMem.serverName) {
                val due = binding?.renewalDue?.invoke(inMem) == true
                if (!account.isRefused(inMem.accessToken) && !due) return inMem.homeserverOrigin to inMem.accessToken
            }
            synchronized(stateLock) { if (cachedSession === inMem) cachedSession = null }
        }
        return establishExchanged(strategy, mode, refused = inMem).session.let { it.homeserverOrigin to it.accessToken }
    }

    /**
     * Exchange mode: the last check before a request with [token] is sent, run inside the Matrix client's lock
     * (a `/sync` queued behind another one runs it once it gets the lock). The request is not sent once the
     * token's homeserver ended the member's access, or once the token was refused or replaced meanwhile.
     */
    private fun dispatchGuard(token: String): (() -> Unit)? {
        val mode = (authStrategy as? AuthStrategy.SsoVault)?.exchange ?: return null
        val server = synchronized(stateLock) { cachedSession?.takeIf { it.accessToken == token }?.serverName } ?: matrixServerName
        return {
            rememberedGuard(mode)?.let { checkAccount(it) }
            val account = mode.accountFor(server)
            checkAccount(account)
            val current = synchronized(stateLock) { cachedSession }
            if (account.isRefused(token) || current?.accessToken != token) throw MatrixClientException(MatrixClientError.UNAUTHORIZED)
        }
    }

    private fun <T> withAuthenticatedRetry(
        syncFence: SessionFence? = null,
        block: (String, String, SessionFence?, (() -> Unit)?) -> T,
    ): T {
        val (origin, token) = resolveAuthenticatedContext()
        return try {
            block(origin, token, syncFence, dispatchGuard(token))
        } catch (err: MatrixClientException) {
            val strategy = authStrategy as? AuthStrategy.SsoVault ?: throw err
            val current = synchronized(stateLock) { cachedSession }
            if (err.reason != MatrixClientError.UNAUTHORIZED || current == null) {
                throw err
            }
            if (strategy.exchange != null) {
                if (current.accessToken != token) {
                    // Another transport already replaced the session this request held: it is used as it is,
                    // with no refresh, and still checked at dispatch.
                    return block(current.homeserverOrigin, current.accessToken, syncFence, dispatchGuard(current.accessToken))
                }
                val recovered = recoverExchanged(strategy, strategy.exchange, current)
                // A silent recovery keeps the caller's fence; only the interactive sign-in outlives it.
                return block(recovered.session.homeserverOrigin, recovered.session.accessToken,
                    if (recovered.interactive) null else syncFence, dispatchGuard(recovered.session.accessToken))
            }
            return recoverLegacy(strategy, current, syncFence, block)
        }
    }

    /** One switch-off `/refresh` of a stored row's refresh token, as every transport waiting on it sees its end. */
    private class LegacyRefreshFlight {
        val done = java.util.concurrent.CountDownLatch(1)
        /** The session the row holds once it ended: the rotation kept, or a sibling's newer sign-in. */
        @Volatile var kept: PersistedMatrixSession? = null
        /** Matrix answered or refused the refresh token: no transport ever submits it again. */
        @Volatile var spent = false
        /** Neither (nothing reached Matrix, or the answer never came): what a waiter reports, sending nothing. */
        @Volatile var failure: MatrixClientError? = null
    }

    /** What [keepLegacyRotation] found in the row. */
    private sealed interface RotationKept {
        data object Saved : RotationKept
        data object Refused : RotationKept
        /** The row no longer holds the refreshed session (a sibling's newer sign-in, or none): left as it is. */
        class Replaced(val stored: PersistedMatrixSession?) : RotationKept
    }

    /**
     * Without exchange mode, Matrix refused [current]. Its refresh token is submitted once for every transport of
     * the process: the first to get here owns the `/refresh` (and the save of its rotation); a sibling that gets
     * here for the same row and token meanwhile waits for that outcome and adopts it, or signs in again once the
     * token is spent. No logout runs while the `/refresh` is still owned.
     */
    private fun <T> recoverLegacy(
        strategy: AuthStrategy.SsoVault,
        current: PersistedMatrixSession,
        syncFence: SessionFence?,
        block: (String, String, SessionFence?, (() -> Unit)?) -> T,
    ): T {
        val expectedSub = strategy.expectedSubjectProvider()
        var flight: LegacyRefreshFlight? = null
        var flightKey: String? = null
        var refreshToken: String? = null
        while (true) {
            // The flight is looked up by the held refresh token, spent or not: a sibling's flight still in the air
            // for it is joined even once Matrix answered it, so its saved rotation is adopted here as well.
            val rawRefresh = current.refreshToken ?: break
            val key = legacyFlightKey(strategy, rawRefresh)
            var mine = false
            var stored: PersistedMatrixSession? = null
            val existing = synchronized(legacyRefreshFlights) {
                legacyRefreshFlights[key]?.let { return@synchronized it }
                // No flight in the air: one that ended already saved its outcome (its entry goes only after the
                // save), so the row is read here before anything is sent.
                stored = storedLegacyRow(strategy)
                if (legacyRefreshIsUnsendable(current, rawRefresh, stored)) return@synchronized null
                LegacyRefreshFlight().also { legacyRefreshFlights[key] = it; mine = true }
            }
            if (existing == null) {
                val replacement = stored?.takeIf { usableLegacyReplacement(current, rawRefresh, it, expectedSub) }
                synchronized(stateLock) { refusedLegacyTokens += current.accessToken }
                // Spent with nothing kept in its place: the member signs in again.
                if (replacement == null) break
                adoptLegacy(strategy, withoutSpentRefresh(replacement), syncFence)
                return block(replacement.homeserverOrigin, replacement.accessToken, syncFence, null)
            }
            if (mine) { flight = existing; flightKey = key; refreshToken = rawRefresh; break }
            awaitLegacyFlight(existing, syncFence)
            // The wait may have ended with the sibling's outcome as this transport's own fence closed.
            checkLegacyFences(syncFence)
            existing.kept?.takeIf { it.serverName == current.serverName && it.userId == current.userId }?.let { kept ->
                synchronized(stateLock) { refusedLegacyTokens += current.accessToken }
                adoptLegacy(strategy, kept, syncFence)
                return block(kept.homeserverOrigin, kept.accessToken, syncFence, null)
            }
            if (!existing.spent) throw MatrixClientException(existing.failure ?: MatrixClientError.TRANSPORT)
            // Spent by the sibling: this transport never sends it; the next turn finds it unsendable.
            synchronized(stateLock) { refusedLegacyTokens += current.accessToken }
        }

        var kept: PersistedMatrixSession? = null
        if (refreshToken != null) {
            val owner = checkNotNull(flight)
            // Rotations that cannot be kept: logged out once the flight is over, so no sibling waits on a logout.
            val owedLogouts = ArrayList<String>()
            try {
                kept = refreshLegacy(strategy, current, refreshToken, expectedSub, owner, owedLogouts)
                owner.kept = kept
            } catch (error: Exception) {
                if (!owner.spent) owner.failure = (error as? MatrixClientException)?.reason ?: MatrixClientError.SERVICE_UNAVAILABLE
                throw error
            } finally {
                synchronized(legacyRefreshFlights) { if (legacyRefreshFlights[flightKey] === owner) legacyRefreshFlights.remove(flightKey) }
                owner.done.countDown()
                for (access in owedLogouts) runCatching { roomClient.logout(current.homeserverOrigin, access) }
            }
        }
        if (kept != null) {
            adoptLegacy(strategy, kept, syncFence)
            return block(kept.homeserverOrigin, kept.accessToken, syncFence, null)
        }
        // No refresh token left, or Matrix refused it: the member signs in again.
        val authenticated = roomClient.authenticateWithSso(
            homeserverOrigin = current.homeserverOrigin,
            serverName = matrixServerName,
            deviceId = strategy.vaultDeviceId,
            expectedSubject = expectedSub,
            ssoAuthorizer = strategy.ssoAuthorizer,
        )
        keepSignInOrLogOut(strategy, authenticated)
        // A fresh sign-in belongs to no sync cycle: only this transport's fence gates its adoption.
        adoptLegacy(strategy, authenticated, null)
        return block(authenticated.homeserverOrigin, authenticated.accessToken, null, null)
    }

    /**
     * The owned `/refresh` of [current]'s [refreshToken]. Returns the session the row now holds (the rotation, or a
     * sibling's newer sign-in that replaced it meanwhile), or null when Matrix refused the token (a sign-in follows).
     * A rotation that cannot be kept, or arrives as the fence closes, is put in [owedLogouts] and never stored.
     */
    private fun refreshLegacy(
        strategy: AuthStrategy.SsoVault,
        current: PersistedMatrixSession,
        refreshToken: String,
        expectedSub: String,
        flight: LegacyRefreshFlight,
        owedLogouts: MutableList<String>,
    ): PersistedMatrixSession? {
        var answered = false
        val (newAccess, newRefresh) = try {
            roomClient.refreshSession(current.homeserverOrigin, refreshToken, discardRotation = { owedLogouts += it }) {
                // Matrix answered: the single-use refresh token is spent from now on, whatever the body is. The
                // refusal is published (here and to every sibling transport) and the stored row loses the token
                // before anything else runs, the logout of an unusable rotation included: a channel reopened
                // while that logout is blocked never reads the spent token back and sends it again.
                answered = true
                flight.spent = true
                spendLegacyRefresh(strategy, current)
            }
        } catch (refreshErr: MatrixClientException) {
            // Answered but unusable: the held session and the stored row already lost the token, and the next `401`
            // signs in again instead.
            if (answered) throw refreshErr
            if (refreshErr.reason != MatrixClientError.UNAUTHORIZED && refreshErr.reason != MatrixClientError.FORBIDDEN) {
                throw refreshErr
            }
            flight.spent = true
            return null
        }
        val rotation = PersistedMatrixSession(
            homeserverOrigin = current.homeserverOrigin,
            serverName = current.serverName,
            userId = current.userId,
            deviceId = current.deviceId,
            accessToken = newAccess,
            refreshToken = newRefresh ?: refreshToken,
        )
        // The member left as the rotation arrived: it is logged out, and never stored.
        if (roomClient.isFenceInvalidated) {
            owedLogouts += newAccess
            throw MatrixClientException(MatrixClientError.SIGNED_OUT)
        }
        val outcome = try {
            keepLegacyRotation(strategy, current, rotation)
        } catch (error: Exception) {
            owedLogouts += newAccess
            runCatching { stripSpentLegacyRefresh(strategy, current) }
            throw error
        }
        when (outcome) {
            RotationKept.Saved -> if (roomClient.isFenceInvalidated) {
                // Stored as the member left: logged out, and its refresh token never sent.
                owedLogouts += newAccess
                spendLegacyRefresh(strategy, rotation)
                throw MatrixClientException(MatrixClientError.SIGNED_OUT)
            }
            RotationKept.Refused -> {
                owedLogouts += newAccess
                runCatching { stripSpentLegacyRefresh(strategy, current) }
                throw MatrixClientException(MatrixClientError.SIGNED_OUT)
            }
            is RotationKept.Replaced -> {
                // A sibling's newer sign-in (or none) holds the row: never overwritten; the rotation is logged out.
                owedLogouts += newAccess
                val sibling = outcome.stored?.takeIf {
                    it.serverName == matrixServerName && it.userId == "@$expectedSub:$matrixServerName" &&
                        synchronized(stateLock) { it.accessToken !in refusedLegacyTokens }
                } ?: throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                return withoutSpentRefresh(sibling)
            }
        }
        return rotation
    }

    /** Waits, with no lock held, for a sibling's `/refresh` of the same row; either fence ends the wait. */
    private fun awaitLegacyFlight(flight: LegacyRefreshFlight, syncFence: SessionFence?) {
        try {
            while (!flight.done.await(50, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                checkLegacyFences(syncFence)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw MatrixClientException(MatrixClientError.SIGNED_OUT)
        }
    }

    /** The transport's own fence and the sync cycle's: a closed one adopts nothing and reports nothing. */
    private fun checkLegacyFences(syncFence: SessionFence?) {
        if (roomClient.isFenceInvalidated || syncFence?.isInvalidated == true) {
            throw MatrixClientException(MatrixClientError.SIGNED_OUT)
        }
    }

    /** The switch-off vault row as it is now; null when there is none or it cannot be read. */
    private fun storedLegacyRow(strategy: AuthStrategy.SsoVault): PersistedMatrixSession? = runCatching {
        strategy.loadVault(strategy.organisationId, strategy.vaultDeviceId)?.let(PersistedMatrixSession::decodeVaultBytes)
    }.getOrNull()

    /**
     * Whether [current]'s [rawRefresh] must not be sent, with no flight in the air for it: it was spent (here, or by
     * a sibling transport), or the row no longer holds [current]'s exact access and refresh tokens, whatever holds
     * it now (a usable replacement is adopted by the caller; a refused one means a sign-in). A row that cannot be
     * read leaves only what this process knows.
     */
    private fun legacyRefreshIsUnsendable(
        current: PersistedMatrixSession,
        rawRefresh: String,
        stored: PersistedMatrixSession?,
    ): Boolean {
        if (withoutSpentRefresh(current).refreshToken == null) return true
        if (stored == null) return false
        return stored.refreshToken != rawRefresh || stored.accessToken != current.accessToken
    }

    /** [stored] replaced [current] in the row for the same member, without its refresh token, and is not refused. */
    private fun usableLegacyReplacement(
        current: PersistedMatrixSession,
        rawRefresh: String,
        stored: PersistedMatrixSession,
        expectedSub: String,
    ): Boolean =
        stored.accessToken != current.accessToken && stored.refreshToken != rawRefresh &&
            stored.serverName == current.serverName && stored.userId == current.userId &&
            stored.serverName == matrixServerName && stored.userId == "@$expectedSub:$matrixServerName" &&
            synchronized(stateLock) { stored.accessToken !in refusedLegacyTokens } &&
            (authStrategy as? AuthStrategy.SsoVault)?.spentRefreshTokens?.isSpent(stored.accessToken) != true

    /**
     * Caches and publishes [session] only while this transport's fence and [syncFence] are active, holding their
     * locks (then [stateLock]): a sign-out racing it either waits until the session is published, or the adoption
     * throws `SIGNED_OUT` with nothing cached or published.
     */
    private fun adoptLegacy(
        strategy: AuthStrategy.SsoVault,
        session: PersistedMatrixSession,
        syncFence: SessionFence?,
    ) {
        roomClient.runIfFenceActive(syncFence) {
            synchronized(stateLock) {
                cachedSession = session
                cachedHomeserverOrigin = session.homeserverOrigin
                currentOwnUserId = session.userId
            }
            strategy.onSessionEstablished?.invoke(session)
        }
    }

    /**
     * Without exchange mode, stores a fresh sign-in; one that cannot be kept (refused, or the save throws) is
     * logged out before the failure surfaces, so no session is left live on Matrix.
     */
    private fun keepSignInOrLogOut(strategy: AuthStrategy.SsoVault, authenticated: PersistedMatrixSession) {
        val saved = try {
            saveLegacyVault(strategy, authenticated)
        } catch (error: Exception) {
            runCatching { roomClient.logout(authenticated.homeserverOrigin, authenticated.accessToken) }
            throw error
        }
        if (!saved) {
            runCatching { roomClient.logout(authenticated.homeserverOrigin, authenticated.accessToken) }
            throw MatrixClientException(MatrixClientError.SIGNED_OUT)
        }
    }

    /**
     * Without exchange mode, Matrix answered [current]'s `/refresh`: its single-use refresh token is spent. Recorded
     * here and for every sibling transport (under [stateLock]), the held session dropped, then the stored row
     * stripped of the token, all before the caller does anything else with the answer.
     */
    private fun spendLegacyRefresh(strategy: AuthStrategy.SsoVault, current: PersistedMatrixSession) {
        synchronized(stateLock) {
            refusedLegacyTokens += current.accessToken
            strategy.spentRefreshTokens?.markSpent(current.accessToken)
            if (cachedSession === current) cachedSession = null
        }
        runCatching { stripSpentLegacyRefresh(strategy, current) }
    }

    /**
     * Without exchange mode, stores [session] as the vault's row, under the process's [fallbackVaultLock]: a
     * sibling's load and compare-and-save ([stripSpentLegacyRefresh], [keepLegacyRotation]) never interleaves with
     * it (and never writes an older row over this one). Never held across a network call.
     */
    private fun saveLegacyVault(strategy: AuthStrategy.SsoVault, session: PersistedMatrixSession): Boolean {
        val bytes = session.encodeVaultBytes()
        return synchronized(fallbackVaultLock) { strategy.saveVault(strategy.organisationId, strategy.vaultDeviceId, bytes) }
    }

    /**
     * Stores [rotation] only while the row still holds [refreshed], the session whose refresh token rotated: a
     * sibling's newer sign-in stored meanwhile, or a row removed, is never overwritten. Compared and saved under
     * [fallbackVaultLock], where every switch-off save runs.
     */
    private fun keepLegacyRotation(
        strategy: AuthStrategy.SsoVault,
        refreshed: PersistedMatrixSession,
        rotation: PersistedMatrixSession,
    ): RotationKept = synchronized(fallbackVaultLock) {
        val stored = strategy.loadVault(strategy.organisationId, strategy.vaultDeviceId)
            ?.let { runCatching { PersistedMatrixSession.decodeVaultBytes(it) }.getOrNull() }
        when {
            stored?.accessToken != refreshed.accessToken -> RotationKept.Replaced(stored)
            strategy.saveVault(strategy.organisationId, strategy.vaultDeviceId, rotation.encodeVaultBytes()) -> RotationKept.Saved
            else -> RotationKept.Refused
        }
    }

    /**
     * Drops [spent]'s refresh token from the stored row, only while that row is still [spent]'s session: a row a
     * later sign-in or rotation stored is never touched. The app's hook runs it under the vault lock and the realm
     * session's fence; without one, a load and compare-and-save stands in, serialised with every transport's
     * switch-off save by [fallbackVaultLock] (one per process, as the vault is), with no network call under it.
     */
    private fun stripSpentLegacyRefresh(strategy: AuthStrategy.SsoVault, spent: PersistedMatrixSession): Boolean {
        strategy.stripSpentRefreshToken?.let { return it(strategy.organisationId, strategy.vaultDeviceId, spent.accessToken) }
        return synchronized(fallbackVaultLock) {
            val stored = strategy.loadVault(strategy.organisationId, strategy.vaultDeviceId)
                ?.let(PersistedMatrixSession::decodeVaultBytes)
            if (stored?.accessToken != spent.accessToken || stored.refreshToken == null) true
            else strategy.saveVault(strategy.organisationId, strategy.vaultDeviceId, stored.copy(refreshToken = null).encodeVaultBytes())
        }
    }

    private companion object {
        /** Serialises the switch-off vault row's saves, compare-and-saves and stand-in strip, across every transport. */
        val fallbackVaultLock = Any()

        /** The process's switch-off `/refresh` calls in flight, by vault row and refresh token (digested). */
        val legacyRefreshFlights = HashMap<String, LegacyRefreshFlight>()

        fun legacyFlightKey(strategy: AuthStrategy.SsoVault, refreshToken: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest("${strategy.organisationId}\n${strategy.vaultDeviceId}\n$refreshToken".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }

    override fun <T> asMemberAction(block: () -> T): T {
        val previous = memberAction.get()
        memberAction.set(true)
        try { return block() } finally { if (previous == null) memberAction.remove() else memberAction.set(previous) }
    }

    private fun isMemberAction(): Boolean = memberAction.get() == true

    /** Renews only an existing session for the tenant Core currently resolves. */
    fun maintainSession() {
        val strategy = authStrategy as? AuthStrategy.SsoVault ?: return
        val mode = strategy.exchange ?: return
        establishExchanged(strategy, mode, refused = null, existingOnly = true)
    }

    /** Opens the workspace message stream without a browser. */
    fun syncWorkspace(revalidateTenant: Boolean = false): String {
        val mode = (authStrategy as? AuthStrategy.SsoVault)?.exchange ?: throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        if (revalidateTenant) resolvedBinding(mode, revalidate = true)
        return withAuthenticatedRetry { origin, token, _, guard -> roomClient.syncWorkspace(origin, token, guard) }
    }

    /**
     * Keeps the validated binding for ordinary requests. Foreground reuse and due renewal read Core again
     * and discard the earlier exchange URL even if Core is unavailable.
     */
    private fun resolvedBinding(mode: MatrixExchangeMode, revalidate: Boolean = false): MatrixExchangeBinding? {
        val known = exchangeBinding
        if (!revalidate && known != null && (known.exchange != null || !isMemberAction())) return known
        if (revalidate) synchronized(stateLock) { exchangeBinding = null }
        return mode.resolve()?.also { binding ->
            // Keep the tenant before using it. A later offline read can still guard against ended access.
            val kept = try { mode.rememberTenant(binding.serverSlug) } catch (_: MatrixExchangeStorageException) {
                throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
            }
            if (!kept) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
            synchronized(stateLock) {
                organisationSlug = binding.serverSlug
                matrixServerName = "${binding.serverSlug}.$matrixDomain"
                exchangeBinding = binding
            }
        } ?: known.takeUnless { revalidate }
    }

    private class Established(val session: PersistedMatrixSession, val interactive: Boolean)

    /** The process's shared state of the homeserver this transport is on now. */
    private fun account(mode: MatrixExchangeMode): MatrixExchangeAccount = mode.accountFor(matrixServerName)

    /** Once the account's access ended, this transport forgets its session and sends nothing. */
    private fun checkAccess(mode: MatrixExchangeMode) = checkAccount(account(mode))

    private fun checkAccount(account: MatrixExchangeAccount) {
        try {
            account.checkNotEnded()
        } catch (error: MatrixClientException) {
            if (error.reason == MatrixClientError.ACCESS_ENDED) synchronized(stateLock) { cachedSession = null }
            throw error
        }
    }

    /**
     * Core's tenant read failed: the tenant this organisation resolved to before (in this process or an
     * earlier one) still decides. Its account, with its server name; null when none was kept.
     */
    private fun rememberedTenant(mode: MatrixExchangeMode): Pair<String, MatrixExchangeAccount>? {
        val slug = try { mode.rememberedTenant() } catch (_: MatrixExchangeStorageException) {
            throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
        } ?: return null
        val server = "$slug.$matrixDomain"
        return server to mode.accountFor(server)
    }

    /**
     * Without the tenant read (the session came from the fallback), the account of the tenant this organisation
     * last resolved to: its end stops this transport's session too. Null once the tenant is read, or where none
     * was kept. @throws MatrixClientException [MatrixClientError.SERVICE_UNAVAILABLE] when it cannot be read.
     */
    private fun rememberedGuard(mode: MatrixExchangeMode): MatrixExchangeAccount? =
        if (exchangeBinding != null) null else rememberedTenant(mode)?.second

    /** Runs [block] under the locks of [accounts] (by server name), always taken in server-name order. */
    private fun <T> withAccountLocks(accounts: List<Pair<String, MatrixExchangeAccount>>, block: () -> T): T {
        val ordered = accounts.sortedBy { it.first }.map { it.second }.distinct()
        fun locked(index: Int): T = if (index == ordered.size) block() else ordered[index].lock.withLock { locked(index + 1) }
        return locked(0)
    }

    /** Runs [block] holding [mode]'s tenant-publication read lock: no tenant is remembered or cleared meanwhile. */
    private fun <T> withPublishedTenants(mode: MatrixExchangeMode, block: () -> T): T {
        // Never `lock?.withLock(block) ?: block()`: a block that returns null would run a second time, unlocked.
        val readLock = mode.tenantPublishReadLock
        return if (readLock != null) readLock.withLock(block) else block()
    }

    /**
     * Runs [block] holding the lock of every account [resolveGuards] names, read again under those locks: when a
     * tenant was remembered (or forgotten) between the read and the locks, they are released and taken again, in
     * server-name order, until the set read under them is the set held. [block] gets that set. With [published],
     * [block] also runs under the tenant-publication read lock taken for that comparison, so no tenant is
     * remembered or cleared until it returns: only for short sections, never across a network call.
     */
    private fun <T> withLiveAccountLocks(
        mode: MatrixExchangeMode,
        resolveGuards: () -> List<Pair<String, MatrixExchangeAccount>>,
        published: Boolean = true,
        block: (List<Pair<String, MatrixExchangeAccount>>) -> T,
    ): T {
        fun read() = resolveGuards().distinctBy { it.first }.sortedBy { it.first }
        fun matches(locked: List<Pair<String, MatrixExchangeAccount>>) = read().map { it.first } == locked.map { it.first }
        while (true) {
            val locked = read()
            var stable = false
            val result = withAccountLocks(locked) {
                if (published) withPublishedTenants(mode) { if (matches(locked)) { stable = true; block(locked) } else null }
                else if (!withPublishedTenants(mode) { matches(locked) }) null
                else { stable = true; block(locked) }
            }
            @Suppress("UNCHECKED_CAST")
            if (stable) return result as T
        }
    }

    /**
     * A session for the tenant's homeserver, by the exchange where Core advertises it. [refused] is the stored
     * session Matrix just refused (its refresh too): it is never restored or sent again, by any transport.
     * Each exchange step runs under the account's lock, re-reading the vault first (another transport may have
     * stored a session meanwhile); a back-off wait runs with the lock released.
     */
    private fun establishExchanged(
        strategy: AuthStrategy.SsoVault,
        mode: MatrixExchangeMode,
        refused: PersistedMatrixSession?,
    ): Established = checkNotNull(establishExchanged(strategy, mode, refused, existingOnly = false))

    private fun establishExchanged(
        strategy: AuthStrategy.SsoVault,
        mode: MatrixExchangeMode,
        refused: PersistedMatrixSession?,
        existingOnly: Boolean,
    ): Established? {
        var established: Established? = null
        try {
            established = resolveExchangedSession(strategy, mode, refused, existingOnly)
            return established
        } finally {
            // A later poll must read Core again before sending another identity token.
            if (established == null) synchronized(stateLock) {
                if (exchangeBinding?.exchange != null) exchangeBinding = null
            }
        }
    }

    private fun resolveExchangedSession(
        strategy: AuthStrategy.SsoVault,
        mode: MatrixExchangeMode,
        refused: PersistedMatrixSession?,
        existingOnly: Boolean,
    ): Established? {
        val expectedSub = strategy.expectedSubjectProvider()
        val reason = if (refused == null) MatrixExchangeReason.NO_SESSION else MatrixExchangeReason.REFRESH_REFUSED
        var retryRevalidate = false
        while (true) {
            val binding = resolvedBinding(mode, revalidate = exchangeBinding == null || refused != null || retryRevalidate)
            val exchange = binding?.exchange
            if (binding == null || exchange == null) {
                return if (existingOnly) null else gatedFallback(strategy, mode, expectedSub, binding, refused)
            }
            checkAccess(mode)
            if (exchangeFallbackPending) {
                // No new token is sent on a poll; the member's action opens the fallback, or tries again where it cannot.
                if (existingOnly) return null
                if (!isMemberAction() || mode.fallbackAvailable()) return gatedFallback(strategy, mode, expectedSub, binding, refused)
                exchangeFallbackPending = false
            }
            val account = account(mode)
            // An issued session that could not be sealed: logged out once the account's lock is released.
            var owedLogout: PersistedMatrixSession? = null
            // Issued tokens the exchange could not hand over (contract failures, a member who left): the same.
            val exchangeLogouts = ArrayList<() -> Unit>()
            val step: Any? = try { account.lock.withLock {
                account.checkNotEnded()
                val existing = usable(binding.loadVault, expectedSub, account, refused)
                if (existing == null && existingOnly) return@withLock null
                existing?.takeUnless(binding.renewalDue)?.let { return@withLock it }
                when (val outcome = exchange(reason, { account.markEndedNow() }, exchangeLogouts)) {
                    is MatrixExchangeOutcome.Issued -> outcome.session.also { issued ->
                        owedLogout = issued
                        persistIssued(binding, issued)
                        owedLogout = null
                    }
                    is MatrixExchangeOutcome.Wait -> outcome
                    MatrixExchangeOutcome.Unavailable -> { exchangeFallbackPending = true; null }
                    MatrixExchangeOutcome.RequestRejected -> throw MatrixClientException(MatrixClientError.MESSAGES_UNAVAILABLE)
                    // The endpoint's recorded state is unreadable: nothing was sent, and no fallback opens over it.
                    MatrixExchangeOutcome.StorageUnavailable -> throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                    MatrixExchangeOutcome.AccessEnded -> {
                        synchronized(stateLock) { cachedSession = null }
                        account.endAccess(binding.endAccess)
                        throw MatrixClientException(MatrixClientError.ACCESS_ENDED)
                    }
                    MatrixExchangeOutcome.IdentityUnavailable, MatrixExchangeOutcome.RateLimited, is MatrixExchangeOutcome.Deferred ->
                        throw MatrixClientException(MatrixClientError.TRY_LATER)
                    is MatrixExchangeOutcome.Transport -> throw MatrixClientException(MatrixClientError.TRANSPORT, outcome.reason)
                }
            } } finally {
                owedLogout?.let { issued -> runCatching { binding.logout(issued) } }
                for (logout in exchangeLogouts) runCatching { logout() }
            }
            when (step) {
                is PersistedMatrixSession -> return Established(adopt(strategy, step), interactive = false)
                is MatrixExchangeOutcome.Wait -> {
                    binding.pause(step.millis)
                    retryRevalidate = true
                }
                else -> return if (existingOnly) null else gatedFallback(strategy, mode, expectedSub, binding, refused)
            }
        }
    }

    /**
     * A stored session of this transport's homeserver and member, or null. A vault that cannot be read
     * surfaces as [MatrixClientError.SERVICE_UNAVAILABLE], never as an empty slot.
     */
    private fun restored(load: () -> ByteArray?, expectedSub: String): PersistedMatrixSession? {
        val bytes = load() ?: return null
        return runCatching { PersistedMatrixSession.decodeVaultBytes(bytes) }.getOrNull()
            ?.takeIf { it.serverName == matrixServerName && it.userId == "@$expectedSub:$matrixServerName" }
    }

    /** [restored], unless Matrix already refused it: [refused] here, or any transport on [account]. */
    private fun usable(load: () -> ByteArray?, expectedSub: String, account: MatrixExchangeAccount,
        refused: PersistedMatrixSession?): PersistedMatrixSession? {
        // An ended account is never restored, whichever process or transport saw it end.
        checkAccount(account)
        return restored(load, expectedSub)?.takeIf { stored ->
            stored.accessToken != refused?.accessToken && !account.isRefused(stored.accessToken)
        }
    }

    /**
     * Seals an issued session; one that cannot be kept, or arrives after the member left, throws. Its caller logs
     * it out, once the account's lock is released (a logout is a network call).
     */
    private fun persistIssued(binding: MatrixExchangeBinding, session: PersistedMatrixSession) {
        val saved = !roomClient.isFenceInvalidated && binding.saveExchangedVault(session.encodeVaultBytes())
        if (!saved || roomClient.isFenceInvalidated) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
    }

    private val readinessRecovery = java.util.concurrent.atomic.AtomicBoolean()

    private fun adopt(strategy: AuthStrategy.SsoVault, session: PersistedMatrixSession): PersistedMatrixSession {
        try { strategy.onSessionEstablished?.invoke(session) }
        catch (error: MatrixClientException) {
            val mode = strategy.exchange
            if (error.reason != MatrixClientError.UNAUTHORIZED || mode == null || !readinessRecovery.compareAndSet(false, true)) throw error
            try { return recoverExchanged(strategy, mode, session).session }
            finally { readinessRecovery.set(false) }
        }
        synchronized(stateLock) {
            cachedSession = session
            cachedHomeserverOrigin = session.homeserverOrigin
            currentOwnUserId = session.userId
        }
        exchangeFallbackPending = false
        return session
    }

    /**
     * The interactive SSO path, only where the device can receive its callback and only as the member's
     * own action. [binding] is the tenant's homeserver: a stored session there (other than [refused]) is used
     * as is. Without it (Core could not be read), nothing of today's homeserver is restored, synced or signed
     * in to unless both gates pass.
     */
    private fun gatedFallback(
        strategy: AuthStrategy.SsoVault,
        mode: MatrixExchangeMode,
        expectedSub: String,
        binding: MatrixExchangeBinding?,
        refused: PersistedMatrixSession?,
    ): Established {
        // Without the tenant read, the tenant this organisation resolved to before ends this path too, at every
        // step: an end recorded for it meanwhile (a sibling's `403`) stops the sign-in on today's homeserver. It
        // is read again at each step, so a tenant remembered (or ended) while the browser was open still counts.
        val serverName = matrixServerName
        val account = mode.accountFor(serverName)
        fun guards(): List<Pair<String, MatrixExchangeAccount>> =
            listOfNotNull(if (binding == null) rememberedTenant(mode) else null, serverName to account)
        /** The accounts the last [checkAll] read: the main thread checks these without reading anything. */
        val lastGuarded = java.util.concurrent.atomic.AtomicReference(listOf(serverName to account))
        fun checkAll() { guards().also { lastGuarded.set(it) }.forEach { checkAccount(it.second) } }
        checkAll()
        val load = binding?.loadVault ?: { strategy.loadVault(strategy.organisationId, strategy.vaultDeviceId) }
        if (binding != null) usable(load, expectedSub, account, refused)?.let { return Established(adopt(strategy, it), false) }
        if (!mode.fallbackAvailable()) throw MatrixClientException(MatrixClientError.MESSAGES_UNAVAILABLE)
        if (!isMemberAction()) throw MatrixClientException(MatrixClientError.OPEN_MESSAGES_REQUIRED)
        if (binding == null) usable(load, expectedSub, account, refused)?.let {
            checkAll()
            return Established(adopt(strategy, it), false)
        }
        // Discovery takes time, and so does the browser: a sibling's `403` meanwhile stops both.
        checkAll()
        val discovered = roomClient.discoverHomeserverOrigin(organisationSlug, matrixDomain)
        checkAll()
        val authenticated = roomClient.authenticateWithSso(
            homeserverOrigin = discovered,
            serverName = serverName,
            deviceId = strategy.vaultDeviceId,
            expectedSubject = expectedSub,
            ssoAuthorizer = object : MatrixSsoAuthorizer {
                override fun authorize(request: MatrixSsoRedirectRequest): MatrixSsoTokenGrant = authorize(request) {}

                override fun authorize(request: MatrixSsoRedirectRequest, beforePresent: () -> Unit): MatrixSsoTokenGrant {
                    checkAll()
                    // The browser is shown later, on the main thread: an end recorded while it was queued there
                    // still stops it, with a check that never blocks that thread.
                    return strategy.ssoAuthorizer.authorize(request) {
                        lastGuarded.get().forEach { it.second.checkNotEndedNow() }
                        // A tenant remembered (and ended) after the last check, seen without reading or locking.
                        mode.rememberedTenantNow()?.checkNotEndedNow()
                        beforePresent()
                    }
                }
            },
            // The browser was open for a while: an end recorded meanwhile stops the login token's redemption.
            beforeLogin = { checkAll() },
        )
        val bytes = authenticated.encodeVaultBytes()
        val saved = try {
            withLiveAccountLocks(mode, ::guards) { locked ->
                // The access may have ended while the browser was open: the new session is not kept then. Every
                // account checked here is locked, a tenant remembered meanwhile included, so none ends mid-seal, and
                // no other tenant is remembered until the seal is committed.
                locked.none { it.second.isAccessEnded } &&
                    (if (binding != null) binding.saveVault(bytes) else strategy.saveVault(strategy.organisationId, strategy.vaultDeviceId, bytes))
            }
        } catch (error: Exception) {
            runCatching { roomClient.logout(authenticated.homeserverOrigin, authenticated.accessToken) }
            throw error
        }
        if (!saved) {
            runCatching { roomClient.logout(authenticated.homeserverOrigin, authenticated.accessToken) }
            checkAll()
            throw MatrixClientException(MatrixClientError.SIGNED_OUT)
        }
        return Established(adopt(strategy, authenticated), interactive = true)
    }

    /**
     * Matrix refused [current]. Under the locks of every account that ends it: a session another transport stored
     * meanwhile (a rotation, a new exchange) is used with no `/refresh`; otherwise [current] is recorded as refused
     * first (in memory and on disk) and only then is its single-use refresh token spent, once, so no restart,
     * sibling or later process ever sends it again, whatever happens to the answer or to the seal. A refusal that
     * cannot be written fails closed with nothing sent. The rotation is sealed under the same locks, re-taken when
     * a tenant was remembered while `/refresh` was in flight. When Matrix refuses the refresh too (or there is
     * none), a silent re-exchange follows. Without the tenant read (the session came from the fallback), the
     * tenant this organisation last resolved to ends it too: read again before the refresh and before the seal.
     */
    private fun recoverExchanged(
        strategy: AuthStrategy.SsoVault,
        mode: MatrixExchangeMode,
        current: PersistedMatrixSession,
    ): Established {
        val expectedSub = strategy.expectedSubjectProvider()
        val account = mode.accountFor(current.serverName)
        val binding = exchangeBinding
        val load = binding?.loadVault ?: { strategy.loadVault(strategy.organisationId, strategy.vaultDeviceId) }
        val save: (ByteArray) -> Boolean = { bytes ->
            if (binding != null) binding.saveVault(bytes) else strategy.saveVault(strategy.organisationId, strategy.vaultDeviceId, bytes)
        }
        /** The remembered tenant's account, read live; null once the tenant is read or where none was kept. */
        fun remembered(): Pair<String, MatrixExchangeAccount>? = if (binding == null) rememberedTenant(mode) else null
        fun guards(): List<Pair<String, MatrixExchangeAccount>> = listOfNotNull(remembered(), current.serverName to account)
        /**
         * Every account of [accounts] that ends this session, checked without retrying a removal (other locks are
         * held). Only accounts whose lock the caller holds: a tenant remembered meanwhile is never read unlocked.
         */
        fun checkEnded(accounts: Collection<MatrixExchangeAccount>) {
            accounts.forEach { guard ->
                if (guard.isAccessEnded) {
                    synchronized(stateLock) { cachedSession = null }
                    throw MatrixClientException(MatrixClientError.ACCESS_ENDED)
                }
            }
        }
        fun dropCurrent() = synchronized(stateLock) {
            if (cachedSession === current) cachedSession = null
            exchangeBinding = null
        }
        /**
         * The rotation last logged out here: each is logged out once, whichever step failed. Only ever called with
         * no account lock and no tenant-publication read lock held: a logout is a network call, and a sign-out
         * (which takes the publication write lock) never waits for one.
         */
        var discarded: PersistedMatrixSession? = null
        fun discard(rotation: PersistedMatrixSession) {
            if (discarded === rotation) return
            discarded = rotation
            runCatching { roomClient.logout(rotation.homeserverOrigin, rotation.accessToken) }
        }
        /**
         * Seals [refreshed]; callers hold the lock of every account of [locked] and the tenant-publication read
         * lock, so no tenant is remembered, or ends unseen, until the seal is committed. A rotation that cannot be
         * kept is logged out.
         */
        fun seal(refreshed: PersistedMatrixSession, locked: List<Pair<String, MatrixExchangeAccount>>): PersistedMatrixSession {
            // The tenant may have ended while `/refresh` was in flight: the rotation is not kept then.
            checkEnded(locked.map { it.second })
            if (!save(refreshed.encodeVaultBytes())) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
            return refreshed
        }
        remembered()?.let { checkAccount(it.second) }
        checkAccount(account)
        // The account locks are held across `/refresh` (siblings wait instead of spending the token again); the
        // tenant-publication read lock is not, so a slow refresh never holds back a tenant's publication.
        // What a failure under the locks leaves to log out, once they are all released.
        var owedRotation: PersistedMatrixSession? = null
        var owedRawAccess: String? = null
        val step: Any? = try { withLiveAccountLocks(mode, ::guards, published = false) { locked ->
            checkAccount(account)
            checkEnded(locked.map { it.second })
            restored(load, expectedSub)?.takeIf { it.accessToken != current.accessToken && !account.isRefused(it.accessToken) }
                ?.let { return@withLiveAccountLocks it }
            // A sibling already had this session refused: its single-use refresh token is not spent again.
            val alreadyRefused = account.isRefused(current.accessToken)
            val refreshToken = current.refreshToken?.takeUnless { alreadyRefused }
            if (!alreadyRefused) {
                // Written ahead: once the refusal is kept, the refresh token may go out; never the other way round.
                try { account.markRefused(current.accessToken) } catch (error: MatrixClientException) {
                    dropCurrent()
                    throw error
                }
            }
            if (refreshToken == null) return@withLiveAccountLocks null
            var answered = false
            val refreshed = try {
                // An unusable rotation is logged out once every lock is released, never under them.
                val (newAccess, newRefresh) = roomClient.refreshSession(current.homeserverOrigin, refreshToken,
                    discardRotation = { owedRawAccess = it }) { answered = true }
                if (newAccess == current.accessToken) {
                    // The refused token handed back as its own rotation: never used, never logged out by this path.
                    throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                }
                try {
                    current.copy(accessToken = newAccess, refreshToken = newRefresh ?: refreshToken)
                } catch (invalid: MatrixClientException) {
                    // A rotation that cannot be kept is logged out with its own token (once the locks are released),
                    // and the spent session goes.
                    owedRawAccess = newAccess
                    throw invalid
                }
            } catch (refreshErr: MatrixClientException) {
                if (answered || refreshErr.reason != MatrixClientError.UNAUTHORIZED && refreshErr.reason != MatrixClientError.FORBIDDEN) {
                    // Spent or not, the held session is already refused: it goes, and the failure surfaces.
                    dropCurrent()
                    throw refreshErr
                }
                null
            } ?: return@withLiveAccountLocks null
            // From here on the rotation is live at Matrix: any failure before it is sealed logs it out.
            try {
                withPublishedTenants(mode) {
                    // A tenant remembered while `/refresh` was in flight: its lock is taken (in order) before the seal.
                    if (guards().distinctBy { it.first }.sortedBy { it.first }.map { it.first } != locked.map { it.first }) Reseal(refreshed)
                    else seal(refreshed, locked)
                }
            } catch (error: Throwable) {
                owedRotation = refreshed
                throw error
            }
        } } finally {
            // Every account lock and the publication read lock are released here: the owed logouts go out now.
            owedRawAccess?.let { token -> runCatching { roomClient.logout(current.homeserverOrigin, token) } }
            owedRotation?.let(::discard)
        }
        val recovered = if (step !is Reseal) step as PersistedMatrixSession? else {
            val outcome = try {
                withLiveAccountLocks(mode, ::guards) { locked ->
                    val stored = restored(load, expectedSub)
                    if (stored?.accessToken != current.accessToken) {
                        // Another transport replaced (or purged) the slot while the locks were released: it is not
                        // overwritten. The rotation is logged out only after every lock is released.
                        val ended = try { checkEnded(locked.map { it.second }); null } catch (error: MatrixClientException) { error }
                        ResealOutcome.Replace(step.session,
                            candidate = if (ended != null) null else stored?.takeIf { !account.isRefused(it.accessToken) },
                            endedError = ended)
                    } else {
                        ResealOutcome.Keep(seal(step.session, locked))
                    }
                }
            } catch (error: Throwable) {
                // The live locks could not be taken (a remembered tenant that cannot be read), or the seal failed.
                discard(step.session)
                throw error
            }
            when (outcome) {
                is ResealOutcome.Keep -> outcome.session
                is ResealOutcome.Replace -> {
                    discard(outcome.toDiscard)
                    outcome.endedError?.let { throw it }
                    outcome.candidate
                }
            }
        }
        if (recovered != null) return Established(adopt(strategy, recovered), interactive = false)
        dropCurrent()
        return establishExchanged(strategy, mode, refused = current)
    }

    /** A rotation refreshed under one set of locks, to be sealed under the set that is live now. */
    private class Reseal(val session: PersistedMatrixSession)

    /** What a [Reseal] decided under the live locks; its logout, if any, runs only once they are released. */
    private sealed class ResealOutcome {
        class Keep(val session: PersistedMatrixSession) : ResealOutcome()
        class Replace(
            val toDiscard: PersistedMatrixSession,
            val candidate: PersistedMatrixSession?,
            val endedError: MatrixClientException?,
        ) : ResealOutcome()
    }

    override fun updateChannelSecurity(organisationId: String, channelId: String, isConfidential: Boolean?) {
        roomClient.updateChannelSecurity(organisationId, channelId, isConfidential)
    }

    override fun bootstrapRoom(organisationId: String, channelId: String): BootstrappedMatrixRoom =
        bootstrapRoom(organisationId, channelId, null)

    override fun bootstrapRoom(
        organisationId: String,
        channelId: String,
        syncFence: SessionFence?,
    ): BootstrappedMatrixRoom {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId)) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        // Bootstrap (`/.well-known` -> SSO Custom Tab + `/login` -> room directory -> initial `/sync`)
        // is fenced strictly by `roomClient.fence` (session/conversation lifetime) so Activity
        // backgrounding during the SSO Custom Tab never invalidates the single-use `loginToken`.
        val confidential = if (fetchWorkspace != null) workspaceChannelConfidentiality(fetchWorkspace.invoke(organisationId), channelId)
            else roomClient.channelConfidentiality(organisationId, channelId)
        return withAuthenticatedRetry(syncFence = null) { origin, token, _, guard ->
            val roomId = roomClient.resolveChannelRoomId(origin, token, channelId, matrixServerName, extraFence = null, beforeDispatch = guard)
            roomClient.bindChannelSecurity(organisationId, channelId, origin, roomId.rawValue, confidential)
            roomClient.joinRoom(origin, token, roomId.rawValue, guard)
            val batch = roomClient.sync(origin, token, since = null, roomId = roomId.rawValue, extraFence = null, beforeDispatch = guard)
            BootstrappedMatrixRoom(roomId.rawValue, batch)
        }
    }

    override fun syncRoom(roomId: String, since: String?): MatrixSyncBatch =
        syncRoom(roomId, since, null)

    override fun syncRoom(
        roomId: String,
        since: String?,
        syncFence: SessionFence?,
    ): MatrixSyncBatch = withAuthenticatedRetry(syncFence) { origin, token, activeSyncFence, guard ->
        roomClient.sync(origin, token, since, roomId = roomId, extraFence = activeSyncFence, beforeDispatch = guard)
    }

    override fun backfillRoomPage(roomId: String, fromToken: String, toToken: String?, limit: Int): MatrixTimelinePage =
        withAuthenticatedRetry { origin, token, activeSyncFence, guard ->
            roomClient.fetchRoomMessagePage(origin, token, roomId, fromToken, toToken, limit, activeSyncFence, guard)
        }

    override fun backfillRoomMessages(roomId: String, fromToken: String, limit: Int): List<MatrixRawTimelineEvent> =
        backfillRoomMessages(roomId, fromToken, limit, null)

    override fun backfillRoomMessages(
        roomId: String,
        fromToken: String,
        limit: Int,
        syncFence: SessionFence?,
    ): List<MatrixRawTimelineEvent> = withAuthenticatedRetry(syncFence) { origin, token, activeSyncFence, guard ->
        roomClient.fetchRoomMessages(origin, token, roomId, fromToken, limit, extraFence = activeSyncFence, beforeDispatch = guard)
    }

    private fun <T> withPlaintextRoom(roomId: String, block: (String, String, SessionFence?, (() -> Unit)?) -> T): T {
        val origin = synchronized(stateLock) { cachedHomeserverOrigin } ?: throw MatrixClientException(MatrixClientError.PLAINTEXT_FORBIDDEN)
        roomClient.requirePlaintextAllowed(origin, roomId)
        return withAuthenticatedRetry(block = block)
    }

    override fun sendMessage(
        roomId: String,
        transactionId: String,
        body: String,
        replyToEventId: String?,
        attachments: List<AttachmentMetadataRef>,
    ): String = withPlaintextRoom(roomId) { origin, token, _, guard ->
        roomClient.sendTextMessage(origin, token, roomId, transactionId, body, replyToEventId, attachments, guard)
    }

    override fun editMessage(roomId: String, transactionId: String, targetEventId: String, newBody: String): String =
        withPlaintextRoom(roomId) { origin, token, _, guard ->
            roomClient.editMessage(origin, token, roomId, transactionId, targetEventId, newBody, guard)
        }

    override fun redactEvent(roomId: String, transactionId: String, targetEventId: String): String =
        withPlaintextRoom(roomId) { origin, token, _, guard ->
            roomClient.redactEvent(origin, token, roomId, transactionId, targetEventId, beforeDispatch = guard)
        }

    override fun sendReaction(roomId: String, transactionId: String, targetEventId: String, emojiKey: String): String =
        withPlaintextRoom(roomId) { origin, token, _, guard ->
            roomClient.sendReaction(origin, token, roomId, transactionId, targetEventId, emojiKey, guard)
        }

    override fun uploadAttachment(
        organisationId: String,
        channelId: String,
        payload: AttachmentUploadPayload,
    ): AttachmentMetadataRef = roomClient.uploadChannelAttachment(organisationId, channelId, payload)

    override fun uploadAttachment(
        organisationId: String,
        channelId: String,
        payload: AttachmentUploadPayload,
        uploadFence: SessionFence?,
    ): AttachmentMetadataRef = roomClient.uploadChannelAttachment(organisationId, channelId, payload, extraFence = uploadFence)

    override fun uploadRoomAttachment(
        organisationId: String,
        roomId: String,
        payload: AttachmentUploadPayload,
    ): AttachmentMetadataRef = uploadRoomAttachment(organisationId, roomId, payload, uploadFence = null)

    override fun uploadRoomAttachment(
        organisationId: String,
        roomId: String,
        payload: AttachmentUploadPayload,
        uploadFence: SessionFence?,
    ): AttachmentMetadataRef {
        val origin = synchronized(stateLock) { cachedHomeserverOrigin }
            ?: throw MatrixClientException(MatrixClientError.PLAINTEXT_FORBIDDEN)
        return roomClient.uploadRoomAttachment(
            organisationId = organisationId,
            roomId = roomId,
            payload = payload,
            homeserverOrigin = origin,
            extraFence = uploadFence,
        )
    }

    override fun resolveAttachmentDownload(
        organisationId: String,
        attachmentId: String,
    ): AttachmentDownloadMetadata = roomClient.resolveAttachmentDownload(organisationId, attachmentId)

    override fun downloadAttachmentBytes(
        downloadUrl: String,
        expectedSha256: String,
        maxBytes: Int,
        expectedSizeBytes: Int?,
        downloadFence: SessionFence?,
    ): ByteArray = roomClient.downloadAttachmentBytes(
        downloadUrl = downloadUrl,
        expectedSha256 = expectedSha256,
        maxBytes = maxBytes,
        expectedSizeBytes = expectedSizeBytes,
        extraFence = downloadFence,
    )

    override fun cancelAttachmentUpload(
        organisationId: String,
        attachmentId: String,
    ) = roomClient.cancelAttachmentUpload(organisationId, attachmentId)

    override fun fetchCapabilities(): MatrixServerCapabilities =
        withAuthenticatedRetry { origin, token, activeSyncFence, guard ->
            roomClient.fetchCapabilities(origin, token, extraFence = activeSyncFence, beforeDispatch = guard)
        }

    override fun bootstrapDirectRoom(
        organisationId: String,
        roomId: String,
        syncFence: SessionFence?,
    ): BootstrappedMatrixRoom {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId) || !DirectConversations.isMatrixRoomId(roomId)) {
            throw MatrixClientException(MatrixClientError.INVALID_INPUT)
        }
        return withAuthenticatedRetry(syncFence = null) { origin, token, _, guard ->
            roomClient.bindDirectRoomSecurity(origin, roomId)
            roomClient.joinRoom(origin, token, roomId, guard)
            val batch = roomClient.sync(origin, token, since = null, roomId = roomId, extraFence = null, beforeDispatch = guard)
            BootstrappedMatrixRoom(roomId, batch)
        }
    }

    override fun inviteToRoom(roomId: String, recipientUserId: String) =
        withAuthenticatedRetry { origin, token, _, guard ->
            roomClient.inviteToRoom(origin, token, roomId, recipientUserId, guard)
        }

    override fun leaveRoom(roomId: String) =
        withAuthenticatedRetry { origin, token, _, guard ->
            roomClient.leaveRoom(origin, token, roomId, guard)
        }

    override fun joinRoom(roomId: String) =
        withAuthenticatedRetry { origin, token, _, guard ->
            roomClient.joinRoom(origin, token, roomId, guard)
        }

    override fun getDirectAccountData(): DirectMap =
        withAuthenticatedRetry { origin, token, activeSyncFence, guard ->
            roomClient.getDirectAccountData(origin, token, ownUserId, extraFence = activeSyncFence, beforeDispatch = guard)
        }

    override fun setDirectAccountData(map: DirectMap) {
        withAuthenticatedRetry { origin, token, _, guard ->
            roomClient.setDirectAccountData(origin, token, ownUserId, map, guard)
        }
    }

    override fun updateDirectAccountData(transform: (DirectMap) -> DirectMap): DirectMap =
        withAuthenticatedRetry { origin, token, activeSyncFence, guard ->
            roomClient.updateDirectAccountData(
                homeserverOrigin = origin,
                matrixAccessToken = token,
                userId = ownUserId,
                transform = transform,
                extraFence = activeSyncFence,
                beforeDispatch = guard,
            )
        }

    override fun searchUserDirectory(searchTerm: String, limit: Int): List<MatrixDirectoryUser> =
        withAuthenticatedRetry { origin, token, activeSyncFence, guard ->
            roomClient.searchUserDirectory(
                homeserverOrigin = origin,
                matrixAccessToken = token,
                searchTerm = searchTerm,
                ownUserId = ownUserId,
                limit = limit,
                extraFence = activeSyncFence,
                beforeDispatch = guard,
            )
        }

    override fun createDirectRoom(inviteUserIds: List<String>): String {
        val roomId = withAuthenticatedRetry { origin, token, _, guard ->
            roomClient.createDirectRoom(
                homeserverOrigin = origin,
                matrixAccessToken = token,
                inviteUserIds = inviteUserIds,
                setHistoryVisibility = false,
                beforeDispatch = guard,
            )
        }
        withAuthenticatedRetry { origin, token, _, guard ->
            roomClient.setRoomHistoryVisibility(
                homeserverOrigin = origin,
                matrixAccessToken = token,
                roomId = roomId,
                historyVisibility = "invited",
                beforeDispatch = guard,
            )
        }
        return roomId
    }

    override fun syncDirectOverview(
        since: String?,
        existingDirectMap: DirectMap,
        syncFence: SessionFence?,
        onEncryptedRoomsObserved: ((Set<String>) -> Unit)?,
    ): MatrixDirectSyncSnapshot = withAuthenticatedRetry(syncFence) { origin, token, activeSyncFence, guard ->
        roomClient.syncDirectOverview(
            homeserverOrigin = origin,
            matrixAccessToken = token,
            ownUserId = ownUserId,
            since = since,
            existingDirectMap = existingDirectMap,
            extraFence = activeSyncFence,
            beforeDispatch = guard,
            onEncryptedRoomsObserved = onEncryptedRoomsObserved,
        )
    }
}

internal fun workspaceChannelConfidentiality(result: WorkspaceOutcome, channelId: String): Boolean? {
    when (result) {
        WorkspaceOutcome.SignedOut -> throw MatrixClientException(MatrixClientError.SIGNED_OUT)
        is WorkspaceOutcome.Unavailable -> when (val failure = result.failure) {
            WorkspaceFailure.Forbidden -> throw MatrixClientException(MatrixClientError.FORBIDDEN)
            WorkspaceFailure.NotFound -> throw MatrixClientException(MatrixClientError.NOT_FOUND)
            WorkspaceFailure.ProtocolViolation -> throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            WorkspaceFailure.ServiceUnavailable -> throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
            WorkspaceFailure.IdentityUnavailable -> throw MatrixClientException(MatrixClientError.IDENTITY_UNAVAILABLE)
            is WorkspaceFailure.Transport -> throw MatrixClientException(MatrixClientError.TRANSPORT, failure.reason)
        }
        is WorkspaceOutcome.Loaded -> Unit
    }
    val channels = result.workspace.uncategorisedChannels + result.workspace.categories.flatMap { it.channels }
    val channel = channels.firstOrNull { it.id == channelId && it.lifecycle == WorkspaceChannelLifecycle.ACTIVE }
        ?: throw MatrixClientException(MatrixClientError.FORBIDDEN)
    return channel.isConfidential
}
