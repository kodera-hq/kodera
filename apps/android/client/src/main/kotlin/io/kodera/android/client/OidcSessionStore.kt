package io.kodera.android.client

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import io.kodera.android.domain.IssuerAdmission
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.domain.TrustPolicy
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Locale
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Non-authoritative local space directory entry for multi-space navigation (`F7`).
 *
 * Security invariant: this record NEVER stores roles, capabilities, permissions, or access
 * authority. Core `/me` and `/workspace` remain the sole authority whenever a space activates.
 */
data class KnownSpace(
    val organisationId: String,
    val slug: String,
    val name: String,
    val issuer: String,
    val realm: String,
    val isDefaultCommunity: Boolean = false,
    val lastKnownUnreadCount: Int = 0,
    val needsReauth: Boolean = false,
) {
    val isCommunity: Boolean
        get() = isDefaultCommunity || slug.equals("community", ignoreCase = true)

    /**
     * Validated canonical issuer string, or `null` if malformed. Fails closed rather than falling
     * back to an unvalidated raw issuer string.
     */
    fun canonicalIssuerOrNull(loopback: LoopbackPolicy = LoopbackPolicy.REFUSE): String? =
        runCatching { OidcIssuerKey.canonicalize(issuer, loopback) }.getOrNull()

    val canonicalIssuer: String
        get() = canonicalIssuerOrNull(LoopbackPolicy.ADMIT_FOR_DEVELOPMENT)
            ?: throw TokenStoreException("invalid issuer")

    val spaceKey: String
        get() = "$canonicalIssuer|$organisationId"
}

/**
 * Non-authoritative local space directory, active-issuer pointer, independent issuer inventory,
 * and locally signed-out shared-realm space tombstones persisted under `session/`.
 */
data class KnownSpaceDirectory(
    val activeIssuer: String? = null,
    val activeOrganisationId: String? = null,
    val spaces: List<KnownSpace> = emptyList(),
    /** Locally signed-out `(canonicalIssuer|organisationId)` keys so `/me` does not silently resurrect them. */
    val signedOutSpaceKeys: Set<String> = emptySet(),
    /** Independent issuer inventory preserved even if spaces are trimmed or transiently empty. */
    val knownIssuers: Set<String> = emptySet(),
)

/**
 * Deterministic space ordering for the Space Rail and workspace switcher:
 * Community first (`isDefaultCommunity` or `slug == "community"`), then all other spaces sorted
 * deterministically by display name, slug, and organisation ID.
 */
fun orderKnownSpaces(spaces: List<KnownSpace>): List<KnownSpace> {
    val deduped = LinkedHashMap<String, KnownSpace>(spaces.size)
    for (space in spaces) {
        val key = runCatching { space.spaceKey }.getOrNull() ?: continue
        deduped[key] = space
    }
    return deduped.values.sortedWith(
        compareBy<KnownSpace>(
            { !it.isCommunity },
            { it.name.lowercase(Locale.ROOT) },
            { it.slug.lowercase(Locale.ROOT) },
            { it.organisationId },
        )
    )
}

/**
 * Canonical issuer normalization and deterministic SHA-256 key derivation for per-issuer OIDC storage.
 * Aligned with [IssuerAdmission]: `https` only unless [LoopbackPolicy.ADMIT_FOR_DEVELOPMENT] is
 * explicitly passed for loopback development origins (`http://localhost:PORT` / `http://127.0.0.1:PORT`).
 */
object OidcIssuerKey {
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val HEX_64 = Regex("^[0-9a-f]{64}$")

    /**
     * Canonicalizes an OIDC issuer URL: lowercase trimmed scheme + host + non-default port +
     * normalized path without trailing slash, query, fragment, userinfo, percent-encoding, or
     * traversal segments.
     *
     * @throws TokenStoreException when [rawIssuer] is malformed or violates [loopback].
     */
    fun canonicalize(rawIssuer: String, loopback: LoopbackPolicy = LoopbackPolicy.REFUSE): String {
        val trimmed = rawIssuer.trim()
        if (trimmed.isEmpty() || trimmed.length > 2048) {
            throw TokenStoreException("invalid issuer")
        }
        if (trimmed.any { it.code <= 32 || it.code >= 127 || it == '\\' }) {
            throw TokenStoreException("invalid issuer")
        }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            throw TokenStoreException("invalid issuer")
        }
        if (uri.isOpaque || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
            throw TokenStoreException("invalid issuer")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
            ?: throw TokenStoreException("invalid issuer")
        val rawAuthority = uri.rawAuthority
            ?: throw TokenStoreException("invalid issuer")
        val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            ?: throw TokenStoreException("invalid issuer")
        val colonIndex = rawAuthority.indexOf(':')
        if (colonIndex >= 0) {
            // Reject empty port (`https://host:/...`), multiple colons, or non-canonical port digits.
            val rawPort = rawAuthority.substring(colonIndex + 1)
            if (rawPort.length !in 1..5 || rawPort.first() == '0' || rawPort.any { it !in '0'..'9' }) {
                throw TokenStoreException("invalid issuer")
            }
        }
        val port = uri.port
        if (port < -1 || port == 0 || port > 65535) {
            throw TokenStoreException("invalid issuer")
        }
        val portSegment = when (scheme) {
            "https" -> {
                try {
                    IssuerAdmission.validateOrigin("https://$host", loopback)
                } catch (_: Exception) {
                    throw TokenStoreException("invalid issuer")
                }
                if (port == -1 || port == 443) "" else ":$port"
            }
            "http" -> {
                if (!loopback.admitsLoopback) throw TokenStoreException("invalid issuer")
                val effectivePort = if (port == -1) 80 else port
                val origin = "http://$host:$effectivePort"
                if (!IssuerAdmission.isLoopbackDevelopmentOrigin(origin)) {
                    throw TokenStoreException("invalid issuer")
                }
                // Always retain explicit port for development loopback origins so canonicalized
                // issuers match IssuerAdmission.isLoopbackDevelopmentOrigin (`http://host:PORT`).
                ":$effectivePort"
            }
            else -> throw TokenStoreException("invalid issuer")
        }
        val rawPath = uri.rawPath.orEmpty()
        if (!rawPath.startsWith("/") || "//" in rawPath || '%' in rawPath) {
            throw TokenStoreException("invalid issuer")
        }
        val segments = rawPath.split('/')
        if (segments.any { it == "." || it == ".." }) {
            throw TokenStoreException("invalid issuer")
        }
        val normalizedPath = rawPath.trimEnd('/')
        if (!normalizedPath.startsWith("/realms/")) {
            throw TokenStoreException("invalid issuer")
        }
        val realm = normalizedPath.removePrefix("/realms/")
        if ('/' in realm || !TrustPolicy.canonicalSlug(realm)) {
            throw TokenStoreException("invalid issuer")
        }
        return "$scheme://$host$portSegment$normalizedPath"
    }

    /** Lowercase 64-character SHA-256 hex digest of the canonical issuer string. */
    fun sha256Hex(rawIssuer: String, loopback: LoopbackPolicy = LoopbackPolicy.REFUSE): String {
        val canonical = canonicalize(rawIssuer, loopback)
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    internal fun isValidHashHex(stem: String): Boolean = HEX_64.matches(stem)
}

/** Result of reading the sealed local space directory without silently flattening transient outages. */
sealed interface KnownSpaceDirectoryLoad {
    data class Loaded(val directory: KnownSpaceDirectory) : KnownSpaceDirectoryLoad
    data object Absent : KnownSpaceDirectoryLoad
    data class TransientFailure(val error: TokenStoreException) : KnownSpaceDirectoryLoad
}

/**
 * Per-issuer OIDC session store (`F7`). Each issuer's grant is stored independently and bound by
 * AEAD AAD to its canonical issuer; signing into or retiring one issuer never touches sibling issuers.
 */
interface OidcSessionStore {
    /** Performs a one-time idempotent migration from legacy single-issuer storage if present. */
    fun migrateLegacyIfNeeded()

    /** Loads the serialized grant envelope for [issuer], or null if absent. */
    fun load(issuer: String): ByteArray?

    /** Atomically saves [data] bound to [issuer] with AAD committing to the canonical issuer. */
    fun save(issuer: String, data: ByteArray)

