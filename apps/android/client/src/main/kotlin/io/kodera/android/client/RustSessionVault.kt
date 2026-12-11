package io.kodera.android.client

import io.kodera.android.domain.IssuerVaultEntry
import io.kodera.android.domain.Kdv2SessionVaultCodec
import io.kodera.android.domain.MatrixSessionRecord
import io.kodera.android.domain.VaultAccount
import io.kodera.android.domain.VaultKeyOperationException
import io.kodera.android.domain.VaultV2Failure
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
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
 * cannot be read or listed, or when the Keystore or the cipher provider fails an operation. Only a
 * session whose GCM tag does not authenticate inside a readable entry is reported as absent, so a
 * fresh sign-in can replace it without touching the issuer's other sessions or its `installation_id`.
 *
 * Every write is synced: the file before it is renamed into place, then its directory (and the
 * directories it created), so a `KDV1` item is retired only once its replacement is durable.
 *
 * A Keystore key whose destruction fails keeps a durable record (`<name>.key-retire`, or
 * `kdv1.key-retire` for the legacy key) until a later wipe, open or vault instance destroys it.
 */
class RustSessionVault(
    private val directory: File,
    /** The Keystore key of one issuer entry, by its file name. */
    private val issuerKeys: (String) -> SessionKeys,
    private val legacyFile: File,
    private val legacyKeys: SessionKeys,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
    /** Flushes a file or a directory to the storage device. Tests inject a failure. */
    private val sync: (File) -> Unit = ::fsync,
) {
    /** Retirements decided but not yet run, oldest first. Guarded by itself, and never held for I/O. */
    private val pending = ArrayList<VaultRetirement>()

    /**
     * Opens the slot, migrating a matching legacy session first. Null only when [isActive] is false.
     * A retirement still pending for the binding's issuer runs first: see [beginRetirement].
     */
    fun open(binding: SessionVaultBinding, isActive: () -> Boolean = { true }): SessionVaultSlot? = synchronized(GATE) {
        if (!isActive()) return null
        drain(binding)
        // A retirement that just ran may have ended this caller's own session.
        if (!isActive()) return null
        val (entry, key) = prepare(binding)
        SessionVaultSlot(checkNotNull(entry.installationId), readable(entry, binding.account, key))
    }

    /**
     * Seals a `PersistedMatrixSession` v1 payload into the binding's slot. The fence check and the whole
     * read-modify-write run under one lock, which [retire] shares: a late Matrix login or token
     * refresh can never recreate an entry a sign-out wiped. A session for the same Matrix device keeps
     * its issue time and registered pushers; a new device starts with fresh metadata.
     *
     * @throws VaultV2Failure when the payload is not a session of the binding's account.
     * @throws TokenStoreException when the entry cannot be read or written.
     */
    fun sealIfActive(plaintext: ByteArray, binding: SessionVaultBinding, isActive: () -> Boolean): Boolean = synchronized(GATE) {
        if (!isActive()) return false
        var record = MatrixSessionRecord.fromKdv1PersistedSessionJson(plaintext, binding.account, now())
        drain(binding)
        if (!isActive()) return false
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
     * Records, without any I/O, that [issuer]'s entry (every entry when null) is to be wiped, with the
     * legacy `KDV1` item when it belongs to one of [legacyOrganisationIds] (always, when [issuer] is
     * null). Until [retire] runs it, the next [open] or [sealIfActive] of that issuer runs it first, so a
     * sign-out whose clean-up is still in flight can never wipe what a later sign-in of the same issuer
     * stores: whichever comes first retires the old entry, and the other finds it done.
     */
    fun beginRetirement(
        issuer: String?,
        legacyOrganisationIds: Collection<String> = emptyList(),
        beforeWipe: () -> Unit = {},
    ): VaultRetirement = VaultRetirement(issuer, legacyOrganisationIds.toList(), beforeWipe).also { retirement ->
        synchronized(pending) { pending += retirement }
    }

    /**
     * Runs [retirement] unless it ran already. [legacyDeviceId] is the local device binding that
     * authenticates a legacy item's ownership; without it, an issuer-scoped retirement keeps that item.
     *
     * @return true when it ran now, false when an earlier call or a later sign-in's open ran it.
     * @throws TokenStoreException when a step failed; the retirement stays pending.
     */
    fun retire(retirement: VaultRetirement, legacyDeviceId: String? = null): Boolean = synchronized(GATE) {
        if (retirement.done) return false
        run(retirement, legacyDeviceId)
        true
    }

    /**
     * Runs [beforeWipe] (such as the session fence's invalidation) and wipes under the vault lock: the
     * [issuer]'s entry and key, or every entry when [issuer] is null, and the legacy `KDV1` item when it
     * authenticates as one of [legacyOrganisationIds] on [legacyDeviceId] (always, when [issuer] is null).
     * Each key is destroyed before its file is deleted, so a file left behind can no longer be opened.
     * Every step is attempted; any failure is reported at the end, and the caller owns the retry: nothing
     * is left pending for a later open.
     */
    fun retireAndWipe(
        issuer: String? = null,
        legacyOrganisationIds: Collection<String> = emptyList(),
        legacyDeviceId: String? = null,
        beforeWipe: () -> Unit = {},
    ): Unit = synchronized(GATE) {
        run(VaultRetirement(issuer, legacyOrganisationIds.toList(), beforeWipe), legacyDeviceId)
    }

    /**
     * The binding's session as it stood before [retirement] ran, read without migrating, creating or
     * retiring anything; null once it has run. A sign-out uses it to log the ending session out.
     */
    fun sessionBeforeRetirement(retirement: VaultRetirement, binding: SessionVaultBinding): MatrixSessionRecord? =
        synchronized(GATE) {
            if (retirement.done || retirement.issuer.let { it != null && it != binding.issuer }) return null
            val name = accountName(binding.issuer)
            val entry = parseEntry(read(entryFile(name)) ?: return null, binding.issuer)
            val key = keystore { issuerKeys(name).existing() } ?: return null
            readable(entry, binding.account, key)
        }

    /** Whether a legacy `KDV1` item is still stored, or may be: its local device binding is still needed. */
    fun holdsLegacyItem(): Boolean = synchronized(GATE) {
        try { present(legacyFile) } catch (_: TokenStoreException) { true }
    }

    /** Callers hold [GATE]. Runs every pending retirement that covers [binding]'s issuer, oldest first. */
    private fun drain(binding: SessionVaultBinding) {
        val due = synchronized(pending) { pending.filter { it.issuer == null || it.issuer == binding.issuer } }
        for (retirement in due) if (!retirement.done) run(retirement, binding.deviceId)
    }

    /** Callers hold [GATE]. */
    private fun run(retirement: VaultRetirement, legacyDeviceId: String?) {
        retirement.beforeWipe()
        var wiped = true
        val names = if (retirement.issuer != null) listOf(accountName(retirement.issuer)) else entryNames()
        for (name in names) wiped = retireEntry(name) and wiped
        wiped = retireLegacyItem(retirement, legacyDeviceId) and wiped
        if (!wiped) throw TokenStoreException("session vault not wiped")
        retirement.done = true
        synchronized(pending) { pending.remove(retirement) }
    }

    /**
     * Destroys the key of entry [name], then deletes its file. When the key survives, its record (the
     * tombstone, or else the entry file itself) stays, so a later wipe still finds the alias.
     */
    private fun retireEntry(name: String): Boolean {
        val tombstone = keyTombstone(name)
        if (!destroy(issuerKeys(name))) {
            if (record(tombstone)) delete(entryFile(name))
            return false
        }
        return delete(entryFile(name)) and delete(tombstone)
    }

    /**
     * A global retirement destroys the legacy key and deletes the legacy item, stored or not. An
     * issuer-scoped one does so only when the item authenticates as one of its organisations on
     * [legacyDeviceId]; any other item stays, for its own workspace's open, and only a pending legacy
     * key destruction is retried.
     */
    private fun retireLegacyItem(retirement: VaultRetirement, legacyDeviceId: String?): Boolean {
        if (retirement.issuer != null) {
            val retried = retryLegacyKeyRetirement()
            val owned = try {
                val legacy = read(legacyFile) ?: return retried
                isLegacyOwnedBy(legacy, retirement.legacyOrganisationIds, legacyDeviceId)
            } catch (_: TokenStoreException) {
                return false
            }
            if (!owned) return retried
        }
        val tombstone = File(directory, LEGACY_KEY_TOMBSTONE)
        if (!destroy(legacyKeys)) {
            if (record(tombstone)) delete(legacyFile)
            return false
        }
        return delete(legacyFile) and delete(tombstone)
    }

    /** Whether [legacy] authenticates under one of [organisationIds] on [deviceId]. Key failures propagate. */
    private fun isLegacyOwnedBy(legacy: ByteArray, organisationIds: List<String>, deviceId: String?): Boolean {
        if (deviceId == null || organisationIds.isEmpty()) return false
        val key = keystore { legacyKeys.existing() } ?: return false
        return organisationIds.any { organisationId ->
            try {
                Kdv2SessionVaultCodec.openV1Checked(legacy, organisationId, deviceId, key).fill(0)
                true
            } catch (_: VaultV2Failure) {
                false
            } catch (_: VaultKeyOperationException) {
                throw TokenStoreException("session vault key unavailable")
            }
        }
    }

    /** Retries a legacy key destruction a retirement recorded; false while the key still survives. */
    private fun retryLegacyKeyRetirement(): Boolean {
        val tombstone = File(directory, LEGACY_KEY_TOMBSTONE)
        val recorded = try { present(tombstone) } catch (_: TokenStoreException) { return false }
        if (!recorded) return true
        if (!destroy(legacyKeys)) return false
        return delete(legacyFile) and delete(tombstone)
    }

    /**
     * Callers hold [GATE]. Reads the issuer entry (or starts one), gives it an `installation_id`, and
     * migrates the legacy item when it belongs to [binding]. The entry is committed, and durable, before
     * the legacy item is retired.
     */
    private fun prepare(binding: SessionVaultBinding): Pair<IssuerVaultEntry, SecretKey> {
        val name = accountName(binding.issuer)
        val file = entryFile(name)
        // A wipe of this issuer whose key destruction failed: finish it before the entry is used again.
        if (present(keyTombstone(name)) && !retireEntry(name)) throw TokenStoreException("session vault key not retired")
        retryLegacyKeyRetirement()
        val stored = read(file)
        val entry = if (stored == null) codec { IssuerVaultEntry(binding.issuer, null) } else parseEntry(stored, binding.issuer)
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
                } catch (_: VaultKeyOperationException) {
                    throw TokenStoreException("session vault key unavailable")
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

    private fun parseEntry(stored: ByteArray, issuer: String): IssuerVaultEntry {
        val entry = try { IssuerVaultEntry.fromCanonicalJson(stored) } catch (_: VaultV2Failure) {
            throw TokenStoreException("session vault entry unreadable")
        }
        if (entry.issuer != issuer) throw TokenStoreException("session vault entry of another issuer")
        return entry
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
        } catch (_: VaultKeyOperationException) {
            throw TokenStoreException("session vault key unavailable")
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

    /**
     * Retires the migrated legacy item: the key's retirement is recorded first, then the ciphertext is
     * deleted (a failure is a storage error) and the key destroyed. A key that survives keeps its record,
     * and every later open or wipe retries it.
     */
    private fun retireLegacy() {
        val tombstone = File(directory, LEGACY_KEY_TOMBSTONE)
        if (!record(tombstone)) throw TokenStoreException("legacy session vault key retirement not recorded")
        if (!delete(legacyFile)) throw TokenStoreException("legacy session vault not retired")
        if (destroy(legacyKeys)) delete(tombstone)
    }

    /** Null when the slot is empty or its tag does not authenticate; Keystore and provider failures propagate. */
    private fun readable(entry: IssuerVaultEntry, account: VaultAccount, key: SecretKey): MatrixSessionRecord? =
        try {
            entry.openSession(account, key)
        } catch (_: VaultV2Failure) {
            null
        } catch (_: VaultKeyOperationException) {
            throw TokenStoreException("session vault key unavailable")
        }

    private fun entryFile(name: String): File = File(directory, name + ENTRY_SUFFIX)

    private fun keyTombstone(name: String): File = File(directory, name + KEY_TOMBSTONE_SUFFIX)

    /** Every entry name with a file, a pending write or an outstanding key retirement. A listing failure propagates. */
    private fun entryNames(): List<String> {
        if (Files.notExists(directory.toPath())) return emptyList()
        val files = directory.list() ?: throw TokenStoreException("session vault not listable")
        return files.mapNotNull { file ->
            when {
                file.endsWith(ENTRY_SUFFIX) -> file.removeSuffix(ENTRY_SUFFIX)
                file.endsWith(ENTRY_SUFFIX + PENDING_SUFFIX) -> file.removeSuffix(ENTRY_SUFFIX + PENDING_SUFFIX)
                file.endsWith(KEY_TOMBSTONE_SUFFIX) && file != LEGACY_KEY_TOMBSTONE -> file.removeSuffix(KEY_TOMBSTONE_SUFFIX)
                else -> null
            }
        }.distinct()
    }

    private fun now(): Long = clockMs()

    /** Whether [file] exists; a file whose existence cannot be established is a storage error. */
    private fun present(file: File): Boolean {
        val path = file.toPath()
        return when {
            Files.exists(path) -> true
            Files.notExists(path) -> false
            else -> throw TokenStoreException("session vault unreadable")
        }
    }

    private fun read(file: File): ByteArray? {
        if (!present(file)) return null
        return try { file.readBytes() } catch (_: IOException) { throw TokenStoreException("session vault unreadable") }
    }

    /** Durably records a pending key retirement at [tombstone]; false when it could not be written. */
    private fun record(tombstone: File): Boolean = try {
        if (!present(tombstone)) write(tombstone, TOMBSTONE)
        true
    } catch (_: TokenStoreException) {
        false
    }

    /**
     * Writes and syncs a sibling file, renames it over [file], then syncs the directory (and the
     * directories this created), so a crash leaves the old entry or the new one, and a return means the
     * new one is on the device.
     */
    private fun write(file: File, bytes: ByteArray) {
        val parent = checkNotNull(file.parentFile)
        val pending = File(parent, file.name + PENDING_SUFFIX)
        var renamed = false
        try {
            ensureDirectory(parent)
            FileOutputStream(pending).use { it.write(bytes) }
            sync(pending)
            if (!pending.renameTo(file)) throw IOException("rename failed")
            renamed = true
            sync(parent)
        } catch (_: IOException) {
            if (!renamed) pending.delete()
            throw TokenStoreException("session vault unwritable")
        }
    }

    /** Creates [directory] with its missing parents, syncing each parent that gained a directory. */
    private fun ensureDirectory(directory: File) {
        val missing = ArrayList<File>()
        var cursor: File? = directory
        while (cursor != null && !cursor.isDirectory) {
            missing += cursor
            cursor = cursor.parentFile
        }
        if (missing.isEmpty()) return
        if (!directory.mkdirs() && !directory.isDirectory) throw IOException("directory not created")
        for (created in missing.asReversed()) created.parentFile?.let(sync)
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

    /**
     * The codec refuses only what this vault itself built from validated input: a storage-shaped
     * failure. A key or provider failure while sealing is a storage error too.
     */
    private inline fun <T> codec(block: () -> T): T = try {
        block()
    } catch (_: VaultV2Failure) {
        throw TokenStoreException("session vault entry refused")
    } catch (_: VaultKeyOperationException) {
        throw TokenStoreException("session vault key unavailable")
    }

    companion object {
        /** Orders every vault instance of the process over the same files. */
        private val GATE = Any()
        const val ENTRY_SUFFIX = ".kdv2"
        private const val PENDING_SUFFIX = ".pending"
        /** `<name>.key-retire`: the key of entry `<name>` must still be destroyed. */
        const val KEY_TOMBSTONE_SUFFIX = ".key-retire"
        /** The legacy `KDV1` key must still be destroyed. Not an entry name: entry names are 43 characters. */
        const val LEGACY_KEY_TOMBSTONE = "kdv1.key-retire"
        private val TOMBSTONE = byteArrayOf(0x31)

        /** The entry's file name (and Keystore alias suffix): unpadded base64url of SHA-256(issuer). */
        fun accountName(issuer: String): String =
            IssuerVaultEntry.base64url(MessageDigest.getInstance("SHA-256").digest(issuer.toByteArray(Charsets.UTF_8)))

        /** Flushes [file], a regular file or a directory, to the storage device. */
        fun fsync(file: File) {
            FileChannel.open(file.toPath(), StandardOpenOption.READ).use { it.force(true) }
        }
    }
}

/**
 * A vault retirement decided by a session's end and run later, by [RustSessionVault.retire] or by the
 * next open or seal of its issuer, whichever comes first. Holds no secret.
 */
class VaultRetirement internal constructor(
    internal val issuer: String?,
    internal val legacyOrganisationIds: List<String>,
    internal val beforeWipe: () -> Unit,
) {
    @Volatile internal var done: Boolean = false
    override fun toString(): String = "VaultRetirement(done=$done)"
}
