package io.kodera.android.confidential.vault

import io.kodera.android.client.confidential.CONFIDENTIAL_MAX_SAFE_INTEGER
import io.kodera.android.client.confidential.ConfidentialAuthorityInvalidatedException
import io.kodera.android.client.confidential.ConfidentialClaimKeyStore
import io.kodera.android.client.confidential.ConfidentialClaimStorageException
import io.kodera.android.client.confidential.ConfidentialClaimTarget
import io.kodera.android.client.confidential.ConfidentialRetainedClaim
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
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Atomic, crash-safe file-backed claim key store stored at `<vaultDir>/claim-slots/slots.json`.
 *
 * Enforces `0700` directory / `0600` file creation attributes and permissions on POSIX filesystems,
 * symlink refusal, `FileChannel.force(true)` + atomic move + honest directory fsync,
 * [ConfidentialAuthorityToken] liveness before AND after commit, non-optional `expectedKey` matching
 * on settle, authoritative `operationId -> claimTargets` bindings, and a bounded 512-slot cap.
 */
class FileConfidentialClaimKeyStore internal constructor(
    vaultDir: File,
    private val authority: ConfidentialAuthorityToken,
    private val maxSlots: Int,
    private val checkNotMainThread: () -> Unit,
    private val afterMoveObserver: (() -> Unit)?,
    private val directorySync: (File) -> Unit,
) : ConfidentialClaimKeyStore {

    constructor(
        vaultDir: File,
        authority: ConfidentialAuthorityToken,
        maxSlots: Int = MAX_SLOTS,
        checkNotMainThread: () -> Unit = VaultDisk::checkNotMainThread,
    ) : this(vaultDir, authority, maxSlots, checkNotMainThread, null, ::syncDirectoryStrict)

    private val slotsDir: File
    private val slotsFile: File
    private val lockFile: File
    private val lock: ReentrantLock

    init {
        require(maxSlots in 1..MAX_SLOTS) { "Invalid maxSlots" }
        VaultDisk.rejectLink(vaultDir)
        slotsDir = File(vaultDir, DIRECTORY_NAME)
        slotsFile = File(slotsDir, FILE_NAME)
        lockFile = File(slotsDir, LOCK_FILE_NAME)
        lock = locks.computeIfAbsent(slotsDir.absoluteFile.normalize().path) { ReentrantLock() }
    }

    override fun load(roomId: String, targetDeviceId: String, epoch: Long): ConfidentialRetainedClaim? {
        validateSlotKey(roomId, targetDeviceId, epoch)
        return exclusive {
            val state = readStateLocked()
            state.slots[SlotKey(roomId, targetDeviceId, epoch)]
        }
    }

    override fun retainOrLoad(
        roomId: String,
        targetDeviceId: String,
        epoch: Long,
        create: () -> ConfidentialRetainedClaim,
    ): ConfidentialRetainedClaim {
        validateSlotKey(roomId, targetDeviceId, epoch)
        return exclusive {
            val state = readStateLocked()
            val key = SlotKey(roomId, targetDeviceId, epoch)
            state.slots[key]?.let { return@exclusive it }
            if (state.slots.size >= maxSlots) throw ConfidentialClaimStorageException()
            val created = create()
            requireAuthority()
            state.slots[key] = created
            writeStateLocked(state)
            created
        }
    }

    override fun settle(roomId: String, targetDeviceId: String, epoch: Long, expectedKey: String): Boolean {
        validateSlotKey(roomId, targetDeviceId, epoch)
        if (!TrustPolicy.canonicalNonNilUUID(expectedKey)) throw IllegalArgumentException("Invalid expectedKey")
        return exclusive {
            val state = readStateLocked()
            val key = SlotKey(roomId, targetDeviceId, epoch)
            val existing = state.slots[key] ?: return@exclusive false
            if (existing.idempotencyKey != expectedKey) return@exclusive false
            state.slots.remove(key)
            writeStateLocked(state)
            true
        }
    }

    override fun pruneEpochsBelow(roomId: String, minEpoch: Long): Int {
        if (!TrustPolicy.canonicalNonNilUUID(roomId)) throw IllegalArgumentException("Invalid roomId")
        if (minEpoch !in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) throw IllegalArgumentException("Invalid minEpoch")
        return exclusive {
            val state = readStateLocked()
            var removed = 0
            val iter = state.slots.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key.roomId == roomId && entry.key.epoch < minEpoch) {
                    iter.remove()
                    removed++
                }
            }
            if (removed > 0) writeStateLocked(state)
            removed
        }
    }

    override fun bindOperationClaims(roomId: String, operationId: String, targets: List<ConfidentialClaimTarget>) {
        if (!TrustPolicy.canonicalNonNilUUID(roomId)) throw IllegalArgumentException("Invalid roomId")
        if (!TrustPolicy.canonicalNonNilUUID(operationId)) throw IllegalArgumentException("Invalid operationId")
        exclusive {
            val state = readStateLocked()
            val key = OpKey(roomId, operationId)
            val merged = ((state.operationClaims[key] ?: emptyList()) + targets).distinct()
            if (merged.isEmpty()) return@exclusive
            if (!state.operationClaims.containsKey(key) && state.operationClaims.size >= maxSlots) {
                throw ConfidentialClaimStorageException()
            }
            state.operationClaims[key] = merged
            writeStateLocked(state)
        }
    }

    override fun loadOperationClaims(roomId: String, operationId: String): List<ConfidentialClaimTarget> {
        if (!TrustPolicy.canonicalNonNilUUID(roomId)) throw IllegalArgumentException("Invalid roomId")
        if (!TrustPolicy.canonicalNonNilUUID(operationId)) throw IllegalArgumentException("Invalid operationId")
        return exclusive {
            val state = readStateLocked()
            state.operationClaims[OpKey(roomId, operationId)]?.toList() ?: emptyList()
        }
    }

    override fun clearOperationClaims(roomId: String, operationId: String) {
        if (!TrustPolicy.canonicalNonNilUUID(roomId)) throw IllegalArgumentException("Invalid roomId")
        if (!TrustPolicy.canonicalNonNilUUID(operationId)) throw IllegalArgumentException("Invalid operationId")
        exclusive {
            val state = readStateLocked()
            val removed = state.operationClaims.remove(OpKey(roomId, operationId))
            if (removed != null) writeStateLocked(state)
        }
    }

    override fun listOperationClaimIds(roomId: String): List<String> {
        if (!TrustPolicy.canonicalNonNilUUID(roomId)) throw IllegalArgumentException("Invalid roomId")
        return exclusive {
            val state = readStateLocked()
            state.operationClaims.keys.filter { it.roomId == roomId }.map { it.operationId }
        }
    }

    private data class SlotKey(val roomId: String, val targetDeviceId: String, val epoch: Long)
    private data class OpKey(val roomId: String, val operationId: String)
    private class PersistedState(
        val slots: LinkedHashMap<SlotKey, ConfidentialRetainedClaim> = LinkedHashMap(),
        val operationClaims: LinkedHashMap<OpKey, List<ConfidentialClaimTarget>> = LinkedHashMap(),
    )

    private fun requireAuthority() {
        if (!authority.isCurrent()) throw ConfidentialAuthorityInvalidatedException()
    }

    private fun validateSlotKey(roomId: String, targetDeviceId: String, epoch: Long) {
        if (!TrustPolicy.canonicalNonNilUUID(roomId) ||
            !TrustPolicy.canonicalNonNilUUID(targetDeviceId) ||
            epoch !in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) {
            throw IllegalArgumentException("Invalid claim slot key")
        }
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
                throw CancellationException("Claim store interrupted").apply { initCause(error) }
            } catch (error: ClosedByInterruptException) {
                Thread.currentThread().interrupt()
                throw CancellationException("Claim store interrupted").apply { initCause(error) }
            } catch (error: FileLockInterruptionException) {
                Thread.currentThread().interrupt()
                throw CancellationException("Claim store interrupted").apply { initCause(error) }
            } catch (error: InterruptedIOException) {
                if (error is SocketTimeoutException) throw ConfidentialClaimStorageException()
                Thread.currentThread().interrupt()
                throw CancellationException("Claim store interrupted").apply { initCause(error) }
            } catch (error: ConfidentialAuthorityInvalidatedException) {
                throw error
            } catch (error: ConfidentialClaimStorageException) {
                throw error
            } catch (error: IllegalArgumentException) {
                throw error
            } catch (_: ConfidentialVaultException) {
                throw ConfidentialClaimStorageException()
            } catch (_: IOException) {
                throw ConfidentialClaimStorageException()
            } catch (_: SecurityException) {
                throw ConfidentialClaimStorageException()
            }
        }
    }

    private fun ensureSecureDirectory() {
        var parent: File? = slotsDir.absoluteFile
        while (parent != null) {
            VaultDisk.rejectLink(parent)
            parent = parent.parentFile
        }
        val existed = slotsDir.exists()
        if (!existed) {
            VaultDisk.safeDirectory(slotsDir.parentFile!!)
            try {
                Files.createDirectory(slotsDir.toPath(), DIR_MODE_0700)
            } catch (_: UnsupportedOperationException) {
                if (!slotsDir.mkdir() && !slotsDir.isDirectory) throw ConfidentialClaimStorageException()
            } catch (_: FileAlreadyExistsException) {
                if (!slotsDir.isDirectory) throw ConfidentialClaimStorageException()
            }
            slotsDir.parentFile?.let(directorySync)
        }
        enforcePosixPermissions(slotsDir, "rwx------")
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

    private fun readStateLocked(): PersistedState {
        requireAuthority()
        VaultDisk.rejectLink(slotsFile)
        if (!slotsFile.exists()) return PersistedState()
        val raw = VaultDisk.read(slotsFile, MAX_FILE_BYTES)
        val json = try {
            VaultDisk.json(raw)
        } catch (_: ConfidentialVaultException) {
            throw ConfidentialClaimStorageException()
        }
        val keys = json.keys().asSequence().toSet()
        if (keys != setOf("version", "slots", "operationClaims") && keys != setOf("version", "slots")) {
            throw ConfidentialClaimStorageException()
        }
        if (json.optInt("version", -1) != 1) throw ConfidentialClaimStorageException()

        val state = PersistedState()
        val array = json.optJSONArray("slots") ?: throw ConfidentialClaimStorageException()
        if (array.length() > maxSlots) throw ConfidentialClaimStorageException()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: throw ConfidentialClaimStorageException()
            if (item.keys().asSequence().toSet() != setOf("roomId", "targetDeviceId", "epoch", "idempotencyKey", "signedRequestBodyBase64")) {
                throw ConfidentialClaimStorageException()
            }
            val roomId = item.optString("roomId", "")
            val targetDeviceId = item.optString("targetDeviceId", "")
            val epochText = item.optString("epoch", "")
            val idempotencyKey = item.optString("idempotencyKey", "")
            val bodyB64 = item.optString("signedRequestBodyBase64", "")
            if (!TrustPolicy.canonicalNonNilUUID(roomId) ||
                !TrustPolicy.canonicalNonNilUUID(targetDeviceId) ||
                !TrustPolicy.canonicalNonNilUUID(idempotencyKey) ||
                !PLAIN_DECIMAL.matches(epochText)) {
                throw ConfidentialClaimStorageException()
            }
            val epoch = epochText.toLongOrNull()?.takeIf { it in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER }
                ?: throw ConfidentialClaimStorageException()
            val bodyBytes = try {
                Base64.getDecoder().decode(bodyB64)
            } catch (_: IllegalArgumentException) {
                throw ConfidentialClaimStorageException()
            }
            if (bodyBytes.size !in 2..MAX_SIGNED_CLAIM_BYTES ||
                Base64.getEncoder().encodeToString(bodyBytes) != bodyB64) {
                throw ConfidentialClaimStorageException()
            }
            val key = SlotKey(roomId, targetDeviceId, epoch)
            if (state.slots.containsKey(key)) throw ConfidentialClaimStorageException()
            state.slots[key] = ConfidentialRetainedClaim(idempotencyKey, bodyBytes)
        }

        val opArray = json.optJSONArray("operationClaims")
        if (opArray != null) {
            if (opArray.length() > maxSlots) throw ConfidentialClaimStorageException()
            for (i in 0 until opArray.length()) {
                val entry = opArray.optJSONObject(i) ?: throw ConfidentialClaimStorageException()
                if (entry.keys().asSequence().toSet() != setOf("roomId", "operationId", "targets")) {
                    throw ConfidentialClaimStorageException()
                }
                val roomId = entry.optString("roomId", "")
                val operationId = entry.optString("operationId", "")
                if (!TrustPolicy.canonicalNonNilUUID(roomId) || !TrustPolicy.canonicalNonNilUUID(operationId)) {
                    throw ConfidentialClaimStorageException()
                }
                val targetsJson = entry.optJSONArray("targets") ?: throw ConfidentialClaimStorageException()
                if (targetsJson.length() !in 1..128) throw ConfidentialClaimStorageException()
                val targets = ArrayList<ConfidentialClaimTarget>(targetsJson.length())
                for (j in 0 until targetsJson.length()) {
                    val t = targetsJson.optJSONObject(j) ?: throw ConfidentialClaimStorageException()
                    if (t.keys().asSequence().toSet() != setOf("targetDeviceId", "epoch", "expectedKey")) {
                        throw ConfidentialClaimStorageException()
                    }
                    val targetDeviceId = t.optString("targetDeviceId", "")
                    val epochText = t.optString("epoch", "")
                    val expectedKey = t.optString("expectedKey", "")
                    if (!TrustPolicy.canonicalNonNilUUID(targetDeviceId) ||
                        !TrustPolicy.canonicalNonNilUUID(expectedKey) ||
                        !PLAIN_DECIMAL.matches(epochText)) {
                        throw ConfidentialClaimStorageException()
                    }
                    val epoch = epochText.toLongOrNull()?.takeIf { it in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER }
                        ?: throw ConfidentialClaimStorageException()
                    targets.add(ConfidentialClaimTarget(targetDeviceId, epoch, expectedKey))
                }
                val opKey = OpKey(roomId, operationId)
                if (state.operationClaims.containsKey(opKey)) throw ConfidentialClaimStorageException()
                state.operationClaims[opKey] = targets
            }
        }
        return state
    }

    private fun writeStateLocked(state: PersistedState) {
        requireAuthority()
        if (state.slots.size > maxSlots || state.operationClaims.size > maxSlots) {
            throw ConfidentialClaimStorageException()
        }
        val slotsArray = JSONArray()
        for ((key, claim) in state.slots) {
            slotsArray.put(
                JSONObject()
                    .put("roomId", key.roomId)
                    .put("targetDeviceId", key.targetDeviceId)
                    .put("epoch", key.epoch.toString())
                    .put("idempotencyKey", claim.idempotencyKey)
                    .put("signedRequestBodyBase64", Base64.getEncoder().encodeToString(claim.signedRequestBody))
            )
        }
        val opArray = JSONArray()
        for ((opKey, targets) in state.operationClaims) {
            val tArr = JSONArray()
            for (target in targets) {
                tArr.put(
                    JSONObject()
                        .put("targetDeviceId", target.targetDeviceId)
                        .put("epoch", target.epoch.toString())
                        .put("expectedKey", target.expectedKey)
                )
            }
            opArray.put(
                JSONObject()
                    .put("roomId", opKey.roomId)
                    .put("operationId", opKey.operationId)
                    .put("targets", tArr)
            )
        }
        val root = JSONObject()
            .put("version", 1)
            .put("slots", slotsArray)
            .put("operationClaims", opArray)
        val encoded = root.toString().toByteArray(Charsets.UTF_8)
        if (encoded.size > MAX_FILE_BYTES) throw ConfidentialClaimStorageException()

        VaultDisk.rejectLink(slotsFile)
        val temp = File(slotsDir, "$FILE_NAME.tmp.${UUID.randomUUID()}")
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
            VaultDisk.rejectLink(slotsFile)
            Files.move(temp.toPath(), slotsFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            enforcePosixPermissions(slotsFile, "rw-------")
            directorySync(slotsDir)
            afterMoveObserver?.invoke()
            // Final post-publish authority liveness fence.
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
        // Genuine IOException / SecurityException is intentionally NOT swallowed.
    }

    companion object {
        const val DIRECTORY_NAME = "claim-slots"
        const val FILE_NAME = "slots.json"
        private const val LOCK_FILE_NAME = ".slots.lock"
        const val MAX_SLOTS = 512
        private const val MAX_FILE_BYTES = 2 * 1024 * 1024
        private const val MAX_SIGNED_CLAIM_BYTES = 8_192
        private val PLAIN_DECIMAL = Regex("^(?:0|[1-9][0-9]{0,15})$")
        private val DIR_MODE_0700 = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        private val FILE_MODE_0600 = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        private val locks = ConcurrentHashMap<String, ReentrantLock>()

        /** Honest directory fsync: ignores only UnsupportedOperationException on non-POSIX FS, never IOException. */
        internal fun syncDirectoryStrict(directory: File) {
            VaultDisk.rejectLink(directory)
            try {
                FileChannel.open(directory.toPath(), READ, NOFOLLOW_LINKS).use { it.force(true) }
            } catch (_: UnsupportedOperationException) {
                // Directory channels / force are unsupported on this filesystem provider.
            }
        }
    }
}