    /**
     * Transactionally saves [data] for [issuer] and updates the active-issuer pointer to [issuer].
     * If updating the active-issuer pointer fails, rolls back [issuer]'s stored grant to its exact
     * previous state (or removes it if newly created) so failed sign-ins never replace an existing
     * identity or leave an unactivated issuer eligible for switching.
     */
    fun saveAndActivate(issuer: String, data: ByteArray) {
        val previous = runCatching { load(issuer) }.getOrNull()
        save(issuer, data)
        try {
            setActiveIssuer(issuer)
        } catch (error: TokenStoreException) {
            if (previous != null) runCatching { save(issuer, previous) }
            else runCatching { wipe(issuer) }
            throw error
        }
    }

    /** Destroys only [issuer]'s stored grant and key without touching any other issuer. */
    fun wipe(issuer: String)

    /** Destroys every stored issuer grant, key, legacy copy, and known-space directory. */
    fun wipeAll()

    /** True if a stored grant file exists for [issuer] (does not decrypt). */
    fun hasStoredGrant(issuer: String): Boolean

    /** True if ANY per-issuer `.bin` file exists on disk (even if the space directory was corrupted). */
    fun hasAnyStoredGrantFile(): Boolean = storedIssuers().isNotEmpty()

    /** Returns the active-issuer pointer from the local space directory, if any. */
    fun activeIssuer(): String?

    /** Updates the active-issuer pointer without altering stored grants. */
    fun setActiveIssuer(issuer: String?)

    /**
     * Atomically restores both [activeIssuer] and [activeOrganisationId] (used to roll back a
     * cancelled/superseded issuer switch without losing the previous issuer's active organisation).
     */
    fun restoreActivePointer(activeIssuer: String?, activeOrganisationId: String?) {
        val current = loadKnownSpaces()
        saveKnownSpaces(current.copy(activeIssuer = activeIssuer, activeOrganisationId = activeOrganisationId))
    }

    /** Loads the non-authoritative local space directory (never throws on absent file). */
    fun loadKnownSpaces(): KnownSpaceDirectory

    /**
     * Loads the non-authoritative local space directory while distinguishing [KnownSpaceDirectoryLoad.Absent]
     * from a [KnownSpaceDirectoryLoad.TransientFailure] so callers never flatten tombstones on transient outages.
     */
    fun loadKnownSpacesChecked(): KnownSpaceDirectoryLoad = KnownSpaceDirectoryLoad.Loaded(loadKnownSpaces())

    /** Atomically persists the non-authoritative local space directory. */
    fun saveKnownSpaces(directory: KnownSpaceDirectory)

    /** Returns the set of canonical issuers currently known to have stored grants. */
    fun storedIssuers(): Set<String>

    /**
     * Returns canonical issuers whose scoped local retirement did not complete durably across
     * process restarts. Callers MUST treat every returned issuer as ineligible for restore/switch
     * until its retirement wipe succeeds or a fresh interactive sign-in replaces it.
     */
    fun pendingRetireIssuers(): Set<String> = emptySet()

    /** Durably marks [issuer] as pending scoped retirement across process restarts. */
    fun markPendingRetireIssuer(issuer: String) {}

    /** Clears the durable pending scoped retirement marker for [issuer]. */
    fun clearPendingRetireIssuer(issuer: String) {}

    /**
     * Retries destroying any orphaned Keystore aliases recorded by `<hash>.key-retire` markers
     * (without touching healthy grants) and removes each marker once its alias is destroyed.
     * Returns `true` iff no `.key-retire` marker remains.
     */
    fun sweepPendingKeyRetires(): Boolean = true

    /**
     * Returns canonical issuers -> organisation IDs whose scoped Matrix vault retirement failed
     * and must be retried across process restarts.
     */
    fun pendingVaultRetirements(): Map<String, Set<String>> = emptyMap()

    /** Durably records a failed scoped Matrix vault retirement for ([issuer], [organisationId]). Returns true iff persisted durably. */
    fun markPendingVaultRetirement(issuer: String, organisationId: String): Boolean = true

    /** Clears durable pending Matrix vault retirement markers for [issuer] (or all when null). Returns true iff cleared durably. */
    fun clearPendingVaultRetirement(issuer: String? = null): Boolean = true
}

/**
 * In-memory [OidcSessionStore] for fast unit and controller tests. Enforces canonical-issuer keying
 * and AAD-equivalent issuer isolation without touching disk.
 */
class InMemoryOidcSessionStore(
    private val legacyStore: TokenStore? = null,
    private val loopback: LoopbackPolicy = LoopbackPolicy.REFUSE,
) : OidcSessionStore {
    private val lock = Any()
    private val grants = LinkedHashMap<String, ByteArray>()
    private val pendingRetires = LinkedHashSet<String>()
    private val pendingVaultRetires = LinkedHashMap<String, LinkedHashSet<String>>()
    private var directory = KnownSpaceDirectory()

    override fun migrateLegacyIfNeeded() {
        synchronized(lock) {
            val legacy = legacyStore ?: return
            val bytes = try {
                legacy.load()
            } catch (error: TokenStoreException) {
                if (error.isTransient) throw error
                if (grants.isNotEmpty()) {
                    runCatching { legacy.wipe() }
                    return
                }
                throw error
            } ?: return
            val issuer = extractEnvelopeIssuer(bytes)
                ?: throw TokenStoreException("unrecognised legacy envelope")
            val canonical = OidcIssuerKey.canonicalize(issuer, loopback)
            val existing = grants[canonical]
            if (existing == null || extractEnvelopeIssuer(existing)?.let {
                    runCatching { OidcIssuerKey.canonicalize(it, loopback) }.getOrNull()
                } != canonical
            ) {
                grants[canonical] = bytes.copyOf()
            }
            if (directory.activeIssuer == null) {
                directory = directory.copy(
                    activeIssuer = canonical,
                    knownIssuers = directory.knownIssuers + canonical,
                )
            }
            legacy.wipe()
        }
    }

    override fun load(issuer: String): ByteArray? = synchronized(lock) {
        grants[OidcIssuerKey.canonicalize(issuer, loopback)]?.copyOf()
    }

    override fun save(issuer: String, data: ByteArray) {
        synchronized(lock) {
            val canonical = OidcIssuerKey.canonicalize(issuer, loopback)
            grants[canonical] = data.copyOf()
            directory = directory.copy(knownIssuers = directory.knownIssuers + canonical)
        }
    }

    override fun saveAndActivate(issuer: String, data: ByteArray) {
        synchronized(lock) {
            val canonical = OidcIssuerKey.canonicalize(issuer, loopback)
            val previousGrant = grants[canonical]?.copyOf()
            val previousDirectory = directory
            val hadRetire = canonical in pendingRetires
            val previousVaultOrgs = pendingVaultRetires[canonical]?.toSet()
            save(canonical, data)
            try {
                setActiveIssuer(canonical)
                pendingRetires.remove(canonical)
                pendingVaultRetires.remove(canonical)
            } catch (error: TokenStoreException) {
                if (previousGrant != null) grants[canonical] = previousGrant else grants.remove(canonical)
                directory = previousDirectory
                if (hadRetire) pendingRetires += canonical else pendingRetires.remove(canonical)
                if (previousVaultOrgs != null) pendingVaultRetires[canonical] = LinkedHashSet(previousVaultOrgs) else pendingVaultRetires.remove(canonical)
                throw error
            }
        }
    }

    override fun wipe(issuer: String) {
        synchronized(lock) {
            val canonical = OidcIssuerKey.canonicalize(issuer, loopback)
            grants.remove(canonical)
            pendingRetires.remove(canonical)
            directory = directory.copy(
                activeIssuer = directory.activeIssuer?.takeUnless { it == canonical },
                knownIssuers = directory.knownIssuers - canonical,
            )
        }
    }

    override fun wipeAll() {
        synchronized(lock) {
            grants.clear()
            pendingRetires.clear()
            pendingVaultRetires.clear()
            directory = KnownSpaceDirectory()
            legacyStore?.wipe()
        }
    }

    override fun hasStoredGrant(issuer: String): Boolean = synchronized(lock) {
        val canonical = runCatching { OidcIssuerKey.canonicalize(issuer, loopback) }.getOrNull() ?: return false
        grants.containsKey(canonical)
    }

    override fun hasAnyStoredGrantFile(): Boolean = synchronized(lock) { grants.isNotEmpty() }

    override fun activeIssuer(): String? = synchronized(lock) { directory.activeIssuer }

    override fun setActiveIssuer(issuer: String?) {
        synchronized(lock) {
            val canonical = issuer?.let { OidcIssuerKey.canonicalize(it, loopback) }
            val nextActiveOrgId = if (directory.activeIssuer == canonical) directory.activeOrganisationId else null
            directory = directory.copy(
                activeIssuer = canonical,
                activeOrganisationId = nextActiveOrgId,
                knownIssuers = if (canonical != null) directory.knownIssuers + canonical else directory.knownIssuers,
            )
        }
    }

    override fun restoreActivePointer(activeIssuer: String?, activeOrganisationId: String?) {
        synchronized(lock) {
            val canonical = activeIssuer?.let { OidcIssuerKey.canonicalize(it, loopback) }
            directory = directory.copy(
                activeIssuer = canonical,
                activeOrganisationId = activeOrganisationId,
                knownIssuers = if (canonical != null) directory.knownIssuers + canonical else directory.knownIssuers,
            )
        }
    }

    override fun loadKnownSpaces(): KnownSpaceDirectory = synchronized(lock) { directory }

    override fun saveKnownSpaces(directory: KnownSpaceDirectory) {
        synchronized(lock) {
            val active = directory.activeIssuer?.let { OidcIssuerKey.canonicalize(it, loopback) }
            val ordered = orderKnownSpaces(directory.spaces)
            val issuers = LinkedHashSet<String>()
            // Transactionally preserve existing knownIssuers that still have stored grants.
            this.directory.knownIssuers.filterTo(issuers) { grants.containsKey(it) }
            active?.let { issuers += it }
            directory.knownIssuers.mapNotNullTo(issuers) { runCatching { OidcIssuerKey.canonicalize(it, loopback) }.getOrNull() }
            ordered.mapNotNullTo(issuers) { it.canonicalIssuerOrNull(loopback) }
            this.directory = directory.copy(
                activeIssuer = active,
                spaces = ordered,
                knownIssuers = issuers,
            )
        }
    }

    override fun storedIssuers(): Set<String> = synchronized(lock) { grants.keys.toSet() }

    override fun pendingRetireIssuers(): Set<String> = synchronized(lock) { pendingRetires.toSet() }

    override fun markPendingRetireIssuer(issuer: String) {
        synchronized(lock) {
            pendingRetires += OidcIssuerKey.canonicalize(issuer, loopback)
        }
    }

    override fun clearPendingRetireIssuer(issuer: String) {
        synchronized(lock) {
            runCatching { OidcIssuerKey.canonicalize(issuer, loopback) }.getOrNull()?.let { pendingRetires.remove(it) }
        }
    }

    override fun pendingVaultRetirements(): Map<String, Set<String>> = synchronized(lock) {
        pendingVaultRetires.mapValues { it.value.toSet() }
    }

    override fun markPendingVaultRetirement(issuer: String, organisationId: String): Boolean = synchronized(lock) {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId)) return@synchronized false
        val canonical = OidcIssuerKey.canonicalize(issuer, loopback)
        pendingVaultRetires.getOrPut(canonical) { LinkedHashSet() }.add(organisationId)
        true
    }

    override fun clearPendingVaultRetirement(issuer: String?): Boolean = synchronized(lock) {
        if (issuer == null) {
            pendingVaultRetires.clear()
        } else {
            runCatching { OidcIssuerKey.canonicalize(issuer, loopback) }.getOrNull()?.let { pendingVaultRetires.remove(it) }
        }
        true
    }
}

