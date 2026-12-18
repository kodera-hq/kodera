package io.kodera.android.client

import io.kodera.android.domain.IssuerVaultEntry
import io.kodera.android.domain.Kdv1SessionVaultCodec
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
 * Every write is synced: the file before it is renamed into place, then its directory, and the
 * parent of every directory it created, until that parent's sync has succeeded (a retry, or a later
 * instance that finds the vault directory without a committed file, syncs it again), so a `KDV1` item
 * is retired only once its replacement is durable.
 *
 * A Keystore key whose destruction fails keeps a durable record (`<name>.key-retire`, or
 * `kdv1.key-retire` for the legacy key) until a later wipe, open or vault instance destroys it. A record
 * that is already present is synced again before anything it stands in for is deleted. A new issuer
 * key is announced (`<name>.key-init`) before it is created, so a global wipe still finds an alias
 * whose first entry was never committed. While `kdv1.key-retire` is outstanding, the legacy item is
 * being erased: it is never read or migrated again.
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
    /** Recovery after an interrupted sign-out must also seal every still-readable session before wiping. */
    private val sealBeforeWipe: ((String, String, List<Pair<VaultAccount, MatrixSessionRecord>>) -> Unit)? = null,
) {
    /** Retirements decided but not yet run, oldest first. Guarded by itself, and never held for I/O. */
    private val pending = ArrayList<VaultRetirement>()

    /**
     * Directories that gained a child directory whose link is not yet known to be durable: each is
     * synced before the next write completes, and leaves only once that sync succeeded. Guarded by [GATE].
     */
    private val pendingParentSyncs = LinkedHashSet<File>()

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
    fun sealIfActive(plaintext: ByteArray, binding: SessionVaultBinding, isActive: () -> Boolean): Boolean =
        seal(plaintext, binding, isActive, false)

    fun sealExchangedIfActive(plaintext: ByteArray, binding: SessionVaultBinding, isActive: () -> Boolean): Boolean =
        seal(plaintext, binding, isActive, true)

    private fun seal(plaintext: ByteArray, binding: SessionVaultBinding, isActive: () -> Boolean, exchanged: Boolean): Boolean = synchronized(GATE) {
        if (!isActive()) return false
        var record = MatrixSessionRecord.fromKdv1PersistedSessionJson(plaintext, binding.account, now())
        drain(binding)
        if (!isActive()) return false
        val (entry, key) = prepare(binding)
        val prior = readable(entry, binding.account, key)
        if (exchanged && prior?.deviceId?.startsWith("KDR") == true && prior.deviceId != record.deviceId) {
            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        }
        if (prior != null && prior.deviceId == record.deviceId) {
            record = MatrixSessionRecord(record.role, record.homeserverOrigin, record.deviceId, record.accessToken,
                record.refreshToken, prior.pusherIds, if (exchanged) now() else prior.issuedAtMs)
        }
        codec { entry.sealSession(binding.account, key, record) }
        write(entryFile(accountName(binding.issuer)), entry.toCanonicalBytes())
        true
    }

    /**
     * Drops the refresh token of the binding's session, in one read-modify-write under the vault lock, only
     * while [isActive] and only when the stored session is still the one whose access token is
     * [spentAccessToken]: a session a later sign-in or rotation stored in its place is never touched. True
     * when the stored session holds no refresh token of [spentAccessToken] any more (it was dropped now, or
     * the slot holds another session or none).
     *
     * @throws TokenStoreException when the entry cannot be read or written.
     */
    fun stripRefreshTokenIfMatching(binding: SessionVaultBinding, spentAccessToken: String, isActive: () -> Boolean): Boolean =
        synchronized(GATE) {
            if (!isActive()) return false
            drain(binding)
            if (!isActive()) return false
            val (entry, key) = prepare(binding)
            val stored = readable(entry, binding.account, key)
            if (stored == null || stored.accessToken != spentAccessToken || stored.refreshToken == null) return true
            codec { entry.sealSession(binding.account, key, stored.withTokens(stored.accessToken, null)) }
            write(entryFile(accountName(binding.issuer)), entry.toCanonicalBytes())
            true
        }

    /**
     * Removes the binding's one Matrix session, with the pushers it recorded, while [isActive]; the issuer's
     * other sessions, its `installation_id` and its key stay. Used when a homeserver ends the member's access.
     *
     * @throws TokenStoreException when the entry cannot be read or written.
     */
    fun removeSessionIfActive(
        binding: SessionVaultBinding,
        sealSignOut: ((String, MatrixSessionRecord) -> Unit)? = null,
        isActive: () -> Boolean,
    ): Boolean = synchronized(GATE) {
        if (!isActive()) return false
        drain(binding)
        if (!isActive()) return false
        val (entry, key) = prepare(binding)
        fun seal(installation: String, record: MatrixSessionRecord) {
            if (sealSignOut != null) sealSignOut(installation, record)
            else sealBeforeWipe?.invoke(binding.issuer, installation, listOf(binding.account to record))
        }
        readable(entry, binding.account, key)?.let { seal(entry.installationId.orEmpty(), it) }
        val legacy = read(legacyFile)
        val legacyKey = legacy?.let { keystore { legacyKeys.existing() } }
        if (legacy != null && legacyKey != null) {
            val plaintext = try {
                Kdv2SessionVaultCodec.openV1Checked(legacy, binding.organisationId, binding.deviceId, legacyKey)
            } catch (_: VaultV2Failure) {
                null
            } catch (_: VaultKeyOperationException) {
                throw TokenStoreException("session vault key unavailable")
            }
            val record = plaintext?.let {
                try { MatrixSessionRecord.fromKdv1PersistedSessionJson(it, binding.account, now()) }
                catch (_: VaultV2Failure) { null }
                finally { it.fill(0) }
            }
            if (record != null) {
                seal("", record)
                retireLegacy()
            }
        }
        if (entry.removeSession(binding.account)) write(entryFile(accountName(binding.issuer)), entry.toCanonicalBytes())
        true
    }

    /**
     * Removes all Matrix sessions on [serverName] inside [issuer]'s entry without touching other
     * workspaces sharing [issuer]. Used when retiring an inactive shared-issuer workspace whose
     * subject cannot be taken from a different active issuer.
     *
     * @throws TokenStoreException when the entry cannot be read or written.
     */
    fun removeSessionsForServer(
        issuer: String,
        serverName: String,
        organisationId: String,
        legacyDeviceId: String?,
        sealSignOut: ((String, VaultAccount, MatrixSessionRecord) -> Unit)? = null,
    ): Boolean = synchronized(GATE) {
        val name = accountName(issuer)
        val file = entryFile(name)
        val stored = read(file)
        if (stored != null) {
            val entry = parseEntry(stored, issuer)
            val key = keystore { issuerKeys(name).existing() }
            val matching = entry.accounts.filter { it.serverName.equals(serverName, ignoreCase = true) }
            var changed = false
            for (account in matching) {
                if (key != null) {
                    readable(entry, account, key)?.let { record ->
                        if (sealSignOut != null) sealSignOut(entry.installationId.orEmpty(), account, record)
                        else sealBeforeWipe?.invoke(issuer, entry.installationId.orEmpty(), listOf(account to record))
                    }
                }
                if (entry.removeSession(account)) changed = true
            }
            if (changed) write(file, entry.toCanonicalBytes())
        }
        if (legacyDeviceId != null) {
            val legacy = read(legacyFile)
            val legacyKey = legacy?.let { keystore { legacyKeys.existing() } }
            if (legacy != null && legacyKey != null) {
                val plaintext = try {
                    Kdv2SessionVaultCodec.openV1Checked(legacy, organisationId, legacyDeviceId, legacyKey)
                } catch (_: VaultV2Failure) {
                    null
                } catch (_: VaultKeyOperationException) {
                    throw TokenStoreException("session vault key unavailable")
                }
                if (plaintext != null) {
                    val sealed = try {
                        val session = PersistedMatrixSession.decodeVaultBytes(plaintext)
                        val account = VaultAccount(session.serverName, session.userId)
                        account to MatrixSessionRecord.fromKdv1PersistedSessionJson(plaintext, account, now())
                    } catch (_: VaultV2Failure) {
                        null
                    } finally {
                        plaintext.fill(0)
                    }
                    if (sealed != null) {
                        if (sealSignOut != null) sealSignOut("", sealed.first, sealed.second)
                        else sealBeforeWipe?.invoke(issuer, "", listOf(sealed))
                        retireLegacy()
                    }
                }
            }
        }
        true
    }

    fun wipe() = retireAndWipe()

    /**
     * Records, without any I/O, that [issuer]'s entry (every entry when null) is to be wiped, with the
     * legacy `KDV1` item when it belongs to one of [legacyOrganisationIds] (always, when [issuer] is
     * null). Until [retire] runs it, the next [open] or [sealIfActive] of that issuer runs it first, so a
     * sign-out whose clean-up is still in flight can never wipe what a later sign-in of the same issuer
     * stores: whichever comes first retires the old entry, and the other finds it done.
     *
     * [logoutAccount] names the ending session's slot in [issuer]'s entry when its Matrix logout still
     * needs it: an open or seal that runs the retirement first keeps that session, in memory only, for
     * [sessionBeforeRetirement].
     */
    fun beginRetirement(
        issuer: String?,
        legacyOrganisationIds: Collection<String> = emptyList(),
        logoutAccount: VaultAccount? = null,
        sealSignOut: ((String, List<Pair<VaultAccount, MatrixSessionRecord>>) -> Unit)? = null,
        sealSignOutForIssuer: ((String, String, List<Pair<VaultAccount, MatrixSessionRecord>>) -> Unit)? = null,
        finalizeSealSignOut: (() -> Unit)? = null,
        legacyOrganisationIssuers: Map<String, Set<String>> = emptyMap(),
        beforeWipe: () -> Unit = {},
    ): VaultRetirement = VaultRetirement(issuer, legacyOrganisationIds.toList(), logoutAccount?.takeIf { issuer != null },
        beforeWipe, sealSignOut, sealSignOutForIssuer, finalizeSealSignOut, legacyOrganisationIssuers,
        requireLegacySeal = sealSignOutForIssuer != null).also { retirement ->
            synchronized(pending) { pending += retirement }
        }

    /** Whether [retirement] has yet to run successfully. */
    fun isPending(retirement: VaultRetirement): Boolean = synchronized(pending) { retirement in pending }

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
        legacyIssuer: String? = issuer,
        legacyOrganisationIssuers: Map<String, Set<String>> = emptyMap(),
        requireLegacySeal: Boolean = false,
        beforeWipe: () -> Unit = {},
    ): Unit = synchronized(GATE) {
        run(
            VaultRetirement(
                issuer = issuer,
                legacyOrganisationIds = legacyOrganisationIds.toList(),
                logoutAccount = null,
                beforeWipe = beforeWipe,
                legacyOrganisationIssuers = legacyOrganisationIssuers,
                requireLegacySeal = requireLegacySeal,
            ),
            legacyDeviceId,
            legacyIssuer,
        )
    }

    /**
     * The session of [retirement]'s logout account as it stood before the retirement ran, read without
     * migrating, creating or retiring anything. Once an open or seal has run it, the copy that run kept
     * is handed out, once; null when there is none, or once [VaultRetirement.forgetLogoutSession] ran.
     * A sign-out uses it to log the ending session out.
     */
    fun sessionBeforeRetirement(retirement: VaultRetirement): MatrixSessionRecord? = synchronized(GATE) {
        retirement.takeLogoutSession()?.let { return it }
        if (retirement.done) return null
        logoutSession(retirement)
    }

    /** Whether a legacy `KDV1` item is still stored, or may be: its local device binding is still needed. */
    fun holdsLegacyItem(): Boolean = synchronized(GATE) {
        try { present(legacyFile) } catch (_: TokenStoreException) { true }
    }

    /**
     * Whether any issuer entry, pending write, key announcement or key retirement is stored, or may be:
     * the local identifiers are still someone's.
     */
    fun hasEntries(): Boolean = synchronized(GATE) {
        try { entryNames().isNotEmpty() } catch (_: TokenStoreException) { true }
    }

    /** Callers hold [GATE]. The logout account's session in its entry, or null. */
    private fun logoutSession(retirement: VaultRetirement): MatrixSessionRecord? {
        val issuer = retirement.issuer ?: return null
        val account = retirement.logoutAccount ?: return null
        val name = accountName(issuer)
        val entry = parseEntry(read(entryFile(name)) ?: return null, issuer)
        val key = keystore { issuerKeys(name).existing() } ?: return null
        return readable(entry, account, key)
    }

    /**
     * Callers hold [GATE]. Runs every pending retirement that covers [binding]'s issuer, oldest first,
     * keeping each one's logout session first: its sign-out has not read it yet, and is about to lose it.
     */
    private fun drain(binding: SessionVaultBinding) {
        val due = synchronized(pending) { pending.filter { it.issuer == null || it.issuer == binding.issuer } }
        // Every logout session is kept before any retirement runs: the first run erases the entry.
        for (retirement in due) if (!retirement.done && retirement.wantsLogoutSession()) {
            retirement.keepLogoutSession(logoutSession(retirement))
        }
        for (retirement in due) if (!retirement.done) run(retirement, binding.deviceId)
    }

    /** Callers hold [GATE]. */
    private fun run(retirement: VaultRetirement, legacyDeviceId: String?, legacyIssuer: String? = retirement.issuer) {
        retirement.beforeWipe()
        val issuer = retirement.issuer
        val names = if (retirement.issuer != null) listOf(accountName(retirement.issuer)) else entryNames()
        if (!retirement.signOutSealed && retirement.sealSignOutForIssuer != null) {
            for (name in names) {
                val bytes = read(entryFile(name)) ?: continue
                val entry = codec { IssuerVaultEntry.fromCanonicalJson(bytes) }
                val key = keystore { issuerKeys(name).existing() }
                val records = if (key == null) emptyList() else entry.accounts.mapNotNull { account ->
                    readable(entry, account, key)?.let { account to it }
                }
                retirement.sealSignOutForIssuer.invoke(entry.issuer, entry.installationId.orEmpty(), records)
            }
            val legacy = read(legacyFile)
            val legacyKey = legacy?.let { keystore { legacyKeys.existing() } }
            if (legacy != null && legacyKey != null) {
                var matchedLegacy = false
                if (legacyDeviceId != null) {
                    for (org in retirement.legacyOrganisationIds) {
                        val plaintext = try { Kdv2SessionVaultCodec.openV1Checked(legacy, org, legacyDeviceId, legacyKey) }
                        catch (_: VaultV2Failure) { continue }
                        catch (_: VaultKeyOperationException) { throw TokenStoreException("sign-out key unavailable") }
                        try {
                            val session = PersistedMatrixSession.decodeVaultBytes(plaintext)
                            val account = VaultAccount(session.serverName, session.userId)
                            val record = MatrixSessionRecord.fromKdv1PersistedSessionJson(plaintext, account, now())
                            val owners = retirement.legacyOrganisationIssuers[org].orEmpty()
                            if (owners.isNotEmpty()) {
                                for (owningIssuer in owners) {
                                    retirement.sealSignOutForIssuer.invoke(owningIssuer, "", listOf(account to record))
                                }
                            } else if (legacyIssuer != null) {
                                retirement.sealSignOutForIssuer.invoke(legacyIssuer, "", listOf(account to record))
                            } else {
                                throw TokenStoreException("legacy session owner unknown", isTransient = true)
                            }
                        } finally { plaintext.fill(0) }
                        matchedLegacy = true
                        break
                    }
                }
                // Fail closed if a valid-looking KDV1 legacy item with an active key could not be
                // matched and sealed before global destruction!
                if (!matchedLegacy && isLikelyKdv1Frame(legacy)) {
                    throw TokenStoreException("legacy session vault unsealed", isTransient = true)
                }
            }
            retirement.finalizeSealSignOut?.invoke()
            retirement.signOutSealed = true
        } else if (!retirement.signOutSealed && issuer != null && retirement.sealSignOut != null) {
            val name = accountName(issuer)
            val entry = read(entryFile(name))?.let { parseEntry(it, issuer) }
            val records = if (entry == null) emptyList() else {
                val key = keystore { issuerKeys(name).existing() }
                if (key == null) emptyList() else entry.accounts.mapNotNull { account -> readable(entry, account, key)?.let { account to it } }
            }
            val allRecords = records.toMutableList()
            if (legacyDeviceId != null) {
                val legacy = read(legacyFile)
                val key = legacy?.let { keystore { legacyKeys.existing() } }
                if (legacy != null && key != null) for (org in retirement.legacyOrganisationIds) {
                    val plaintext = try { Kdv2SessionVaultCodec.openV1Checked(legacy, org, legacyDeviceId, key) }
                    catch (_: VaultV2Failure) { continue }
                    catch (_: VaultKeyOperationException) { throw TokenStoreException("sign-out key unavailable") }
                    try {
                        val session = PersistedMatrixSession.decodeVaultBytes(plaintext)
                        val account = VaultAccount(session.serverName, session.userId)
                        allRecords.add(account to MatrixSessionRecord.fromKdv1PersistedSessionJson(plaintext, account, now()))
                    } finally { plaintext.fill(0) }
                    break
                }
            }
            retirement.sealSignOut.invoke(entry?.installationId.orEmpty(), allRecords)
            retirement.signOutSealed = true
        }
        var wiped = true
        if (retirement.sealSignOut == null && retirement.sealSignOutForIssuer == null && sealBeforeWipe != null) {
            for (name in names) {
                val bytes = read(entryFile(name)) ?: continue
                val entry = codec { IssuerVaultEntry.fromCanonicalJson(bytes) }
                val key = keystore { issuerKeys(name).existing() } ?: continue
                val records = entry.accounts.mapNotNull { account -> readable(entry, account, key)?.let { account to it } }
                sealBeforeWipe.invoke(entry.issuer, entry.installationId.orEmpty(), records)
            }
        }
        // Marker recovery also snapshots the separately bound legacy item before destruction.
        if (retirement.sealSignOut == null && retirement.sealSignOutForIssuer == null && sealBeforeWipe != null) {
            val legacy = read(legacyFile)
            val key = legacy?.let { keystore { legacyKeys.existing() } }
            if (legacy != null && key != null) {
                var matchedLegacy = false
                if (legacyDeviceId != null) {
                    for (org in retirement.legacyOrganisationIds) {
                        val plaintext = try { Kdv2SessionVaultCodec.openV1Checked(legacy, org, legacyDeviceId, key) }
                        catch (_: VaultV2Failure) { continue }
                        catch (_: VaultKeyOperationException) { throw TokenStoreException("sign-out key unavailable") }
                        try {
                            val session = PersistedMatrixSession.decodeVaultBytes(plaintext)
                            val account = VaultAccount(session.serverName, session.userId)
                            val record = MatrixSessionRecord.fromKdv1PersistedSessionJson(plaintext, account, now())
                            val owners = retirement.legacyOrganisationIssuers[org].orEmpty()
                            if (owners.isNotEmpty()) {
                                for (owningIssuer in owners) {
                                    sealBeforeWipe.invoke(owningIssuer, "", listOf(account to record))
                                }
                            } else if (legacyIssuer != null) {
                                sealBeforeWipe.invoke(legacyIssuer, "", listOf(account to record))
                            } else if (retirement.requireLegacySeal) {
                                throw TokenStoreException("legacy session owner unknown", isTransient = true)
                            } else {
                                sealBeforeWipe.invoke(session.homeserverOrigin, "", listOf(account to record))
                            }
                        } finally { plaintext.fill(0) }
                        matchedLegacy = true
                        break
                    }
                }
                if (!matchedLegacy && retirement.requireLegacySeal && isLikelyKdv1Frame(legacy)) {
                    throw TokenStoreException("legacy session vault unsealed", isTransient = true)
                }
            }
        }
        for (name in names) wiped = retireEntry(name) and wiped
        wiped = retireLegacyItem(retirement, legacyDeviceId) and wiped
        if (!wiped) throw TokenStoreException("session vault not wiped")
        retirement.done = true
        synchronized(pending) { pending.remove(retirement) }
    }

    /**
     * Destroys the key of entry [name], then deletes its file and its key announcement. When the key
     * survives, its record (the durable tombstone, or else the entry file itself) stays, so a later wipe
     * still finds the alias. The tombstone goes last, once nothing else of the entry is left.
     */
    private fun retireEntry(name: String): Boolean {
        val tombstone = keyTombstone(name)
        if (!destroy(issuerKeys(name))) {
            if (record(tombstone)) {
                delete(entryFile(name))
                delete(keyAnnouncement(name))
            }
            return false
        }
        val removed = delete(entryFile(name)) and delete(keyAnnouncement(name))
        return removed && delete(tombstone)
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
        return delete(legacyFile) && delete(tombstone)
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

    /**
     * Finishes a legacy retirement a tombstone records: the key is destroyed and the ciphertext deleted,
     * and the tombstone goes only once both are gone. When the key survives, the ciphertext is still
     * deleted, once the tombstone is durable. True when no legacy retirement is outstanding afterwards.
     */
    private fun retryLegacyKeyRetirement(): Boolean {
        val tombstone = File(directory, LEGACY_KEY_TOMBSTONE)
        val recorded = try { present(tombstone) } catch (_: TokenStoreException) { return false }
        if (!recorded) return true
        if (!record(tombstone)) return false
        if (!destroy(legacyKeys)) {
            delete(legacyFile)
            return false
        }
        return delete(legacyFile) && delete(tombstone)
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
        // A legacy item under retirement is being erased: it is never migrated, and an open never
        // proceeds while its ciphertext cannot be removed. A key that alone survives keeps its record.
        val legacyRetiring = !retryLegacyKeyRetirement() || present(File(directory, LEGACY_KEY_TOMBSTONE))
        if (legacyRetiring && present(legacyFile)) throw TokenStoreException("session vault key not retired")
        val stored = read(file)
        val entry = if (stored == null) codec { IssuerVaultEntry(binding.issuer, null) } else parseEntry(stored, binding.issuer)
        val needsId = entry.installationId == null
        if (needsId) codec { entry.setInstallationId(IssuerVaultEntry.mintInstallationId(random)) }
        val legacy = if (legacyRetiring) null else read(legacyFile)
        val legacyKey = legacy?.let { keystore { legacyKeys.existing() } }
        // A missing key leaves every sealed session of the entry unreadable: a fresh sign-in replaces them.
        val key = issuerKey(name)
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
        settleKeyAnnouncement(name)
        if (retire) retireLegacy()
        return entry to key
    }

    /**
     * Callers hold [GATE]. The issuer's key, created when missing. Its creation is announced durably
     * first, so an alias whose first entry is never committed still has a record a global wipe finds.
     */
    private fun issuerKey(name: String): SecretKey {
        val keys = issuerKeys(name)
        keystore { keys.existing() }?.let { return it }
        write(keyAnnouncement(name), TOMBSTONE)
        return keystore { keys.getOrCreate() }
    }

    /**
     * Callers hold [GATE]. Drops a key announcement once the entry it stands in for is committed and its
     * directory synced; a failure keeps it, which only costs a later wipe one more alias to destroy.
     */
    private fun settleKeyAnnouncement(name: String) {
        val announcement = keyAnnouncement(name)
        if (!present(announcement) || !present(entryFile(name))) return
        try { sync(directory) } catch (_: IOException) { return }
        delete(announcement)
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

    private fun keyAnnouncement(name: String): File = File(directory, name + KEY_INIT_SUFFIX)

    /**
     * Every entry name with a file, an outstanding key retirement or key announcement, or a pending
     * write of any of them. A listing failure propagates.
     */
    private fun entryNames(): List<String> {
        if (Files.notExists(directory.toPath())) return emptyList()
        val files = directory.list() ?: throw TokenStoreException("session vault not listable")
        return files.mapNotNull { listed ->
            val file = listed.removeSuffix(PENDING_SUFFIX)
            when {
                file == LEGACY_KEY_TOMBSTONE -> null
                file.endsWith(ENTRY_SUFFIX) -> file.removeSuffix(ENTRY_SUFFIX)
                file.endsWith(KEY_TOMBSTONE_SUFFIX) -> file.removeSuffix(KEY_TOMBSTONE_SUFFIX)
                file.endsWith(KEY_INIT_SUFFIX) -> file.removeSuffix(KEY_INIT_SUFFIX)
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

    /**
     * Durably records a pending key retirement at [tombstone]; false when it could not be made durable.
     * A tombstone already present may have been renamed into place by a write whose directory sync then
     * failed: its directory is synced again before anything is deleted on its strength.
     */
    private fun record(tombstone: File): Boolean = try {
        if (present(tombstone)) {
            val parent = checkNotNull(tombstone.parentFile)
            ensureDirectory(parent)
            sync(parent)
        } else {
            write(tombstone, TOMBSTONE)
        }
        true
    } catch (_: TokenStoreException) {
        false
    } catch (_: IOException) {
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

    /**
     * Creates [directory] with its missing parents, then syncs, outermost first, each parent that gained
     * a directory. A parent stays owed its sync until one succeeds, so a retry never skips it; and while
     * [directory] holds no committed file, its own parent is synced again, since a failed sync in an
     * earlier process may have left its link to [directory] volatile.
     */
    private fun ensureDirectory(directory: File) {
        val missing = ArrayList<File>()
        var cursor: File? = directory
        while (cursor != null && !cursor.isDirectory) {
            missing += cursor
            cursor = cursor.parentFile
        }
        for (created in missing.asReversed()) created.parentFile?.let { pendingParentSyncs += it }
        if (missing.isNotEmpty() && !directory.mkdirs() && !directory.isDirectory) throw IOException("directory not created")
        if (!holdsCommittedFile(directory)) {
            val parent = directory.parentFile
            if (parent != null) {
                val outer = parent.parentFile
                if (outer != null && (parent == legacyFile.parentFile || parent.list()?.let { it.size == 1 && it[0] == directory.name } == true)) {
                    pendingParentSyncs += outer
                }
                pendingParentSyncs += parent
            }
        }
        for (parent in pendingParentSyncs.toList()) {
            sync(parent)
            pendingParentSyncs -= parent
        }
    }

    /** Whether [directory] holds a committed entry, tombstone or key announcement; false when unlistable. */
    private fun holdsCommittedFile(directory: File): Boolean = directory.list().orEmpty().any {
        it.endsWith(ENTRY_SUFFIX) || it.endsWith(KEY_TOMBSTONE_SUFFIX) || it.endsWith(KEY_INIT_SUFFIX)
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
        /** `<name>.key-init`: the key of entry `<name>` may exist before the entry is committed. */
        const val KEY_INIT_SUFFIX = ".key-init"
        private val TOMBSTONE = byteArrayOf(0x31)

        private fun isLikelyKdv1Frame(bytes: ByteArray): Boolean =
            bytes.size >= Kdv1SessionVaultCodec.MAGIC.size + 12 + 1 + 16 &&
                bytes[0] == Kdv1SessionVaultCodec.MAGIC[0] &&
                bytes[1] == Kdv1SessionVaultCodec.MAGIC[1] &&
                bytes[2] == Kdv1SessionVaultCodec.MAGIC[2] &&
                bytes[3] == Kdv1SessionVaultCodec.MAGIC[3]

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
 * next open or seal of its issuer, whichever comes first. Holds no secret, except the ending session
 * an open or seal kept for the sign-out's Matrix logout, until that sign-out takes or forgets it.
 */
class VaultRetirement internal constructor(
    val issuer: String?,
    val legacyOrganisationIds: List<String>,
    internal val logoutAccount: VaultAccount?,
    internal val beforeWipe: () -> Unit,
    internal val sealSignOut: ((String, List<Pair<VaultAccount, MatrixSessionRecord>>) -> Unit)? = null,
    internal val sealSignOutForIssuer: ((String, String, List<Pair<VaultAccount, MatrixSessionRecord>>) -> Unit)? = null,
    internal val finalizeSealSignOut: (() -> Unit)? = null,
    val legacyOrganisationIssuers: Map<String, Set<String>> = emptyMap(),
    internal val requireLegacySeal: Boolean = false,
) {
    @Volatile internal var done: Boolean = false
    internal var signOutSealed = false

    /**
     * The ending session, kept in memory only by an open or seal that ran this retirement before its
     * sign-out read it; handed out once. Secret.
     */
    private var capturedLogoutSession: MatrixSessionRecord? = null
    private var logoutForgotten: Boolean = false

    internal fun wantsLogoutSession(): Boolean = synchronized(this) {
        logoutAccount != null && !logoutForgotten && capturedLogoutSession == null
    }

    internal fun keepLogoutSession(session: MatrixSessionRecord?) = synchronized(this) {
        if (!logoutForgotten && capturedLogoutSession == null) capturedLogoutSession = session
    }

    internal fun takeLogoutSession(): MatrixSessionRecord? = synchronized(this) {
        capturedLogoutSession.also { capturedLogoutSession = null }
    }

    /** The sign-out is over: any session kept for its logout is dropped, and none is kept from now on. */
    fun forgetLogoutSession() = synchronized(this) {
        logoutForgotten = true
        capturedLogoutSession = null
    }

    override fun toString(): String = "VaultRetirement(done=$done)"
}
