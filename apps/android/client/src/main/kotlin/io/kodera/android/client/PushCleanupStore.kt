package io.kodera.android.client

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import io.kodera.android.domain.IssuerAdmission
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.domain.TrustPolicy
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Durable pending push unregistration record persisted whenever a Core push deletion or
 * Matrix `/_matrix/client/v3/pushers/set` (`kind: null`) cannot complete immediately due to
 * a transient network or storage outage.
 *
 * All serialized keys are pinned via [@SerializedName] so R8/ProGuard minification never breaks
 * compatibility across releases. Sealed at rest with AES-256-GCM under a dedicated Keystore key
 * inside `filesDir/session/push-cleanup` (excluded from cloud backup and device transfer).
 */
class PendingPushCleanup(
    @SerializedName("id")
    val id: String,
    @SerializedName("app_id")
    val appId: String,
    @SerializedName("pushkey")
    val pushkey: String,
    @SerializedName("core_device_id")
    val coreDeviceId: String? = null,
    @SerializedName("issuer")
    val issuer: String? = null,
    @SerializedName("organisation_id")
    val organisationId: String? = null,
    @SerializedName("matrix_homeserver_origin")
    val matrixHomeserverOrigin: String? = null,
    @SerializedName("matrix_access_token")
    val matrixAccessToken: String? = null,
    @SerializedName("core_pending")
    val corePending: Boolean = coreDeviceId != null,
    @SerializedName("matrix_pending")
    val matrixPending: Boolean = matrixHomeserverOrigin != null && matrixAccessToken != null,
    @SerializedName("created_at_ms")
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    val isComplete: Boolean get() = !corePending && !matrixPending

    fun isExpired(nowMs: Long, ttlMs: Long = PushCleanupStore.MAX_PENDING_AGE_MS): Boolean =
        createdAtMs <= 0L || (nowMs > createdAtMs && (nowMs - createdAtMs) >= ttlMs)

    fun markCoreDone(): PendingPushCleanup = PendingPushCleanup(
        id = id,
        appId = appId,
        pushkey = pushkey,
        coreDeviceId = coreDeviceId,
        issuer = issuer,
        organisationId = organisationId,
        matrixHomeserverOrigin = matrixHomeserverOrigin,
        matrixAccessToken = matrixAccessToken,
        corePending = false,
        matrixPending = matrixPending,
        createdAtMs = createdAtMs,
    )

    fun markMatrixDone(): PendingPushCleanup = PendingPushCleanup(
        id = id,
        appId = appId,
        pushkey = pushkey,
        coreDeviceId = coreDeviceId,
        issuer = issuer,
        organisationId = organisationId,
        matrixHomeserverOrigin = matrixHomeserverOrigin,
        matrixAccessToken = null,
        corePending = corePending,
        matrixPending = false,
        createdAtMs = createdAtMs,
    )

    override fun toString(): String = "PendingPushCleanup(id=$id, corePending=$corePending, matrixPending=$matrixPending)"

    companion object {
        fun deterministicId(
            appId: String,
            pushkey: String,
            coreDeviceId: String?,
            issuer: String?,
            matrixHomeserverOrigin: String?,
        ): String = MessageDigest.getInstance("SHA-256")
            .digest(
                Gson().toJson(listOf(appId, pushkey, coreDeviceId, issuer, matrixHomeserverOrigin))
                    .toByteArray(Charsets.UTF_8)
            )
            .joinToString("") { "%02x".format(it) }
    }
}

/**
 * AEAD-sealed, owner-only (`0600`), atomic write-fsync-rename store for pending push cleanups.
 *
 * Durability & safety invariants:
 * - Storage failures during [enqueue] propagate as [TokenStoreException] (never silently swallowed).
 * - Unreadable sealed files are treated as unresolved (`hasPendingOrUnresolved() == true`,
 *   [replay] returns `false`) rather than silently dropped; only authenticated-tag corruption
 *   ([AEADBadTagException]) or malformed payloads are not retried as valid credentials, while
 *   transient Keystore/IO outages leave files intact for retry.
 * - Abandoned records older than [MAX_PENDING_AGE_MS] (7 days) are purged during [replay] so
 *   stale Matrix access tokens cannot remain persisted indefinitely.
 */
