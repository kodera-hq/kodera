package io.kodera.android.confidential.vault

import io.kodera.android.client.confidential.CONFIDENTIAL_MAX_SAFE_INTEGER
import io.kodera.android.client.confidential.ConfidentialAuthorityInvalidatedException
import io.kodera.android.client.confidential.ConfidentialClaimKeyStore
import io.kodera.android.client.confidential.ConfidentialClaimStorageException
import io.kodera.android.client.confidential.ConfidentialRetainedClaim
import io.kodera.android.domain.TrustPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Atomic, crash-safe file-backed claim key store stored at `<vaultDir>/claim-slots/slots.json`.
 *
 * Enforces `0700` directory / `0600` file permissions on POSIX filesystems, symlink refusal,
 * `FileChannel.force(true)` + atomic move + directory fsync, [ConfidentialAuthorityToken] liveness,
 * non-optional `expectedKey` matching on settle, and a bounded 512-slot cap.
 */
class FileConfidentialClaimKeyStore(
    vaultDir: File,
    private val authority: ConfidentialAuthorityToken,
    private val maxSlots: Int = MAX_SLOTS,
    private val checkNotMainThread: () -> Unit = VaultDisk::checkNotMainThread,
) : ConfidentialClaimKeyStore {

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
            val map = readSlotsLocked()
            map[SlotKey(roomId, targetDeviceId, epoch)]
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
            val map = readSlotsLocked()
            val key = SlotKey(roomId, targetDeviceId, epoch)
            map[key]?.let { return@exclusive it }
            if (map.size >= maxSlots) throw ConfidentialClaimStorageException()
            val created = create()
            requireAuthority()
            map[key] = created
            writeSlotsLocked(map)
            created
        }
    }

    override fun settle(roomId: String, targetDeviceId: String, epoch: Long, expectedKey: String): Boolean {
        validateSlotKey(roomId, targetDeviceId, epoch)
        if (!TrustPolicy.canonicalNonNilUUID(expectedKey)) throw IllegalArgumentException("Invalid expectedKey")
        return exclusive {
            val map = readSlotsLocked()
            val key = SlotKey(roomId, targetDeviceId, epoch)
            val existing = map[key] ?: return@exclusive false
            if (existing.idempotencyKey != expectedKey) return@exclusive false
            map.remove(key)
            writeSlotsLocked(map)
            true
        }
    }

    override fun pruneEpochsBelow(roomId: String, minEpoch: Long): Int {
        if (!TrustPolicy.canonicalNonNilUUID(roomId)) throw IllegalArgumentException("Invalid roomId")
        if (minEpoch !in 0L..CONFIDENTIAL_MAX_SAFE_INTEGER) throw IllegalArgumentException("Invalid minEpoch")
        return exclusive {
            val map = readSlotsLocked()
            var removed = 0
            val iter = map.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key.roomId == roomId && entry.key.epoch < minEpoch) {
                    iter.remove()
                    removed++
                }
            }
            if (removed > 0) writeSlotsLocked(map)
            removed
        }
    }

    private data class SlotKey(val roomId: String, val targetDeviceId: String, val epoch: Long)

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
                VaultDisk.rejectLink(lockFile)
                FileChannel.open(lockFile.toPath(), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
                    channel.lock().use {
                        requireAuthority()
                        block()
                    }
                }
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
        VaultDisk.safeDirectory(slotsDir)
        applyPosixPermissions(slotsDir, "rwx------")
    }

    private fun readSlotsLocked(): LinkedHashMap<SlotKey, ConfidentialRetainedClaim> {
        requireAuthority()
        VaultDisk.rejectLink(slotsFile)
        if (!slotsFile.exists()) return LinkedHashMap()
        val raw = VaultDisk.read(slotsFile, MAX_FILE_BYTES)
        val json = try {
            VaultDisk.json(raw)
        } catch (_: ConfidentialVaultException) {
            throw ConfidentialClaimStorageException()
        }
        if (json.keys().asSequence().toSet() != setOf("version", "slots") || json.optInt("version", -1) != 1) {
            throw ConfidentialClaimStorageException()
        }
        val array = json.optJSONArray("slots") ?: throw ConfidentialClaimStorageException()
        if (array.length() > maxSlots) throw ConfidentialClaimStorageException()
        val result = LinkedHashMap<SlotKey, ConfidentialRetainedClaim>(array.length())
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
            if (result.containsKey(key)) throw ConfidentialClaimStorageException()
            result[key] = ConfidentialRetainedClaim(idempotencyKey, bodyBytes)
        }
        return result
    }

    private fun writeSlotsLocked(map: Map<SlotKey, ConfidentialRetainedClaim>) {
        requireAuthority()
        if (map.size > maxSlots) throw ConfidentialClaimStorageException()
        val array = JSONArray()
        for ((key, claim) in map) {
            array.put(
                JSONObject()
                    .put("roomId", key.roomId)
                    .put("targetDeviceId", key.targetDeviceId)
                    .put("epoch", key.epoch.toString())
                    .put("idempotencyKey", claim.idempotencyKey)
                    .put("signedRequestBodyBase64", Base64.getEncoder().encodeToString(claim.signedRequestBody))
            )
        }
        val root = JSONObject().put("version", 1).put("slots", array)
        val encoded = root.toString().toByteArray(Charsets.UTF_8)
        if (encoded.size > MAX_FILE_BYTES) throw ConfidentialClaimStorageException()

        VaultDisk.rejectLink(slotsFile)
        val temp = File(slotsDir, "$FILE_NAME.tmp.${UUID.randomUUID()}")
        try {
            FileChannel.open(temp.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { channel ->
                val buffer = ByteBuffer.wrap(encoded)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            applyPosixPermissions(temp, "rw-------")
            requireAuthority()
            VaultDisk.rejectLink(temp)
            VaultDisk.rejectLink(slotsFile)
            Files.move(temp.toPath(), slotsFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            applyPosixPermissions(slotsFile, "rw-------")
            VaultDisk.syncDirectory(slotsDir)
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private fun applyPosixPermissions(file: File, mode: String) {
        try {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(mode))
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystem.
        } catch (_: IOException) {
            // Best-effort on filesystems without POSIX ACL support.
        }
    }

    companion object {
        const val DIRECTORY_NAME = "claim-slots"
        const val FILE_NAME = "slots.json"
        private const val LOCK_FILE_NAME = ".slots.lock"
        const val MAX_SLOTS = 512
        private const val MAX_FILE_BYTES = 2 * 1024 * 1024
        private const val MAX_SIGNED_CLAIM_BYTES = 8_192
        private val PLAIN_DECIMAL = Regex("^(?:0|[1-9][0-9]{0,15})$")
        private val locks = ConcurrentHashMap<String, ReentrantLock>()
    }
}
