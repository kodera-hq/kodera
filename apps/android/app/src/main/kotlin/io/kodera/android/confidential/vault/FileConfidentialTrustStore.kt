package io.kodera.android.confidential.vault

import io.kodera.android.client.confidential.ConfidentialAuthorityInvalidatedException
import io.kodera.android.client.confidential.ConfidentialTrustScope
import io.kodera.android.client.confidential.ConfidentialTrustStorageException
import io.kodera.android.client.confidential.ConfidentialTrustStore
import io.kodera.android.domain.TrustPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.nio.channels.FileLockInterruptionException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Atomic, crash-safe file-backed trust store stored at `<vaultDir>/trust-store/pins.json`.
 *
 * Isolates pinned `(deviceId -> masterKeyBase64)` entries strictly by
 * `(organisationId, membershipId, ownDeviceId)`. Enforces `0700` directory / `0600` file modes on
 * POSIX filesystems, symlink refusal, `FileChannel.force(true)` + `ATOMIC_MOVE` + strict directory
 * fsync, and [ConfidentialAuthorityToken] liveness before AND after commit.
 *
 * Wiped automatically by [AtomicConfidentialVaultStore.teardownAndWipe], by [wipeScope]/[wipeAll],
 * and on sign-out / account erasure via [wipeAllUnderBaseDir].
 */