class PushCleanupStore(
    private val directory: File,
    private val keys: SessionKeys,
    private val loopback: LoopbackPolicy = LoopbackPolicy.REFUSE,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sync: (File) -> Unit = RustSessionVault::fsync,
) {
    /**
     * Durably seals [cleanup] on disk before returning.
     * @throws TokenStoreException on storage, Keystore, or validation refusal.
     */
    fun enqueue(cleanup: PendingPushCleanup): Unit = synchronized(GATE) {
        storage {
            validate(cleanup)
            if (cleanup.isComplete) return@storage
            val file = File(directory, "${cleanup.id}.sealed")
            write(file, cleanup)
        }
    }

    /** Returns all currently readable pending cleanup records; throws [TokenStoreException] if directory is unreadable. */
    fun pending(): List<PendingPushCleanup> = synchronized(GATE) {
        val list = ArrayList<PendingPushCleanup>()
        for (file in entries()) {
            try {
                list += read(file)
            } catch (_: Exception) {
                // Keep unreadable files on disk; callers check [hasPendingOrUnresolved] for unresolved state.
            }
        }
        list
    }

    /** True when any `.sealed` cleanup file exists on disk (including transiently unreadable entries). */
    fun hasPendingOrUnresolved(): Boolean = synchronized(GATE) {
        try {
            entries().isNotEmpty()
        } catch (_: Exception) {
            true
        }
    }

    fun updateOrRemove(cleanup: PendingPushCleanup): Unit = synchronized(GATE) {
        storage {
            val file = File(directory, "${cleanup.id}.sealed")
            val merged = if (file.exists()) {
                val existing = runCatching { read(file) }.getOrNull()
                if (existing != null) mergeClearedLegs(existing, cleanup) else cleanup
            } else {
                cleanup
            }
            if (merged.isComplete) {
                if (file.exists()) remove(file)
            } else {
                validate(merged)
                write(file, merged)
            }
        }
    }

    fun removeById(id: String): Unit = synchronized(GATE) {
        if (!HEX_ID.matches(id)) return@synchronized
        storage {
            val file = File(directory, "$id.sealed")
            if (file.exists()) remove(file)
        }
    }

    /**
     * Supersedes any pending Core `DELETE` cleanup obligation for `(issuer, coreDeviceId)` once a
     * fresh/restored Core subscription is confirmed active for that exact device ID (e.g. after a
     * dedicated-issuer space switch fails and rolls back). Preserves any independent Matrix leg.
     */
    fun supersedeCoreCleanup(issuer: String?, coreDeviceId: String): Int = synchronized(GATE) {
        if (!TrustPolicy.canonicalNonNilUUID(coreDeviceId)) return@synchronized 0
        val files = try {
            entries()
        } catch (_: Exception) {
            return@synchronized 0
        }
        var superseded = 0
        for (file in files) {
            val loaded = try {
                if (file.exists()) read(file) else null
            } catch (_: Exception) {
                null
            } ?: continue
            val issuerMatches = issuer == null || loaded.issuer == null || loaded.issuer == issuer
            if (loaded.corePending && loaded.coreDeviceId == coreDeviceId && issuerMatches) {
                val updated = loaded.markCoreDone()
                runCatching {
                    writeOrRemoveLocked(file, updated)
                    superseded++
                }
            }
        }
        superseded
    }

    /**
     * Supersedes any pending Matrix `/pushers/set` (`kind: null`) cleanup obligation for
     * `(homeserverOrigin, pushkey, appId)` once a fresh/restored Matrix pusher is confirmed active.
     * Preserves any independent Core leg and unrelated Matrix obligations.
     */
    fun supersedeMatrixCleanup(
        homeserverOrigin: String,
        pushkey: String,
        appId: String = NativePushValidation.DEFAULT_APP_ID,
    ): Int = synchronized(GATE) {
        val files = try {
            entries()
        } catch (_: Exception) {
            return@synchronized 0
        }
        var superseded = 0
        for (file in files) {
            val loaded = try {
                if (file.exists()) read(file) else null
            } catch (_: Exception) {
                null
            } ?: continue
            if (loaded.matrixPending &&
                loaded.matrixHomeserverOrigin == homeserverOrigin &&
                loaded.pushkey == pushkey &&
                loaded.appId == appId
            ) {
                val updated = loaded.markMatrixDone()
                runCatching {
                    writeOrRemoveLocked(file, updated)
                    superseded++
                }
            }
        }
        superseded
    }

    /**
     * Replays all pending cleanups using [deleteCore] and [deleteMatrix].
     * Each handler returns `true` when the remote side confirmed deletion (or terminal
     * `403`/`404`/`410`/`401 M_UNKNOWN_TOKEN`), or `false` when a transient outage requires retry.
     *
     * Concurrency & expiry guarantees:
     * - Re-reads each record under [GATE] before each leg and merges leg completion under [GATE] so
     *   a concurrent [supersedeCoreCleanup] or [supersedeMatrixCleanup] is never skipped or clobbered.
     * - Purges records whose age exceeds [MAX_PENDING_AGE_MS] (including unreadable files whose
     *   Keystore key vanished past the 7-day TTL) so abandoned tokens or vanished keys cannot wedge
     *   `signOutFinishing` forever.
     * - Returns `true` ONLY when zero pending or unresolved files remain on disk.
     */
    fun replay(
        deleteCore: (PendingPushCleanup) -> Boolean,
        deleteMatrix: (PendingPushCleanup) -> Boolean,
    ): Boolean {
        val files = try {
            synchronized(GATE) { entries() }
        } catch (_: Exception) {
            return false
        }
        val now = clockMs()
        var sawUnresolved = false
        for (file in files) {
            val claimed = synchronized(GATE) { CLAIMS.add(file.absolutePath) }
            if (!claimed) {
                sawUnresolved = true
                continue
            }
            try {
                val initial = try {
                    synchronized(GATE) { if (file.exists()) read(file) else null }
                } catch (_: AEADBadTagException) {
                    // Permanent authentication-tag / framing corruption while Keystore is healthy:
                    // purge the unreadable file so signOutFinishing cannot wedge indefinitely.
                    runCatching { synchronized(GATE) { if (file.exists()) remove(file) } }
                        .onFailure { sawUnresolved = true }
                    continue
                } catch (_: IllegalArgumentException) {
                    // Permanent malformed JSON / invalid schema after successful AEAD decryption: purge.
                    runCatching { synchronized(GATE) { if (file.exists()) remove(file) } }
                        .onFailure { sawUnresolved = true }
                    continue
                } catch (_: com.google.gson.JsonParseException) {
                    // Permanent JSON syntax corruption after successful AEAD decryption: purge.
                    runCatching { synchronized(GATE) { if (file.exists()) remove(file) } }
                        .onFailure { sawUnresolved = true }
                    continue
                } catch (_: KeyMissingException) {
                    // Keystore returned null (key vanished): purge if file mtime is older than 7-day TTL
                    // so a permanently vanished key cannot wedge signOutFinishing forever; otherwise keep.
                    val expired = synchronized(GATE) {
                        val mtime = if (file.exists()) file.lastModified() else 0L
                        mtime > 0L && now > mtime && (now - mtime) >= MAX_PENDING_AGE_MS
                    }
                    if (expired) {
                        runCatching { synchronized(GATE) { if (file.exists()) remove(file) } }
                            .onFailure { sawUnresolved = true }
                    } else {
                        sawUnresolved = true
                    }
                    continue
                } catch (_: Exception) {
                    // Transient Keystore/IO failure: preserve file intact for retry.
                    sawUnresolved = true
                    continue
                } ?: continue

                if (initial.isExpired(now)) {
                    runCatching { synchronized(GATE) { if (file.exists()) remove(file) } }
                        .onFailure { sawUnresolved = true }
                    continue
                }

                // 1. Re-read under GATE before executing Matrix leg so a concurrent supersession skips it!
                val forMatrix = synchronized(GATE) {
                    if (file.exists()) runCatching { read(file) }.getOrNull() else null
                }
                if (forMatrix != null && forMatrix.matrixPending) {
                    val ok = runCatching { deleteMatrix(forMatrix) }.getOrDefault(false)
                    if (ok) {
                        runCatching {
                            synchronized(GATE) {
                                val latest = if (file.exists()) read(file) else null
                                if (latest != null) {
                                    writeOrRemoveLocked(file, latest.markMatrixDone())
                                }
                            }
                        }.onFailure { sawUnresolved = true }
                    }
                }

                // 2. Re-read under GATE before executing Core leg so a concurrent supersession skips it!
                val forCore = synchronized(GATE) {
                    if (file.exists()) runCatching { read(file) }.getOrNull() else null
                }
                if (forCore != null && forCore.corePending) {
                    val ok = runCatching { deleteCore(forCore) }.getOrDefault(false)
                    if (ok) {
                        runCatching {
                            synchronized(GATE) {
                                val latest = if (file.exists()) read(file) else null
                                if (latest != null) {
                                    writeOrRemoveLocked(file, latest.markCoreDone())
                                }
                            }
                        }.onFailure { sawUnresolved = true }
                    }
                }

                val stillExists = synchronized(GATE) { file.exists() }
                if (stillExists) {
                    sawUnresolved = true
                }
            } finally {
                synchronized(GATE) { CLAIMS.remove(file.absolutePath) }
            }
        }
        return !sawUnresolved && !hasPendingOrUnresolved()
    }

    private fun mergeClearedLegs(existing: PendingPushCleanup, incoming: PendingPushCleanup): PendingPushCleanup {
        var result = existing
        if (!incoming.corePending && result.corePending) result = result.markCoreDone()
        if (!incoming.matrixPending && result.matrixPending) result = result.markMatrixDone()
        return result
    }

    /** Caller holds [GATE]. */
    private fun writeOrRemoveLocked(file: File, cleanup: PendingPushCleanup) {
        if (cleanup.isComplete) {
            if (file.exists()) remove(file)
        } else {
            validate(cleanup)
            write(file, cleanup)
        }
    }

    private class KeyMissingException : IOException("push cleanup key missing")

    private fun validate(cleanup: PendingPushCleanup) {
        require(HEX_ID.matches(cleanup.id)) { "invalid cleanup id" }
        require(NativePushValidation.validateAppId(cleanup.appId) != null) { "invalid appId" }
        require(NativePushValidation.validatePushkey(cleanup.pushkey) != null) { "invalid pushkey" }
        if (cleanup.coreDeviceId != null) {
            require(TrustPolicy.canonicalNonNilUUID(cleanup.coreDeviceId)) { "invalid coreDeviceId" }
        }
        if (cleanup.organisationId != null) {
            require(TrustPolicy.canonicalNonNilUUID(cleanup.organisationId)) { "invalid organisationId" }
        }
        if (cleanup.matrixHomeserverOrigin != null) {
            IssuerAdmission.validateOrigin(cleanup.matrixHomeserverOrigin, loopback)
        }
        if (cleanup.matrixAccessToken != null) {
            require(cleanup.matrixAccessToken.length in 1..4096 && TrustPolicy.isVisibleASCII(cleanup.matrixAccessToken)) {
                "invalid matrixAccessToken"
            }
        }
    }

    private fun entries(): List<File> {
        if (Files.notExists(directory.toPath())) return emptyList()
        val listing = directory.listFiles() ?: throw IOException("push cleanup directory unreadable")
        return listing
            .filter { it.isFile && it.name.endsWith(".sealed") }
            .sortedBy { it.name }
    }

    private fun read(file: File): PendingPushCleanup {
        // Resolve the Keystore key FIRST so a transient Keystore outage or missing key is never
        // misclassified as permanent ciphertext length/tag corruption.
        val key = keys.existing() ?: throw KeyMissingException()
        val bytes = file.readBytes()
        if (bytes.size !in 29..65536) throw AEADBadTagException("invalid sealed push cleanup length")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(aad(file.name))
        val plaintext = cipher.doFinal(bytes, 12, bytes.size - 12)
        return try {
            val decoded = Gson().fromJson(String(plaintext, Charsets.UTF_8), PendingPushCleanup::class.java)
                ?: throw IllegalArgumentException("null cleanup record")
            decoded.also(::validate)
        } finally {
            plaintext.fill(0)
        }
    }

    private fun write(file: File, cleanup: PendingPushCleanup) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keys.getOrCreate())
        cipher.updateAAD(aad(file.name))
        val plaintext = Gson().toJson(cleanup).toByteArray(Charsets.UTF_8)
        val sealed = try {
            cipher.iv + cipher.doFinal(plaintext)
        } finally {
            plaintext.fill(0)
        }
        require(sealed.size <= 65536)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("unable to create push cleanup directory")
        }
        runCatching { Files.setPosixFilePermissions(directory.toPath(), DIR_PERMS) }
        syncParents()
        val pending = File(directory, "${file.name}.pending")
        try {
            FileOutputStream(pending).use { out ->
                out.write(sealed)
                out.fd.sync()
            }
            runCatching { Files.setPosixFilePermissions(pending.toPath(), FILE_PERMS) }
            Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            runCatching { Files.setPosixFilePermissions(file.toPath(), FILE_PERMS) }
            sync(directory)
        } catch (err: Exception) {
            runCatching { pending.delete() }
            throw err
        }
    }

    private fun remove(file: File) {
        Files.deleteIfExists(file.toPath())
        sync(directory)
    }

    private fun syncParents() {
        directory.parentFile?.parentFile?.let { runCatching { sync(it) } }
        directory.parentFile?.let { runCatching { sync(it) } }
    }

    private fun aad(fileName: String): ByteArray =
        "io.kodera.app push-cleanup v1:$fileName".toByteArray(Charsets.UTF_8)

    private inline fun <T> storage(block: () -> T): T = try {
        block()
    } catch (err: TokenStoreException) {
        throw err
    } catch (_: Exception) {
        throw TokenStoreException("push cleanup store unavailable", isTransient = true)
    }

    companion object {
        /** Abandoned cleanup entries older than 7 days are purged so old tokens cannot sit indefinitely. */
        const val MAX_PENDING_AGE_MS: Long = 7L * 24L * 60L * 60L * 1000L
        private val GATE = Any()
        private val CLAIMS = HashSet<String>()
        private val HEX_ID = Regex("^[0-9a-f]{64}$")
        private val FILE_PERMS = PosixFilePermissions.fromString("rw-------")
        private val DIR_PERMS = PosixFilePermissions.fromString("rwx------")
    }
}
