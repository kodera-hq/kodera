package io.kodera.g12.android

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.kodera.android.client.AccessToken
import io.kodera.android.client.AccessTokenProvider
import io.kodera.android.client.CoreRequester
import io.kodera.android.client.confidential.ConfidentialDeviceVerificationState
import io.kodera.android.client.confidential.ConfidentialEnvelopeKind
import io.kodera.android.client.confidential.ConfidentialRelayClient
import io.kodera.android.client.confidential.ConfidentialRelayEnvelope
import io.kodera.android.client.confidential.ConfidentialRelayError
import io.kodera.android.client.confidential.ConfidentialRelayFeatureGate
import io.kodera.android.client.confidential.ConfidentialRelayRequestSigner
import io.kodera.android.client.confidential.ConfidentialRelayResult
import io.kodera.android.client.confidential.ConfidentialRosterEntry
import io.kodera.android.client.confidential.verifyDiscoveredDevices
import io.kodera.android.domain.Kvkb1
import io.kodera.android.domain.Kvkb1Context
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.crypto.ConfidentialDevice
import io.kodera.crypto.ConfidentialFfiException
import io.kodera.crypto.ConfidentialRoomActor
import io.kodera.crypto.FfiBackupKdfKind
import io.kodera.crypto.FfiCasAcknowledgement
import io.kodera.crypto.FfiCasOutcome
import io.kodera.crypto.FfiDeviceAcknowledgement
import io.kodera.crypto.FfiEnvelopeKind
import io.kodera.crypto.FfiFeedEnvelope
import io.kodera.crypto.FfiFeedPage
import io.kodera.crypto.FfiHistoryPin
import io.kodera.crypto.FfiInitialRoomCasRequest
import io.kodera.crypto.FfiPendingDigest
import io.kodera.crypto.FfiPendingSend
import io.kodera.crypto.FfiRoomCasRequest
import io.kodera.crypto.FfiRoomDeviceSnapshot
import io.kodera.crypto.FfiRosterEntry
import io.kodera.crypto.FfiVaultScope
import io.kodera.crypto.HostVaultCallback
import io.kodera.crypto.createVault
import io.kodera.crypto.inspectKvkb1Header
import io.kodera.crypto.restoreMobileBackup
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private val gson = Gson()
private val b64Enc = Base64.getEncoder()
private val b64Dec = Base64.getDecoder()
private val rng = SecureRandom()

