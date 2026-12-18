package io.kodera.android.client.confidential

import io.kodera.android.client.ConfidentialHttpMethod
import io.kodera.android.client.ConfidentialHttpResponse
import io.kodera.android.client.ConfidentialRequesterReply
import io.kodera.android.client.CoreRequester
import io.kodera.android.client.DiscoveryDecodingException
import io.kodera.android.client.JsonValue
import io.kodera.android.client.StrictJson
import io.kodera.android.client.arrayValue
import io.kodera.android.client.integerValue
import io.kodera.android.client.objectValue
import io.kodera.android.client.stringValue
import io.kodera.android.domain.TrustPolicy
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/**
 * HTTP client for all 13 Core confidential relay endpoints.
 *
 * Transmits signed request bodies verbatim without re-serialization, enforces per-endpoint request
 * size caps and the 512 KiB response cap, requires strict `application/json` on 2xx payloads and
 * `application/problem+json` on typed refusals, and validates every wire schema fail-closed.
 */
class ConfidentialRelayClient(
    private val requester: CoreRequester,
    private val featureGate: ConfidentialRelayFeatureGate = ConfidentialRelayFeatureGate.disabled(),
) : ConfidentialRelayApi {

    override fun registerDevice(
        organisationId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialRegisteredDevice> = executePost(
        path = orgPath(organisationId, "devices") ?: return invalidInput(),
        signedBody = signedBody,
        idempotencyKey = idempotencyKey,
        maxRequestBytes = SMALL_REQUEST_CAP,
        acceptedStatuses = setOf(200, 201),
        decode = ::parseRegisteredDevice,
    )

    override fun revokeDevice(
        organisationId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialRevokedDevice> = executePost(
        path = orgPath(organisationId, "devices/revoke") ?: return invalidInput(),
        signedBody = signedBody,
        idempotencyKey = idempotencyKey,
        maxRequestBytes = SMALL_REQUEST_CAP,
        acceptedStatuses = setOf(200),
        decode = ::parseRevokedDevice,
    )

    override fun publishKeyPackage(
        organisationId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialPublishedKeyPackage> = executePost(
        path = orgPath(organisationId, "key-packages") ?: return invalidInput(),
        signedBody = signedBody,
        idempotencyKey = idempotencyKey,
        maxRequestBytes = KEY_PACKAGE_REQUEST_CAP,
        acceptedStatuses = setOf(200, 201),
        decode = ::parsePublishedKeyPackage,
    )

    override fun createRoom(
        organisationId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialRoomCreated> = executePost(
        path = orgPath(organisationId, "rooms") ?: return invalidInput(),
        signedBody = signedBody,
        idempotencyKey = idempotencyKey,
        maxRequestBytes = SMALL_REQUEST_CAP,
        acceptedStatuses = setOf(200, 201),
        decode = ::parseRoomCreated,
    )

    override fun claimKeyPackage(
        organisationId: String,
        roomId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialKeyPackageClaim> = executePost(
        path = roomPath(organisationId, roomId, "key-packages/claims") ?: return invalidInput(),
        signedBody = signedBody,
        idempotencyKey = idempotencyKey,
        maxRequestBytes = SMALL_REQUEST_CAP,
        acceptedStatuses = setOf(200),
        decode = ::parseKeyPackageClaim,
    )

    override fun commitEpoch(
        organisationId: String,
        roomId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialEpochCommitted> = executePost(
        path = roomPath(organisationId, roomId, "commits") ?: return invalidInput(),
        signedBody = signedBody,
        idempotencyKey = idempotencyKey,
        maxRequestBytes = COMMIT_REQUEST_CAP,
        acceptedStatuses = setOf(200, 201),
        decode = ::parseEpochCommitted,
    )

    override fun retireRoomDevice(
        organisationId: String,
        roomId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialParticipantRetired> = executePost(
        path = roomPath(organisationId, roomId, "participants/retire") ?: return invalidInput(),
        signedBody = signedBody,
        idempotencyKey = idempotencyKey,
        maxRequestBytes = SMALL_REQUEST_CAP,
        acceptedStatuses = setOf(200),
        decode = ::parseParticipantRetired,
    )

    override fun sendEnvelope(
        organisationId: String,
        roomId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialEnvelopeAccepted> = executePost(
        path = roomPath(organisationId, roomId, "envelopes") ?: return invalidInput(),
        signedBody = signedBody,
        idempotencyKey = idempotencyKey,
        maxRequestBytes = SEND_APPLICATION_REQUEST_CAP,
        acceptedStatuses = setOf(200, 201),
        decode = ::parseEnvelopeAccepted,
    )

    override fun listEnvelopes(
        organisationId: String,
        roomId: String,
        deviceId: String,
        after: Long,
    ): ConfidentialRelayResult<ConfidentialEnvelopePage> {
        if (!featureGate.isEnabled) return featureDisabled()
        val path = roomPath(organisationId, roomId, "envelopes") ?: return invalidInput()
        if (!TrustPolicy.canonicalNonNilUUID(deviceId) || after !in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) {
            return invalidInput()
        }
        val query = listOf("deviceId" to deviceId, "after" to after.toString())
        val reply = requester.sendConfidential(
            method = ConfidentialHttpMethod.GET,
            path = path,
            query = query,
        )
        return handleJsonReply(reply, setOf(200)) { bytes ->
            parseEnvelopePage(bytes, roomId, after)
        }
    }

    override fun readOperation(
        organisationId: String,
        roomId: String,
        operationId: String,
        operation: ConfidentialRecordedOperation,
        signedBody: ByteArray,
    ): ConfidentialRelayResult<ConfidentialOperationOutcome> {
        if (!featureGate.isEnabled) return featureDisabled()
        if (!TrustPolicy.canonicalNonNilUUID(organisationId) ||
            !TrustPolicy.canonicalNonNilUUID(roomId) ||
            !TrustPolicy.canonicalNonNilUUID(operationId)) {
            return invalidInput()
        }
        if (signedBody.size > COMMIT_REQUEST_CAP) {
            return ConfidentialRelayResult.Failure(ConfidentialRelayError.PayloadTooLarge)
        }
        if (signedBody.size < 2) return invalidInput()
        val parsed = try {
            StrictJson.parse(signedBody, COMMIT_REQUEST_CAP).objectValue()
        } catch (_: DiscoveryDecodingException) {
            return invalidInput()
        }
        val requestEpoch = try {
            safeInteger(parsed["epoch"], 0L)
        } catch (_: ProtocolViolationException) {
            return invalidInput()
        }
        // Verbatim byte wrapping: signed request bytes cross unmodified.
        val wrapped = wrapReadOperation(operation, signedBody)
        if (wrapped.size > READ_OPERATION_REQUEST_CAP) {
            return ConfidentialRelayResult.Failure(ConfidentialRelayError.PayloadTooLarge)
        }
        val path = "/api/v1/organisations/$organisationId/confidential/rooms/$roomId/operations/$operationId"
        val reply = requester.sendConfidential(
            method = ConfidentialHttpMethod.POST,
            path = path,
            jsonBody = wrapped,
            idempotencyKey = null, // MUST be omitted on read-operation.
            maxRequestBytes = READ_OPERATION_REQUEST_CAP,
        )
        return when (reply) {
            is ConfidentialRequesterReply.Answered -> {
                val response = reply.response
                if (response.status == 404) {
                    ConfidentialRelayResult.Success(
                        ConfidentialOperationOutcome.Unknown(operation, requestEpoch)
                    )
                } else if (response.status == 200) {
                    if (!hasJsonMediaType(response)) {
                        return ConfidentialRelayResult.Failure(ConfidentialRelayError.ProtocolViolation)
                    }
                    try {
                        ConfidentialRelayResult.Success(parseOperationOutcome(response.body, operationId))
                    } catch (_: ProtocolViolationException) {
                        ConfidentialRelayResult.Failure(ConfidentialRelayError.ProtocolViolation)
                    }
                } else {
                    ConfidentialRelayResult.Failure(parseErrorResponse(response))
                }
            }
            else -> mapNonAnswered(reply)
        }
    }

    override fun discoverRoom(
        organisationId: String,
        roomId: String,
        deviceId: String,
    ): ConfidentialRelayResult<ConfidentialRoomDiscovery> {
        if (!featureGate.isEnabled) return featureDisabled()
        val path = roomPath(organisationId, roomId, "discovery") ?: return invalidInput()
        if (!TrustPolicy.canonicalNonNilUUID(deviceId)) return invalidInput()
        val reply = requester.sendConfidential(
            method = ConfidentialHttpMethod.GET,
            path = path,
            query = listOf("deviceId" to deviceId),
        )
        return handleJsonReply(reply, setOf(200), ::parseRoomDiscovery)
    }

    override fun publishVerificationBundle(
        organisationId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialVerificationBundlePublished> = executePost(
        path = orgPath(organisationId, "verification-bundles") ?: return invalidInput(),
        signedBody = signedBody,
        idempotencyKey = idempotencyKey,
        maxRequestBytes = SMALL_REQUEST_CAP,
        acceptedStatuses = setOf(200, 201),
        decode = ::parseVerificationBundlePublished,
    )

    override fun getKeyBackup(
        organisationId: String,
    ): ConfidentialRelayResult<ConfidentialKeyBackupArchive> {
        if (!featureGate.isEnabled) return featureDisabled()
        val path = orgPath(organisationId, "key-backup") ?: return invalidInput()
        val reply = requester.sendConfidential(
            method = ConfidentialHttpMethod.GET,
            path = path,
        )
        return handleJsonReply(reply, setOf(200), ::parseKeyBackupArchive)
    }

    override fun publishKeyBackup(
        organisationId: String,
        signedBody: ByteArray,
        idempotencyKey: String,
    ): ConfidentialRelayResult<ConfidentialKeyBackupMetadata> = executePost(
        path = orgPath(organisationId, "key-backup") ?: return invalidInput(),
        signedBody = signedBody,
        idempotencyKey = idempotencyKey,
        maxRequestBytes = KEY_BACKUP_REQUEST_CAP,
        acceptedStatuses = setOf(200, 201),
        decode = ::parseKeyBackupMetadata,
    )

    override fun discardKeyBackup(
        organisationId: String,
    ): ConfidentialRelayResult<ConfidentialKeyBackupDiscarded> {
        if (!featureGate.isEnabled) return featureDisabled()
        val path = orgPath(organisationId, "key-backup") ?: return invalidInput()
        val reply = requester.sendConfidential(
            method = ConfidentialHttpMethod.DELETE,
            path = path,
        )
        return when (reply) {
            is ConfidentialRequesterReply.Answered -> {
                val response = reply.response
                if (response.status == 204) {
                    if (response.body.isNotEmpty()) {
                        return ConfidentialRelayResult.Failure(ConfidentialRelayError.ProtocolViolation)
                    }
                    val nextEpoch = parsePositiveHeaderInt(response, HEADER_NEXT_BACKUP_EPOCH)
                        ?: return ConfidentialRelayResult.Failure(ConfidentialRelayError.ProtocolViolation)
                    ConfidentialRelayResult.Success(ConfidentialKeyBackupDiscarded(nextEpoch))
                } else {
                    ConfidentialRelayResult.Failure(parseErrorResponse(response))
                }
            }
            else -> mapNonAnswered(reply)
        }
    }

    private fun <T> executePost(
        path: String,
        signedBody: ByteArray,
        idempotencyKey: String,
        maxRequestBytes: Int,
        acceptedStatuses: Set<Int>,
        decode: (ByteArray) -> T,
    ): ConfidentialRelayResult<T> {
        if (!featureGate.isEnabled) return featureDisabled()
        if (!TrustPolicy.canonicalNonNilUUID(idempotencyKey)) return invalidInput()
        if (signedBody.size > maxRequestBytes) {
            return ConfidentialRelayResult.Failure(ConfidentialRelayError.PayloadTooLarge)
        }
        if (signedBody.size < 2) return invalidInput()
        val reply = requester.sendConfidential(
            method = ConfidentialHttpMethod.POST,
            path = path,
            jsonBody = signedBody,
            idempotencyKey = idempotencyKey,
            maxRequestBytes = maxRequestBytes,
        )
        return handleJsonReply(reply, acceptedStatuses, decode)
    }

    private fun <T> handleJsonReply(
        reply: ConfidentialRequesterReply,
        acceptedStatuses: Set<Int>,
        decode: (ByteArray) -> T,
    ): ConfidentialRelayResult<T> = when (reply) {
        is ConfidentialRequesterReply.Answered -> {
            val response = reply.response
            if (response.status in acceptedStatuses) {
                if (!hasJsonMediaType(response)) {
                    ConfidentialRelayResult.Failure(ConfidentialRelayError.ProtocolViolation)
                } else {
                    try {
                        ConfidentialRelayResult.Success(decode(response.body))
                    } catch (_: ProtocolViolationException) {
                        ConfidentialRelayResult.Failure(ConfidentialRelayError.ProtocolViolation)
                    }
                }
            } else {
                ConfidentialRelayResult.Failure(parseErrorResponse(response))
            }
        }
        else -> mapNonAnswered(reply)
    }

    private fun <T> mapNonAnswered(reply: ConfidentialRequesterReply): ConfidentialRelayResult<T> {
        val error = when (reply) {
            ConfidentialRequesterReply.SignedOut -> ConfidentialRelayError.SignedOut
            ConfidentialRequesterReply.IdentityUnavailable -> ConfidentialRelayError.IdentityUnavailable
            ConfidentialRequesterReply.PayloadTooLarge -> ConfidentialRelayError.PayloadTooLarge
            ConfidentialRequesterReply.ResponseTooLarge -> ConfidentialRelayError.ResponseTooLarge
            ConfidentialRequesterReply.Unsendable, ConfidentialRequesterReply.PathRefused -> ConfidentialRelayError.InvalidInput
            is ConfidentialRequesterReply.Transport -> ConfidentialRelayError.Transport(reply.reason)
            is ConfidentialRequesterReply.Answered -> ConfidentialRelayError.ProtocolViolation
        }
        return ConfidentialRelayResult.Failure(error)
    }

    private fun <T> invalidInput(): ConfidentialRelayResult<T> =
        ConfidentialRelayResult.Failure(ConfidentialRelayError.InvalidInput)

    private fun <T> featureDisabled(): ConfidentialRelayResult<T> =
        ConfidentialRelayResult.Failure(ConfidentialRelayError.FeatureDisabled)

    private fun orgPath(organisationId: String, suffix: String): String? {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId)) return null
        return "/api/v1/organisations/$organisationId/confidential/$suffix"
    }

    private fun roomPath(organisationId: String, roomId: String, suffix: String): String? {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId) || !TrustPolicy.canonicalNonNilUUID(roomId)) {
            return null
        }
        return "/api/v1/organisations/$organisationId/confidential/rooms/$roomId/$suffix"
    }

    internal companion object {
        const val SMALL_REQUEST_CAP = 8_192
        const val KEY_PACKAGE_REQUEST_CAP = 32_768
        const val SEND_APPLICATION_REQUEST_CAP = 120_000
        const val KEY_BACKUP_REQUEST_CAP = 400_000
        const val COMMIT_REQUEST_CAP = 786_432
        const val READ_OPERATION_REQUEST_CAP = 787_456

        const val HEADER_CONTENT_TYPE = "content-type"
        const val HEADER_RETRY_AFTER = "retry-after"
        const val HEADER_REQUEST_ID = "x-request-id"
        const val HEADER_NEXT_VERIFICATION_REVISION = "x-kodera-next-verification-revision"
        const val HEADER_NEXT_BACKUP_EPOCH = "x-kodera-next-backup-epoch"
        const val HEADER_IDEMPOTENCY_REPLAYED = "idempotency-replayed"

        private val HEX_64 = Regex("^[0-9a-f]{64}$")
        private val PLAIN_NON_NEGATIVE_INT = Regex("^(?:0|[1-9][0-9]{0,15})$")
        private val base64Decoder = Base64.getDecoder()
        private val base64Encoder = Base64.getEncoder()

        private class ProtocolViolationException : RuntimeException()

        private fun violate(): Nothing = throw ProtocolViolationException()

        internal fun wrapReadOperation(operation: ConfidentialRecordedOperation, signedBody: ByteArray): ByteArray {
            val header = """{"operation":"${operation.wireStatement}","request":""".toByteArray(Charsets.US_ASCII)
            val out = ByteArrayOutputStream(header.size + signedBody.size + 1)
            out.write(header)
            out.write(signedBody)
            out.write('}'.code)
            return out.toByteArray()
        }

        private fun mediaType(response: ConfidentialHttpResponse): String? {
            val raw = response.singleHeader(HEADER_CONTENT_TYPE) ?: return null
            return raw.substringBefore(';').trim().lowercase(Locale.ROOT)
        }

        private fun hasJsonMediaType(response: ConfidentialHttpResponse): Boolean =
            mediaType(response) == "application/json"

        private fun parseNonNegativeHeaderInt(response: ConfidentialHttpResponse, headerName: String): Long? {
            val raw = response.singleHeader(headerName)?.trim() ?: return null
            if (!PLAIN_NON_NEGATIVE_INT.matches(raw)) return null
            val parsed = raw.toLongOrNull() ?: return null
            return parsed.takeIf { it in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER }
        }

        private fun parsePositiveHeaderInt(response: ConfidentialHttpResponse, headerName: String): Long? =
            parseNonNegativeHeaderInt(response, headerName)?.takeIf { it >= 1L }

        internal fun parseErrorResponse(response: ConfidentialHttpResponse): ConfidentialRelayError {
            val headerRetry = parseNonNegativeHeaderInt(response, HEADER_RETRY_AFTER)
            val headerRequestId = response.singleHeader(HEADER_REQUEST_ID)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 }
            val hasNextBackupEpochHeader = response.headers(HEADER_NEXT_BACKUP_EPOCH).isNotEmpty()
            val nextBackupEpoch = parsePositiveHeaderInt(response, HEADER_NEXT_BACKUP_EPOCH)
            val nextBackupEpochMalformed = hasNextBackupEpochHeader && nextBackupEpoch == null
            if (mediaType(response) != "application/problem+json") {
                return ConfidentialRelayError.HttpStatus(
                    status = response.status,
                    retryAfterSeconds = headerRetry,
                    requestId = headerRequestId,
                    nextBackupEpochMalformed = nextBackupEpochMalformed,
                )
            }
            val parsed = try {
                StrictJson.parse(response.body, CoreRequester.CONFIDENTIAL_RESPONSE_BODY_LIMIT).objectValue()
            } catch (_: DiscoveryDecodingException) {
                return ConfidentialRelayError.HttpStatus(
                    response.status,
                    headerRetry,
                    headerRequestId,
                    nextBackupEpochMalformed = nextBackupEpochMalformed,
                )
            }
            val type = (parsed["type"] as? JsonValue.StringValue)?.value
            val status = try { parsed["status"]?.integerValue() } catch (_: DiscoveryDecodingException) { null }
            if (type == null || !type.startsWith(ConfidentialProblemTypes.PREFIX) || status != response.status.toLong()) {
                return ConfidentialRelayError.HttpStatus(
                    response.status,
                    headerRetry,
                    headerRequestId,
                    nextBackupEpochMalformed = nextBackupEpochMalformed,
                )
            }
            val title = (parsed["title"] as? JsonValue.StringValue)?.value
            val detail = (parsed["detail"] as? JsonValue.StringValue)?.value
            val bodyRequestId = (parsed["request_id"] as? JsonValue.StringValue)?.value
            val rawRetry = try {
                when (val node = parsed["retry_after_s"]) {
                    null, JsonValue.NullValue -> null
                    else -> node.integerValue().coerceAtLeast(0L)
                }
            } catch (_: DiscoveryDecodingException) {
                null
            }
            val retryAfter = rawRetry ?: headerRetry
            val nextRevision = parsePositiveHeaderInt(response, HEADER_NEXT_VERIFICATION_REVISION)
            val replayed = response.singleHeader(HEADER_IDEMPOTENCY_REPLAYED)?.trim()?.equals("true", ignoreCase = true) == true
            return ConfidentialRelayError.Problem(
                ConfidentialProblem(
                    type = type,
                    status = response.status,
                    title = title,
                    detail = detail,
                    requestId = bodyRequestId ?: headerRequestId,
                    retryAfterSeconds = retryAfter,
                    nextVerificationRevision = nextRevision,
                    nextBackupEpoch = nextBackupEpoch,
                    idempotencyReplayed = replayed,
                    nextBackupEpochMalformed = nextBackupEpochMalformed,
                )
            )
        }

        private fun parseObject(bytes: ByteArray): Map<String, JsonValue> = try {
            StrictJson.parse(bytes, CoreRequester.CONFIDENTIAL_RESPONSE_BODY_LIMIT).objectValue()
        } catch (_: DiscoveryDecodingException) {
            violate()
        }

        private fun requireExactKeys(
            obj: Map<String, JsonValue>,
            required: Set<String>,
            optional: Set<String> = emptySet(),
        ) {
            if (!obj.keys.containsAll(required)) violate()
            for (key in obj.keys) {
                if (key !in required && key !in optional) violate()
            }
        }

        private fun requireString(value: JsonValue?): String =
            (value as? JsonValue.StringValue)?.value ?: violate()

        private fun requireBool(value: JsonValue?): Boolean =
            (value as? JsonValue.BooleanValue)?.value ?: violate()

        private fun requireUuid(value: JsonValue?): String =
            requireString(value).also { if (!TrustPolicy.canonicalNonNilUUID(it)) violate() }

        private fun requireHex64(value: JsonValue?): String =
            requireString(value).also { if (!HEX_64.matches(it)) violate() }

        private fun safeInteger(value: JsonValue?, minimum: Long = 0L): Long {
            val number = (value as? JsonValue.NumberValue)?.raw ?: violate()
            if (!PLAIN_NON_NEGATIVE_INT.matches(number)) violate()
            val parsed = number.toLongOrNull() ?: violate()
            if (parsed < minimum || parsed > CONFIDENTIAL_MAX_SAFE_INTEGER) violate()
            return parsed
        }

        internal fun decodeCanonicalBase64(value: JsonValue?, minBytes: Int, maxBytes: Int): Pair<String, ByteArray> {
            val text = requireString(value)
            if (text.isEmpty() || text.length % 4 != 0) violate()
            val maxEncoded = 4 * ((maxBytes + 2) / 3)
            if (text.length > maxEncoded) violate()
            val decoded = try {
                base64Decoder.decode(text)
            } catch (_: IllegalArgumentException) {
                violate()
            }
            if (decoded.size !in minBytes..maxBytes) violate()
            if (base64Encoder.encodeToString(decoded) != text) violate()
            return text to decoded
        }

        private fun parseDeviceIdList(value: JsonValue?, minSize: Int = 1, maxSize: Int = 128): List<String> {
            val items = (value as? JsonValue.ArrayValue)?.values ?: violate()
            if (items.size !in minSize..maxSize) violate()
            val seen = HashSet<String>(items.size)
            return items.map { item ->
                val id = requireUuid(item)
                if (!seen.add(id)) violate()
                id
            }
        }

        private fun parseRoster(value: JsonValue?): List<ConfidentialRosterEntry> {
            val items = (value as? JsonValue.ArrayValue)?.values ?: violate()
            if (items.size !in 1..128) violate()
            val seen = HashSet<String>(items.size)
            return items.map { item ->
                val obj = (item as? JsonValue.ObjectValue)?.fields ?: violate()
                requireExactKeys(obj, setOf("deviceId", "signingKey"))
                val deviceId = requireUuid(obj["deviceId"])
                if (!seen.add(deviceId)) violate()
                val (signingKeyText, publicKey) = decodeCanonicalBase64(obj["signingKey"], 32, 32)
                ConfidentialRosterEntry(deviceId, signingKeyText, publicKey)
            }
        }

        internal fun parseRegisteredDevice(bytes: ByteArray): ConfidentialRegisteredDevice {
            val obj = parseObject(bytes)
            requireExactKeys(obj, setOf("deviceId", "signingKey"))
            val deviceId = requireUuid(obj["deviceId"])
            val (signingKey, _) = decodeCanonicalBase64(obj["signingKey"], 32, 32)
            return ConfidentialRegisteredDevice(deviceId, signingKey)
        }

        internal fun parseRevokedDevice(bytes: ByteArray): ConfidentialRevokedDevice {
            val obj = parseObject(bytes)
            requireExactKeys(obj, setOf("deviceId", "revoked"))
            val deviceId = requireUuid(obj["deviceId"])
            val revoked = requireBool(obj["revoked"])
            if (!revoked) violate()
            return ConfidentialRevokedDevice(deviceId, revoked = true)
        }

        internal fun parsePublishedKeyPackage(bytes: ByteArray): ConfidentialPublishedKeyPackage {
            val obj = parseObject(bytes)
            requireExactKeys(obj, setOf("keyPackageId", "reference", "expiresAt"))
            val id = requireUuid(obj["keyPackageId"])
            val (ref, _) = decodeCanonicalBase64(obj["reference"], 32, 32)
            val expiresAt = requireString(obj["expiresAt"]).also { if (it.isEmpty()) violate() }
            return ConfidentialPublishedKeyPackage(id, ref, expiresAt)
        }

        internal fun parseRoomCreated(bytes: ByteArray): ConfidentialRoomCreated {
            val obj = parseObject(bytes)
            requireExactKeys(obj, setOf("roomId", "algorithm", "epoch", "deviceIds"))
            val roomId = requireUuid(obj["roomId"])
            val algorithm = requireString(obj["algorithm"])
            if (algorithm != ConfidentialRelayAlgorithm.OPEN_MLS.wireName) violate()
            val epoch = safeInteger(obj["epoch"], 0L)
            if (epoch != 0L) violate()
            val deviceIds = parseDeviceIdList(obj["deviceIds"], minSize = 1, maxSize = 1)
            return ConfidentialRoomCreated(roomId, algorithm, epoch, deviceIds)
        }

        internal fun parseKeyPackageClaim(bytes: ByteArray): ConfidentialKeyPackageClaim {
            val obj = parseObject(bytes)
            requireExactKeys(obj, setOf("keyPackageId", "deviceId", "signingKey", "keyPackage", "epoch"))
            val keyPackageId = requireUuid(obj["keyPackageId"])
            val deviceId = requireUuid(obj["deviceId"])
            val (signingKeyText, publicKey) = decodeCanonicalBase64(obj["signingKey"], 32, 32)
            val (_, keyPackage) = decodeCanonicalBase64(obj["keyPackage"], 1, 16_384)
            val epoch = safeInteger(obj["epoch"], 0L)
            return ConfidentialKeyPackageClaim(keyPackageId, deviceId, signingKeyText, publicKey, keyPackage, epoch)
        }

        internal fun parseEpochCommitted(bytes: ByteArray): ConfidentialEpochCommitted {
            val obj = parseObject(bytes)
            requireExactKeys(
                obj,
                required = setOf("epoch", "commitEnvelopeId", "commitSequence", "headSequence", "commitSha256"),
                optional = setOf("deviceIds"),
            )
            val epoch = safeInteger(obj["epoch"], 1L)
            val commitEnvelopeId = requireUuid(obj["commitEnvelopeId"])
            val commitSequence = safeInteger(obj["commitSequence"], 1L)
            val headSequence = safeInteger(obj["headSequence"], 1L)
            if (headSequence < commitSequence) violate()
            val commitSha256 = requireHex64(obj["commitSha256"])
            val deviceIds = obj["deviceIds"]?.let { parseDeviceIdList(it, 1, 128) }
            return ConfidentialEpochCommitted(epoch, commitEnvelopeId, commitSequence, headSequence, deviceIds, commitSha256)
        }

        internal fun parseParticipantRetired(bytes: ByteArray): ConfidentialParticipantRetired {
            val obj = parseObject(bytes)
            requireExactKeys(obj, setOf("epoch", "rekeyRequired"))
            val rekeyRequired = requireBool(obj["rekeyRequired"])
            if (!rekeyRequired) violate()
            return ConfidentialParticipantRetired(
                epoch = safeInteger(obj["epoch"], 0L),
                rekeyRequired = true,
            )
        }

        internal fun parseEnvelopeAccepted(bytes: ByteArray): ConfidentialEnvelopeAccepted {
            val obj = parseObject(bytes)
            requireExactKeys(obj, setOf("envelopeId", "sequence", "epoch"))
            return ConfidentialEnvelopeAccepted(
                envelopeId = requireUuid(obj["envelopeId"]),
                sequence = safeInteger(obj["sequence"], 1L),
                epoch = safeInteger(obj["epoch"], 0L),
            )
        }

        internal fun parseEnvelopePage(bytes: ByteArray, expectedRoomId: String, after: Long): ConfidentialEnvelopePage {
            val obj = parseObject(bytes)
            requireExactKeys(
                obj,
                setOf("roomId", "algorithm", "epoch", "rekeyRequired", "hasMore", "nextAfter", "devices", "envelopes"),
            )
            val roomId = requireUuid(obj["roomId"])
            val algorithm = requireString(obj["algorithm"])
            if (roomId != expectedRoomId || algorithm != ConfidentialRelayAlgorithm.OPEN_MLS.wireName) violate()
            val epoch = safeInteger(obj["epoch"], 0L)
            val rekeyRequired = requireBool(obj["rekeyRequired"])
            val hasMore = requireBool(obj["hasMore"])
            val devices = parseRoster(obj["devices"])
            val rawEnvelopes = (obj["envelopes"] as? JsonValue.ArrayValue)?.values ?: violate()
            if (rawEnvelopes.size > 100) violate()
            // Reject empty non-terminal page: prevents infinite pagination spin.
            if (hasMore && rawEnvelopes.isEmpty()) violate()

            var prev = after
            val envelopes = rawEnvelopes.map { item ->
                val e = (item as? JsonValue.ObjectValue)?.fields ?: violate()
                requireExactKeys(
                    e,
                    required = setOf("id", "kind", "epoch", "sequence", "senderDeviceId", "ciphertext"),
                    optional = setOf("roster"),
                )
                val kind = when (requireString(e["kind"])) {
                    "application" -> ConfidentialEnvelopeKind.APPLICATION
                    "commit" -> ConfidentialEnvelopeKind.COMMIT
                    "welcome" -> ConfidentialEnvelopeKind.WELCOME
                    else -> violate()
                }
                if (e.containsKey("roster") && kind == ConfidentialEnvelopeKind.APPLICATION) violate()
                val sequence = safeInteger(e["sequence"], 1L)
                if (sequence <= prev) violate()
                prev = sequence
                val (_, ciphertext) = decodeCanonicalBase64(e["ciphertext"], 16, 262_144)
                val roster = e["roster"]?.let(::parseRoster)
                ConfidentialRelayEnvelope(
                    id = requireUuid(e["id"]),
                    kind = kind,
                    epoch = safeInteger(e["epoch"], 0L),
                    sequence = sequence,
                    senderDeviceId = requireUuid(e["senderDeviceId"]),
                    ciphertext = ciphertext,
                    roster = roster,
                )
            }
            val nextAfter = safeInteger(obj["nextAfter"], 0L)
            if (nextAfter != prev) violate()
            return ConfidentialEnvelopePage(
                roomId = roomId,
                algorithm = algorithm,
                epoch = epoch,
                rekeyRequired = rekeyRequired,
                hasMore = hasMore,
                nextAfter = nextAfter,
                devices = devices,
                envelopes = envelopes,
            )
        }

        internal fun parseOperationOutcome(bytes: ByteArray, operationId: String): ConfidentialOperationOutcome {
            val obj = parseObject(bytes)
            val idempotencyKey = requireUuid(obj["idempotencyKey"])
            if (idempotencyKey != operationId) violate()
            val roomEpoch = safeInteger(obj["roomEpoch"], 0L)
            val requestEpoch = safeInteger(obj["requestEpoch"], 0L)
            val operation = when (requireString(obj["operation"])) {
                "commit" -> ConfidentialRecordedOperation.COMMIT_EPOCH
                "claim" -> ConfidentialRecordedOperation.CLAIM_KEY_PACKAGE
                else -> violate()
            }
            return when (requireString(obj["outcome"])) {
                "accepted" -> when (operation) {
                    ConfidentialRecordedOperation.COMMIT_EPOCH -> {
                        requireExactKeys(
                            obj,
                            setOf("idempotencyKey", "roomEpoch", "outcome", "operation", "requestEpoch", "epoch", "commitSequence", "commitSha256"),
                        )
                        ConfidentialOperationOutcome.AcceptedCommit(
                            idempotencyKey = idempotencyKey,
                            roomEpoch = roomEpoch,
                            requestEpoch = requestEpoch,
                            epoch = safeInteger(obj["epoch"], 1L),
                            commitSequence = safeInteger(obj["commitSequence"], 1L),
                            commitSha256 = requireHex64(obj["commitSha256"]),
                        )
                    }
                    ConfidentialRecordedOperation.CLAIM_KEY_PACKAGE -> {
                        requireExactKeys(
                            obj,
                            setOf("idempotencyKey", "roomEpoch", "outcome", "operation", "requestEpoch", "epoch", "targetDeviceId", "keyPackageId"),
                        )
                        ConfidentialOperationOutcome.AcceptedClaim(
                            idempotencyKey = idempotencyKey,
                            roomEpoch = roomEpoch,
                            requestEpoch = requestEpoch,
                            epoch = safeInteger(obj["epoch"], 0L),
                            targetDeviceId = requireUuid(obj["targetDeviceId"]),
                            keyPackageId = requireUuid(obj["keyPackageId"]),
                        )
                    }
                }
                "refused" -> when (requireString(obj["reason"])) {
                    "refused" -> {
                        requireExactKeys(
                            obj,
                            setOf("idempotencyKey", "roomEpoch", "outcome", "operation", "requestEpoch", "reason", "status"),
                        )
                        val status = safeInteger(obj["status"], 400L)
                        if (status !in 400L..499L || status == 429L) violate()
                        ConfidentialOperationOutcome.Refused(
                            idempotencyKey = idempotencyKey,
                            roomEpoch = roomEpoch,
                            requestEpoch = requestEpoch,
                            operation = operation,
                            status = status.toInt(),
                        )
                    }
                    "superseded" -> {
                        requireExactKeys(
                            obj,
                            setOf("idempotencyKey", "roomEpoch", "outcome", "operation", "requestEpoch", "reason"),
                        )
                        if (roomEpoch <= requestEpoch) violate()
                        ConfidentialOperationOutcome.Superseded(
                            idempotencyKey = idempotencyKey,
                            roomEpoch = roomEpoch,
                            requestEpoch = requestEpoch,
                            operation = operation,
                        )
                    }
                    else -> violate()
                }
                else -> violate()
            }
        }

        internal fun parseRoomDiscovery(bytes: ByteArray): ConfidentialRoomDiscovery {
            val obj = parseObject(bytes)
            requireExactKeys(
                obj,
                setOf(
                    "roomId",
                    "channelId",
                    "epoch",
                    "algorithm",
                    "rekeyRequired",
                    "deviceIds",
                    "commitSequence",
                    "commitDigest",
                    "acceptedAt",
                    "verificationBundles",
                ),
            )
            val roomId = requireUuid(obj["roomId"])
            val channelId = requireUuid(obj["channelId"])
            val epoch = safeInteger(obj["epoch"], 0L)
            val algorithm = requireString(obj["algorithm"])
            val rekeyRequired = requireBool(obj["rekeyRequired"])
            val deviceIds = parseDeviceIdList(obj["deviceIds"], 1, 128)
            val commitSequence = safeInteger(obj["commitSequence"], 0L)
            val commitDigest = requireHex64(obj["commitDigest"])
            val acceptedAt = requireString(obj["acceptedAt"]).also { if (it.isEmpty()) violate() }
            val rawBundles = (obj["verificationBundles"] as? JsonValue.ArrayValue)?.values ?: violate()
            if (rawBundles.size > 128) violate()
            val allowedDevices = deviceIds.toHashSet()
            val seenBundles = HashSet<String>(rawBundles.size)
            val bundles = rawBundles.map { item ->
                val b = (item as? JsonValue.ObjectValue)?.fields ?: violate()
                requireExactKeys(
                    b,
                    setOf(
                        "deviceId",
                        "membershipId",
                        "revision",
                        "masterKey",
                        "selfSigningKey",
                        "signingKey",
                        "crossSigningSignature",
                        "deviceSignature",
                        "signature",
                    ),
                )
                val bundleDeviceId = requireUuid(b["deviceId"])
                if (bundleDeviceId !in allowedDevices || !seenBundles.add(bundleDeviceId)) violate()
                ConfidentialVerificationBundleEntry(
                    deviceId = bundleDeviceId,
                    membershipId = requireUuid(b["membershipId"]),
                    revision = safeInteger(b["revision"], 1L),
                    masterKey = decodeCanonicalBase64(b["masterKey"], 32, 32).first,
                    selfSigningKey = decodeCanonicalBase64(b["selfSigningKey"], 32, 32).first,
                    signingKey = decodeCanonicalBase64(b["signingKey"], 32, 32).first,
                    crossSigningSignature = decodeCanonicalBase64(b["crossSigningSignature"], 64, 64).first,
                    deviceSignature = decodeCanonicalBase64(b["deviceSignature"], 64, 64).first,
                    signature = decodeCanonicalBase64(b["signature"], 64, 64).first,
                )
            }
            return ConfidentialRoomDiscovery(
                roomId = roomId,
                channelId = channelId,
                epoch = epoch,
                algorithm = algorithm,
                rekeyRequired = rekeyRequired,
                deviceIds = deviceIds,
                commitSequence = commitSequence,
                commitDigest = commitDigest,
                acceptedAt = acceptedAt,
                verificationBundles = bundles,
            )
        }

        internal fun parseVerificationBundlePublished(bytes: ByteArray): ConfidentialVerificationBundlePublished {
            val obj = parseObject(bytes)
            requireExactKeys(obj, setOf("deviceId", "revision"))
            return ConfidentialVerificationBundlePublished(
                deviceId = requireUuid(obj["deviceId"]),
                revision = safeInteger(obj["revision"], 1L),
            )
        }

        internal fun parseKeyBackupMetadata(bytes: ByteArray): ConfidentialKeyBackupMetadata {
            val obj = parseObject(bytes)
            requireExactKeys(
                obj,
                setOf("backupEpoch", "kdfKind", "iterations", "capsuleSha256", "sourceDeviceId", "publishedAt"),
            )
            return extractBackupMetadata(obj)
        }

        internal fun parseKeyBackupArchive(bytes: ByteArray): ConfidentialKeyBackupArchive {
            val obj = parseObject(bytes)
            requireExactKeys(
                obj,
                setOf("backupEpoch", "kdfKind", "iterations", "capsuleSha256", "sourceDeviceId", "publishedAt", "capsule"),
            )
            val metadata = extractBackupMetadata(obj)
            val (_, capsule) = decodeCanonicalBase64(obj["capsule"], 42, 262_144)
            val digest = sha256Hex(capsule)
            if (digest != metadata.capsuleSha256) violate()
            return ConfidentialKeyBackupArchive(metadata, capsule)
        }

        private fun extractBackupMetadata(obj: Map<String, JsonValue>): ConfidentialKeyBackupMetadata {
            val backupEpoch = safeInteger(obj["backupEpoch"], 1L)
            val kdfKind = requireString(obj["kdfKind"])
            val iterations = safeInteger(obj["iterations"], 0L)
            when (kdfKind) {
                "recovery-key" -> if (iterations != 0L) violate()
                "passphrase" -> if (iterations !in 600_000L..2_000_000L) violate()
                else -> violate()
            }
            val capsuleSha256 = requireHex64(obj["capsuleSha256"])
            val sourceDeviceId = requireUuid(obj["sourceDeviceId"])
            val publishedAt = requireString(obj["publishedAt"]).also { if (it.isEmpty()) violate() }
            return ConfidentialKeyBackupMetadata(
                backupEpoch = backupEpoch,
                kdfKind = kdfKind,
                iterations = iterations,
                capsuleSha256 = capsuleSha256,
                sourceDeviceId = sourceDeviceId,
                publishedAt = publishedAt,
            )
        }

        internal fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
