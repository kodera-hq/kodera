package io.kodera.android.confidential.vault

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import androidx.annotation.RequiresApi
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Arrays
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface ConfidentialKeystoreBackend {
    fun create(alias: String, strongBox: Boolean): SecretKey
    fun existing(alias: String): SecretKey?
    fun aliases(): List<String>
    fun delete(alias: String)
}

class AndroidConfidentialKeystoreBackend : ConfidentialKeystoreBackend {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    override fun create(alias: String, strongBox: Boolean): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).setRandomizedEncryptionRequired(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            spec.setUnlockedDeviceRequired(false)
            spec.setIsStrongBoxBacked(strongBox)
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec.build()); generateKey()
        }
    }
    override fun existing(alias: String): SecretKey? = store().getKey(alias, null) as? SecretKey
    override fun aliases(): List<String> = store().aliases().toList()
    override fun delete(alias: String) { store().deleteEntry(alias) }
}

/** Injectable durable wrap persistence. Implementations must atomically replace and sync writes. */
interface ConfidentialWrapStore {
    fun read(name: String): ByteArray?
    fun write(name: String, bytes: ByteArray)
    fun names(): List<String>
    fun delete(name: String)
}

class FileConfidentialWrapStore(private val directory: File) : ConfidentialWrapStore {
    private fun file(name: String, rejectLink: Boolean = true): File {
        valid(Regex("^[A-Za-z0-9._-]{1,160}$").matches(name) && name != "." && name != "..")
        VaultDisk.safeDirectory(directory)
        return File(directory, name).also {
            valid(it.absoluteFile.normalize().parentFile == directory.absoluteFile.normalize())
            if (rejectLink) VaultDisk.rejectLink(it)
        }
    }
    override fun read(name: String): ByteArray? = file(name).let { if (it.exists()) VaultDisk.read(it, 4096) else null }
    override fun write(name: String, bytes: ByteArray) { VaultDisk.atomic(file(name), bytes) }
    override fun names(): List<String> {
        VaultDisk.safeDirectory(directory)
        return directory.list()?.toList() ?: refuse(ConfidentialVaultError.HostStorageUnavailable)
    }
    override fun delete(name: String) { Files.deleteIfExists(file(name, false).toPath()); VaultDisk.syncDirectory(directory) }
}

data class ConfidentialStagedHostSecret(val stageId: String, val secret: ConfidentialSecretBytes) : AutoCloseable {
    override fun close() { secret.close() }
    override fun toString(): String = "[REDACTED]"
}

