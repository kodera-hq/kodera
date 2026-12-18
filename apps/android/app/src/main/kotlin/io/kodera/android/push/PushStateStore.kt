package io.kodera.android.push

import io.kodera.android.client.Dec3PushWakeupParser
import io.kodera.android.client.NativePushTransport
import io.kodera.android.client.NativePushValidation
import io.kodera.android.client.RustSessionVault
import io.kodera.android.client.SessionKeys
import io.kodera.android.domain.TrustPolicy
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Non-sensitive opaque room routing hint used when a background push wakeup arrives.
 * Never stores message text, sender display names, room titles, or room aliases (`DEC-3`).
 */
data class PushRoomRouteHint(
    val organisationId: String,
    val channelId: String? = null,
    val isConfidential: Boolean = false,
    val isDirect: Boolean = false,
)

/**
 * Sealed per-device push registration state stored under `filesDir/session/push-state.bin`
 * (excluded from cloud backup and device transfer).
 */
data class PersistedPushState(
    val unifiedPushInstanceToken: String? = null,
    val unifiedPushDistributorPackage: String? = null,
    val activeTransport: String? = null,
    val activePushkey: String? = null,
    val activeAppId: String = NativePushValidation.DEFAULT_APP_ID,
    val activeOrganisationId: String? = null,
    val activeIssuer: String? = null,
    val activeHomeserverOrigin: String? = null,
    val roomDirectory: Map<String, PushRoomRouteHint> = emptyMap(),
) {
    val parsedTransport: NativePushTransport? get() = activeTransport?.let(NativePushTransport::fromWire)

    companion object {
        const val MAX_ROOM_DIRECTORY_ENTRIES: Int = 512
    }
}

/**
 * AEAD-sealed (`AES-256-GCM`), owner-only (`0600`), atomic write-fsync-rename store for
 * `filesDir/session/push-state.bin`.
 */