/**
 * Android Keystore-sealed multi-issuer OIDC session store (`F7`).
 *
 * - Per-issuer grants live in `oidcIssuersDirectory/<sha256(canonicalIssuer)>.bin`, sealed with
 *   AES-256-GCM under a per-issuer [SessionKeys] AND with AEAD AAD binding the exact canonical
 *   issuer string (swapping or replaying a file across issuers fails closed on GCM verification).
 * - Writes use atomic temp file + `fsync` + verified owner-only `0600` permissions + atomic move +
 *   directory `fsync`.
 * - Non-authoritative space directory + active-issuer pointer + issuer inventory + locally
 *   signed-out space tombstones live in `knownSpacesFile`, sealed with AES-256-GCM under
 *   [knownSpacesKeys] with fixed AAD and strict per-entry schema decoding (zero permissions or
 *   capability fields; one malformed org entry never invalidates sibling entries).
 * - One-time idempotent migration from legacy `core-session.bin` writes, syncs, and authenticates
 *   the per-issuer replacement BEFORE wiping the legacy file.
 */
class EncryptedMultiIssuerOidcStore(
    private val oidcIssuersDirectory: File,
    private val issuerKeys: (hashHex: String) -> SessionKeys,
    private val knownSpacesFile: File,
    private val knownSpacesKeys: SessionKeys,
    private val legacyFile: File? = null,
    private val legacyKeys: SessionKeys? = null,
    private val loopback: LoopbackPolicy = LoopbackPolicy.REFUSE,
    private val syncDir: (File) -> Unit = ::fsyncDirectory,
) : OidcSessionStore {
    private val lock = Any()
    private val legacyStore: EncryptedFileTokenStore? =
        if (legacyFile != null && legacyKeys != null) EncryptedFileTokenStore(legacyFile, legacyKeys) else null

    override fun migrateLegacyIfNeeded() {
        synchronized(lock) {
            val file = legacyFile ?: return
            val store = legacyStore ?: return
            if (!file.exists()) return
            val legacyBytes = try {
                store.load()
            } catch (error: TokenStoreException) {
                // Propagate transient I/O or Keystore availability errors unchanged — never wipe
                // the recoverable legacy grant or any sibling grants on a transient failure.
                if (error.isTransient) throw error
                // Crash-window / orphan recovery: if per-issuer entries already exist on disk and
                // the legacy file is permanently unreadable (e.g., key destroyed before unlink on
                // an earlier migration), dispose of ONLY the orphaned legacy file, never siblings.
                val hasMigratedEntries = listIssuerBinFilesLocked().isNotEmpty()
                if (hasMigratedEntries) {
                    runCatching { store.wipe() }
                    runCatching { file.delete() }
                    runCatching { File(file.parentFile, file.name + ".pending").delete() }
                    file.parentFile?.let { runCatching { syncDir(it) } }
                    return
                }
                throw error
            } ?: return

            val rawIssuer = extractEnvelopeIssuer(legacyBytes)
                ?: throw TokenStoreException("unrecognised legacy envelope", isTransient = false)
            val canonical = OidcIssuerKey.canonicalize(rawIssuer, loopback)
            val hash = OidcIssuerKey.sha256Hex(canonical, loopback)
            val target = File(oidcIssuersDirectory, "$hash.bin")
            val targetAlreadyValid = if (target.isFile) {
                try {
                    val existingBytes = unsealFileLocked(target, issuerKeys(hash), issuerAad(canonical))
                    val existingIssuer = extractEnvelopeIssuer(existingBytes)
                    existingIssuer != null &&
                        runCatching { OidcIssuerKey.canonicalize(existingIssuer, loopback) }.getOrNull() == canonical
                } catch (error: TokenStoreException) {
                    // Propagate transient target-read/Keystore errors unchanged — never overwrite an
                    // existing unreadable replacement or destroy legacy unless authenticated corruption
                    // is confirmed!
                    if (error.isTransient) throw error
                    false
                }
            } else {
                false
            }
            if (!targetAlreadyValid) {
                // Write durably, then read back and authenticate AAD + payload before retiring legacy.
                saveCanonicalLocked(canonical, legacyBytes)
                val verified = unsealFileLocked(target, issuerKeys(hash), issuerAad(canonical))
                if (!verified.contentEquals(legacyBytes)) {
                    throw TokenStoreException("migration verification failed", isTransient = true)
                }
            }
            val currentDir = loadKnownSpacesLocked(allowCorruptFallback = true, propagateTransient = true)
            val nextDir = currentDir.copy(
                activeIssuer = currentDir.activeIssuer ?: canonical,
                knownIssuers = currentDir.knownIssuers + canonical,
            )
            if (nextDir != currentDir) {
                // Fail migration before wiping legacy if directory pointer cannot be durably written.
                saveKnownSpacesLocked(nextDir)
            }
            // Only retire the legacy copy once the per-issuer replacement is durably written and authenticated.
            store.wipe()
            file.parentFile?.let { runCatching { syncDir(it) } }
        }
    }

    override fun load(issuer: String): ByteArray? = synchronized(lock) {
        val canonical = OidcIssuerKey.canonicalize(issuer, loopback)
        val hash = OidcIssuerKey.sha256Hex(canonical, loopback)
        val file = File(oidcIssuersDirectory, "$hash.bin")
        if (!file.exists()) return null
        unsealFileLocked(file, issuerKeys(hash), issuerAad(canonical))
    }

    override fun save(issuer: String, data: ByteArray) {
        synchronized(lock) {
            val canonical = OidcIssuerKey.canonicalize(issuer, loopback)
            saveCanonicalLocked(canonical, data)
            val current = try {
                loadKnownSpacesLocked(allowCorruptFallback = true, propagateTransient = true)
            } catch (_: TokenStoreException) {
                // Do not overwrite a transiently unreadable directory with an empty snapshot.
                return
            }
            if (canonical !in current.knownIssuers) {
                runCatching { saveKnownSpacesLocked(current.copy(knownIssuers = current.knownIssuers + canonical)) }
            }
        }
    }

    override fun saveAndActivate(issuer: String, data: ByteArray) {
        synchronized(lock) {
            val canonical = OidcIssuerKey.canonicalize(issuer, loopback)
            val hash = OidcIssuerKey.sha256Hex(canonical, loopback)
            val target = File(oidcIssuersDirectory, "$hash.bin")
            val pending = File(oidcIssuersDirectory, "$hash.bin.pending")
            val issuerRetire = File(oidcIssuersDirectory, "$hash.retire")
            val vaultRetire = File(oidcIssuersDirectory, "$hash.vault-retire")
            // Fail before touching the grant file if known-spaces.bin is transiently unreadable.
            val currentDir = loadKnownSpacesLocked(allowCorruptFallback = true, propagateTransient = true)
            val previousCiphertext = if (target.isFile) {
                try { target.readBytes() } catch (_: IOException) {
                    throw TokenStoreException("unreadable", isTransient = true)
                }
            } else null
            val previousDirectoryBytes = if (knownSpacesFile.isFile) {
                try { knownSpacesFile.readBytes() } catch (_: IOException) {
                    throw TokenStoreException("unreadable", isTransient = true)
                }
            } else null
            val previousIssuerRetireBytes = if (issuerRetire.isFile) {
                try { issuerRetire.readBytes() } catch (_: IOException) {
                    throw TokenStoreException("unreadable", isTransient = true)
                }
            } else null
            val previousVaultRetireBytes = if (vaultRetire.isFile) {
                try { vaultRetire.readBytes() } catch (_: IOException) {
                    throw TokenStoreException("unreadable", isTransient = true)
                }
            } else null
            var directoryWriteAttempted = false
            var markersClearedAttempted = false
            try {
                saveCanonicalLocked(canonical, data)
                val nextActiveOrgId = if (currentDir.activeIssuer == canonical) currentDir.activeOrganisationId else null
                val nextDir = currentDir.copy(
                    activeIssuer = canonical,
                    activeOrganisationId = nextActiveOrgId,
                    knownIssuers = currentDir.knownIssuers + canonical,
                )
                directoryWriteAttempted = true
                saveKnownSpacesLocked(nextDir)
                // Only clear pending retirement markers AFTER grant + directory activation commit!
                markersClearedAttempted = true
                var deletedMarker = false
                if (issuerRetire.exists()) {
                    if (!deleteFileStrict(issuerRetire)) {
                        throw TokenStoreException("pending retirement marker stuck", isTransient = true)
                    }
                    deletedMarker = true
                }
                if (vaultRetire.exists()) {
                    if (!deleteFileStrict(vaultRetire)) {
                        throw TokenStoreException("pending vault retirement marker stuck", isTransient = true)
                    }
                    deletedMarker = true
                }
                if (deletedMarker && oidcIssuersDirectory.exists()) {
                    try { syncDir(oidcIssuersDirectory) } catch (_: IOException) {
                        throw TokenStoreException("unwritable", isTransient = true)
                    }
                }
            } catch (error: TokenStoreException) {
                // Roll back the grant file, known-spaces.bin, and any pre-existing retirement
                // markers so a failed sign-in never replaces Identity 1 or erases a pending fence!
                var rollbackConfirmed = true
                if (markersClearedAttempted) {
                    if (previousIssuerRetireBytes != null && !issuerRetire.isFile) {
                        try { writeRawAtomicLocked(issuerRetire, previousIssuerRetireBytes) }
                        catch (_: TokenStoreException) { rollbackConfirmed = false }
                    }
                    if (previousVaultRetireBytes != null && !vaultRetire.isFile) {
                        try { writeRawAtomicLocked(vaultRetire, previousVaultRetireBytes) }
                        catch (_: TokenStoreException) { rollbackConfirmed = false }
                    }
                }
                if (previousCiphertext != null) {
                    try {
                        writeRawAtomicLocked(target, previousCiphertext)
                    } catch (_: TokenStoreException) {
                        rollbackConfirmed = false
                    }
                } else {
                    val keyDestroyed = try {
                        issuerKeys(hash).destroy()
                        true
                    } catch (_: Exception) {
                        false
                    }
                    val markerDurable = if (!keyDestroyed) {
                        recordKeyRetireMarkerLocked(File(oidcIssuersDirectory, "$hash.key-retire"))
                    } else false
                    if (keyDestroyed || markerDurable) {
                        val targetDeleted = deleteFileStrict(target)
                        val pendingDeleted = deleteFileStrict(pending)
                        val dirSynced = try {
                            if (oidcIssuersDirectory.exists()) syncDir(oidcIssuersDirectory)
                            true
                        } catch (_: IOException) {
                            false
                        }
                        if (!keyDestroyed || !targetDeleted || !pendingDeleted || !dirSynced) {
                            rollbackConfirmed = false
                        }
                    } else {
                        rollbackConfirmed = false
                    }
                }
                if (directoryWriteAttempted) {
                    if (previousDirectoryBytes != null) {
                        try {
                            writeRawAtomicLocked(knownSpacesFile, previousDirectoryBytes)
                        } catch (_: TokenStoreException) {
                            rollbackConfirmed = false
                        }
                    } else {
                        val dirDeleted = deleteFileStrict(knownSpacesFile)
                        val parentSynced = try {
                            knownSpacesFile.parentFile?.takeIf { it.exists() }?.let { syncDir(it) }
                            true
                        } catch (_: IOException) {
                            false
                        }
                        if (!dirDeleted || !parentSynced) {
                            rollbackConfirmed = false
                        }
                    }
                }
                if (!rollbackConfirmed) {
                    throw TokenStoreException("saveAndActivate rollback unconfirmed", isTransient = true, rollbackUnconfirmed = true)
                }
                throw error
            }
        }
    }

    override fun wipe(issuer: String) {
        synchronized(lock) {
            val canonical = OidcIssuerKey.canonicalize(issuer, loopback)
            val hash = OidcIssuerKey.sha256Hex(canonical, loopback)
            val file = File(oidcIssuersDirectory, "$hash.bin")
            val pending = File(oidcIssuersDirectory, "$hash.bin.pending")
            val keyRetire = File(oidcIssuersDirectory, "$hash.key-retire")
            val issuerRetire = File(oidcIssuersDirectory, "$hash.retire")
            var ok = true
            // Persist a durable scoped retirement fence BEFORE any destructive step so a crash
            // mid-wipe cannot resurrect the retiring issuer on cold restart.
            val hadExistingState = file.exists() || pending.exists() || keyRetire.exists() || issuerRetire.exists()
            if (hadExistingState && !recordIssuerRetireMarkerLocked(issuerRetire, canonical)) {
                ok = false
            }
            // Attempt key destruction first so retained ciphertext is unreadable even if unlink fails.
            val keyDestroyed = try {
                issuerKeys(hash).destroy()
                true
            } catch (_: Exception) {
                false
            }
            val markerDurable = if (!keyDestroyed) {
                ok = false
                recordKeyRetireMarkerLocked(keyRetire)
            } else {
                false
            }
            if (!runCatching { !pending.exists() || pending.delete() }.getOrDefault(false)) ok = false
            // If key destruction failed, ONLY delete the .bin when the .key-retire marker was
            // confirmed durable (written + 0600 + fd.sync + dir fsync); otherwise retain the .bin
            // so retries still discover and destroy the surviving alias.
            if (keyDestroyed || markerDurable) {
                if (!runCatching { !file.exists() || file.delete() }.getOrDefault(false)) ok = false
            }
            if (keyDestroyed) {
                if (!runCatching { !keyRetire.exists() || keyRetire.delete() }.getOrDefault(false)) ok = false
            }
            val currentDir = try {
                loadKnownSpacesLocked(allowCorruptFallback = true, propagateTransient = true)
            } catch (_: TokenStoreException) {
                ok = false
                null
            }
            if (currentDir != null) {
                val nextDir = currentDir.copy(
                    activeIssuer = currentDir.activeIssuer?.takeUnless { it == canonical },
                    knownIssuers = currentDir.knownIssuers - canonical,
                )
                if (nextDir != currentDir) {
                    try { saveKnownSpacesLocked(nextDir) } catch (_: TokenStoreException) { ok = false }
                }
            }
            if (ok) {
                if (!runCatching { !issuerRetire.exists() || issuerRetire.delete() }.getOrDefault(false)) ok = false
                if (oidcIssuersDirectory.exists()) {
                    try { syncDir(oidcIssuersDirectory) } catch (_: Exception) { ok = false }
                }
            } else if (!issuerRetire.isFile) {
                recordIssuerRetireMarkerLocked(issuerRetire, canonical)
            }
            if (!ok) throw TokenStoreException("not removed", isTransient = true)
        }
    }

    override fun wipeAll() {
        synchronized(lock) {
            var allRemoved = true
            val knownDirectory = try {
                loadKnownSpacesLocked(allowCorruptFallback = true, propagateTransient = false)
            } catch (_: Exception) {
                allRemoved = false
                KnownSpaceDirectory()
            }
            val keyHashes = LinkedHashSet<String>()
            knownDirectory.activeIssuer?.let { runCatching { keyHashes += OidcIssuerKey.sha256Hex(it, loopback) } }
            knownDirectory.knownIssuers.forEach { runCatching { keyHashes += OidcIssuerKey.sha256Hex(it, loopback) } }
            knownDirectory.spaces.forEach { space ->
                runCatching { keyHashes += OidcIssuerKey.sha256Hex(space.issuer, loopback) }
            }
            // Distinguish a missing directory from a failed directory enumeration (`listFiles() == null`).
            val existingFiles: Array<File> = if (!oidcIssuersDirectory.exists()) {
                emptyArray()
            } else {
                val listed = try { oidcIssuersDirectory.listFiles() } catch (_: Exception) { null }
                if (listed == null) {
                    allRemoved = false
                    emptyArray()
                } else {
                    listed
                }
            }
            for (entry in existingFiles) {
                val stem = entry.name
                    .removeSuffix(".pending")
                    .removeSuffix(".vault-retire")
                    .removeSuffix(".key-retire")
                    .removeSuffix(".retire")
                    .removeSuffix(".bin")
                if (OidcIssuerKey.isValidHashHex(stem)) keyHashes += stem
            }
            val failedKeyHashes = HashSet<String>()
            val durableMarkerHashes = HashSet<String>()
            for (hash in keyHashes) {
                val destroyed = try {
                    issuerKeys(hash).destroy()
                    true
                } catch (_: Exception) {
                    false
                }
                if (!destroyed) {
                    allRemoved = false
                    failedKeyHashes += hash
                    if (recordKeyRetireMarkerLocked(File(oidcIssuersDirectory, "$hash.key-retire"))) {
                        durableMarkerHashes += hash
                    }
                }
            }
            for (entry in existingFiles) {
                val stem = entry.name
                    .removeSuffix(".pending")
                    .removeSuffix(".vault-retire")
                    .removeSuffix(".key-retire")
                    .removeSuffix(".retire")
                    .removeSuffix(".bin")
                if (stem in failedKeyHashes) {
                    // Retain the .key-retire marker (or the .bin when durable marker persistence
                    // did not succeed) so the next wipeAll() retry discovers the surviving alias.
                    if (entry.name == "$stem.key-retire") continue
                    if (stem !in durableMarkerHashes) continue
                }
                val deleted = runCatching { !entry.exists() || entry.deleteRecursively() }.getOrDefault(false)
                if (!deleted) allRemoved = false
            }
            if (oidcIssuersDirectory.exists()) {
                try { syncDir(oidcIssuersDirectory) } catch (_: Exception) { allRemoved = false }
            }

            val knownKeyDestroyed = try {
                knownSpacesKeys.destroy()
                true
            } catch (_: Exception) {
                false
            }
            if (!knownKeyDestroyed) allRemoved = false
            val knownPending = File(knownSpacesFile.parentFile, knownSpacesFile.name + ".pending")
            if (!runCatching { !knownPending.exists() || knownPending.delete() }.getOrDefault(false)) {
                allRemoved = false
            }
            val knownRemoved = runCatching { !knownSpacesFile.exists() || knownSpacesFile.delete() }.getOrDefault(false)
            if (!knownRemoved) allRemoved = false
            knownSpacesFile.parentFile?.let { parent ->
                if (parent.exists()) {
                    try { syncDir(parent) } catch (_: Exception) { allRemoved = false }
                }
            }

            if (legacyKeys != null) {
                val legacyKeyDestroyed = try {
                    legacyKeys.destroy()
                    true
                } catch (_: Exception) {
                    false
                }
                if (!legacyKeyDestroyed) allRemoved = false
            }
            try { legacyStore?.wipe() } catch (_: Exception) { allRemoved = false }
            if (!allRemoved) throw TokenStoreException("not removed", isTransient = true)
        }
    }

    private fun recordKeyRetireMarkerLocked(marker: File): Boolean = try {
        val parent = marker.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) return false
        FileOutputStream(marker).use { out ->
            out.write(byteArrayOf(0x31))
            out.flush()
            out.fd.sync()
        }
        restrictFileOwnerOnly(marker)
        syncDir(parent)
        true
    } catch (_: Exception) {
        false
    }

    override fun hasStoredGrant(issuer: String): Boolean = synchronized(lock) {
        val canonical = runCatching { OidcIssuerKey.canonicalize(issuer, loopback) }.getOrNull() ?: return false
        issuerFileForCanonical(canonical).isFile
    }

    override fun hasAnyStoredGrantFile(): Boolean = synchronized(lock) {
        listIssuerBinFilesLocked().isNotEmpty()
    }

    override fun activeIssuer(): String? = synchronized(lock) {
        loadKnownSpacesLocked(allowCorruptFallback = true).activeIssuer
    }

    override fun setActiveIssuer(issuer: String?) {
        synchronized(lock) {
            val canonical = issuer?.let { OidcIssuerKey.canonicalize(it, loopback) }
            val current = loadKnownSpacesLocked(allowCorruptFallback = true, propagateTransient = true)
            val nextActiveOrgId = if (current.activeIssuer == canonical) current.activeOrganisationId else null
            val nextIssuers = if (canonical != null) current.knownIssuers + canonical else current.knownIssuers
            if (current.activeIssuer == canonical && current.activeOrganisationId == nextActiveOrgId && current.knownIssuers == nextIssuers) return
            saveKnownSpacesLocked(current.copy(activeIssuer = canonical, activeOrganisationId = nextActiveOrgId, knownIssuers = nextIssuers))
        }
    }

    override fun restoreActivePointer(activeIssuer: String?, activeOrganisationId: String?) {
        synchronized(lock) {
            val canonical = activeIssuer?.let { OidcIssuerKey.canonicalize(it, loopback) }
            val current = loadKnownSpacesLocked(allowCorruptFallback = true, propagateTransient = true)
            val nextIssuers = if (canonical != null) current.knownIssuers + canonical else current.knownIssuers
            if (current.activeIssuer == canonical && current.activeOrganisationId == activeOrganisationId && current.knownIssuers == nextIssuers) return
            saveKnownSpacesLocked(current.copy(activeIssuer = canonical, activeOrganisationId = activeOrganisationId, knownIssuers = nextIssuers))
        }
    }

    override fun loadKnownSpaces(): KnownSpaceDirectory = synchronized(lock) {
        loadKnownSpacesLocked(allowCorruptFallback = true, propagateTransient = false)
    }

    override fun loadKnownSpacesChecked(): KnownSpaceDirectoryLoad = synchronized(lock) {
        if (!knownSpacesFile.exists()) return@synchronized KnownSpaceDirectoryLoad.Absent
        try {
            KnownSpaceDirectoryLoad.Loaded(loadKnownSpacesLocked(allowCorruptFallback = true, propagateTransient = true))
        } catch (error: TokenStoreException) {
            if (error.isTransient) KnownSpaceDirectoryLoad.TransientFailure(error)
            else KnownSpaceDirectoryLoad.Loaded(KnownSpaceDirectory())
        }
    }

    override fun saveKnownSpaces(directory: KnownSpaceDirectory) {
        synchronized(lock) {
            saveKnownSpacesLocked(directory)
        }
    }

    override fun storedIssuers(): Set<String> = synchronized(lock) {
        val result = LinkedHashSet<String>()
        val directory = loadKnownSpacesLocked(allowCorruptFallback = true, propagateTransient = false)
        val candidates = LinkedHashSet<String>()
        directory.activeIssuer?.let { candidates += it }
        candidates += directory.knownIssuers
        for (space in directory.spaces) {
            space.canonicalIssuerOrNull(loopback)?.let { candidates += it }
        }
        for (issuer in candidates) {
            if (issuerFileForCanonical(issuer).isFile) result += issuer
        }
        result
    }

    private fun listIssuerBinFilesLocked(): List<File> =
        try {
            oidcIssuersDirectory.listFiles()?.filter { it.isFile && it.name.endsWith(".bin") }.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }

    private fun issuerFileForCanonical(canonical: String): File =
        File(oidcIssuersDirectory, "${OidcIssuerKey.sha256Hex(canonical, loopback)}.bin")

    override fun pendingRetireIssuers(): Set<String> = synchronized(lock) {
        if (!oidcIssuersDirectory.exists()) return@synchronized emptySet()
        val files = try { oidcIssuersDirectory.listFiles() } catch (_: Exception) { null }
            ?: throw TokenStoreException("unreadable retirement directory", isTransient = true)
        val result = LinkedHashSet<String>()
        for (entry in files) {
            if (!entry.isFile || !entry.name.endsWith(".retire")) continue
            val stem = entry.name.removeSuffix(".retire")
            if (!OidcIssuerKey.isValidHashHex(stem)) continue
            val raw = try {
                entry.readText(Charsets.UTF_8).trim()
            } catch (_: IOException) {
                throw TokenStoreException("unreadable retirement marker", isTransient = true)
            } catch (_: SecurityException) {
                throw TokenStoreException("unreadable retirement marker", isTransient = true)
            }
            val canonical = runCatching { OidcIssuerKey.canonicalize(raw, loopback) }.getOrNull() ?: continue
            if (OidcIssuerKey.sha256Hex(canonical, loopback) == stem) {
                result += canonical
            }
        }
        result
    }

    override fun markPendingRetireIssuer(issuer: String) {
        synchronized(lock) {
            val canonical = OidcIssuerKey.canonicalize(issuer, loopback)
            val hash = OidcIssuerKey.sha256Hex(canonical, loopback)
            recordIssuerRetireMarkerLocked(File(oidcIssuersDirectory, "$hash.retire"), canonical)
        }
    }

    override fun clearPendingRetireIssuer(issuer: String) {
        synchronized(lock) {
            val canonical = runCatching { OidcIssuerKey.canonicalize(issuer, loopback) }.getOrNull() ?: return
            val hash = OidcIssuerKey.sha256Hex(canonical, loopback)
            val marker = File(oidcIssuersDirectory, "$hash.retire")
            if (marker.exists()) {
                deleteFileStrict(marker)
                if (oidcIssuersDirectory.exists()) runCatching { syncDir(oidcIssuersDirectory) }
            }
        }
    }

    override fun sweepPendingKeyRetires(): Boolean = synchronized(lock) {
        if (!oidcIssuersDirectory.exists()) return@synchronized true
        val files = try { oidcIssuersDirectory.listFiles() } catch (_: Exception) { null } ?: return@synchronized false
        var allClean = true
        var deletedAny = false
        for (entry in files) {
            if (!entry.isFile || !entry.name.endsWith(".key-retire")) continue
            val stem = entry.name.removeSuffix(".key-retire")
            if (!OidcIssuerKey.isValidHashHex(stem)) continue
            val bin = File(oidcIssuersDirectory, "$stem.bin")
            val retireMarker = File(oidcIssuersDirectory, "$stem.retire")
            // Only destroy a key alias when its grant file is absent or the issuer is retiring;
            // report false whenever a .key-retire marker still remains on disk.
            if (bin.isFile && !retireMarker.isFile) {
                allClean = false
                continue
            }
            val destroyed = try {
                issuerKeys(stem).destroy()
                true
            } catch (_: Exception) {
                false
            }
            if (destroyed) {
                if (deleteFileStrict(entry)) {
                    deletedAny = true
                } else {
                    allClean = false
                }
            } else {
                allClean = false
            }
        }
        if (deletedAny && oidcIssuersDirectory.exists()) {
            try { syncDir(oidcIssuersDirectory) } catch (_: Exception) { allClean = false }
        }
        allClean
    }

    override fun pendingVaultRetirements(): Map<String, Set<String>> = synchronized(lock) {
        if (!oidcIssuersDirectory.exists()) return@synchronized emptyMap()
        val files = try { oidcIssuersDirectory.listFiles() } catch (_: Exception) { null }
            ?: throw TokenStoreException("unreadable retirement directory", isTransient = true)
        val result = LinkedHashMap<String, Set<String>>()
        for (entry in files) {
            if (!entry.isFile || !entry.name.endsWith(".vault-retire")) continue
            val stem = entry.name.removeSuffix(".vault-retire")
            if (!OidcIssuerKey.isValidHashHex(stem)) continue
            val parsed = parseVaultRetireMarkerLocked(entry, stem, propagateIoErrors = true) ?: continue
            result[parsed.first] = parsed.second
        }
        result
    }

    override fun markPendingVaultRetirement(issuer: String, organisationId: String): Boolean = synchronized(lock) {
        if (!TrustPolicy.canonicalNonNilUUID(organisationId)) return@synchronized false
        val canonical = OidcIssuerKey.canonicalize(issuer, loopback)
        val hash = OidcIssuerKey.sha256Hex(canonical, loopback)
        val marker = File(oidcIssuersDirectory, "$hash.vault-retire")
        val existingOrgs = if (marker.isFile) parseVaultRetireMarkerLocked(marker, hash)?.second.orEmpty() else emptySet()
        val nextOrgs = (existingOrgs + organisationId).sorted().take(MAX_KNOWN_SPACES)
        val payload = JsonObject().apply {
            addProperty("issuer", canonical)
            val arr = JsonArray()
            nextOrgs.forEach(arr::add)
            add("orgs", arr)
        }.toString().toByteArray(Charsets.UTF_8)
        try {
            writeRawAtomicLocked(marker, payload)
            true
        } catch (_: TokenStoreException) {
            false
        }
    }

    override fun clearPendingVaultRetirement(issuer: String?): Boolean = synchronized(lock) {
        if (issuer == null) {
            if (!oidcIssuersDirectory.exists()) return@synchronized true
            val files = try { oidcIssuersDirectory.listFiles() } catch (_: Exception) { null } ?: return@synchronized false
            var ok = true
            var deletedAny = false
            for (entry in files) {
                if (entry.isFile && entry.name.endsWith(".vault-retire")) {
                    if (deleteFileStrict(entry)) deletedAny = true else ok = false
                }
            }
            if (deletedAny && oidcIssuersDirectory.exists()) {
                try { syncDir(oidcIssuersDirectory) } catch (_: Exception) { ok = false }
            }
            ok
        } else {
            val canonical = runCatching { OidcIssuerKey.canonicalize(issuer, loopback) }.getOrNull() ?: return@synchronized true
            val hash = OidcIssuerKey.sha256Hex(canonical, loopback)
            val marker = File(oidcIssuersDirectory, "$hash.vault-retire")
            if (!marker.exists()) return@synchronized true
            if (!deleteFileStrict(marker)) return@synchronized false
            if (oidcIssuersDirectory.exists()) {
                try { syncDir(oidcIssuersDirectory) } catch (_: Exception) { return@synchronized false }
            }
            true
        }
    }

    private fun recordIssuerRetireMarkerLocked(marker: File, canonical: String): Boolean = try {
        writeRawAtomicLocked(marker, canonical.toByteArray(Charsets.UTF_8))
        true
    } catch (_: Exception) {
        false
    }

    private fun parseVaultRetireMarkerLocked(
        marker: File,
        expectedHash: String,
        propagateIoErrors: Boolean = false,
    ): Pair<String, Set<String>>? {
        val bytes = try {
            marker.readBytes()
        } catch (_: IOException) {
            if (propagateIoErrors) throw TokenStoreException("unreadable vault retirement marker", isTransient = true)
            return null
        } catch (_: SecurityException) {
            if (propagateIoErrors) throw TokenStoreException("unreadable vault retirement marker", isTransient = true)
            return null
        }
        return try {
            val obj = StrictJson.parse(bytes, byteLimit = MAX_BYTES).objectValue()
            if (obj.keys != setOf("issuer", "orgs")) null
            else {
                val canonical = OidcIssuerKey.canonicalize(obj.getValue("issuer").stringValue(), loopback)
                if (OidcIssuerKey.sha256Hex(canonical, loopback) != expectedHash) null
                else {
                    val orgs = obj.getValue("orgs").arrayValue()
                        .take(MAX_KNOWN_SPACES)
                        .mapNotNull { runCatching { it.stringValue() }.getOrNull() }
                        .filter { TrustPolicy.canonicalNonNilUUID(it) }
                        .toSet()
                    if (orgs.isEmpty()) null else canonical to orgs
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun saveCanonicalLocked(canonical: String, data: ByteArray) {
        val hash = OidcIssuerKey.sha256Hex(canonical, loopback)
        val keyRetire = File(oidcIssuersDirectory, "$hash.key-retire")
        if (keyRetire.isFile) {
            try {
                issuerKeys(hash).destroy()
            } catch (_: Exception) {
                throw TokenStoreException("pending key retirement blocked save", isTransient = true)
            }
            if (!deleteFileStrict(keyRetire)) {
                throw TokenStoreException("pending key retirement marker stuck", isTransient = true)
            }
            if (oidcIssuersDirectory.exists()) {
                try { syncDir(oidcIssuersDirectory) } catch (_: IOException) {
                    throw TokenStoreException("unwritable", isTransient = true)
                }
            }
        }
        val target = File(oidcIssuersDirectory, "$hash.bin")
        sealFileAtomicLocked(target, issuerKeys(hash), issuerAad(canonical), data)
    }

    private fun loadKnownSpacesLocked(
        allowCorruptFallback: Boolean,
        propagateTransient: Boolean = false,
    ): KnownSpaceDirectory {
        if (!knownSpacesFile.exists()) return KnownSpaceDirectory()
        val plaintext = try {
            unsealFileLocked(knownSpacesFile, knownSpacesKeys, KNOWN_SPACES_AAD)
        } catch (error: TokenStoreException) {
            if (propagateTransient && error.isTransient) throw error
            if (allowCorruptFallback) return KnownSpaceDirectory()
            throw error
        } catch (_: Exception) {
            if (propagateTransient) throw TokenStoreException("unreadable", isTransient = true)
            if (allowCorruptFallback) return KnownSpaceDirectory()
            throw TokenStoreException("unreadable", isTransient = true)
        }
        return decodeKnownSpaces(plaintext, loopback) ?: if (allowCorruptFallback) KnownSpaceDirectory()
        else throw TokenStoreException("unrecognised known-spaces", isTransient = false)
    }

    private fun saveKnownSpacesLocked(directory: KnownSpaceDirectory) {
        val active = directory.activeIssuer?.let { OidcIssuerKey.canonicalize(it, loopback) }
        val ordered = orderKnownSpaces(directory.spaces).mapNotNull { space ->
            val canon = space.canonicalIssuerOrNull(loopback) ?: return@mapNotNull null
            val safeName = sanitizeSpaceName(space.name, space.slug)
            space.copy(issuer = canon, name = safeName, lastKnownUnreadCount = space.lastKnownUnreadCount.coerceAtLeast(0))
        }
        // Transactionally merge on-disk knownIssuers whose .bin files still exist so rebuilding
        // the directory from visible spaces never drops another stored issuer's inventory record.
        val existingOnDisk = loadKnownSpacesLocked(allowCorruptFallback = true, propagateTransient = true)
        val issuers = LinkedHashSet<String>()
        for (existingIssuer in existingOnDisk.knownIssuers) {
            val canon = runCatching { OidcIssuerKey.canonicalize(existingIssuer, loopback) }.getOrNull() ?: continue
            if (issuerFileForCanonical(canon).isFile) issuers += canon
        }
        active?.let { issuers += it }
        directory.knownIssuers.mapNotNullTo(issuers) { runCatching { OidcIssuerKey.canonicalize(it, loopback) }.getOrNull() }
        ordered.mapTo(issuers) { it.issuer }
        val tombstones = directory.signedOutSpaceKeys
            .filter { isValidSpaceKey(it, loopback) }
            .take(MAX_KNOWN_SPACES)
            .toSet()
        val normalized = KnownSpaceDirectory(
            activeIssuer = active,
            activeOrganisationId = directory.activeOrganisationId?.takeIf { TrustPolicy.canonicalNonNilUUID(it) },
            spaces = ordered,
            signedOutSpaceKeys = tombstones,
            knownIssuers = issuers.take(MAX_KNOWN_SPACES).toSet(),
        )
        val encoded = encodeKnownSpaces(normalized)
        sealFileAtomicLocked(knownSpacesFile, knownSpacesKeys, KNOWN_SPACES_AAD, encoded)
    }

    private fun unsealFileLocked(file: File, keys: SessionKeys, aad: ByteArray): ByteArray {
        val sealed = try {
            file.readBytes()
        } catch (_: IOException) {
            throw TokenStoreException("unreadable", isTransient = true)
        } catch (_: SecurityException) {
            throw TokenStoreException("unreadable", isTransient = true)
        }
        if (sealed.size < 2 + IV_BYTES + TAG_BYTES || sealed.size > MAX_BYTES ||
            sealed[0] != VERSION || sealed[1].toInt() != IV_BYTES
        ) {
            throw TokenStoreException("unrecognised", isTransient = false)
        }
        val key = try {
            keys.existing()
        } catch (_: GeneralSecurityException) {
            throw TokenStoreException("keystore unavailable", isTransient = true)
        } catch (_: RuntimeException) {
            throw TokenStoreException("keystore unavailable", isTransient = true)
        } ?: throw TokenStoreException("no key", isTransient = false)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, sealed, 2, IV_BYTES))
            cipher.updateAAD(aad)
            cipher.doFinal(sealed, 2 + IV_BYTES, sealed.size - 2 - IV_BYTES)
        } catch (_: AEADBadTagException) {
            throw TokenStoreException("unsealable", isTransient = false)
        } catch (_: GeneralSecurityException) {
            throw TokenStoreException("keystore unavailable", isTransient = true)
        } catch (_: RuntimeException) {
            throw TokenStoreException("keystore unavailable", isTransient = true)
        }
    }

    private fun sealFileAtomicLocked(file: File, keys: SessionKeys, aad: ByteArray, data: ByteArray) {
        val sealed = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keys.getOrCreate())
            val iv = cipher.iv
            if (iv == null || iv.size != IV_BYTES) throw TokenStoreException("unexpected iv", isTransient = true)
            cipher.updateAAD(aad)
            byteArrayOf(VERSION, IV_BYTES.toByte()) + iv + cipher.doFinal(data)
        } catch (error: TokenStoreException) {
            throw error
        } catch (_: GeneralSecurityException) {
            throw TokenStoreException("unsealable", isTransient = true)
        } catch (_: RuntimeException) {
            throw TokenStoreException("unsealable", isTransient = true)
        }
        if (sealed.size > MAX_BYTES) throw TokenStoreException("too large", isTransient = false)
        val parent = file.parentFile ?: throw TokenStoreException("unwritable", isTransient = true)
        writeRawAtomicLocked(file, sealed)
    }

    private fun deleteFileStrict(file: File): Boolean = try {
        Files.deleteIfExists(file.toPath())
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun writeRawAtomicLocked(file: File, bytes: ByteArray) {
        val parent = file.parentFile ?: throw TokenStoreException("unwritable", isTransient = true)
        val pending = File(parent, file.name + ".pending")
        try {
            if (!parent.exists() && !parent.mkdirs()) throw IOException("mkdirs")
            restrictDirectoryOwnerOnly(parent)
            FileOutputStream(pending).use { out ->
                restrictFileOwnerOnly(pending)
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            restrictFileOwnerOnly(pending)
            try {
                Files.move(pending.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(pending.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            restrictFileOwnerOnly(file)
            syncDir(parent)
        } catch (_: IOException) {
            runCatching { pending.delete() }
            throw TokenStoreException("unwritable", isTransient = true)
        } catch (_: SecurityException) {
            runCatching { pending.delete() }
            throw TokenStoreException("unwritable", isTransient = true)
        }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val VERSION: Byte = 1
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        const val MAX_BYTES = 256 * 1024
        const val MAX_KNOWN_SPACES = 128
        val KNOWN_SPACES_AAD = "io.kodera.app known-spaces v1".toByteArray(Charsets.US_ASCII)

        fun issuerAad(canonicalIssuer: String): ByteArray =
            ("io.kodera.app oidc-issuer v2\u0000$canonicalIssuer").toByteArray(Charsets.UTF_8)

        fun restrictFileOwnerOnly(file: File) {
            val posixOk = try {
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"))
                true
            } catch (_: UnsupportedOperationException) {
                false
            }
            if (!posixOk) {
                val ok = file.setReadable(false, false) &&
                    file.setReadable(true, true) &&
                    file.setWritable(false, false) &&
                    file.setWritable(true, true) &&
                    file.setExecutable(false, false)
                if (!ok) throw IOException("owner-only file permissions refused")
            }
        }

        fun restrictDirectoryOwnerOnly(dir: File) {
            val posixOk = try {
                Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwx------"))
                true
            } catch (_: UnsupportedOperationException) {
                false
            }
            if (!posixOk) {
                val ok = dir.setReadable(false, false) &&
                    dir.setReadable(true, true) &&
                    dir.setWritable(false, false) &&
                    dir.setWritable(true, true) &&
                    dir.setExecutable(false, false) &&
                    dir.setExecutable(true, true)
                if (!ok) throw IOException("owner-only directory permissions refused")
            }
        }

        fun sanitizeSpaceName(rawName: String, fallbackSlug: String): String {
            val trimmed = rawName.trim()
            if (trimmed.isEmpty()) return fallbackSlug
            if (trimmed.scalarCount() <= 200) return trimmed
            val endIndex = trimmed.offsetByCodePoints(0, 200)
            return trimmed.substring(0, endIndex)
        }

        fun isValidSpaceKey(key: String, loopback: LoopbackPolicy): Boolean {
            val sep = key.lastIndexOf('|')
            if (sep <= 0 || sep == key.lastIndex) return false
            val issuer = key.substring(0, sep)
            val orgId = key.substring(sep + 1)
            return TrustPolicy.canonicalNonNilUUID(orgId) &&
                runCatching { OidcIssuerKey.canonicalize(issuer, loopback) == issuer }.getOrDefault(false)
        }

        fun encodeKnownSpaces(directory: KnownSpaceDirectory): ByteArray {
            val root = JsonObject().apply {
                addProperty("version", 2)
                if (directory.activeIssuer != null) addProperty("active_issuer", directory.activeIssuer)
                else add("active_issuer", JsonNull.INSTANCE)
                if (directory.activeOrganisationId != null) addProperty("active_organisation_id", directory.activeOrganisationId)
                else add("active_organisation_id", JsonNull.INSTANCE)
                val spacesArray = JsonArray()
                for (space in directory.spaces.take(MAX_KNOWN_SPACES)) {
                    spacesArray.add(JsonObject().apply {
                        addProperty("organisation_id", space.organisationId)
                        addProperty("slug", space.slug)
                        addProperty("name", sanitizeSpaceName(space.name, space.slug))
                        addProperty("issuer", space.issuer)
                        addProperty("realm", space.realm)
                        addProperty("is_default_community", space.isDefaultCommunity)
                        addProperty("last_known_unread_count", space.lastKnownUnreadCount.coerceAtLeast(0))
                        addProperty("needs_reauth", space.needsReauth)
                    })
                }
                add("spaces", spacesArray)
                val signedOutArray = JsonArray()
                for (key in directory.signedOutSpaceKeys.sorted().take(MAX_KNOWN_SPACES)) {
                    signedOutArray.add(key)
                }
                add("signed_out_space_keys", signedOutArray)
                val issuersArray = JsonArray()
                for (issuer in directory.knownIssuers.sorted().take(MAX_KNOWN_SPACES)) {
                    issuersArray.add(issuer)
                }
                add("known_issuers", issuersArray)
            }
            return root.toString().toByteArray(Charsets.UTF_8)
        }

        val ROOT_KEYS_V1 = setOf("version", "active_issuer", "active_organisation_id", "spaces")
        val ROOT_KEYS_V2 = ROOT_KEYS_V1 + setOf("signed_out_space_keys", "known_issuers")
        val SPACE_KEYS = setOf(
            "organisation_id",
            "slug",
            "name",
            "issuer",
            "realm",
            "is_default_community",
            "last_known_unread_count",
            "needs_reauth",
        )

        fun decodeKnownSpaces(data: ByteArray, loopback: LoopbackPolicy): KnownSpaceDirectory? = try {
            val root = StrictJson.parse(data, byteLimit = MAX_BYTES).objectValue()
            val version = root["version"]?.integerValue() ?: return null
            val expectedKeys = when (version) {
                1L -> ROOT_KEYS_V1
                2L -> ROOT_KEYS_V2
                else -> return null
            }
            if (root.keys != expectedKeys) return null
            val activeIssuer = root.getValue("active_issuer")
                .takeUnless { it == JsonValue.NullValue }?.stringValue()
                ?.let { runCatching { OidcIssuerKey.canonicalize(it, loopback) }.getOrNull() }
            val activeOrgId = root.getValue("active_organisation_id")
                .takeUnless { it == JsonValue.NullValue }?.stringValue()
                ?.takeIf { TrustPolicy.canonicalNonNilUUID(it) }
            val rawSpaces = root.getValue("spaces").arrayValue()
            // Per-entry fault isolation: skip a single malformed/tampered org entry rather than
            // invalidating the whole directory and locking the member out of healthy sibling spaces.
            val spaces = ArrayList<KnownSpace>()
            for (element in rawSpaces.take(MAX_KNOWN_SPACES)) {
                val parsed = parseSingleSpace(element, loopback) ?: continue
                spaces += parsed
            }
            val signedOutKeys = if (version == 2L) {
                root.getValue("signed_out_space_keys").arrayValue()
                    .take(MAX_KNOWN_SPACES)
                    .mapNotNull { runCatching { it.stringValue() }.getOrNull() }
                    .filter { isValidSpaceKey(it, loopback) }
                    .toSet()
            } else emptySet()
            val knownIssuers = LinkedHashSet<String>()
            activeIssuer?.let { knownIssuers += it }
            spaces.mapTo(knownIssuers) { it.issuer }
            if (version == 2L) {
                root.getValue("known_issuers").arrayValue()
                    .take(MAX_KNOWN_SPACES)
                    .mapNotNull { runCatching { OidcIssuerKey.canonicalize(it.stringValue(), loopback) }.getOrNull() }
                    .forEach { knownIssuers += it }
            }
            KnownSpaceDirectory(
                activeIssuer = activeIssuer,
                activeOrganisationId = activeOrgId,
                spaces = orderKnownSpaces(spaces),
                signedOutSpaceKeys = signedOutKeys,
                knownIssuers = knownIssuers,
            )
        } catch (_: Exception) {
            null
        }

        private fun parseSingleSpace(element: JsonValue, loopback: LoopbackPolicy): KnownSpace? = try {
            val obj = element.objectValue()
            // Fail closed per entry on any unexpected field (e.g. capability/permission injection).
            if (obj.keys != SPACE_KEYS) null
            else {
                val orgId = obj.getValue("organisation_id").stringValue()
                val slug = obj.getValue("slug").stringValue()
                val rawName = obj.getValue("name").stringValue()
                val issuer = OidcIssuerKey.canonicalize(obj.getValue("issuer").stringValue(), loopback)
                val realm = obj.getValue("realm").stringValue()
                val isDefaultCommunity = obj.getValue("is_default_community").booleanValue()
                val unread = obj.getValue("last_known_unread_count").integerValue()
                val needsReauth = obj.getValue("needs_reauth").booleanValue()
                if (!TrustPolicy.canonicalNonNilUUID(orgId) || !TrustPolicy.canonicalSlug(slug) ||
                    realm.isBlank() || realm.toByteArray(Charsets.UTF_8).size > 64 ||
                    unread < 0L || unread > Int.MAX_VALUE.toLong()
                ) {
                    null
                } else {
                    val safeName = sanitizeSpaceName(rawName, slug)
                    KnownSpace(
                        organisationId = orgId,
                        slug = slug,
                        name = safeName,
                        issuer = issuer,
                        realm = realm,
                        isDefaultCommunity = isDefaultCommunity,
                        lastKnownUnreadCount = unread.toInt(),
                        needsReauth = needsReauth,
                    )
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}

internal fun extractEnvelopeIssuer(data: ByteArray): String? = try {
    val root = StrictJson.parse(data).objectValue()
    if (root.keys != setOf("version", "issuer", "state") || root.getValue("version").integerValue() != 1L) null
    else root.getValue("issuer").stringValue()
} catch (_: Exception) {
    null
}

private fun fsyncDirectory(directory: File) {
    if (!directory.isDirectory) return
    try {
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    } catch (error: IOException) {
        val message = error.message.orEmpty().lowercase(Locale.ROOT)
        // Only tolerate genuine unsupported-fsync errors (EINVAL / EOPNOTSUPP / EROFS).
        // Never swallow EBADF ("bad file descriptor") or genuine persistence/IO errors.
        if ("invalid argument" in message || "operation not supported" in message || "read-only file system" in message) {
            return
        }
        throw error
    }
}
