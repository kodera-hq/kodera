package io.kodera.android.client

import com.google.gson.Gson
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
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Durable pending push unregistration record persisted whenever a Core push deletion or
 * Matrix `/_matrix/client/v3/pushers/set` (`kind: null`) cannot complete immediately due to
 * a transient network or storage outage.
 *
 * Sealed at rest with AES-256-GCM under a dedicated Keystore key inside `filesDir/session/push-cleanup`
 * (excluded from cloud backup and device transfer).
 */
class PendingPushCleanup(
    val id: String,
    val appId: String,
    val pushkey: String,
    val coreDeviceId: String? = null,
    val issuer: String? = null,
    val organisationId: String? = null,
    val matrixHomeserverOrigin: String? = null,
    val matrixAccessToken: String? = null,
    val corePending: Boolean = coreDeviceId != null,
    val matrixPending: Boolean = matrixHomeserverOrigin != null && matrixAccessToken != null,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    val isComplete: Boolean get() = !corePending && !matrixPending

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
 * Ensures transient offline/5xx failures during space switch, scoped workspace sign-out,
 * global sign-out, account deletion, or transport switch are durably tracked and retried until
 * confirmed complete.
 */
class PushCleanupStore(
    private val directory: File,
    private val keys: SessionKeys,
    private val loopback: LoopbackPolicy = LoopbackPolicy.REFUSE,
    private val sync: (File) -> Unit = RustSessionVault::fsync,
) {
    fun enqueue(cleanup: PendingPushCleanup): Unit = synchronized(GATE) {
        validate(cleanup)
        if (cleanup.isComplete) return@synchronized
        val file = File(directory, "${cleanup.id}.sealed")
        write(file, cleanup)
    }

    fun pending(): List<PendingPushCleanup> = synchronized(GATE) {
        entries().mapNotNull { file ->
            runCatching { read(file) }.getOrNull()
        }
    }

    fun updateOrRemove(cleanup: PendingPushCleanup): Unit = synchronized(GATE) {
        val file = File(directory, "${cleanup.id}.sealed")
        if (cleanup.isComplete) {
            if (file.exists()) remove(file)
        } else {
            validate(cleanup)
            write(file, cleanup)
        }
    }

    fun removeById(id: String): Unit = synchronized(GATE) {
        if (!HEX_ID.matches(id)) return@synchronized
        val file = File(directory, "$id.sealed")
        if (file.exists()) remove(file)
    }

    /**
     * Replays all pending cleanups using the supplied [deleteCore] and [deleteMatrix] handlers.
     * Each handler returns `true` when the remote side confirmed deletion (or terminal 404/M_UNKNOWN_TOKEN),
     * or `false` when a transient error requires keeping the record for a later retry.
     *
     * Returns `true` when zero pending cleanups remain.
     */
    fun replay(
        deleteCore: (PendingPushCleanup) -> Boolean,
        deleteMatrix: (PendingPushCleanup) -> Boolean,
    ): Boolean {
        val snapshot = pending()
        for (item in snapshot) {
            val claimed = synchronized(GATE) { CLAIMS.add(item.id) }
            if (!claimed) continue
            try {
                var current = item
                if (current.matrixPending) {
                    val ok = runCatching { deleteMatrix(current) }.getOrDefault(false)
                    if (ok) {
                        current = current.markMatrixDone()
                        updateOrRemove(current)
                    }
                }
                if (current.corePending) {
                    val ok = runCatching { deleteCore(current) }.getOrDefault(false)
                    if (ok) {
                        current = current.markCoreDone()
                        updateOrRemove(current)
                    }
                }
            } finally {
                synchronized(GATE) { CLAIMS.remove(item.id) }
            }
        }
        return pending().isEmpty()
    }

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
        return (directory.listFiles() ?: return emptyList())
            .filter { it.isFile && it.name.endsWith(".sealed") }
            .sortedBy { it.name }
    }

    private fun read(file: File): PendingPushCleanup {
        val bytes = file.readBytes()
        require(bytes.size in 29..65536)
        val key = checkNotNull(keys.existing())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(aad(file.name))
        val plaintext = cipher.doFinal(bytes, 12, bytes.size - 12)
        return try {
            Gson().fromJson(String(plaintext, Charsets.UTF_8), PendingPushCleanup::class.java).also(::validate)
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

    private companion object {
        val GATE = Any()
        val CLAIMS = HashSet<String>()
        val HEX_ID = Regex("^[0-9a-f]{64}$")
        val FILE_PERMS = PosixFilePermissions.fromString("rw-------")
        val DIR_PERMS = PosixFilePermissions.fromString("rwx------")
    }
}