class PushStateStore(
    private val file: File,
    private val keys: SessionKeys,
    private val sync: (File) -> Unit = RustSessionVault::fsync,
) {
    private val lock = Any()

    fun load(): PersistedPushState = synchronized(lock) {
        if (!file.isFile) return@synchronized PersistedPushState()
        return@synchronized try {
            val bytes = file.readBytes()
            if (bytes.size !in 29..MAX_SEALED_BYTES) {
                runCatching { Files.deleteIfExists(file.toPath()) }
                return@synchronized PersistedPushState()
            }
            val key = keys.existing() ?: return@synchronized PersistedPushState()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD(AAD)
            val plaintext = cipher.doFinal(bytes, 12, bytes.size - 12)
            try {
                sanitize(decodeJson(String(plaintext, Charsets.UTF_8)))
            } finally {
                plaintext.fill(0)
            }
        } catch (_: Exception) {
            runCatching { Files.deleteIfExists(file.toPath()) }
            PersistedPushState()
        }
    }

    fun save(state: PersistedPushState): Unit = synchronized(lock) {
        val sanitized = sanitize(state)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keys.getOrCreate())
        cipher.updateAAD(AAD)
        val plaintext = encodeJson(sanitized).toByteArray(Charsets.UTF_8)
        val sealed = try {
            cipher.iv + cipher.doFinal(plaintext)
        } finally {
            plaintext.fill(0)
        }
        require(sealed.size <= MAX_SEALED_BYTES) { "push state exceeds size bound" }
        val parent = file.parentFile ?: throw IOException("missing parent directory")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("cannot create session directory")
        }
        runCatching { Files.setPosixFilePermissions(parent.toPath(), DIR_PERMS) }
        val pending = File(parent, "${file.name}.pending")
        try {
            FileOutputStream(pending).use { out ->
                out.write(sealed)
                out.fd.sync()
            }
            runCatching { Files.setPosixFilePermissions(pending.toPath(), FILE_PERMS) }
            Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            runCatching { Files.setPosixFilePermissions(file.toPath(), FILE_PERMS) }
            sync(parent)
        } catch (err: Exception) {
            runCatching { pending.delete() }
            throw err
        }
    }

    fun update(transform: (PersistedPushState) -> PersistedPushState): PersistedPushState = synchronized(lock) {
        val next = sanitize(transform(load()))
        save(next)
        next
    }

    fun wipe(): Boolean = synchronized(lock) {
        var ok = true
        try {
            Files.deleteIfExists(file.toPath())
            file.parentFile?.takeIf { it.isDirectory }?.let { runCatching { sync(it) } }
        } catch (_: Exception) {
            ok = false
        }
        try {
            keys.destroy()
        } catch (_: Exception) {
            ok = false
        }
        ok
    }

    private fun sanitize(state: PersistedPushState): PersistedPushState {
        val token = state.unifiedPushInstanceToken?.takeIf { it.length in 16..128 && TrustPolicy.isVisibleASCII(it) }
        val dist = state.unifiedPushDistributorPackage?.takeIf { it.length in 1..256 && TrustPolicy.isVisibleASCII(it) }
        val transport = state.activeTransport?.takeIf { NativePushTransport.fromWire(it) != null }
        val pushkey = state.activePushkey?.let(NativePushValidation::validatePushkey)
        val appId = NativePushValidation.validateAppId(state.activeAppId) ?: NativePushValidation.DEFAULT_APP_ID
        val orgId = state.activeOrganisationId?.takeIf(TrustPolicy::canonicalNonNilUUID)
        val cleanRooms = LinkedHashMap<String, PushRoomRouteHint>()
        for ((roomId, hint) in state.roomDirectory.orEmpty()) {
            if (cleanRooms.size >= PersistedPushState.MAX_ROOM_DIRECTORY_ENTRIES) break
            if (!Dec3PushWakeupParser.validRoomId(roomId)) continue
            if (!TrustPolicy.canonicalNonNilUUID(hint.organisationId)) continue
            if (hint.channelId != null && !TrustPolicy.canonicalNonNilUUID(hint.channelId)) continue
            cleanRooms[roomId] = hint
        }
        return PersistedPushState(
            unifiedPushInstanceToken = token,
            unifiedPushDistributorPackage = dist,
            activeTransport = transport,
            activePushkey = pushkey,
            activeAppId = appId,
            activeOrganisationId = orgId,
            activeIssuer = state.activeIssuer?.takeIf { it.length in 1..2048 },
            activeHomeserverOrigin = state.activeHomeserverOrigin?.takeIf { it.length in 1..2048 },
            roomDirectory = cleanRooms,
        )
    }

    private companion object {
        const val MAX_SEALED_BYTES = 131_072
        val AAD = "io.kodera.app push-state v1".toByteArray(Charsets.US_ASCII)
        val FILE_PERMS = PosixFilePermissions.fromString("rw-------")
        val DIR_PERMS = PosixFilePermissions.fromString("rwx------")

        fun encodeJson(state: PersistedPushState): String {
            val root = JSONObject()
            state.unifiedPushInstanceToken?.let { root.put("up_token", it) }
            state.unifiedPushDistributorPackage?.let { root.put("up_dist", it) }
            state.activeTransport?.let { root.put("transport", it) }
            state.activePushkey?.let { root.put("pushkey", it) }
            root.put("app_id", state.activeAppId)
            state.activeOrganisationId?.let { root.put("org_id", it) }
            state.activeIssuer?.let { root.put("issuer", it) }
            state.activeHomeserverOrigin?.let { root.put("homeserver", it) }
            val rooms = JSONObject()
            for ((roomId, hint) in state.roomDirectory) {
                rooms.put(
                    roomId,
                    JSONObject().apply {
                        put("org_id", hint.organisationId)
                        hint.channelId?.let { put("channel_id", it) }
                        put("confidential", hint.isConfidential)
                        put("direct", hint.isDirect)
                    }
                )
            }
            root.put("rooms", rooms)
            return root.toString()
        }

        fun decodeJson(raw: String): PersistedPushState {
            val root = JSONObject(raw)
            fun optNonEmpty(obj: JSONObject, key: String): String? =
                if (obj.has(key) && !obj.isNull(key)) obj.optString(key, "").takeIf { it.isNotEmpty() } else null

            val rooms = LinkedHashMap<String, PushRoomRouteHint>()
            val roomsObj = root.optJSONObject("rooms")
            if (roomsObj != null) {
                val keys = roomsObj.keys()
                while (keys.hasNext()) {
                    val roomId = keys.next()
                    val entry = roomsObj.optJSONObject(roomId) ?: continue
                    val orgId = optNonEmpty(entry, "org_id") ?: continue
                    rooms[roomId] = PushRoomRouteHint(
                        organisationId = orgId,
                        channelId = optNonEmpty(entry, "channel_id"),
                        isConfidential = entry.optBoolean("confidential", false),
                        isDirect = entry.optBoolean("direct", false),
                    )
                }
            }
            return PersistedPushState(
                unifiedPushInstanceToken = optNonEmpty(root, "up_token"),
                unifiedPushDistributorPackage = optNonEmpty(root, "up_dist"),
                activeTransport = optNonEmpty(root, "transport"),
                activePushkey = optNonEmpty(root, "pushkey"),
                activeAppId = optNonEmpty(root, "app_id") ?: NativePushValidation.DEFAULT_APP_ID,
                activeOrganisationId = optNonEmpty(root, "org_id"),
                activeIssuer = optNonEmpty(root, "issuer"),
                activeHomeserverOrigin = optNonEmpty(root, "homeserver"),
                roomDirectory = rooms,
            )
        }
    }
}