private fun sha256Bytes(data: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(data)

private fun sha256Hex(data: ByteArray): String =
    sha256Bytes(data).joinToString("") { "%02x".format(it.toInt() and 0xff) }

private fun hexEncode(data: ByteArray): String =
    data.joinToString("") { "%02x".format(it.toInt() and 0xff) }

private fun hexDecode(hex: String): ByteArray {
    require(hex.length % 2 == 0) { "invalid hex length" }
    return ByteArray(hex.length / 2) { i ->
        hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
}

private fun randomBytes(count: Int): ByteArray = ByteArray(count).also { rng.nextBytes(it) }

private fun canonicalUuid(): String = UUID.randomUUID().toString().lowercase()

private fun writeAtomic(file: File, bytes: ByteArray) {
    val tmp = File(file.parentFile, "${file.name}.tmp")
    tmp.writeBytes(bytes)
    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
}

/** Exact RFC 2898 PBKDF2-HMAC-SHA-512 matching `ConfidentialPbkdf2.kt`. */
private fun pbkdf2Sha512(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
    require(iterations in 600_000..2_000_000 && salt.size in 16..64)
    val password = passphrase.toByteArray(Charsets.UTF_8)
    val first = ByteArray(salt.size + 4)
    val u = ByteArray(64)
    val result = ByteArray(64)
    val derived = ByteArray(32)
    try {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(password, "HmacSHA512"))
        salt.copyInto(first)
        first[first.lastIndex] = 1
        mac.update(first)
        mac.doFinal(u, 0)
        u.copyInto(result)
        repeat(iterations - 1) {
            mac.update(u)
            mac.doFinal(u, 0)
            for (i in result.indices) result[i] = (result[i].toInt() xor u[i].toInt()).toByte()
        }
        result.copyInto(derived, endIndex = 32)
        return derived
    } finally {
        password.fill(0)
        first.fill(0)
        u.fill(0)
        result.fill(0)
    }
}

/** Builds an exact `KDH1` DeviceHttpRecord matching `packages/kodera-rs/src/device_http_record.rs`. */
private fun buildKdh1(
    recordId: String,
    accountId: String,
    organisationId: String,
    membershipId: String,
    publicKeyHex: String,
    nativeGeneration: Long,
    sealedDevice: ByteArray,
    admissionOpId: String,
    admissionBodySha256: String,
    deviceId: String,
    admissionResponseSha256: String,
): ByteArray {
    val sealedSha = sha256Hex(sealedDevice)
    val json = """{"version":1,"recordId":"$recordId","scope":["$accountId","$organisationId","$membershipId","$publicKeyHex"],"nativeGeneration":$nativeGeneration,"sealedSha256":"$sealedSha","admission":{"operationId":"$admissionOpId","bodySha256":"$admissionBodySha256","deviceId":"$deviceId","responseSha256":"$admissionResponseSha256"},"pending":null,"publication":null}"""
    val jsonBytes = json.toByteArray(Charsets.UTF_8)
    val out = ByteBuffer.allocate(8 + jsonBytes.size)
    out.put("KDH1".toByteArray(Charsets.US_ASCII))
    out.putInt(jsonBytes.size)
    out.put(jsonBytes)
    return out.array()
}

private fun <T> ConfidentialRelayResult<T>.requireSuccess(label: String): T = when (this) {
    is ConfidentialRelayResult.Success -> value
    is ConfidentialRelayResult.Failure -> throw RuntimeException("$label failed: $error")
}

private class StaticTokenProvider(private val token: String) : AccessTokenProvider {
    override fun accessToken(forceRefresh: Boolean): AccessToken = AccessToken(token, 1L)
    override fun endSession(token: AccessToken) {}
}

private data class PersistedPendingSend(
    val id: String,
    val ciphertextB64: String,
)

private data class PersistedVaultMeta(
    var vaultId: String,
    var accountId: String,
    var orgId: String,
    var membershipId: String,
    var deviceId: String,
    var publicKeyHex: String,
    var nativeGeneration: Long,
    var hostGeneration: Long,
    var recordId: String,
    var admissionOpId: String,
    var admissionBodySha256: String,
    var admissionResponseSha256: String,
    var roomId: String?,
    var roomEpoch: Long,
    var roomGeneration: Long,
    var marksGeneration: Long,
    var roomCursor: Long,
    var pendingSends: List<PersistedPendingSend>,
)

private class DiskRoomHost(
    val vaultDir: File,
    val meta: PersistedVaultMeta,
) : HostVaultCallback {
    private val lock = Any()
    private var roster: List<FfiRosterEntry> = emptyList()
    private var feedEnvelopes: List<FfiFeedEnvelope> = emptyList()
    private var feedHead: ULong = 0uL
    private var feedAtHead: Boolean = true
    private var feedPageId: String = canonicalUuid()

    fun updateFeed(
        roster: List<FfiRosterEntry>,
        envelopes: List<FfiFeedEnvelope>,
        head: ULong,
        atHead: Boolean,
    ) = synchronized(lock) {
        this.roster = roster
        this.feedEnvelopes = envelopes
        this.feedHead = head
        this.feedAtHead = atHead
        this.feedPageId = canonicalUuid()
    }

    fun persistMeta() {
        writeAtomic(File(vaultDir, "meta.json"), gson.toJson(meta).toByteArray(Charsets.UTF_8))
    }

    override fun checkCurrent(): Boolean = true

    override fun fetchRoster(): List<FfiRosterEntry> = synchronized(lock) { roster }

    override fun fetchFeedPage(afterSequence: ULong): FfiFeedPage = synchronized(lock) {
        val filtered = feedEnvelopes.filter { it.sequence > afterSequence }
        FfiFeedPage(
            pageId = feedPageId,
            after = afterSequence,
            head = if (feedHead > afterSequence) feedHead else afterSequence,
            atHead = feedAtHead,
            envelopes = filtered,
            stagedCommit = null,
        )
    }

    override fun pinHistory(pin: FfiHistoryPin) = synchronized(lock) {
        writeAtomic(File(vaultDir, "room_history.bin"), pin.sealedHistory)
    }

    override fun verifyHistoryPin(pin: FfiHistoryPin, ack: FfiCasAcknowledgement): Boolean = synchronized(lock) {
        pin.checkpointSha256.contentEquals(ack.checkpointSha256)
    }

    override fun compareAndSwapInitialRoom(req: FfiInitialRoomCasRequest): FfiCasOutcome = synchronized(lock) {
        if (meta.roomGeneration.toULong() != req.room.expectedRoomGeneration ||
            meta.marksGeneration.toULong() != req.room.expectedMarksGeneration
        ) {
            return FfiCasOutcome.Conflict
        }
        writeAtomic(File(vaultDir, "kdv1.bin"), req.sealedDevice)
        writeAtomic(File(vaultDir, "kdh1.bin"), req.deviceHttpRecord)
        writeAtomic(File(vaultDir, "room_checkpoint.bin"), req.room.checkpoint)
        writeAtomic(File(vaultDir, "room_marks.bin"), req.room.marks)
        req.room.historyPin?.let { writeAtomic(File(vaultDir, "room_history.bin"), it.sealedHistory) }
        meta.nativeGeneration = req.deviceNativeGeneration.toLong()
        meta.hostGeneration = req.deviceHostGeneration.toLong()
        meta.roomId = req.scope.roomId
        meta.roomEpoch = req.room.epoch.toLong()
        meta.roomGeneration = req.room.roomGeneration.toLong()
        meta.marksGeneration = req.room.marksGeneration.toLong()
        meta.roomCursor = req.room.cursor.toLong()
        meta.pendingSends = req.room.pendingSends.map {
            PersistedPendingSend(it.id, b64Enc.encodeToString(it.ciphertext))
        }
        persistMeta()
        val ack = FfiCasAcknowledgement(
            roomGeneration = req.room.roomGeneration,
            marksGeneration = req.room.marksGeneration,
            checkpointSha256 = sha256Bytes(req.room.checkpoint),
            marksSha256 = sha256Bytes(req.room.marks),
            pendingSends = req.room.pendingSends.map { FfiPendingDigest(it.id, sha256Bytes(it.ciphertext)) },
            device = FfiDeviceAcknowledgement(
                hostGeneration = req.deviceHostGeneration,
                nativeGeneration = req.deviceNativeGeneration,
                checkpointSha256 = sha256Bytes(req.sealedDevice),
                httpRecordSha256 = sha256Bytes(req.deviceHttpRecord),
            ),
        )
        FfiCasOutcome.Committed(ack)
    }

    override fun compareAndSwapRoom(req: FfiRoomCasRequest): FfiCasOutcome = synchronized(lock) {
        if (meta.roomGeneration.toULong() != req.expectedRoomGeneration ||
            meta.marksGeneration.toULong() != req.expectedMarksGeneration
        ) {
            return FfiCasOutcome.Conflict
        }
        writeAtomic(File(vaultDir, "room_checkpoint.bin"), req.checkpoint)
        writeAtomic(File(vaultDir, "room_marks.bin"), req.marks)
        req.historyPin?.let { writeAtomic(File(vaultDir, "room_history.bin"), it.sealedHistory) }
        meta.roomEpoch = req.epoch.toLong()
        meta.roomGeneration = req.roomGeneration.toLong()
        meta.marksGeneration = req.marksGeneration.toLong()
        meta.roomCursor = req.cursor.toLong()
        meta.pendingSends = req.pendingSends.map {
            PersistedPendingSend(it.id, b64Enc.encodeToString(it.ciphertext))
        }
        persistMeta()
        val ack = FfiCasAcknowledgement(
            roomGeneration = req.roomGeneration,
            marksGeneration = req.marksGeneration,
            checkpointSha256 = sha256Bytes(req.checkpoint),
            marksSha256 = sha256Bytes(req.marks),
            pendingSends = req.pendingSends.map { FfiPendingDigest(it.id, sha256Bytes(it.ciphertext)) },
            device = null,
        )
        FfiCasOutcome.Committed(ack)
    }
}

private class AndroidDriverSession {
    private var origin: String = ""
    private var organisationId: String = ""
    private var accountId: String = ""
    private var membershipId: String = ""
    private var bearerToken: String = ""
    private var vaultDir: File = File("/tmp")
    private var requester: CoreRequester? = null
    private var client: ConfidentialRelayClient? = null
    private var device: ConfidentialDevice? = null
    private var room: ConfidentialRoomActor? = null
    private var host: DiskRoomHost? = null
    private var masterKey: ByteArray = ByteArray(0)
    private var securityCode: List<String> = emptyList()

    private fun makeClient(origin: String, bearerToken: String): Pair<CoreRequester, ConfidentialRelayClient> {
        val req = CoreRequester(origin, LoopbackPolicy.ADMIT_FOR_DEVELOPMENT, StaticTokenProvider(bearerToken))
        val gate = ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true")
        return req to ConfidentialRelayClient(req, gate)
    }

    private fun mapEnvelope(env: ConfidentialRelayEnvelope): FfiFeedEnvelope {
        val kind = when (env.kind) {
            ConfidentialEnvelopeKind.APPLICATION -> FfiEnvelopeKind.APPLICATION
            ConfidentialEnvelopeKind.COMMIT -> FfiEnvelopeKind.COMMIT
            ConfidentialEnvelopeKind.WELCOME -> FfiEnvelopeKind.WELCOME
        }
        return FfiFeedEnvelope(
            id = env.id,
            kind = kind,
            epoch = env.epoch.toULong(),
            sequence = env.sequence.toULong(),
            senderDeviceId = env.senderDeviceId,
            ciphertext = env.ciphertext,
        )
    }

    private fun mapRoster(entries: List<ConfidentialRosterEntry>): List<FfiRosterEntry> =
        entries.map { FfiRosterEntry(it.deviceId, it.publicKey) }

    private fun parseRequestedRoster(obj: JsonObject): List<FfiRosterEntry>? {
        val arr = obj.getAsJsonArray("roster") ?: return null
        return arr.map { el ->
            val item = el.asJsonObject
            FfiRosterEntry(item.get("deviceId").asString, hexDecode(item.get("publicKeyHex").asString))
        }
    }

    fun initDevice(req: JsonObject): Map<String, Any?> {
        origin = req.get("origin").asString
        organisationId = req.get("organisationId").asString
        accountId = req.get("accountId").asString
        membershipId = req.get("membershipId").asString
        bearerToken = req.get("bearerToken").asString
        vaultDir = File(req.get("vaultDir").asString).apply { mkdirs() }
        val displayName = req.get("displayName")?.asString ?: "android-device"

        val (coreReq, relay) = makeClient(origin, bearerToken)
        requester?.close()
        requester = coreReq
        client = relay

        val vaultId = canonicalUuid()
        val hostSecret = randomBytes(32)
        writeAtomic(File(vaultDir, "host_secret.bin"), hostSecret)

        val scope = FfiVaultScope(vaultId, accountId, organisationId, membershipId, null)
        val created = createVault(scope, hostSecret, displayName.toByteArray(Charsets.UTF_8))
        val dev = created.device
        device = dev
        writeAtomic(File(vaultDir, "kmve1.bin"), created.kmve1Envelope)

        val regBody = dev.signRegisterDevice()
        val regOpId = canonicalUuid()
        val registered = relay.registerDevice(organisationId, regBody, regOpId).requireSuccess("registerDevice")
        val deviceId = registered.deviceId

        val admitted = dev.admitDevice(deviceId, created.nativeGeneration)
        val prepared = dev.prepareKeyPackage(admitted.nativeGeneration)
        val publishBody = dev.signPublishKeyPackage(prepared.packageId)
        relay.publishKeyPackage(organisationId, publishBody, canonicalUuid()).requireSuccess("publishKeyPackage")

        val pubKeyHex = hexEncode(created.devicePublicKey)
        val recordId = canonicalUuid()
        val regBodySha = sha256Hex(regBody)
        val regRespSha = sha256Hex("""{"deviceId":"$deviceId","signingKey":"${registered.signingKey}"}""".toByteArray(Charsets.UTF_8))
        val hostGen = prepared.nativeGeneration.toLong() + 1L
        val kdh1 = buildKdh1(
            recordId = recordId,
            accountId = accountId,
            organisationId = organisationId,
            membershipId = membershipId,
            publicKeyHex = pubKeyHex,
            nativeGeneration = prepared.nativeGeneration.toLong(),
            sealedDevice = prepared.deviceCheckpoint,
            admissionOpId = regOpId,
            admissionBodySha256 = regBodySha,
            deviceId = deviceId,
            admissionResponseSha256 = regRespSha,
        )
        dev.attachDeviceRecord(hostGen.toULong(), kdh1)
        writeAtomic(File(vaultDir, "kdv1.bin"), prepared.deviceCheckpoint)
        writeAtomic(File(vaultDir, "kdh1.bin"), kdh1)

        val bundle = dev.crossSigningBundle(1uL)
        relay.publishVerificationBundle(organisationId, bundle.requestBody, canonicalUuid())
            .requireSuccess("publishVerificationBundle")
        masterKey = bundle.masterKey
        securityCode = ConfidentialRelayRequestSigner.crossSigningSecurityCodeGroups(
            organisationId,
            deviceId,
            bundle.masterKey,
        )

        val meta = PersistedVaultMeta(
            vaultId = vaultId,
            accountId = accountId,
            orgId = organisationId,
            membershipId = membershipId,
            deviceId = deviceId,
            publicKeyHex = pubKeyHex,
            nativeGeneration = prepared.nativeGeneration.toLong(),
            hostGeneration = hostGen,
            recordId = recordId,
            admissionOpId = regOpId,
            admissionBodySha256 = regBodySha,
            admissionResponseSha256 = regRespSha,
            roomId = null,
            roomEpoch = 0L,
            roomGeneration = 0L,
            marksGeneration = 0L,
            roomCursor = 0L,
            pendingSends = emptyList(),
        )
        val diskHost = DiskRoomHost(vaultDir, meta)
        diskHost.persistMeta()
        host = diskHost

        return mapOf(
            "deviceId" to deviceId,
            "publicKeyHex" to pubKeyHex,
            "signingKeyB64" to b64Enc.encodeToString(created.devicePublicKey),
            "masterKeyB64" to b64Enc.encodeToString(bundle.masterKey),
            "securityCode" to securityCode,
            "nativeGeneration" to prepared.nativeGeneration.toLong(),
            "hostGeneration" to hostGen,
            "vaultId" to vaultId,
        )
    }

    fun discoverRoom(req: JsonObject): Map<String, Any?> {
        val roomId = req.get("roomId").asString
        val relay = requireNotNull(client)
        val diskHost = requireNotNull(host)
        val discovery = relay.discoverRoom(organisationId, roomId, diskHost.meta.deviceId)
            .requireSuccess("discoverRoom")
        // Verify all bundles locally using REAL Android :client `verifyDiscoveredDevices`.
        val verified = verifyDiscoveredDevices(organisationId, discovery)
        val devices = linkedMapOf<String, Any?>()
        for (item in verified) {
            val stateWire = when (item.state) {
                ConfidentialDeviceVerificationState.SIGNED -> "signed"
                ConfidentialDeviceVerificationState.MISSING -> "missing"
                ConfidentialDeviceVerificationState.INVALID -> "invalid"
            }
            devices[item.deviceId] = mapOf(
                "state" to stateWire,
                "revision" to item.revision,
                "signingKeyB64" to item.signingKey,
                "masterKeyB64" to item.masterKey,
                "securityCode" to item.securityCode?.split(" "),
            )
        }
        return mapOf(
            "epoch" to discovery.epoch,
            "rekeyRequired" to discovery.rekeyRequired,
            "deviceIds" to discovery.deviceIds,
            "devices" to devices,
        )
    }

    fun joinRoom(req: JsonObject): Map<String, Any?> {
        val roomId = req.get("roomId").asString
        val relay = requireNotNull(client)
        val dev = requireNotNull(device)
        val diskHost = requireNotNull(host)

        val page = relay.listEnvelopes(organisationId, roomId, diskHost.meta.deviceId, 0L)
            .requireSuccess("listEnvelopes(join)")
        val welcomeEnv = page.envelopes.firstOrNull { it.kind == ConfidentialEnvelopeKind.WELCOME }
            ?: throw RuntimeException("no welcome envelope found for Android device")

        val ffiEnvelopes = page.envelopes.map(::mapEnvelope)
        val pageRoster = parseRequestedRoster(req) ?: mapRoster(page.devices)
        val welcomeRoster = welcomeEnv.roster?.let(::mapRoster) ?: pageRoster
        val headSeq = (page.envelopes.maxOfOrNull { it.sequence } ?: welcomeEnv.sequence).toULong()
        diskHost.updateFeed(welcomeRoster, ffiEnvelopes, headSeq, !page.hasMore)

        val kdv1 = File(vaultDir, "kdv1.bin").readBytes()
        val kdh1 = File(vaultDir, "kdh1.bin").readBytes()
        val snapshot = FfiRoomDeviceSnapshot(
            deviceCheckpoint = kdv1,
            nativeGeneration = diskHost.meta.nativeGeneration.toULong(),
            hostGeneration = diskHost.meta.hostGeneration.toULong(),
            deviceHttpRecord = kdh1,
            marksGeneration = 0uL,
        )
        val actor = dev.openRoomActor(roomId, diskHost)
        room = actor
        actor.joinRoom(snapshot, mapEnvelope(welcomeEnv))

        var commitsApplied = 0
        for (env in page.envelopes) {
            if (env.sequence <= welcomeEnv.sequence) continue
            if (env.kind == ConfidentialEnvelopeKind.COMMIT) {
                val commitRoster = env.roster?.let(::mapRoster) ?: pageRoster
                diskHost.updateFeed(commitRoster, ffiEnvelopes, headSeq, !page.hasMore)
                actor.applyCommit()
                commitsApplied += 1
            }
        }
        return mapOf(
            "epoch" to diskHost.meta.roomEpoch,
            "cursor" to diskHost.meta.roomCursor,
            "joinedAtSequence" to welcomeEnv.sequence,
            "commitsApplied" to commitsApplied,
        )
    }

    fun sendMessage(req: JsonObject): Map<String, Any?> {
        val roomId = req.get("roomId").asString
        val text = req.get("text").asString
        val relay = requireNotNull(client)
        val actor = requireNotNull(room)

        val payloadObj = JsonObject().apply {
            addProperty("v", 1)
            addProperty("text", text)
            add("attachments", JsonArray())
        }
        val payloadBytes = gson.toJson(payloadObj).toByteArray(Charsets.UTF_8)
        val sealed = actor.sealApplicationMessage(payloadBytes)
        val accepted = relay.sendEnvelope(organisationId, roomId, sealed.sendRequestBody, canonicalUuid())
            .requireSuccess("sendEnvelope")
        return mapOf(
            "envelopeId" to accepted.envelopeId,
            "sequence" to accepted.sequence,
            "epoch" to accepted.epoch,
            "ciphertextB64" to b64Enc.encodeToString(sealed.ciphertext),
        )
    }

    fun sync(req: JsonObject): Map<String, Any?> {
        val roomId = req.get("roomId").asString
        val relay = requireNotNull(client)
        val actor = requireNotNull(room)
        val diskHost = requireNotNull(host)
        val explicitRoster = parseRequestedRoster(req)

        val messages = mutableListOf<Map<String, Any?>>()
        var commitsApplied = 0
        var safety = 0
        while (safety++ < 64) {
            val after = diskHost.meta.roomCursor
            val page = relay.listEnvelopes(organisationId, roomId, diskHost.meta.deviceId, after)
                .requireSuccess("listEnvelopes(sync)")
            val ffiEnvelopes = page.envelopes.map(::mapEnvelope)
            val pageRoster = explicitRoster ?: mapRoster(page.devices)
            val headSeq = (page.envelopes.maxOfOrNull { it.sequence } ?: after).toULong()
            diskHost.updateFeed(pageRoster, ffiEnvelopes, headSeq, !page.hasMore)
            if (page.envelopes.isEmpty()) break

            for (env in page.envelopes) {
                if (env.sequence <= diskHost.meta.roomCursor) continue
                when (env.kind) {
                    ConfidentialEnvelopeKind.WELCOME -> continue
                    ConfidentialEnvelopeKind.COMMIT -> {
                        val commitRoster = env.roster?.let(::mapRoster) ?: pageRoster
                        diskHost.updateFeed(commitRoster, ffiEnvelopes, headSeq, !page.hasMore)
                        actor.applyCommit()
                        commitsApplied += 1
                    }
                    ConfidentialEnvelopeKind.APPLICATION -> {
                        val opened = actor.openApplicationMessage()
                        actor.acknowledgeDelivery(opened.sequence)
                        if (opened.senderDeviceId != diskHost.meta.deviceId) {
                            val parsed = JsonParser.parseString(opened.message.toString(Charsets.UTF_8)).asJsonObject
                            messages.add(
                                mapOf(
                                    "sequence" to opened.sequence.toLong(),
                                    "epoch" to env.epoch,
                                    "senderDeviceId" to opened.senderDeviceId,
                                    "text" to parsed.get("text").asString,
                                )
                            )
                        }
                    }
                }
            }
            if (!page.hasMore) break
        }
        return mapOf(
            "epoch" to diskHost.meta.roomEpoch,
            "cursor" to diskHost.meta.roomCursor,
            "messages" to messages,
            "commitsApplied" to commitsApplied,
        )
    }

    fun coldRestore(req: JsonObject): Map<String, Any?> {
        origin = req.get("origin").asString
        bearerToken = req.get("bearerToken").asString
        vaultDir = File(req.get("vaultDir").asString)
        val roomId = req.get("roomId").asString

        val meta = gson.fromJson(File(vaultDir, "meta.json").readText(Charsets.UTF_8), PersistedVaultMeta::class.java)
        organisationId = meta.orgId
        accountId = meta.accountId
        membershipId = meta.membershipId

        val (coreReq, relay) = makeClient(origin, bearerToken)
        requester?.close()
        requester = coreReq
        client = relay

        val hostSecret = File(vaultDir, "host_secret.bin").readBytes()
        val kmve1 = File(vaultDir, "kmve1.bin").readBytes()
        val kdv1 = File(vaultDir, "kdv1.bin").readBytes()
        val kdh1 = File(vaultDir, "kdh1.bin").readBytes()
        val roomCheckpoint = File(vaultDir, "room_checkpoint.bin").readBytes()
        val roomMarks = File(vaultDir, "room_marks.bin").readBytes()
        val historyFile = File(vaultDir, "room_history.bin")
        val sealedHistory = if (historyFile.exists()) historyFile.readBytes() else null

        val scope = FfiVaultScope(meta.vaultId, meta.accountId, meta.orgId, meta.membershipId, meta.deviceId)
        val unlocked = ConfidentialDevice.unlockVault(
            scope = scope,
            kmve1Envelope = kmve1,
            hostSecret = hostSecret,
            deviceCheckpoint = kdv1,
            expectedDeviceKey = hexDecode(meta.publicKeyHex),
            expectedGeneration = meta.nativeGeneration.toULong(),
        )
        unlocked.attachDeviceRecord(meta.hostGeneration.toULong(), kdh1)
        device = unlocked

        val diskHost = DiskRoomHost(vaultDir, meta)
        parseRequestedRoster(req)?.let { diskHost.updateFeed(it, emptyList(), meta.roomCursor.toULong(), true) }
        host = diskHost

        val actor = unlocked.openRoomActor(roomId, diskHost)
        val pendingSends = meta.pendingSends.map { FfiPendingSend(it.id, b64Dec.decode(it.ciphertextB64)) }
        actor.restoreRoom(
            checkpoint = roomCheckpoint,
            marks = roomMarks,
            expectedEpoch = meta.roomEpoch.toULong(),
            expectedGeneration = meta.roomGeneration.toULong(),
            marksGeneration = meta.marksGeneration.toULong(),
            sealedHistory = sealedHistory,
            pendingSends = pendingSends,
        )
        room = actor

        val history = actor.readHistory()
        val historyTexts = history.map { it.text.toString(Charsets.UTF_8) }
        val bundle = unlocked.crossSigningBundle(2uL)
        masterKey = bundle.masterKey
        securityCode = ConfidentialRelayRequestSigner.crossSigningSecurityCodeGroups(
            meta.orgId,
            meta.deviceId,
            bundle.masterKey,
        )

        return mapOf(
            "deviceId" to meta.deviceId,
            "epoch" to meta.roomEpoch,
            "cursor" to meta.roomCursor,
            "historyCount" to history.size,
            "historyTexts" to historyTexts,
            "securityCode" to securityCode,
        )
    }

    fun probeRemovedAccess(req: JsonObject): Map<String, Any?> {
        val roomId = req.get("roomId").asString
        val epoch2Obj = req.getAsJsonObject("epoch2ValidEnvelope")
        val epoch3Obj = req.getAsJsonObject("epoch3Envelope")
        val relay = requireNotNull(client)
        val actor = requireNotNull(room)
        val diskHost = requireNotNull(host)
        val roster = parseRequestedRoster(req) ?: emptyList()

        // 1. Positive calibration: prove the exact injection/decrypt path succeeds on a valid
        //    epoch-2 ciphertext sealed before Carol's removal (without sealing any send beforehand!).
        val nextSeqEpoch2 = (diskHost.meta.roomCursor + 1L).toULong()
        val validEpoch2Env = FfiFeedEnvelope(
            id = canonicalUuid(),
            kind = FfiEnvelopeKind.APPLICATION,
            epoch = epoch2Obj.get("epoch").asLong.toULong(),
            sequence = nextSeqEpoch2,
            senderDeviceId = epoch2Obj.get("senderDeviceId").asString,
            ciphertext = b64Dec.decode(epoch2Obj.get("ciphertextB64").asString),
        )
        diskHost.updateFeed(roster, listOf(validEpoch2Env), validEpoch2Env.sequence, true)
        val openedCalibration = actor.openApplicationMessage()
        actor.acknowledgeDelivery(openedCalibration.sequence)
        val calibrationParsed = JsonParser.parseString(openedCalibration.message.toString(Charsets.UTF_8)).asJsonObject
        val calibrationText = calibrationParsed.get("text").asString

        // 2a. Plaintext epoch metadata guard: feed Alice's epoch-3 ciphertext with its genuine
        //     epoch=3 header through the EXACT SAME injection path (zero prior send sealed!)
        //     and require the exact `ConfidentialFfiException.EpochMismatch` exception.
        val nextSeqEpoch3 = (diskHost.meta.roomCursor + 1L).toULong()
        val epoch3Ciphertext = b64Dec.decode(epoch3Obj.get("ciphertextB64").asString)
        val epoch3SenderId = epoch3Obj.get("senderDeviceId").asString
        val injectedEpoch3Env = FfiFeedEnvelope(
            id = epoch3Obj.get("id").asString,
            kind = FfiEnvelopeKind.APPLICATION,
            epoch = epoch3Obj.get("epoch").asLong.toULong(),
            sequence = nextSeqEpoch3,
            senderDeviceId = epoch3SenderId,
            ciphertext = epoch3Ciphertext,
        )
        diskHost.updateFeed(roster, listOf(injectedEpoch3Env), injectedEpoch3Env.sequence, true)
        var mlsDecryptRefused = false
        var mlsDecryptError: String? = null
        try {
            actor.openApplicationMessage()
            mlsDecryptRefused = false
        } catch (ex: ConfidentialFfiException.EpochMismatch) {
            mlsDecryptRefused = true
            mlsDecryptError = ex.javaClass.simpleName
        }

        // 2b. Cryptographic OpenMLS forward-secrecy proof: inject the EXACT SAME epoch-3
        //     ciphertext with forged metadata `epoch = 2` so it bypasses the plaintext
        //     `envelope.epoch != self.epoch()` check and enters OpenMLS `group.process_message(...)`.
        //     Must fail closed with exact `ConfidentialFfiException.AuthenticationFailed`!
        val forgedEpoch2Env = FfiFeedEnvelope(
            id = canonicalUuid(),
            kind = FfiEnvelopeKind.APPLICATION,
            epoch = 2uL,
            sequence = nextSeqEpoch3,
            senderDeviceId = epoch3SenderId,
            ciphertext = epoch3Ciphertext,
        )
        diskHost.updateFeed(roster, listOf(forgedEpoch2Env), forgedEpoch2Env.sequence, true)
        var mlsForgedEpochCryptoRefused = false
        var mlsForgedEpochCryptoError: String? = null
        try {
            actor.openApplicationMessage()
            mlsForgedEpochCryptoRefused = false
        } catch (ex: ConfidentialFfiException.AuthenticationFailed) {
            mlsForgedEpochCryptoRefused = true
            mlsForgedEpochCryptoError = ex.javaClass.simpleName
        }

        // 3. Live Core GET envelopes after removal: must refuse strictly with 403/404 and never expose epoch 3.
        var coreGetStatus = 200
        var coreGetEpoch3Visible = false
        var coreGetError: String? = null
        when (val listRes = relay.listEnvelopes(organisationId, roomId, diskHost.meta.deviceId, diskHost.meta.roomCursor)) {
            is ConfidentialRelayResult.Success -> {
                coreGetEpoch3Visible = listRes.value.envelopes.any { it.epoch >= 3L }
            }
            is ConfidentialRelayResult.Failure -> {
                coreGetError = listRes.error.toString()
                coreGetStatus = when (val e = listRes.error) {
                    is ConfidentialRelayError.Problem -> e.problem.status
                    is ConfidentialRelayError.HttpStatus -> e.status
                    else -> -1
                }
            }
        }

        // 4. Live Core POST envelope at Carol's stale epoch: must be refused strictly with 403/404.
        val payloadBytes = """{"v":1,"text":"unauthorized post-removal probe","attachments":[]}""".toByteArray(Charsets.UTF_8)
        val sealed = actor.sealApplicationMessage(payloadBytes)
        var coreSendStatus = 201
        var coreSendRefused = false
        var coreSendError: String? = null
        when (val sendRes = relay.sendEnvelope(organisationId, roomId, sealed.sendRequestBody, canonicalUuid())) {
            is ConfidentialRelayResult.Success -> {
                coreSendRefused = false
            }
            is ConfidentialRelayResult.Failure -> {
                coreSendRefused = true
                coreSendError = sendRes.error.toString()
                coreSendStatus = when (val e = sendRes.error) {
                    is ConfidentialRelayError.Problem -> e.problem.status
                    is ConfidentialRelayError.HttpStatus -> e.status
                    else -> -1
                }
            }
        }

        return mapOf(
            "calibrationDecryptedText" to calibrationText,
            "coreGetStatus" to coreGetStatus,
            "coreGetEpoch3Visible" to coreGetEpoch3Visible,
            "coreGetError" to coreGetError,
            "coreSendStatus" to coreSendStatus,
            "coreSendRefused" to coreSendRefused,
            "coreSendError" to coreSendError,
            "mlsDecryptRefused" to mlsDecryptRefused,
            "mlsDecryptError" to mlsDecryptError,
            "mlsForgedEpochCryptoRefused" to mlsForgedEpochCryptoRefused,
            "mlsForgedEpochCryptoError" to mlsForgedEpochCryptoError,
        )
    }

    fun restoreKeyBackup(req: JsonObject): Map<String, Any?> {
        val targetOrigin = req.get("origin").asString
        val orgId = req.get("organisationId").asString
        val acctId = req.get("accountId").asString
        val memId = req.get("membershipId").asString
        val token = req.get("bearerToken").asString
        val expectedEpoch = req.get("expectedBackupEpoch").asLong
        val mode = req.get("mode").asString
        val expectedKeyHex = req.get("expectedDeviceKeyHex").asString
        val expectedNativeGen = req.get("expectedNativeGeneration").asLong
        val vaultId = req.get("vaultId").asString
        val deviceId = req.get("deviceId").asString

        val (tempReq, relay) = makeClient(targetOrigin, token)
        try {
            val fetched = relay.getKeyBackup(orgId).requireSuccess("getKeyBackup")
            val capsule = fetched.capsule

            // Pre-PBKDF2 header inspection in BOTH io.kodera.android.domain.Kvkb1 AND Rust FFI inspectKvkb1Header!
            val domainHeader = Kvkb1.validateRelayKvkb1Capsule(
                capsule,
                Kvkb1Context(orgId, acctId, expectedEpoch),
            )
            val ffiHeader = inspectKvkb1Header(capsule, orgId, acctId, expectedEpoch.toULong())
            require(domainHeader.salt.contentEquals(ffiHeader.salt) && domainHeader.iterations.toUInt() == ffiHeader.iterations) {
                "domain vs FFI KVKB1 header mismatch"
            }

            val backupSecret = when (mode) {
                "passphrase" -> {
                    require(ffiHeader.kdfKind == FfiBackupKdfKind.PASSPHRASE) { "expected passphrase kdfKind" }
                    pbkdf2Sha512(req.get("passphrase").asString, ffiHeader.salt, ffiHeader.iterations.toInt())
                }
                "recovery-key" -> {
                    require(ffiHeader.kdfKind == FfiBackupKdfKind.RECOVERY_KEY && ffiHeader.iterations == 0u) {
                        "expected recovery-key kdfKind with 0 iterations"
                    }
                    Kvkb1.parseRecoveryKey(req.get("recoveryKey").asString)
                }
                else -> throw IllegalArgumentException("unsupported restore mode: $mode")
            }

            val scope = FfiVaultScope(vaultId, acctId, orgId, memId, deviceId)
            val expectedKey = hexDecode(expectedKeyHex)
            val newHostSecret = randomBytes(32)
            val fencedMarkerPath = req.get("fencedIncarnationMarkerPath")?.asString
                ?: throw IllegalArgumentException("missing fencedIncarnationMarkerPath")
            val expectedFencedDeviceId = req.get("expectedFencedDeviceId")?.asString
                ?: throw IllegalArgumentException("missing expectedFencedDeviceId")
            val markerFile = File(fencedMarkerPath)
            require(markerFile.isFile) {
                "refusing restore: prior incarnation tombstone not found at $fencedMarkerPath"
            }
            val markerJson = JsonParser.parseString(markerFile.readText(Charsets.UTF_8)).asJsonObject
            val priorIncarnationActuallyFenced =
                markerJson.get("fenced")?.asBoolean == true &&
                    markerJson.get("deviceId")?.asString == expectedFencedDeviceId &&
                    markerJson.get("organisationId")?.asString == orgId
            require(priorIncarnationActuallyFenced) {
                "refusing restore: prior incarnation tombstone identity mismatch at $fencedMarkerPath"
            }

            var negativeUnfencedError: String? = null
            if (req.get("testNegativeUnfenced")?.asBoolean == true) {
                try {
                    restoreMobileBackup(
                        scope, capsule, expectedEpoch.toULong(), backupSecret, newHostSecret,
                        false, expectedKey, expectedNativeGen.toULong(),
                    )
                    throw RuntimeException("unfenced restore unexpectedly succeeded")
                } catch (ex: ConfidentialFfiException.RestoreRequired) {
                    negativeUnfencedError = ex.javaClass.simpleName
                }
            }

            var negativeWrongSecretError: String? = null
            if (req.get("testNegativeWrongSecret")?.asBoolean == true) {
                val wrongSecret = backupSecret.copyOf().also { it[0] = (it[0].toInt() xor 0xff).toByte() }
                try {
                    restoreMobileBackup(
                        scope, capsule, expectedEpoch.toULong(), wrongSecret, newHostSecret,
                        priorIncarnationActuallyFenced, expectedKey, expectedNativeGen.toULong(),
                    )
                    throw RuntimeException("wrong-secret restore unexpectedly succeeded")
                } catch (ex: ConfidentialFfiException.InvalidBackupSecret) {
                    negativeWrongSecretError = ex.javaClass.simpleName
                }
            }

            val restored = restoreMobileBackup(
                scope, capsule, expectedEpoch.toULong(), backupSecret, newHostSecret,
                priorIncarnationActuallyFenced, expectedKey, expectedNativeGen.toULong(),
            )
            try {
                val bundle = restored.device.crossSigningBundle(2uL)
                val restoredCode = ConfidentialRelayRequestSigner.crossSigningSecurityCodeGroups(
                    orgId,
                    deviceId,
                    bundle.masterKey,
                )
                val out = linkedMapOf<String, Any?>(
                    "restoredPublicKeyHex" to hexEncode(restored.devicePublicKey),
                    "restoredMasterKeyB64" to b64Enc.encodeToString(bundle.masterKey),
                    "restoredSecurityCode" to restoredCode,
                    "headerKdfKind" to domainHeader.kdfKind,
                    "headerIterations" to domainHeader.iterations,
                    "restoredNativeGeneration" to restored.nativeGeneration.toLong(),
                )
                if (negativeUnfencedError != null) out["negativeUnfencedError"] = negativeUnfencedError
                if (negativeWrongSecretError != null) out["negativeWrongSecretError"] = negativeWrongSecretError
                return out
            } finally {
                restored.device.closeHandle()
                restored.device.close()
            }
        } finally {
            tempReq.close()
        }
    }

    fun shutdown() {
        room?.closeHandle()
        room?.close()
        room = null
        device?.closeHandle()
        device?.close()
        device = null
        requester?.close()
        requester = null
    }
}

fun main() {
    val session = AndroidDriverSession()
    val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
    while (true) {
        val line = reader.readLine() ?: break
        val trimmed = line.trim()
        if (trimmed.isEmpty()) continue
        val response: Map<String, Any?> = try {
            val req = JsonParser.parseString(trimmed).asJsonObject
            val op = req.get("op").asString
            val data: Map<String, Any?> = when (op) {
                "init_device" -> session.initDevice(req)
                "discover_room" -> session.discoverRoom(req)
                "join_room" -> session.joinRoom(req)
                "send_message" -> session.sendMessage(req)
                "sync" -> session.sync(req)
                "cold_restore" -> session.coldRestore(req)
                "probe_removed_access" -> session.probeRemovedAccess(req)
                "restore_key_backup" -> session.restoreKeyBackup(req)
                "shutdown" -> {
                    session.shutdown()
                    println(gson.toJson(mapOf("ok" to true, "bye" to true)))
                    System.out.flush()
                    break
                }
                else -> throw IllegalArgumentException("unknown op: $op")
            }
            linkedMapOf<String, Any?>("ok" to true).apply { putAll(data) }
        } catch (ex: Throwable) {
            mapOf("ok" to false, "error" to "${ex.javaClass.simpleName}: ${ex.message}")
        }
        println(gson.toJson(response))
        System.out.flush()
    }
}
