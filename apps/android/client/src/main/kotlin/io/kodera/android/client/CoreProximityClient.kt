package io.kodera.android.client

import io.kodera.android.domain.TrustPolicy
import com.google.gson.JsonObject
import com.google.gson.JsonArray
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Volatile workspace radio material; intentionally has no diagnostic data-class representation. */
class ProximityBootstrap(val workspaceId: String, val scopeTag: String, val epoch: Long,
    val epochExpiresAtUnixSeconds: Long, epochMacKey: ByteArray) {
    val epochMacKey: ByteArray = epochMacKey.copyOf()
    override fun toString(): String = "ProximityBootstrap(<redacted>)"
}

data class ProximityCheckInReceipt(val workspaceId: String, val eventScope: String, val handle: String,
    val statusNote: String, val rollingPseudonym: String, val epoch: Long, val ttlSeconds: Long,
    val expiresAt: Long, val gpsPersisted: Boolean)

data class ProximityBrokerPeer(val handle: String, val statusNote: String, val rollingPseudonym: String,
    val transport: String, val distanceBand: String, val expiresInSeconds: Long, val expiresAt: Long)

data class ObservedProximityToken(val beaconTokenHex: String, val distanceBand: String, val transport: String)

class ProximityRefusedException : Exception("Proximity access refused")
class ProximityUnavailableException : Exception("Proximity unavailable")
open class ProximityInvalidException(message: String = "Invalid proximity data") : Exception(message)
class ProximityReceiptMalformedException : ProximityInvalidException("Malformed proximity check-in receipt")

