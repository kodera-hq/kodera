package io.kodera.android.client

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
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

    val canonicalIssuer: String
        get() = runCatching { OidcIssuerKey.canonicalize(issuer) }.getOrDefault(issuer.trim())

    val spaceKey: String
        get() = "$canonicalIssuer|$organisationId"
}

/**
 * Non-authoritative local space directory + active-issuer pointer persisted under `session/`.
 */
data class KnownSpaceDirectory(
    val activeIssuer: String? = null,
    val activeOrganisationId: String? = null,
    val spaces: List<KnownSpace> = emptyList(),
)

/**
 * Deterministic space ordering for the Space Rail and workspace switcher:
 * Community first (`isDefaultCommunity` or `slug == "community"`), then all other spaces sorted
 * deterministically by display name, slug, and organisation ID.
 */
fun orderKnownSpaces(spaces: List<KnownSpace>): List<KnownSpace> {
    val deduped = LinkedHashMap<String, KnownSpace>(spaces.size)
    for (space in spaces) {
        deduped[space.spaceKey] = space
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
 */
object OidcIssuerKey {
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val HEX_64 = Regex("^[0-9a-f]{64}$")

    /**
     * Canonicalizes an OIDC issuer URL: lowercase trimmed scheme + host + non-default port +
     * normalized path without trailing slash, query, fragment, or userinfo.
     *
     * @throws TokenStoreException when [rawIssuer] is malformed or unsafe.
     */
    fun canonicalize(rawIssuer: String): String {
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
        if (scheme != "https" && scheme != "http") {
            throw TokenStoreException("invalid issuer")
        }
        val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            ?: throw TokenStoreException("invalid issuer")
        val port = uri.port
        if (port < -1 || port == 0 || port > 65535) {
            throw TokenStoreException("invalid issuer")
        }
        val portSegment = when {
            port == -1 -> ""
            scheme == "https" && port == 443 -> ""
            scheme == "http" && port == 80 -> ""
            else -> ":$port"
        }
        val rawPath = uri.rawPath.orEmpty()
        if (rawPath.isNotEmpty()) {
            if (!rawPath.startsWith("/") || "//" in rawPath) {
                throw TokenStoreException("invalid issuer")
            }
            val segments = rawPath.split('/')
            if (segments.any { it == "." || it == ".." }) {
                throw TokenStoreException("invalid issuer")
            }
        }
        val normalizedPath = rawPath.trimEnd('/')
        return "$scheme://$host$portSegment$normalizedPath"
    }

    /** Lowercase 64-character SHA-256 hex digest of the canonical issuer string. */
    fun sha256Hex(rawIssuer: String): String {
        val canonical = canonicalize(rawIssuer)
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

    /** Destroys only [issuer]'s stored grant and key without touching any other issuer. */
    fun wipe(issuer: String)

    /** Destroys every stored issuer grant, key, legacy copy, and known-space directory. */
    fun wipeAll()

    /** True if a stored grant file exists for [issuer] (does not decrypt). */
    fun hasStoredGrant(issuer: String): Boolean

    /** Returns the active-issuer pointer from the local space directory, if any. */
    fun activeIssuer(): String?

    /** Updates the active-issuer pointer without altering stored grants. */
    fun setActiveIssuer(issuer: String?)

    /** Loads the non-authoritative local space directory (never throws on absent file). */
    fun loadKnownSpaces(): KnownSpaceDirectory

    /** Atomically persists the non-authoritative local space directory. */
    fun saveKnownSpaces(directory: KnownSpaceDirectory)

    /** Returns the set of canonical issuers currently known to have stored grants. */
    fun storedIssuers(): Set<String>
}

/**
 * In-memory [OidcSessionStore] for fast unit and controller tests. Enforces canonical-issuer keying
 * and AAD-equivalent issuer isolation without touching disk.
 */
class InMemoryOidcSessionStore(
    private val legacyStore: TokenStore? = null,
) : OidcSessionStore {
    private val lock = Any()
    private val grants = LinkedHashMap<String, ByteArray>()
    private var directory = KnownSpaceDirectory()

    override fun migrateLegacyIfNeeded() {
        synchronized(lock) {
            val legacy = legacyStore ?: return
            val bytes = legacy.load() ?: return
            val issuer = extractEnvelopeIssuer(bytes)
                ?: throw TokenStoreException("unrecognised legacy envelope")
            val canonical = OidcIssuerKey.canonicalize(issuer)
            if (!grants.containsKey(canonical)) {
                grants[canonical] = bytes.copyOf()
            }
            if (directory.activeIssuer == null) {
                directory = directory.copy(activeIssuer = canonical)
            }
            legacy.wipe()
        }
    }

    override fun load(issuer: String): ByteArray? = synchronized(lock) {
        grants[OidcIssuerKey.canonicalize(issuer)]?.copyOf()
    }

    override fun save(issuer: String, data: ByteArray) {
        synchronized(lock) {
            grants[OidcIssuerKey.canonicalize(issuer)] = data.copyOf()
        }
    }

    override fun wipe(issuer: String) {
        synchronized(lock) {
            val canonical = OidcIssuerKey.canonicalize(issuer)
            grants.remove(canonical)
            if (directory.activeIssuer == canonical) {
                directory = directory.copy(activeIssuer = null)
            }
        }
    }

    override fun wipeAll() {
        synchronized(lock) {
            grants.clear()
            directory = KnownSpaceDirectory()
            legacyStore?.wipe()
        }
    }

    override fun hasStoredGrant(issuer: String): Boolean = synchronized(lock) {
        grants.containsKey(OidcIssuerKey.canonicalize(issuer))
    }

    override fun activeIssuer(): String? = synchronized(lock) { directory.activeIssuer }

    override fun setActiveIssuer(issuer: String?) {
        synchronized(lock) {
            directory = directory.copy(activeIssuer = issuer?.let(OidcIssuerKey::canonicalize))
        }
    }

    override fun loadKnownSpaces(): KnownSpaceDirectory = synchronized(lock) { directory }

    override fun saveKnownSpaces(directory: KnownSpaceDirectory) {
        synchronized(lock) {
            this.directory = directory.copy(
                activeIssuer = directory.activeIssuer?.let(OidcIssuerKey::canonicalize),
                spaces = orderKnownSpaces(directory.spaces),
            )
        }
    }

    override fun storedIssuers(): Set<String> = synchronized(lock) { grants.keys.toSet() }
}

/**
 * Android Keystore-sealed multi-issuer OIDC session store (`F7`).
 *
 * - Per-issuer grants live in `oidcIssuersDirectory/<sha256(canonicalIssuer)>.bin`, sealed with
 *   AES-256-GCM under a per-issuer [SessionKeys] AND with AEAD AAD binding the exact canonical
 *   issuer string (swapping or replaying a file across issuers fails closed on GCM verification).
 * - Writes use atomic temp file + `fsync` + owner-only `0600` permissions + atomic move + directory
 *   `fsync`.
 * - Non-authoritative space directory + active-issuer pointer live in `knownSpacesFile`, sealed
 *   with AES-256-GCM under [knownSpacesKeys] with fixed AAD and strict schema decoding (zero
 *   permissions or capability fields).
 * - One-time idempotent migration from legacy `core-session.bin` writes and syncs the per-issuer
 *   file first and wipes the legacy file only after the replacement is durable.
 */
class EncryptedMultiIssuerOidcStore(
    private val oidcIssuersDirectory: File,
    private val issuerKeys: (hashHex: String) -> SessionKeys,
    private val knownSpacesFile: File,
    private val knownSpacesKeys: SessionKeys,
    private val legacyFile: File? = null,
    private val legacyKeys: SessionKeys? = null,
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
                // Crash-window recovery: if a prior migration already wrote a per-issuer file and
                // destroyed the legacy key before unlinking core-session.bin, clean up the orphan
                // without losing the migrated session.
                val hasMigratedEntries = listIssuerBinFilesLocked().isNotEmpty()
                val legacyKeyGone = try { legacyKeys?.existing() == null } catch (_: Exception) { false }
                if (hasMigratedEntries && legacyKeyGone) {
                    runCatching { file.delete() }
                    runCatching { File(file.parentFile, file.name + ".pending").delete() }
                    file.parentFile?.let { runCatching { syncDir(it) } }
                    return
                }
                throw error
            } ?: return

            val rawIssuer = extractEnvelopeIssuer(legacyBytes)
                ?: throw TokenStoreException("unrecognised legacy envelope")
            val canonical = OidcIssuerKey.canonicalize(rawIssuer)
            val target = issuerFileForCanonical(canonical)
            if (!target.exists()) {
                saveCanonicalLocked(canonical, legacyBytes)
            }
            val currentDir = loadKnownSpacesLocked(allowCorruptFallback = true)
            if (currentDir.activeIssuer == null) {
                saveKnownSpacesLocked(currentDir.copy(activeIssuer = canonical))
            }
            // Only retire the legacy copy once the per-issuer replacement is durably on disk.
            store.wipe()
            file.parentFile?.let { runCatching { syncDir(it) } }
        }
    }

    override fun load(issuer: String): ByteArray? = synchronized(lock) {
        val canonical = OidcIssuerKey.canonicalize(issuer)
        val hash = OidcIssuerKey.sha256Hex(canonical)
        val file = File(oidcIssuersDirectory, "$hash.bin")
        if (!file.exists()) return null
        unsealFileLocked(file, issuerKeys(hash), issuerAad(canonical))
    }

    override fun save(issuer: String, data: ByteArray) {
        synchronized(lock) {
            val canonical = OidcIssuerKey.canonicalize(issuer)
            saveCanonicalLocked(canonical, data)
        }
    }

    override fun wipe(issuer: String) {
        synchronized(lock) {
            val canonical = OidcIssuerKey.canonicalize(issuer)
            val hash = OidcIssuerKey.sha256Hex(canonical)
            val file = File(oidcIssuersDirectory, "$hash.bin")
            val pending = File(oidcIssuersDirectory, "$hash.bin.pending")
            // Attempt key destruction first so retained ciphertext is unreadable even if unlink fails.
            try { issuerKeys(hash).destroy() } catch (_: GeneralSecurityException) { } catch (_: RuntimeException) { }
            pending.delete()
            val removed = !file.exists() || file.delete()
            if (oidcIssuersDirectory.exists()) runCatching { syncDir(oidcIssuersDirectory) }
            val currentDir = loadKnownSpacesLocked(allowCorruptFallback = true)
            if (currentDir.activeIssuer == canonical) {
                runCatching { saveKnownSpacesLocked(currentDir.copy(activeIssuer = null)) }
            }
            if (!removed) throw TokenStoreException("not removed")
        }
    }

    override fun wipeAll() {
        synchronized(lock) {
            var allRemoved = true
            val knownDirectory = loadKnownSpacesLocked(allowCorruptFallback = true)
            val keyHashes = LinkedHashSet<String>()
            knownDirectory.activeIssuer?.let { runCatching { keyHashes += OidcIssuerKey.sha256Hex(it) } }
            knownDirectory.spaces.forEach { space -> runCatching { keyHashes += OidcIssuerKey.sha256Hex(space.issuer) } }
            val existingFiles = oidcIssuersDirectory.listFiles().orEmpty()
            for (entry in existingFiles) {
                val stem = entry.name.removeSuffix(".pending").removeSuffix(".bin")
                if (OidcIssuerKey.isValidHashHex(stem)) keyHashes += stem
            }
            for (hash in keyHashes) {
                try { issuerKeys(hash).destroy() } catch (_: GeneralSecurityException) { } catch (_: RuntimeException) { }
            }
            for (entry in existingFiles) {
                if (entry.exists() && !entry.deleteRecursively()) allRemoved = false
            }
            if (oidcIssuersDirectory.exists()) runCatching { syncDir(oidcIssuersDirectory) }

            try { knownSpacesKeys.destroy() } catch (_: GeneralSecurityException) { } catch (_: RuntimeException) { }
            File(knownSpacesFile.parentFile, knownSpacesFile.name + ".pending").delete()
            if (knownSpacesFile.exists() && !knownSpacesFile.delete()) allRemoved = false
            knownSpacesFile.parentFile?.let { if (it.exists()) runCatching { syncDir(it) } }

            try { legacyStore?.wipe() } catch (_: TokenStoreException) { allRemoved = false }
            if (!allRemoved) throw TokenStoreException("not removed")
        }
    }

    override fun hasStoredGrant(issuer: String): Boolean = synchronized(lock) {
        val canonical = runCatching { OidcIssuerKey.canonicalize(issuer) }.getOrNull() ?: return false
        issuerFileForCanonical(canonical).isFile
    }

    override fun activeIssuer(): String? = synchronized(lock) {
        loadKnownSpacesLocked(allowCorruptFallback = true).activeIssuer
    }

    override fun setActiveIssuer(issuer: String?) {
        synchronized(lock) {
            val canonical = issuer?.let(OidcIssuerKey::canonicalize)
            val current = loadKnownSpacesLocked(allowCorruptFallback = true)
            if (current.activeIssuer == canonical) return
            saveKnownSpacesLocked(current.copy(activeIssuer = canonical))
        }
    }

    override fun loadKnownSpaces(): KnownSpaceDirectory = synchronized(lock) {
        loadKnownSpacesLocked(allowCorruptFallback = true)
    }

    override fun saveKnownSpaces(directory: KnownSpaceDirectory) {
        synchronized(lock) {
            saveKnownSpacesLocked(directory)
        }
    }

    override fun storedIssuers(): Set<String> = synchronized(lock) {
        val result = LinkedHashSet<String>()
        val directory = loadKnownSpacesLocked(allowCorruptFallback = true)
        directory.activeIssuer?.let { issuer ->
            if (issuerFileForCanonical(issuer).isFile) result += issuer
        }
        for (space in directory.spaces) {
            val canonical = runCatching { OidcIssuerKey.canonicalize(space.issuer) }.getOrNull() ?: continue
            if (issuerFileForCanonical(canonical).isFile) result += canonical
        }
        result
    }

    private fun listIssuerBinFilesLocked(): List<File> =
        oidcIssuersDirectory.listFiles()?.filter { it.isFile && it.name.endsWith(".bin") }.orEmpty()

    private fun issuerFileForCanonical(canonical: String): File =
        File(oidcIssuersDirectory, "${OidcIssuerKey.sha256Hex(canonical)}.bin")

    private fun saveCanonicalLocked(canonical: String, data: ByteArray) {
        val hash = OidcIssuerKey.sha256Hex(canonical)
        val target = File(oidcIssuersDirectory, "$hash.bin")
        sealFileAtomicLocked(target, issuerKeys(hash), issuerAad(canonical), data)
    }

    private fun loadKnownSpacesLocked(allowCorruptFallback: Boolean): KnownSpaceDirectory {
        if (!knownSpacesFile.exists()) return KnownSpaceDirectory()
        val plaintext = try {
            unsealFileLocked(knownSpacesFile, knownSpacesKeys, KNOWN_SPACES_AAD)
        } catch (error: TokenStoreException) {
            if (allowCorruptFallback) return KnownSpaceDirectory()
            throw error
        }
        return decodeKnownSpaces(plaintext) ?: if (allowCorruptFallback) KnownSpaceDirectory()
        else throw TokenStoreException("unrecognised known-spaces")
    }

    private fun saveKnownSpacesLocked(directory: KnownSpaceDirectory) {
        val normalized = directory.copy(
            activeIssuer = directory.activeIssuer?.let(OidcIssuerKey::canonicalize),
            spaces = orderKnownSpaces(directory.spaces),
        )
        val encoded = encodeKnownSpaces(normalized)
        sealFileAtomicLocked(knownSpacesFile, knownSpacesKeys, KNOWN_SPACES_AAD, encoded)
    }

    private fun unsealFileLocked(file: File, keys: SessionKeys, aad: ByteArray): ByteArray {
        val sealed = try {
            file.readBytes()
        } catch (_: IOException) {
            throw TokenStoreException("unreadable")
        }
        if (sealed.size < 2 + IV_BYTES + TAG_BYTES || sealed.size > MAX_BYTES ||
            sealed[0] != VERSION || sealed[1].toInt() != IV_BYTES
        ) {
            throw TokenStoreException("unrecognised")
        }
        val key = try {
            keys.existing()
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        } ?: throw TokenStoreException("no key")
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, sealed, 2, IV_BYTES))
            cipher.updateAAD(aad)
            cipher.doFinal(sealed, 2 + IV_BYTES, sealed.size - 2 - IV_BYTES)
        } catch (_: GeneralSecurityException) {
            throw TokenStoreException("unsealable")
        } catch (_: RuntimeException) {
            throw TokenStoreException("unsealable")
        }
    }

    private fun sealFileAtomicLocked(file: File, keys: SessionKeys, aad: ByteArray, data: ByteArray) {
        val sealed = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keys.getOrCreate())
            val iv = cipher.iv
            if (iv == null || iv.size != IV_BYTES) throw TokenStoreException("unexpected iv")
            cipher.updateAAD(aad)
            byteArrayOf(VERSION, IV_BYTES.toByte()) + iv + cipher.doFinal(data)
        } catch (error: TokenStoreException) {
            throw error
        } catch (_: GeneralSecurityException) {
            throw TokenStoreException("unsealable")
        } catch (_: RuntimeException) {
            throw TokenStoreException("unsealable")
        }
        if (sealed.size > MAX_BYTES) throw TokenStoreException("too large")
        val parent = file.parentFile ?: throw TokenStoreException("unwritable")
        val pending = File(parent, file.name + ".pending")
        try {
            if (!parent.exists() && !parent.mkdirs()) throw IOException("mkdirs")
            restrictDirectoryOwnerOnly(parent)
            FileOutputStream(pending).use { out ->
                restrictFileOwnerOnly(pending)
                out.write(sealed)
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
            pending.delete()
            throw TokenStoreException("unwritable")
        } catch (_: SecurityException) {
            pending.delete()
            throw TokenStoreException("unwritable")
        }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val VERSION: Byte = 1
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        const val MAX_BYTES = 256 * 1024
        const val MAX_KNOWN_SPACES = 64
        val KNOWN_SPACES_AAD = "io.kodera.app known-spaces v1".toByteArray(Charsets.US_ASCII)

        fun issuerAad(canonicalIssuer: String): ByteArray =
            ("io.kodera.app oidc-issuer v2\u0000$canonicalIssuer").toByteArray(Charsets.UTF_8)

        fun restrictFileOwnerOnly(file: File) {
            runCatching {
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"))
            }.onFailure {
                file.setReadable(false, false)
                file.setReadable(true, true)
                file.setWritable(false, false)
                file.setWritable(true, true)
                file.setExecutable(false, false)
            }
        }

        fun restrictDirectoryOwnerOnly(dir: File) {
            runCatching {
                Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwx------"))
            }.onFailure {
                dir.setReadable(false, false)
                dir.setReadable(true, true)
                dir.setWritable(false, false)
                dir.setWritable(true, true)
                dir.setExecutable(false, false)
                dir.setExecutable(true, true)
            }
        }

        fun encodeKnownSpaces(directory: KnownSpaceDirectory): ByteArray {
            val root = JsonObject().apply {
                addProperty("version", 1)
                if (directory.activeIssuer != null) addProperty("active_issuer", directory.activeIssuer)
                else add("active_issuer", JsonNull.INSTANCE)
                if (directory.activeOrganisationId != null) addProperty("active_organisation_id", directory.activeOrganisationId)
                else add("active_organisation_id", JsonNull.INSTANCE)
                val array = JsonArray()
                for (space in directory.spaces.take(MAX_KNOWN_SPACES)) {
                    array.add(JsonObject().apply {
                        addProperty("organisation_id", space.organisationId)
                        addProperty("slug", space.slug)
                        addProperty("name", space.name)
                        addProperty("issuer", space.canonicalIssuer)
                        addProperty("realm", space.realm)
                        addProperty("is_default_community", space.isDefaultCommunity)
                        addProperty("last_known_unread_count", space.lastKnownUnreadCount.coerceAtLeast(0))
                        addProperty("needs_reauth", space.needsReauth)
                    })
                }
                add("spaces", array)
            }
            return root.toString().toByteArray(Charsets.UTF_8)
        }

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

        fun decodeKnownSpaces(data: ByteArray): KnownSpaceDirectory? = try {
            val root = StrictJson.parse(data).objectValue()
            if (root.keys != setOf("version", "active_issuer", "active_organisation_id", "spaces")) return null
            if (root.getValue("version").integerValue() != 1L) return null
            val activeIssuer = root.getValue("active_issuer")
                .takeUnless { it == JsonValue.NullValue }?.stringValue()?.let { OidcIssuerKey.canonicalize(it) }
            val activeOrgId = root.getValue("active_organisation_id")
                .takeUnless { it == JsonValue.NullValue }?.stringValue()
                ?.takeIf { TrustPolicy.canonicalNonNilUUID(it) }
            val rawSpaces = root.getValue("spaces").arrayValue()
            if (rawSpaces.size > MAX_KNOWN_SPACES) return null
            val spaces = rawSpaces.map { element ->
                val obj = element.objectValue()
                // Fail closed on any unexpected field (including any capability/permission field).
                if (obj.keys != SPACE_KEYS) return null
                val orgId = obj.getValue("organisation_id").stringValue()
                val slug = obj.getValue("slug").stringValue()
                val name = obj.getValue("name").stringValue()
                val issuer = OidcIssuerKey.canonicalize(obj.getValue("issuer").stringValue())
                val realm = obj.getValue("realm").stringValue()
                val isDefaultCommunity = obj.getValue("is_default_community").booleanValue()
                val unread = obj.getValue("last_known_unread_count").integerValue()
                val needsReauth = obj.getValue("needs_reauth").booleanValue()
                if (!TrustPolicy.canonicalNonNilUUID(orgId) || !TrustPolicy.canonicalSlug(slug) ||
                    name.isBlank() || name.length > 200 || realm.isBlank() || realm.length > 64 ||
                    unread < 0L || unread > Int.MAX_VALUE.toLong()
                ) return null
                KnownSpace(
                    organisationId = orgId,
                    slug = slug,
                    name = name,
                    issuer = issuer,
                    realm = realm,
                    isDefaultCommunity = isDefaultCommunity,
                    lastKnownUnreadCount = unread.toInt(),
                    needsReauth = needsReauth,
                )
            }
            KnownSpaceDirectory(
                activeIssuer = activeIssuer,
                activeOrganisationId = activeOrgId,
                spaces = orderKnownSpaces(spaces),
            )
        } catch (_: DiscoveryDecodingException) {
            null
        } catch (_: TokenStoreException) {
            null
        }
    }
}

internal fun extractEnvelopeIssuer(data: ByteArray): String? = try {
    val root = StrictJson.parse(data).objectValue()
    if (root.keys != setOf("version", "issuer", "state") || root.getValue("version").integerValue() != 1L) null
    else root.getValue("issuer").stringValue()
} catch (_: DiscoveryDecodingException) {
    null
}

private fun fsyncDirectory(directory: File) {
    if (!directory.isDirectory) return
    try {
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    } catch (_: IOException) {
        // Directory fsync may be unsupported on some virtual filesystems; file fd.sync() already ran.
    }
}
