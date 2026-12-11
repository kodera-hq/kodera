package io.kodera.android.client

import io.kodera.android.domain.IssuerVaultEntry
import io.kodera.android.domain.Kdv2SessionVaultCodec
import io.kodera.android.domain.MatrixSessionRecord
import io.kodera.android.domain.VaultAccount
import io.kodera.android.domain.VaultV2Failure
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKey

/**
 * Which `KDV2` slot a vault call reads or writes. The issuer and the Matrix [account] select the slot;
 * [organisationId] and [deviceId] are only the `KDV1` binding that authenticates a legacy session
 * during its one-time migration.
 */
class SessionVaultBinding(
    val issuer: String,
    val account: VaultAccount,
    val organisationId: String,
    val deviceId: String,
) {
    override fun toString(): String = "SessionVaultBinding(<redacted>)"
}

/** An issuer's stable `installation_id`, and the account's session, or null when none is stored or it is unreadable. */
class SessionVaultSlot(val installationId: String, val session: MatrixSessionRecord?) {
    override fun toString(): String = "SessionVaultSlot(<redacted>)"
}

/**
 * The `KDV2` session vault (ADR-0027, IC-9): one canonical [IssuerVaultEntry] per issuer, at
 * `directory/<base64url(SHA-256(issuer))>.kdv2`, holding the issuer's `installation_id` and up to 64
 * Matrix sessions keyed by `(server_name, user_id)`. Each session is sealed with AES-256-GCM under the
 * issuer's own non-exportable Android Keystore key, with the issuer, server name and user ID as
 * additional authenticated data. Everything sits under `filesDir/session`, which the backup and
 * device-transfer rules exclude, and the keys never leave the Keystore.
 *
 * The single `KDV1` item of earlier versions ([legacyFile], bound to one organisation and local
 * device) migrates once, at the first open of the workspace and account it belongs to: it is opened
 * with its original binding, converted to the canonical `app` record, committed to the issuer entry,
 * and only then retired. An item that belongs to another workspace or account, or cannot be read,
 * stays in place until its own workspace opens. A retry after an interrupted retirement retires it
 * only once both copies are authenticated as the same session.
 *
 * Storage and Keystore errors propagate as [TokenStoreException]: nothing is guessed when the disk
 * cannot be read. An unreadable session inside a readable entry is reported as absent, so a fresh
 * sign-in can replace it without touching the issuer's other sessions or its `installation_id`.
 */