/** Access remains subject to Core's current workspace membership on every explicit bootstrap. */
class CoreProximityClient(private val requester: CoreRequester,
    private val clockUnixSeconds: () -> Long = { System.currentTimeMillis() / 1_000L }) {
    fun bootstrap(workspaceId: String): ProximityBootstrap? {
        if (!TrustPolicy.canonicalNonNilUUID(workspaceId)) return null
        val body = "{\"workspace_id\":\"$workspaceId\",\"event_scope\":\"default\"}".toByteArray(Charsets.UTF_8)
        return when (val reply = requester.post("/api/v1/proximity/bootstrap", body) { response ->
            if (response.code != 200) null else {
                val bytes = CoreRequester.bounded(response.body.byteStream())
                if (bytes == null) null else try { decode(bytes, workspaceId, clockUnixSeconds()) }
                catch (_: DiscoveryDecodingException) { null }
            }
        }) {
            is CoreReply.Answered -> reply.value
            CoreReply.Forbidden, CoreReply.SignedOut -> throw ProximityRefusedException()
            else -> null
        }
    }

    fun checkIn(workspaceId: String, beaconTokenHex: String, ttlSeconds: Long, statusNote: String,
        handle: String? = null, transport: String = "hybrid", distanceBand: String = "near"): ProximityCheckInReceipt {
        validateWorkspace(workspaceId)
        if (!hex(beaconTokenHex, 64) || ttlSeconds !in 60..7200 || !validNote(statusNote) ||
            (handle != null && !validHandle(handle)) || transport !in transports || distanceBand !in bands) invalid()
        val body = scopeBody(workspaceId).apply {
            addProperty("beacon_token", beaconTokenHex)
            addProperty("ttl_seconds", ttlSeconds)
            addProperty("status_note", statusNote)
            if (handle != null) addProperty("handle", handle)
            addProperty("transport", transport)
            addProperty("distance_band", distanceBand)
        }
        return answer(requester.post("/api/v1/proximity/checkin", body.bytes()) { response ->
            requireStatus(response.code, 201)
            try {
                decodeReceipt(readBody(response), workspaceId, ttlSeconds)
            } catch (_: ProximityInvalidException) {
                throw ProximityReceiptMalformedException()
            }
        })
    }

    fun resolve(workspaceId: String, observedTokens: List<ObservedProximityToken>): List<ProximityBrokerPeer> {
        validateWorkspace(workspaceId)
        if (observedTokens.size > 32 || observedTokens.any {
            !hex(it.beaconTokenHex, 64) || it.transport !in transports || it.distanceBand !in bands
        }) invalid()
        val body = scopeBody(workspaceId).apply {
            add("observed_tokens", JsonArray().apply {
                observedTokens.forEach { token -> add(JsonObject().apply {
                    addProperty("beacon_token", token.beaconTokenHex)
                    addProperty("distance_band", token.distanceBand)
                    addProperty("transport", token.transport)
                }) }
            })
        }
        return answer(requester.post("/api/v1/proximity/resolve", body.bytes()) { response ->
            requireStatus(response.code, 200)
            decodePeers(readBody(response), workspaceId, false)
        })
    }

    fun nearby(workspaceId: String): List<ProximityBrokerPeer> {
        validateWorkspace(workspaceId)
        return answer(requester.get("/api/v1/proximity/nearby",
            listOf("workspace_id" to workspaceId, "event_scope" to "default")) { response ->
            requireStatus(response.code, 200)
            decodePeers(readBody(response), workspaceId, true)
        })
    }

    /** Presence departure is best effort and never holds its caller longer than three seconds. */
    fun departPresence(workspaceId: String) {
        if (!TrustPolicy.canonicalNonNilUUID(workspaceId)) return
        val task = FutureTask { requester.postWithin("/api/v1/proximity/checkout", scopeBody(workspaceId).bytes(), 3000) { Unit }; Unit }
        Thread(task, "proximity-departure").apply { isDaemon = true; start() }
        try { task.get(3, TimeUnit.SECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        catch (_: Exception) { }
        finally { task.cancel(true) }
    }

    private fun scopeBody(workspaceId: String) = JsonObject().apply {
        addProperty("workspace_id", workspaceId)
        addProperty("event_scope", "default")
    }

    private fun JsonObject.bytes() = toString().toByteArray(Charsets.UTF_8)
    private fun readBody(response: okhttp3.Response): ByteArray =
        CoreRequester.bounded(response.body.byteStream()) ?: invalid()

    private fun requireStatus(actual: Int, expected: Int) {
        if (actual == expected) return
        if (actual in 400..499) throw ProximityRefusedException()
        throw ProximityUnavailableException()
    }

    private fun <T> answer(reply: CoreReply<T>): T = when (reply) {
        is CoreReply.Answered -> reply.value
        CoreReply.Forbidden, CoreReply.SignedOut -> throw ProximityRefusedException()
        else -> throw ProximityUnavailableException()
    }

    internal companion object {
        private val transports = setOf("ble", "mdns_quic", "hybrid")
        private val bands = setOf("immediate", "near", "ambient")
        private fun invalid(): Nothing = throw ProximityInvalidException()
        private fun validateWorkspace(id: String) { if (!TrustPolicy.canonicalNonNilUUID(id)) invalid() }
        private fun hex(value: String, length: Int) = value.length == length && value.all { it in '0'..'9' || it in 'a'..'f' }
        private fun validHandle(value: String) = Regex("[a-z0-9][a-z0-9_-]{1,31}").matches(value)
        internal fun validNote(value: String): Boolean = value.scalarCount() <= 80 && value.codePoints().allMatch {
            Character.getType(it) !in setOf(Character.CONTROL.toInt(), Character.FORMAT.toInt(),
                Character.SURROGATE.toInt(), Character.PRIVATE_USE.toInt(), Character.UNASSIGNED.toInt())
        }

        internal fun decodeReceipt(data: ByteArray, workspaceId: String, ttlSeconds: Long): ProximityCheckInReceipt = try {
            decoded {
                val f = StrictJson.parse(data).objectValue()
                if (f.keys != setOf("workspace_id", "event_scope", "handle", "status_note", "rolling_pseudonym",
                        "epoch", "ttl_seconds", "expires_at", "gps_persisted")) invalid()
                checkScope(f, workspaceId)
                val handle = f.getValue("handle").stringValue()
                val note = f.getValue("status_note").stringValue()
                val pseudonym = f.getValue("rolling_pseudonym").stringValue()
                val epoch = f.getValue("epoch").integerValue()
                val ttl = f.getValue("ttl_seconds").integerValue()
                val expires = f.getValue("expires_at").integerValue()
                val gps = (f.getValue("gps_persisted") as? JsonValue.BooleanValue)?.value ?: invalid()
                if (!validHandle(handle) || !validNote(note) || !hex(pseudonym, 16) || epoch !in 0..0xFFFF_FFFFL ||
                    ttl !in 1..7200 || ttl != ttlSeconds || expires < 0 || gps) invalid()
                ProximityCheckInReceipt(workspaceId, "default", handle, note, pseudonym, epoch, ttl, expires, gps)
            }
        } catch (_: ProximityInvalidException) {
            throw ProximityReceiptMalformedException()
        }

        internal fun decodePeers(data: ByteArray, workspaceId: String, nearby: Boolean): List<ProximityBrokerPeer> = decoded {
            val f = StrictJson.parse(data, CoreRequester.BODY_LIMIT).objectValue()
            val keys = if (nearby) setOf("workspace_id", "event_scope", "self", "peers") else setOf("workspace_id", "event_scope", "peers")
            if (f.keys != keys) invalid()
            checkScope(f, workspaceId)
            if (nearby) {
                val own = f.getValue("self").objectValue()
                if (own.keys != setOf("handle", "status_note", "expires_in_seconds", "expires_at") ||
                    !validHandle(own.getValue("handle").stringValue()) || !validNote(own.getValue("status_note").stringValue()) ||
                    own.getValue("expires_in_seconds").integerValue() !in 0..7200 || own.getValue("expires_at").integerValue() < 0) invalid()
            }
            val peers = f.getValue("peers").arrayValue()
            if (peers.size > 512) invalid()
            val seen = HashSet<String>()
            peers.map { value ->
                val peer = value.objectValue()
                if (peer.keys != setOf("handle", "status_note", "rolling_pseudonym", "transport", "distance_band",
                        "expires_in_seconds", "expires_at")) invalid()
                val handle = peer.getValue("handle").stringValue()
                val note = peer.getValue("status_note").stringValue()
                val pseudonym = peer.getValue("rolling_pseudonym").stringValue()
                val transport = peer.getValue("transport").stringValue()
                val band = peer.getValue("distance_band").stringValue()
                val remaining = peer.getValue("expires_in_seconds").integerValue()
                val expires = peer.getValue("expires_at").integerValue()
                if (!validHandle(handle) || !validNote(note) || !hex(pseudonym, 16) || !seen.add(pseudonym) ||
                    transport !in transports || band !in bands || remaining !in 0..7200 || expires < 0) invalid()
                ProximityBrokerPeer(handle, note, pseudonym, transport, band, remaining, expires)
            }
        }

        private fun checkScope(fields: Map<String, JsonValue>, workspaceId: String) {
            validateWorkspace(workspaceId)
            if (fields.getValue("workspace_id").stringValue() != workspaceId || fields.getValue("event_scope").stringValue() != "default") invalid()
        }

        private fun <T> decoded(block: () -> T): T = try { block() }
            catch (_: DiscoveryDecodingException) { invalid() }

        fun decode(data: ByteArray, workspaceId: String, nowUnixSeconds: Long = System.currentTimeMillis() / 1_000L): ProximityBootstrap {
            if (!TrustPolicy.canonicalNonNilUUID(workspaceId)) refused()
            val fields = StrictJson.parse(data).objectValue()
            if (fields.keys != setOf("workspace_id", "event_scope", "epoch_mac_key", "epoch", "epoch_expires_at", "epoch_rotation_seconds")) refused()
            if (fields.getValue("workspace_id").stringValue() != workspaceId || fields.getValue("event_scope").stringValue() != "default") refused()
            val epoch = fields.getValue("epoch").integerValue()
            val expires = fields.getValue("epoch_expires_at").integerValue()
            if (nowUnixSeconds < 0 || fields.getValue("epoch_rotation_seconds").integerValue() != 900L || epoch !in 0..0xFFFF_FFFFL ||
                epoch != nowUnixSeconds / 900L || expires != (epoch + 1) * 900L || expires <= nowUnixSeconds) refused()
            val hex = fields.getValue("epoch_mac_key").stringValue()
            if (hex.length != 64 || !hex.all { it in '0'..'9' || it in 'a'..'f' }) refused()
            val key = ByteArray(32) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
            if (key.all { it == 0.toByte() }) refused()
            return ProximityBootstrap(workspaceId, "default", epoch, expires, key)
        }
    }
}