/** A single non-identity random secret. No identity derivation or backup header parsing occurs here. */
class ConfidentialHostSecretCustody(
    internal val vaultDir: File,
    internal val vaultId: String,
    private val backend: ConfidentialKeystoreBackend = AndroidConfidentialKeystoreBackend(),
    private val wraps: ConfidentialWrapStore = FileConfidentialWrapStore(File(vaultDir, ".custody")),
    private val strongBoxSupported: () -> Boolean = { Build.VERSION.SDK_INT >= Build.VERSION_CODES.P },
    private val checkNotMainThread: () -> Unit = VaultDisk::checkNotMainThread,
) {
    private val disk = VaultDisk(vaultDir, checkNotMainThread)
    private val prefix: String
    init {
        ConfidentialVaultNamespace.validateId(vaultId)
        valid(vaultDir.name == vaultId && vaultDir.parentFile?.name == ConfidentialVaultNamespace.DIRECTORY_NAME)
        prefix = ConfidentialVaultNamespace.KEY_ALIAS_PREFIX + vaultId + "."
    }

    private data class Wrap(val keyId: String, val digest: String) {
        fun json() = JSONObject().put("keyId", keyId).put("digest", digest)
    }
    private fun descriptor(json: JSONObject): Wrap {
        valid(json.keys().asSequence().toSet() == setOf("keyId", "digest"))
        val id = json.vaultString("keyId").also(ConfidentialVaultNamespace::validateId)
        val digest = json.vaultString("digest").also(::validateDigest)
        return Wrap(id, digest)
    }
    private fun active(): Wrap? = wraps.read("active")?.let {
        val json = VaultDisk.json(it)
        persistedSchema { descriptor(json) }
    }
    private fun journal(): JSONObject? = wraps.read("rotation-state")?.let { bytes ->
        val json = VaultDisk.json(bytes)
        persistedSchema {
            valid(json.keys().asSequence().toSet() == setOf("stageId", "previous", "staged"))
            ConfidentialVaultNamespace.validateId(json.vaultString("stageId"))
            valid(journalWrap(json, "previous") != journalWrap(json, "staged"))
            json
        }
    }
    private fun journalWrap(journal: JSONObject, field: String) = descriptor(journal.getJSONObject(field))
    private fun alias(wrap: Wrap) = prefix + wrap.keyId
    private fun writeActive(wrap: Wrap) = wraps.write("active", wrap.json().toString().toByteArray(Charsets.UTF_8))

    private fun <T> custody(block: () -> T): T = try { block() } catch (e: ConfidentialVaultException) {
        throw e
    } catch (_: KeyPermanentlyInvalidatedException) {
        refuse(ConfidentialVaultError.RestoreRequired)
    } catch (_: javax.crypto.BadPaddingException) {
        refuse(ConfidentialVaultError.RestoreRequired)
    } catch (_: javax.crypto.IllegalBlockSizeException) {
        refuse(ConfidentialVaultError.RestoreRequired)
    } catch (e: java.security.UnrecoverableKeyException) {
        cipherFailure(e)
    } catch (_: org.json.JSONException) {
        refuse(ConfidentialVaultError.RestoreRequired)
    } catch (_: java.io.IOException) {
        refuse(ConfidentialVaultError.HostStorageUnavailable)
    } catch (e: java.security.GeneralSecurityException) {
        cipherFailure(e)
    } catch (e: java.security.ProviderException) {
        cipherFailure(e)
    }

    private fun cipherFailure(error: Throwable): Nothing {
        // Providers may wrap transient API 33 errors inside UnrecoverableKeyException.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            KeystoreApi33.hasTransientCause(error)) {
            refuse(ConfidentialVaultError.HostCipherUnavailable)
        }
        // Inspect types only, never provider messages.
        val permanent = error.causeChain().any {
            it is KeyPermanentlyInvalidatedException || it is java.security.UnrecoverableKeyException ||
                it is javax.crypto.BadPaddingException || it is javax.crypto.IllegalBlockSizeException
        }
        refuse(if (permanent) ConfidentialVaultError.RestoreRequired else ConfidentialVaultError.HostCipherUnavailable)
    }

    fun loadOrCreateHostSecret(): ConfidentialSecretBytes = disk.exclusive {
        disk.requireUsable()
        custody {
            val current = active()
            if (current != null) {
                reclaimOrphansLocked()
                return@custody unwrap(current)
            }
            // Never replace lost custody for persisted records or an in-flight rotation.
            if (hasPersistedRecords() || journal() != null) refuse(ConfidentialVaultError.RestoreRequired)
            reclaimOrphansLocked()
            val created = createWrap()
            try { writeActive(created.first); created.second } catch (e: Exception) {
                created.second.close(); reclaimBestEffortLocked(); throw e
            }
        }
    }

    private fun hasPersistedRecords(): Boolean {
        val files = vaultDir.listFiles() ?: refuse(ConfidentialVaultError.HostStorageUnavailable)
        val hasBlobs = files.any { it.name.endsWith(".blob") }
        val manifest = File(vaultDir, "manifest.json").also(VaultDisk::rejectLink)
        if (!manifest.exists()) return hasBlobs
        val json = AtomicConfidentialVaultStore.readPersistedManifest(manifest)
        return hasBlobs || !json.isNull("device") || json.getJSONArray("rooms").length() != 0 || json.getJSONArray("pins").length() != 0
    }

    private fun createWrap(): Pair<Wrap, ConfidentialSecretBytes> {
        val keyId = UUID.randomUUID().toString()
        val keyAlias = prefix + keyId
        val raw = ByteArray(32)
        try {
            val key = try { backend.create(keyAlias, strongBoxSupported()) } catch (e: Exception) {
                if (isStrongBoxUnavailable(e)) backend.create(keyAlias, false) else throw e
            }
            SecureRandom().nextBytes(raw)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(keyAlias.toByteArray(Charsets.US_ASCII))
            val wrapped = cipher.iv + cipher.doFinal(raw)
            valid(cipher.iv.size == 12 && wrapped.size == 60)
            wraps.write("$keyId.wrap", wrapped)
            return Wrap(keyId, sha256(wrapped)) to ConfidentialSecretBytes(raw)
        } catch (e: Exception) {
            reclaimBestEffortLocked()
            throw e
        } finally { Arrays.fill(raw, 0.toByte()) }
    }

    /** Called only while holding the shared disk lock; descriptors are parsed before deleting. */
    private fun reclaimOrphansLocked() {
        val live = HashSet<String>()
        active()?.let { live.add(it.keyId) }
        journal()?.let { state ->
            live.add(journalWrap(state, "previous").keyId)
            live.add(journalWrap(state, "staged").keyId)
        }
        for (alias in backend.aliases()) if (alias.startsWith(prefix) && alias.removePrefix(prefix) !in live) {
            backend.delete(alias)
            if (alias in backend.aliases()) refuse(ConfidentialVaultError.HostStorageUnavailable)
        }
        val liveWraps = live.map { "$it.wrap" }.toSet()
        for (name in wraps.names()) if (name.contains(".tmp.") || (name.endsWith(".wrap") && name !in liveWraps)) {
            wraps.delete(name)
        }
    }
    private fun reclaimBestEffortLocked() {
        try { reclaimOrphansLocked() } catch (_: Exception) { /* Retry on the next custody operation. */ }
    }

    private fun unwrap(wrap: Wrap): ConfidentialSecretBytes {
        val bytes = wraps.read("${wrap.keyId}.wrap") ?: refuse(ConfidentialVaultError.RestoreRequired)
        if (bytes.size != 60 || sha256(bytes) != wrap.digest) refuse(ConfidentialVaultError.RestoreRequired)
        val key = backend.existing(alias(wrap)) ?: refuse(ConfidentialVaultError.RestoreRequired)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(alias(wrap).toByteArray(Charsets.US_ASCII))
        val raw = cipher.doFinal(bytes, 12, bytes.size - 12)
        try { return ConfidentialSecretBytes(raw) } finally { Arrays.fill(raw, 0.toByte()) }
    }

    fun stageRotatedHostSecret(): ConfidentialStagedHostSecret = disk.exclusive {
        disk.requireUsable()
        custody {
            reclaimOrphansLocked()
            conflict(journal() == null)
            val previous = active() ?: refuse(ConfidentialVaultError.RestoreRequired)
            try { unwrap(previous).close() }
            catch (e: java.security.GeneralSecurityException) { cipherFailure(e) }
            catch (e: java.security.ProviderException) { cipherFailure(e) }
            val (staged, secret) = createWrap()
            val stageId = UUID.randomUUID().toString()
            try {
                val state = JSONObject().put("stageId", stageId).put("previous", previous.json()).put("staged", staged.json())
                wraps.write("rotation-state", state.toString().toByteArray(Charsets.UTF_8))
                ConfidentialStagedHostSecret(stageId, secret)
            } catch (e: Exception) { secret.close(); reclaimBestEffortLocked(); throw e }
        }
    }

    /** Restart discovery does not require the caller to retain a stage identifier in memory. */
    fun pendingRotationStageId(): String? = disk.exclusive {
        disk.requireUsable()
        custody { journal()?.vaultString("stageId") }
    }

    /** The verifier runs without a custody lock and must prove the small envelope is durably resealed. */
    fun commitRotatedHostSecret(stageId: String, verifyDurableReseal: () -> Boolean) {
        checkNotMainThread()
        ConfidentialVaultNamespace.validateId(stageId)
        conflict(verifyDurableReseal())
        disk.exclusive {
            disk.requireUsable()
            custody {
                val state = journal() ?: refuse(ConfidentialVaultError.HostStorageConflict)
                conflict(state.vaultString("stageId") == stageId)
                val previous = journalWrap(state, "previous")
                val staged = journalWrap(state, "staged")
                val current = active()
                conflict(current == previous || current == staged)
                unwrap(staged).close()
                if (current == previous) writeActive(staged)
                // Leave the journal on any retirement failure; replay after promotion is safe.
                backend.delete(alias(previous))
                if (backend.aliases().contains(alias(previous))) refuse(ConfidentialVaultError.HostStorageUnavailable)
                wraps.delete("${previous.keyId}.wrap")
                wraps.delete("rotation-state")
            }
        }
    }

    fun rollbackStagedHostSecret(stageId: String) = disk.exclusive {
        disk.requireUsable()
        custody {
            ConfidentialVaultNamespace.validateId(stageId)
            val state = journal() ?: refuse(ConfidentialVaultError.HostStorageConflict)
            conflict(state.vaultString("stageId") == stageId)
            val previous = journalWrap(state, "previous")
            val staged = journalWrap(state, "staged")
            conflict(active() == previous)
            backend.delete(alias(staged))
            if (backend.aliases().contains(alias(staged))) refuse(ConfidentialVaultError.HostStorageUnavailable)
            wraps.delete("${staged.keyId}.wrap")
            wraps.delete("rotation-state")
        }
    }

    fun wipeCustody(vaultId: String = this.vaultId) = disk.exclusive {
        valid(vaultId == this.vaultId)
        wipeLocked()
    }

    internal fun wipeLocked() {
        // Every item gets an attempt, including orphan wraps and keys from interrupted staging.
        var failed = false
        val aliases = try { backend.aliases().filter { it.startsWith(prefix) } } catch (_: Exception) { failed = true; emptyList() }
        for (alias in aliases) try { backend.delete(alias) } catch (_: Exception) { failed = true }
        val names = try { wraps.names() } catch (_: Exception) { failed = true; emptyList() }
        for (name in names) try { wraps.delete(name) } catch (_: Exception) { failed = true }
        try { if (backend.aliases().any { it.startsWith(prefix) } || wraps.names().isNotEmpty()) failed = true }
        catch (_: Exception) { failed = true }
        if (failed) refuse(ConfidentialVaultError.TeardownIncomplete)
    }

    private fun isStrongBoxUnavailable(error: Exception): Boolean =
        error.causeChain().any {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) StrongBoxApi28.isUnavailable(it)
            else it.javaClass.name == "android.security.keystore.StrongBoxUnavailableException"
        }
}

@RequiresApi(Build.VERSION_CODES.P)
private object StrongBoxApi28 {
    fun isUnavailable(error: Throwable): Boolean = error is StrongBoxUnavailableException
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private object KeystoreApi33 {
    fun hasTransientCause(error: Throwable): Boolean = error.causeChain().any {
        it is android.security.KeyStoreException && it.isTransientFailure
    }
}