/**
 * Owner-only (`0600`), atomic write-fsync-rename persistence for the `POST_NOTIFICATIONS`
 * refusal cooldown timestamp (`filesDir/session/push-prompt.txt`, excluded from backup).
 */
class PushPromptCooldownStore(
    private val file: File,
    private val sync: (File) -> Unit = RustSessionVault::fsync,
) {
    private val lock = Any()

    fun readLastDeclinedAtMs(): Long? = synchronized(lock) {
        if (!file.isFile) return@synchronized null
        val raw = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull() ?: return@synchronized null
        raw.toLongOrNull()?.takeIf { it > 0L }
    }

    fun writeLastDeclinedAtMs(epochMs: Long): Boolean = synchronized(lock) {
        if (epochMs <= 0L) return@synchronized false
        return@synchronized runCatching {
            val parent = file.parentFile ?: throw IOException("missing parent directory")
            if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("cannot create session directory")
            }
            runCatching { Files.setPosixFilePermissions(parent.toPath(), DIR_PERMS) }
            val pending = File(parent, "${file.name}.pending")
            FileOutputStream(pending).use { out ->
                out.write(epochMs.toString().toByteArray(Charsets.US_ASCII))
                out.fd.sync()
            }
            runCatching { Files.setPosixFilePermissions(pending.toPath(), FILE_PERMS) }
            Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            runCatching { Files.setPosixFilePermissions(file.toPath(), FILE_PERMS) }
            sync(parent)
            true
        }.getOrDefault(false)
    }

    fun clear(): Boolean = synchronized(lock) {
        return@synchronized try {
            Files.deleteIfExists(file.toPath())
            file.parentFile?.takeIf { it.isDirectory }?.let { runCatching { sync(it) } }
            true
        } catch (_: Exception) {
            false
        }
    }

    private companion object {
        val FILE_PERMS = PosixFilePermissions.fromString("rw-------")
        val DIR_PERMS = PosixFilePermissions.fromString("rwx------")
    }
}

/**
 * Enforces `POST_NOTIFICATIONS` permission prompt timing:
 * - Never prompts below Android 13 (API 33) or when permission is already granted.
 * - Prompts ONLY after the user opens a channel.
 * - Persists a 7-day refusal cooldown after denial (cleared on grant, sign-out, or account deletion).
 */
class NotificationPermissionPolicy(
    private val store: PushPromptCooldownStore,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    @Volatile private var promptInFlight = false

    fun shouldPromptOnChannelOpen(sdkInt: Int, isGranted: Boolean): Boolean {
        if (sdkInt < MIN_PROMPT_SDK || isGranted || promptInFlight) return false
        val lastDeclined = store.readLastDeclinedAtMs()
        if (lastDeclined != null) {
            val now = clockMs()
            if (now >= lastDeclined && (now - lastDeclined) < REFUSAL_COOLDOWN_MS) {
                return false
            }
        }
        return true
    }

    fun markPromptLaunched() {
        promptInFlight = true
    }

    fun onPermissionResult(granted: Boolean) {
        promptInFlight = false
        if (granted) {
            store.clear()
        } else {
            store.writeLastDeclinedAtMs(clockMs())
        }
    }

    fun clearOnSignOut(): Boolean {
        promptInFlight = false
        return store.clear()
    }

    companion object {
        const val MIN_PROMPT_SDK: Int = 33
        const val REFUSAL_COOLDOWN_MS: Long = 7L * 24L * 60L * 60L * 1000L
    }
}