class RustSessionVault(
    private val directory: File,
    /** The Keystore key of one issuer entry, by its file name. */
    private val issuerKeys: (String) -> SessionKeys,
    private val legacyFile: File,
    private val legacyKeys: SessionKeys,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    /** Opens the slot, migrating a matching legacy session first. Null only when [isActive] is false. */
    fun open(binding: SessionVaultBinding, isActive: () -> Boolean = { true }): SessionVaultSlot? = synchronized(GATE) {
        if (!isActive()) return null
        val (entry, key) = prepare(binding)
        SessionVaultSlot(checkNotNull(entry.installationId), readable(entry, binding.account, key))
    }

    /**
     * Seals a `PersistedMatrixSession` v1 payload into the binding's slot. The fence check and the whole
     * read-modify-write run under one lock, which [retireAndWipe] shares: a late Matrix login or token
     * refresh can never recreate an entry a sign-out wiped. A session for the same Matrix device keeps
     * its issue time and registered pushers; a new device starts with fresh metadata.
     *
     * @throws VaultV2Failure when the payload is not a session of the binding's account.
     * @throws TokenStoreException when the entry cannot be read or written.
     */
    fun sealIfActive(plaintext: ByteArray, binding: SessionVaultBinding, isActive: () -> Boolean): Boolean = synchronized(GATE) {
        if (!isActive()) return false
        var record = MatrixSessionRecord.fromKdv1PersistedSessionJson(plaintext, binding.account, now())
        val (entry, key) = prepare(binding)
        val prior = readable(entry, binding.account, key)
        if (prior != null && prior.deviceId == record.deviceId) {
            record = MatrixSessionRecord(record.role, record.homeserverOrigin, record.deviceId, record.accessToken,
                record.refreshToken, prior.pusherIds, prior.issuedAtMs)
        }
        codec { entry.sealSession(binding.account, key, record) }
        write(entryFile(accountName(binding.issuer)), entry.toCanonicalBytes())
        true
    }

    fun wipe() = retireAndWipe()

    /**
     * Runs [beforeWipe] (such as the session fence's invalidation) and wipes under the vault lock: the
     * [issuer]'s entry and key, or every entry when [issuer] is null, and the legacy `KDV1` item. Each
     * key is destroyed before its file is deleted, so a file left behind can no longer be opened.
     * Every step is attempted; any failure is reported at the end.
     */
    fun retireAndWipe(issuer: String? = null, beforeWipe: () -> Unit = {}) = synchronized(GATE) {
        beforeWipe()
        val names = if (issuer != null) listOf(accountName(issuer)) else entryNames()
        var wiped = true
        for (name in names) {
            wiped = destroy(issuerKeys(name)) and wiped
            wiped = delete(entryFile(name)) and wiped
        }
        wiped = destroy(legacyKeys) and wiped
        wiped = delete(legacyFile) and wiped
        if (!wiped) throw TokenStoreException("session vault not wiped")
    }

    /**
     * Callers hold [GATE]. Reads the issuer entry (or starts one), gives it an `installation_id`, and
     * migrates the legacy item when it belongs to [binding]. The entry is committed before the legacy
     * item is retired.
     */
    private fun prepare(binding: SessionVaultBinding): Pair<IssuerVaultEntry, SecretKey> {
        val name = accountName(binding.issuer)
        val file = entryFile(name)
        val stored = read(file)
        val entry = if (stored == null) codec { IssuerVaultEntry(binding.issuer, null) }
            else try { IssuerVaultEntry.fromCanonicalJson(stored) } catch (_: VaultV2Failure) {
                throw TokenStoreException("session vault entry unreadable")
            }
        if (entry.issuer != binding.issuer) throw TokenStoreException("session vault entry of another issuer")
        val needsId = entry.installationId == null
        if (needsId) codec { entry.setInstallationId(IssuerVaultEntry.mintInstallationId(random)) }
        val legacy = read(legacyFile)
        val legacyKey = legacy?.let { keystore { legacyKeys.existing() } }
        // A missing key leaves every sealed session of the entry unreadable: a fresh sign-in replaces them.
        val key = keystore { issuerKeys(name).run { existing() ?: getOrCreate() } }
        var migrated: ByteArray? = null
        var retire = false
        if (legacy != null && legacyKey != null) {
            if (entry.sealedSession(binding.account) != null) {
                retire = isMigratedCopy(entry, binding, key, legacy, legacyKey)
            } else {
                migrated = try {
                    Kdv2SessionVaultCodec.migrateSession(legacy, binding.organisationId, binding.deviceId, legacyKey,
                        binding.issuer, binding.account, key, now())
                } catch (_: VaultV2Failure) {
                    // Another workspace's or account's session, or unreadable: it waits for its own workspace.
                    null
                }
            }
        }
        if (migrated != null) {
            codec { entry.insertSealed(binding.account, migrated) }
            retire = true
        }
        if (needsId || migrated != null) write(file, entry.toCanonicalBytes())
        if (retire) retireLegacy()
        return entry to key
    }

    /** Whether the slot holds exactly the legacy session, as migrated by an earlier, interrupted open. */
    private fun isMigratedCopy(
        entry: IssuerVaultEntry,
        binding: SessionVaultBinding,
        key: SecretKey,
        legacy: ByteArray,
        legacyKey: SecretKey,
    ): Boolean {
        val record = readable(entry, binding.account, key) ?: return false
        val plaintext = try {
            Kdv2SessionVaultCodec.openV1Checked(legacy, binding.organisationId, binding.deviceId, legacyKey)
        } catch (_: VaultV2Failure) {
            return false
        }
        return try {
            MatrixSessionRecord.fromKdv1PersistedSessionJson(plaintext, binding.account, record.issuedAtMs)
                .toCanonicalJson().contentEquals(record.toCanonicalJson())
        } catch (_: VaultV2Failure) {
            false
        } finally {
            plaintext.fill(0)
        }
    }

    /** Deletes the legacy ciphertext (a failure is a storage error), then its key. */
    private fun retireLegacy() {
        if (!delete(legacyFile)) throw TokenStoreException("legacy session vault not retired")
        destroy(legacyKeys)
    }

    private fun readable(entry: IssuerVaultEntry, account: VaultAccount, key: SecretKey): MatrixSessionRecord? =
        try { entry.openSession(account, key) } catch (_: VaultV2Failure) { null }

    private fun entryFile(name: String): File = File(directory, name + ENTRY_SUFFIX)

    private fun entryNames(): List<String> =
        (directory.list() ?: emptyArray()).mapNotNull { file ->
            when {
                file.endsWith(ENTRY_SUFFIX) -> file.removeSuffix(ENTRY_SUFFIX)
                file.endsWith(ENTRY_SUFFIX + PENDING_SUFFIX) -> file.removeSuffix(ENTRY_SUFFIX + PENDING_SUFFIX)
                else -> null
            }
        }.distinct()

    private fun now(): Long = clockMs()

    private fun read(file: File): ByteArray? {
        if (!file.exists()) return null
        return try { file.readBytes() } catch (_: IOException) { throw TokenStoreException("session vault unreadable") }
    }

    /** Writes a sibling file and renames it over [file], so a crash leaves the old entry or the new one. */
    private fun write(file: File, bytes: ByteArray) {
        val pending = File(file.parentFile, file.name + PENDING_SUFFIX)
        try {
            file.parentFile?.mkdirs()
            pending.writeBytes(bytes)
            if (!pending.renameTo(file)) throw IOException("rename failed")
        } catch (_: IOException) {
            pending.delete()
            throw TokenStoreException("session vault unwritable")
        }
    }

    /** Deletes [file] and its pending sibling; false when either remains. */
    private fun delete(file: File): Boolean {
        val pending = File(file.parentFile, file.name + PENDING_SUFFIX)
        val pendingRemoved = !pending.exists() || pending.delete()
        return (!file.exists() || file.delete()) && pendingRemoved
    }

    private fun destroy(keys: SessionKeys): Boolean = try {
        keys.destroy()
        true
    } catch (_: GeneralSecurityException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    private inline fun <T> keystore(block: () -> T): T = try {
        block()
    } catch (_: GeneralSecurityException) {
        throw TokenStoreException("session vault key unavailable")
    } catch (_: RuntimeException) {
        throw TokenStoreException("session vault key unavailable")
    }

    /** The codec refuses only what this vault itself built from validated input: a storage-shaped failure. */
    private inline fun <T> codec(block: () -> T): T = try {
        block()
    } catch (_: VaultV2Failure) {
        throw TokenStoreException("session vault entry refused")
    }

    companion object {
        /** Orders every vault instance of the process over the same files. */
        private val GATE = Any()
        const val ENTRY_SUFFIX = ".kdv2"
        private const val PENDING_SUFFIX = ".pending"

        /** The entry's file name (and Keystore alias suffix): unpadded base64url of SHA-256(issuer). */
        fun accountName(issuer: String): String =
            IssuerVaultEntry.base64url(MessageDigest.getInstance("SHA-256").digest(issuer.toByteArray(Charsets.UTF_8)))
    }
}