class FileConfidentialTrustStore internal constructor(
    vaultDir: File,
    private val authority: ConfidentialAuthorityToken,
    private val maxScopes: Int,
    private val maxPinsPerScope: Int,
    private val checkNotMainThread: () -> Unit,
    private val directorySync: (File) -> Unit,
) : ConfidentialTrustStore {

    constructor(
        vaultDir: File,
        authority: ConfidentialAuthorityToken,
        maxScopes: Int = MAX_SCOPES,
        maxPinsPerScope: Int = MAX_PINS_PER_SCOPE,
        checkNotMainThread: () -> Unit = VaultDisk::checkNotMainThread,
    ) : this(vaultDir, authority, maxScopes, maxPinsPerScope, checkNotMainThread, FileConfidentialClaimKeyStore::syncDirectoryStrict)

    private val trustDir: File
    private val pinsFile: File
    private val lockFile: File
    private val lock: ReentrantLock

    init {
        require(maxScopes in 1..MAX_SCOPES) { "Invalid maxScopes" }
        require(maxPinsPerScope in 1..MAX_PINS_PER_SCOPE) { "Invalid maxPinsPerScope" }
        VaultDisk.rejectLink(vaultDir)
        trustDir = File(vaultDir, DIRECTORY_NAME)
        pinsFile = File(trustDir, FILE_NAME)
        lockFile = File(trustDir, LOCK_FILE_NAME)
        lock = locks.computeIfAbsent(trustDir.absoluteFile.normalize().path) { ReentrantLock() }
    }

    override fun read(scope: ConfidentialTrustScope): Map<String, String> = exclusive {
        val state = readStateLocked()
        state[scope]?.toMap() ?: emptyMap()
    }

    override fun pin(scope: ConfidentialTrustScope, deviceId: String, masterKeyBase64: String) {
        if (!TrustPolicy.canonicalNonNilUUID(deviceId) || deviceId == scope.ownDeviceId) {
            throw IllegalArgumentException("Invalid peer deviceId")
        }
        validateCanonicalKey32(masterKeyBase64)
        exclusive {
            val state = readStateLocked()
            val pins = state[scope] ?: run {
                if (state.size >= maxScopes) throw ConfidentialTrustStorageException()
                LinkedHashMap<String, String>().also { state[scope] = it }
            }
            if (!pins.containsKey(deviceId) && pins.size >= maxPinsPerScope) {
                throw ConfidentialTrustStorageException()
            }
            pins[deviceId] = masterKeyBase64
            writeStateLocked(state)
        }
    }

    override fun unpin(scope: ConfidentialTrustScope, deviceId: String): Boolean {
        if (!TrustPolicy.canonicalNonNilUUID(deviceId)) {
            throw IllegalArgumentException("Invalid deviceId")
        }
        return exclusive {
            val state = readStateLocked()
            val pins = state[scope] ?: return@exclusive false
            val removed = pins.remove(deviceId) != null
            if (removed) {
                if (pins.isEmpty()) state.remove(scope)
                writeStateLocked(state)
            }
            removed
        }
    }

    override fun wipeScope(scope: ConfidentialTrustScope) {
        exclusive {
            val state = readStateLocked()
            if (state.remove(scope) != null) {
                if (state.isEmpty()) {
                    deletePinsFileLocked()
                } else {
                    writeStateLocked(state)
                }
            }
        }
    }

    override fun wipeAll() {
        checkNotMainThread()
        lock.withLock {
            try {
                if (!trustDir.exists()) return
                VaultDisk.rejectLink(trustDir)
                if (!trustDir.isDirectory) throw ConfidentialTrustStorageException()
                // Acquire the cross-process OS lock without requiring authority (which may already
                // be invalidated during teardown) so a concurrent writer mid-ATOMIC_MOVE cannot
                // resurrect pins.json after deletion.
                openLockChannel().use { channel ->
                    channel.lock().use {
                        deletePinsFileLocked()
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("Trust store interrupted").apply { initCause(error) }
            } catch (error: ClosedByInterruptException) {
                Thread.currentThread().interrupt()
                throw CancellationException("Trust store interrupted").apply { initCause(error) }
            } catch (error: FileLockInterruptionException) {
                Thread.currentThread().interrupt()
                throw CancellationException("Trust store interrupted").apply { initCause(error) }
            } catch (error: InterruptedIOException) {
                if (error is SocketTimeoutException) throw ConfidentialTrustStorageException()
                Thread.currentThread().interrupt()
                throw CancellationException("Trust store interrupted").apply { initCause(error) }
            } catch (error: ConfidentialTrustStorageException) {
                throw error
            } catch (_: Exception) {
                throw ConfidentialTrustStorageException()
            }
        }
    }

    private fun deletePinsFileLocked() {
        VaultDisk.rejectLink(pinsFile)
        Files.deleteIfExists(pinsFile.toPath())
        if (trustDir.isDirectory) {
            directorySync(trustDir)
        }
    }

    private fun requireAuthority() {
        if (!authority.isCurrent()) throw ConfidentialAuthorityInvalidatedException()
    }

    private fun <T> exclusive(block: () -> T): T {
        checkNotMainThread()
        requireAuthority()
        return lock.withLock {
            requireAuthority()
            try {
                ensureSecureDirectory()
                openLockChannel().use { channel ->
                    channel.lock().use {
                        requireAuthority()
                        block()
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("Trust store interrupted").apply { initCause(error) }
            } catch (error: ClosedByInterruptException) {
                Thread.currentThread().interrupt()
                throw CancellationException("Trust store interrupted").apply { initCause(error) }
            } catch (error: FileLockInterruptionException) {
                Thread.currentThread().interrupt()
                throw CancellationException("Trust store interrupted").apply { initCause(error) }
            } catch (error: InterruptedIOException) {
                if (error is SocketTimeoutException) throw ConfidentialTrustStorageException()
                Thread.currentThread().interrupt()
                throw CancellationException("Trust store interrupted").apply { initCause(error) }
            } catch (error: ConfidentialAuthorityInvalidatedException) {
                throw error
            } catch (error: ConfidentialTrustStorageException) {
                throw error
            } catch (error: IllegalArgumentException) {
                throw error
            } catch (_: ConfidentialVaultException) {
                throw ConfidentialTrustStorageException()
            } catch (_: IOException) {
                throw ConfidentialTrustStorageException()
            } catch (_: SecurityException) {
                throw ConfidentialTrustStorageException()
            }
        }
    }

    private fun ensureSecureDirectory() {
        var parent: File? = trustDir.absoluteFile
        while (parent != null) {
            VaultDisk.rejectLink(parent)
            parent = parent.parentFile
        }
        val existed = trustDir.exists()
        if (!existed) {
            VaultDisk.safeDirectory(trustDir.parentFile!!)
            try {
                Files.createDirectory(trustDir.toPath(), DIR_MODE_0700)
            } catch (_: UnsupportedOperationException) {
                if (!trustDir.mkdir() && !trustDir.isDirectory) throw ConfidentialTrustStorageException()
            } catch (_: FileAlreadyExistsException) {
                if (!trustDir.isDirectory) throw ConfidentialTrustStorageException()
            }
            trustDir.parentFile?.let(directorySync)
        }
        enforcePosixPermissions(trustDir, "rwx------")
    }

    private fun openLockChannel(): FileChannel {
        VaultDisk.rejectLink(lockFile)
        val path = lockFile.toPath()
        if (!Files.exists(path, NOFOLLOW_LINKS)) {
            try {
                FileChannel.open(path, setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS), FILE_MODE_0600).close()
            } catch (_: UnsupportedOperationException) {
                try {
                    FileChannel.open(path, CREATE_NEW, WRITE, NOFOLLOW_LINKS).close()
                } catch (_: FileAlreadyExistsException) {
                    // Created concurrently.
                }
            } catch (_: FileAlreadyExistsException) {
                // Created concurrently.
            }
        }
        VaultDisk.rejectLink(lockFile)
        enforcePosixPermissions(lockFile, "rw-------")
        return FileChannel.open(path, WRITE, NOFOLLOW_LINKS)
    }

    private fun readStateLocked(): LinkedHashMap<ConfidentialTrustScope, LinkedHashMap<String, String>> {
        requireAuthority()
        VaultDisk.rejectLink(pinsFile)
        if (!pinsFile.exists()) return LinkedHashMap()
        val raw = VaultDisk.read(pinsFile, MAX_FILE_BYTES)
        val json = try {
            VaultDisk.json(raw)
        } catch (_: ConfidentialVaultException) {
            throw ConfidentialTrustStorageException()
        }
        if (json.keys().asSequence().toSet() != setOf("version", "scopes")) {
            throw ConfidentialTrustStorageException()
        }
        if (json.optInt("version", -1) != 1) throw ConfidentialTrustStorageException()

        val scopesArray = json.optJSONArray("scopes") ?: throw ConfidentialTrustStorageException()
        if (scopesArray.length() > maxScopes) throw ConfidentialTrustStorageException()
        val state = LinkedHashMap<ConfidentialTrustScope, LinkedHashMap<String, String>>(scopesArray.length())

        for (i in 0 until scopesArray.length()) {
            val scopeObj = scopesArray.optJSONObject(i) ?: throw ConfidentialTrustStorageException()
            if (scopeObj.keys().asSequence().toSet() != setOf("organisationId", "membershipId", "ownDeviceId", "pins")) {
                throw ConfidentialTrustStorageException()
            }
            val orgId = scopeObj.optString("organisationId", "")
            val membershipId = scopeObj.optString("membershipId", "")
            val ownDeviceId = scopeObj.optString("ownDeviceId", "")
            if (!TrustPolicy.canonicalNonNilUUID(orgId) ||
                !TrustPolicy.canonicalNonNilUUID(membershipId) ||
                !TrustPolicy.canonicalNonNilUUID(ownDeviceId)
            ) {
                throw ConfidentialTrustStorageException()
            }
            val scope = ConfidentialTrustScope(orgId, membershipId, ownDeviceId)
            if (state.containsKey(scope)) throw ConfidentialTrustStorageException()

            val pinsArray = scopeObj.optJSONArray("pins") ?: throw ConfidentialTrustStorageException()
            if (pinsArray.length() > maxPinsPerScope) throw ConfidentialTrustStorageException()
            val pins = LinkedHashMap<String, String>(pinsArray.length())
            for (j in 0 until pinsArray.length()) {
                val pinObj = pinsArray.optJSONObject(j) ?: throw ConfidentialTrustStorageException()
                if (pinObj.keys().asSequence().toSet() != setOf("deviceId", "masterKey")) {
                    throw ConfidentialTrustStorageException()
                }
                val deviceId = pinObj.optString("deviceId", "")
                val masterKey = pinObj.optString("masterKey", "")
                if (!TrustPolicy.canonicalNonNilUUID(deviceId) || deviceId == ownDeviceId) {
                    throw ConfidentialTrustStorageException()
                }
                if (!isCanonicalKey32(masterKey)) throw ConfidentialTrustStorageException()
                if (pins.put(deviceId, masterKey) != null) throw ConfidentialTrustStorageException()
            }
            state[scope] = pins
        }
        return state
    }

    private fun writeStateLocked(state: LinkedHashMap<ConfidentialTrustScope, LinkedHashMap<String, String>>) {
        requireAuthority()
        if (state.size > maxScopes) throw ConfidentialTrustStorageException()
        val scopesArray = JSONArray()
        for ((scope, pins) in state) {
            if (pins.size > maxPinsPerScope) throw ConfidentialTrustStorageException()
            val pinsArray = JSONArray()
            for ((deviceId, masterKey) in pins) {
                pinsArray.put(
                    JSONObject()
                        .put("deviceId", deviceId)
                        .put("masterKey", masterKey)
                )
            }
            scopesArray.put(
                JSONObject()
                    .put("organisationId", scope.organisationId)
                    .put("membershipId", scope.membershipId)
                    .put("ownDeviceId", scope.ownDeviceId)
                    .put("pins", pinsArray)
            )
        }
        val root = JSONObject()
            .put("version", 1)
            .put("scopes", scopesArray)
        val encoded = root.toString().toByteArray(Charsets.UTF_8)
        if (encoded.size > MAX_FILE_BYTES) throw ConfidentialTrustStorageException()

        VaultDisk.rejectLink(pinsFile)
        val temp = File(trustDir, "$FILE_NAME.tmp.${UUID.randomUUID()}")
        try {
            val tempChannel = try {
                FileChannel.open(temp.toPath(), setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS), FILE_MODE_0600)
            } catch (_: UnsupportedOperationException) {
                FileChannel.open(temp.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS)
            }
            tempChannel.use { channel ->
                val buffer = ByteBuffer.wrap(encoded)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            enforcePosixPermissions(temp, "rw-------")
            requireAuthority()
            VaultDisk.rejectLink(temp)
            VaultDisk.rejectLink(pinsFile)
            Files.move(temp.toPath(), pinsFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            enforcePosixPermissions(pinsFile, "rw-------")
            directorySync(trustDir)
            requireAuthority()
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private fun enforcePosixPermissions(file: File, mode: String) {
        try {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(mode))
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystem.
        }
    }

    companion object {
        const val DIRECTORY_NAME = "trust-store"
        const val FILE_NAME = "pins.json"
        private const val LOCK_FILE_NAME = ".pins.lock"
        const val MAX_SCOPES = 64
        const val MAX_PINS_PER_SCOPE = 512
        private const val MAX_FILE_BYTES = 1024 * 1024
        private val DIR_MODE_0700 = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        private val FILE_MODE_0600 = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        private val locks = ConcurrentHashMap<String, ReentrantLock>()

        private fun isCanonicalKey32(base64Text: String): Boolean {
            if (base64Text.length != 44 || base64Text.any { it.isWhitespace() }) return false
            val decoded = try {
                Base64.getDecoder().decode(base64Text)
            } catch (_: IllegalArgumentException) {
                return false
            }
            return decoded.size == 32 && Base64.getEncoder().encodeToString(decoded) == base64Text
        }

        private fun validateCanonicalKey32(base64Text: String) {
            if (!isCanonicalKey32(base64Text)) {
                throw IllegalArgumentException("Invalid masterKeyBase64")
            }
        }

        /**
         * Wipes every persisted confidential trust store beneath `<baseDir>/kodera-e2ee-vault/<vaultId>/trust-store/`
         * during sign-out or account erasure. Refuses symlinks without following them.
         * Returns `true` when all trust-store files are absent or successfully deleted.
         */
        fun wipeAllUnderBaseDir(baseDir: File?): Boolean {
            if (baseDir == null || !baseDir.exists() || Files.isSymbolicLink(baseDir.toPath())) return true
            val vaultRoot = File(baseDir, ConfidentialVaultNamespace.DIRECTORY_NAME)
            if (!vaultRoot.exists()) return true
            if (Files.isSymbolicLink(vaultRoot.toPath()) || !vaultRoot.isDirectory) return false
            val vaultDirs = vaultRoot.listFiles() ?: return false
            var allCleared = true
            for (vaultDir in vaultDirs) {
                if (Files.isSymbolicLink(vaultDir.toPath()) || !vaultDir.isDirectory) continue
                val trustDir = File(vaultDir, DIRECTORY_NAME)
                if (!trustDir.exists()) continue
                if (Files.isSymbolicLink(trustDir.toPath())) {
                    if (!runCatching { Files.deleteIfExists(trustDir.toPath()) }.getOrDefault(false)) {
                        allCleared = false
                    }
                    continue
                }
                val dirLock = locks.computeIfAbsent(trustDir.absoluteFile.normalize().path) { ReentrantLock() }
                dirLock.withLock {
                    if (!trustDir.isDirectory) {
                        allCleared = false
                    } else {
                        val lockPath = File(trustDir, LOCK_FILE_NAME).toPath()
                        val wipeChildren: () -> Unit = {
                            val children = trustDir.listFiles()
                            if (children == null) {
                                allCleared = false
                            } else {
                                for (child in children) {
                                    if (child.name == LOCK_FILE_NAME) continue
                                    val deleted = runCatching { Files.deleteIfExists(child.toPath()) }.getOrDefault(false)
                                    if (!deleted && child.exists()) allCleared = false
                                }
                            }
                        }
                        if (Files.exists(lockPath, NOFOLLOW_LINKS) && !Files.isSymbolicLink(lockPath)) {
                            val lockedWipeSucceeded = runCatching {
                                FileChannel.open(lockPath, WRITE, NOFOLLOW_LINKS).use { channel ->
                                    channel.lock().use {
                                        wipeChildren()
                                    }
                                }
                                true
                            }.getOrDefault(false)
                            if (!lockedWipeSucceeded) {
                                allCleared = false
                            }
                            if (!runCatching { Files.deleteIfExists(lockPath) }.getOrDefault(false) &&
                                Files.exists(lockPath, NOFOLLOW_LINKS)
                            ) {
                                allCleared = false
                            }
                        } else {
                            if (Files.isSymbolicLink(lockPath)) {
                                if (!runCatching { Files.deleteIfExists(lockPath) }.getOrDefault(false) &&
                                    Files.exists(lockPath, NOFOLLOW_LINKS)
                                ) {
                                    allCleared = false
                                }
                            }
                            wipeChildren()
                        }
                        runCatching { Files.deleteIfExists(trustDir.toPath()) }
                    }
                }
            }
            return allCleared
        }
    }
}
