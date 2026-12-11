package io.kodera.android.domain

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import java.util.TreeMap
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * `KDV2` mobile session vault, ported from `packages/kodera-rs/src/mobile_vault_v2.rs` (ADR-0027, IC-9):
 * one entry per issuer, Matrix sessions keyed by `(server_name, user_id)` inside it, each sealed with
 * AES-256-GCM under additional authenticated data binding `(issuer, server_name, user_id)`.
 *
 *   "KDV2" || nonce (12 bytes) || ciphertext (1..=262_144 bytes) || GCM tag (16 bytes)
 *   AAD = "kodera-mobile-session-vault-kdv2\0"
 *         || be32(len issuer) || issuer || be32(len server_name) || server_name
 *         || be32(len user_id) || user_id
 *
 * The canonical JSON of a session record and of an issuer entry is written here directly, byte for
 * byte as the Rust reference writes it: keys sorted, no whitespace, absent optionals omitted (never
 * `null`), lowercase hex, and the only escapes `\"` and `\\` inside the two tokens. No general JSON
 * encoder is used, so nothing is ever HTML-escaped. `vectors/mobile-vault-v2.txt` pins every byte.
 */

/** Refusals of the `KDV2` codec, one per `VaultV2Error` variant of the Rust reference. */
enum class VaultV2Error {
    /** A bound identifier, key or record field is empty, oversized or not canonical. */
    INVALID_INPUT,
    /** Plaintext empty or too long, sealed blob too long, or an entry above its count or size bound. */
    CAPACITY,
    /** Shorter than the magic, or than magic + nonce + 1 + tag. */
    TRUNCATED,
    /** A magic prefix that is neither `KDV1` nor `KDV2`, or an unknown schema version. */
    UNKNOWN_VERSION,
    /** A known version presented to the other version's opener. */
    VERSION_MISMATCH,
    /** Wrong key, wrong binding, or a modified nonce, ciphertext or tag. */
    AUTHENTICATION_FAILED,
}

/** A `KDV2` refusal. [field] names the refused field; no failure ever carries input bytes or secrets. */
class VaultV2Failure(val reason: VaultV2Error, val field: String? = null) :
    Exception(if (field != null) "${reason.name}:$field" else reason.name)

private fun invalid(field: String): Nothing = throw VaultV2Failure(VaultV2Error.INVALID_INPUT, field)

/**
 * The key or the cipher provider failed to run an operation: a Keystore or provider error, an
 * unusable key handle, or a cipher that cannot be built or initialised. It says nothing about the
 * stored bytes, so it is never a [VaultV2Failure]: a caller must not treat the slot as corrupt or
 * absent, and must not overwrite it. A wrong key, a wrong binding or modified bytes fail the GCM tag
 * check instead, as [VaultV2Error.AUTHENTICATION_FAILED].
 */
class VaultKeyOperationException(cause: Throwable) : Exception("vault key operation failed", cause)

/** The identifier rules of the Rust reference, shared by the codec, the record and the issuer entry. */
object VaultIdentifiers {
    const val MAX_ISSUER_BYTES: Int = 512
    const val MAX_SERVER_NAME_BYTES: Int = 255
    const val MAX_USER_ID_BYTES: Int = 255
    const val MAX_TOKEN_BYTES: Int = 4_096
    const val MAX_DEVICE_ID_BYTES: Int = 255
    const val MAX_PUSHER_ID_BYTES: Int = 512
    const val MAX_PUSHERS_PER_SESSION: Int = 16
    /** `issued_at_ms` bound: the UUIDv7 48-bit millisecond range. */
    const val MAX_ISSUED_AT_MS: Long = 0x0000_FFFF_FFFF_FFFFL

    private fun visible(c: Char): Boolean = c.code in 0x21..0x7E

    /** Visible ASCII without `"` or `\`, so the canonical JSON never escapes it. Length in bytes (ASCII). */
    internal fun isOpaque(value: String, max: Int): Boolean =
        value.isNotEmpty() && value.length <= max && value.all { visible(it) && it != '"' && it != '\\' }

    /** A Matrix access or refresh token: 1 to 4096 bytes of visible ASCII, `"` and `\` included. */
    internal fun isToken(value: String): Boolean =
        value.isNotEmpty() && value.length <= MAX_TOKEN_BYTES && value.all(::visible)

    private fun portOk(digits: String): Boolean =
        digits.length in 1..5 && digits[0] != '0' && digits.all { it in '0'..'9' } && digits.toInt() <= 65_535

    /**
     * Lowercase `host` or `host:port`, where `host` is a DNS name or IPv4 address (non-empty labels of
     * `[a-z0-9-]`, at most 63 bytes, no leading or trailing `-`) or a bracketed lowercase IPv6 literal
     * that Rust's `Ipv6Addr` parses.
     */
    internal fun authorityOk(authority: String): Boolean {
        val hostOk: Boolean
        val port: String
        if (authority.startsWith('[')) {
            val inner = authority.substring(1)
            val end = inner.indexOf(']')
            if (end < 0) return false
            val literal = inner.substring(0, end)
            hostOk = literal.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' } &&
                Ipv6Literal(literal).parses()
            port = inner.substring(end + 1)
        } else {
            val split = authority.indexOf(':').let { if (it < 0) authority.length else it }
            val host = authority.substring(0, split)
            hostOk = host.isNotEmpty() && host.split('.').all { label ->
                label.isNotEmpty() && label.length <= 63 && !label.startsWith('-') && !label.endsWith('-') &&
                    label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
            }
            port = authority.substring(split)
        }
        return hostOk && (port.isEmpty() || (port.startsWith(':') && portOk(port.substring(1))))
    }

    /** Exactly `localhost:PORT` or `127.0.0.1:PORT`, the port mandatory. */
    private fun loopbackAuthorityOk(authority: String): Boolean =
        listOf("localhost:", "127.0.0.1:").any { authority.startsWith(it) && portOk(authority.substring(it.length)) }

    private fun validateUrl(value: String, allowPath: Boolean, field: String) {
        if (!isOpaque(value, MAX_ISSUER_BYTES)) invalid(field)
        val https = value.startsWith("https://")
        val rest = when {
            https -> value.substring("https://".length)
            value.startsWith("http://") -> value.substring("http://".length)
            else -> invalid(field)
        }
        val slash = rest.indexOf('/').let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, slash)
        val path = rest.substring(slash)
        val ok = authority.isNotEmpty() && '@' !in authority && '?' !in rest && '#' !in rest &&
            !rest.endsWith('/') && (allowPath || path.isEmpty()) &&
            if (https) authorityOk(authority) else loopbackAuthorityOk(authority)
        if (!ok) invalid(field)
    }

    /**
     * Issuer, compared byte for byte with the ID token's `iss`: `https://` with a lowercase host and
     * optional port, or the development loopback `http://localhost:PORT` / `http://127.0.0.1:PORT`; an
     * optional path; no userinfo, query, fragment or trailing `/`; at most 512 bytes.
     */
    fun validateIssuer(issuer: String) = validateUrl(issuer, allowPath = true, field = "issuer")

    /** Homeserver origin (scheme, host and port only): the issuer rules without any path. */
    fun validateOrigin(origin: String) = validateUrl(origin, allowPath = false, field = "homeserver_origin")

    fun validateServerName(serverName: String) {
        if (serverName.isEmpty() || serverName.length > MAX_SERVER_NAME_BYTES || !authorityOk(serverName)) {
            invalid("server_name")
        }
    }

    /** `@localpart:server_name` with the bound server name exactly and a lowercase `[a-z0-9._=\-/+]` localpart. */
    fun validateUserId(userId: String, serverName: String) {
        validateServerName(serverName)
        if (userId.length > MAX_USER_ID_BYTES || !userId.startsWith('@')) invalid("user_id")
        val rest = userId.substring(1)
        val colon = rest.indexOf(':')
        if (colon < 0) invalid("user_id")
        val localpart = rest.substring(0, colon)
        val ok = rest.substring(colon + 1) == serverName && localpart.isNotEmpty() &&
            localpart.all { it in 'a'..'z' || it in '0'..'9' || it in "._=-/+" }
        if (!ok) invalid("user_id")
    }

    /** Canonical unpadded base64url of 16 to 32 bytes: the unused low bits of the last symbol are zero. */
    fun validateInstallationId(installationId: String) {
        val len = installationId.length
        if (len !in 22..43 || len % 4 == 1) invalid("installation_id")
        var last = 0
        for (c in installationId) {
            last = when (c) {
                in 'A'..'Z' -> c - 'A'
                in 'a'..'z' -> c - 'a' + 26
                in '0'..'9' -> c - '0' + 52
                '-' -> 62
                '_' -> 63
                else -> invalid("installation_id")
            }
        }
        val unusedBits = (len * 6) % 8
        if (last and ((1 shl unusedBits) - 1) != 0) invalid("installation_id")
    }
}

/**
 * Rust's `Ipv6Addr` text grammar (`core::net::parser`): up to eight groups of one to four hex digits,
 * one `::` standing for at least one zero group, and an optional trailing dotted IPv4 address whose
 * octets have no leading zero. Every step that fails restores the position, as Rust's
 * `read_atomically` does, and the whole literal must be consumed.
 */
private class Ipv6Literal(private val text: String) {
    private var pos = 0

    fun parses(): Boolean = readIpv6() && pos == text.length

    private fun readChar(c: Char): Boolean {
        if (pos < text.length && text[pos] == c) { pos++; return true }
        return false
    }

    private fun digit(c: Char, radix: Int): Int = when {
        c in '0'..'9' -> c - '0'
        radix == 16 && c in 'a'..'f' -> c - 'a' + 10
        radix == 16 && c in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /** Rust's `read_number`: any digit past [maxDigits] or above [maxValue] refuses the whole number. */
    private fun readNumber(radix: Int, maxDigits: Int, maxValue: Int, allowZeroPrefix: Boolean): Boolean {
        val start = pos
        val leadingZero = pos < text.length && text[pos] == '0'
        var value = 0
        var count = 0
        while (pos < text.length && digit(text[pos], radix) >= 0) {
            count++
            if (count > maxDigits) { pos = start; return false }
            value = value * radix + digit(text[pos], radix)
            if (value > maxValue) { pos = start; return false }
            pos++
        }
        if (count == 0 || (!allowZeroPrefix && leadingZero && count > 1)) { pos = start; return false }
        return true
    }

    private fun readIpv4(): Boolean {
        val start = pos
        for (i in 0 until 4) {
            if ((i > 0 && !readChar('.')) || !readNumber(10, 3, 255, allowZeroPrefix = false)) {
                pos = start
                return false
            }
        }
        return true
    }

    /** Rust's `read_groups`: the number of 16-bit groups read and whether an IPv4 tail ended them. */
    private fun readGroups(limit: Int): Pair<Int, Boolean> {
        for (i in 0 until limit) {
            if (i < limit - 1) {
                val start = pos
                if ((i == 0 || readChar(':')) && readIpv4()) return (i + 2) to true
                pos = start
            }
            val start = pos
            if (!((i == 0 || readChar(':')) && readNumber(16, 4, 0xFFFF, allowZeroPrefix = true))) {
                pos = start
                return i to false
            }
        }
        return limit to false
    }

    private fun readIpv6(): Boolean {
        val (head, headIpv4) = readGroups(8)
        if (head == 8) return true
        if (headIpv4) return false
        if (!readChar(':') || !readChar(':')) return false
        readGroups(8 - (head + 1))
        return true
    }
}

/** A Matrix account inside an issuer entry: a validated `(server_name, user_id)` pair, ordered as Rust orders it. */
class VaultAccount(val serverName: String, val userId: String) : Comparable<VaultAccount> {
    init {
        VaultIdentifiers.validateUserId(userId, serverName)
    }

    // Both fields are ASCII, so UTF-16 order is byte order.
    override fun compareTo(other: VaultAccount): Int =
        serverName.compareTo(other.serverName).takeIf { it != 0 } ?: userId.compareTo(other.userId)

    override fun equals(other: Any?): Boolean =
        other is VaultAccount && serverName == other.serverName && userId == other.userId

    override fun hashCode(): Int = 31 * serverName.hashCode() + userId.hashCode()

    override fun toString(): String = "VaultAccount($serverName)"
}

/** The two session roles of ADR-0027. */
enum class MatrixSessionRole(val wire: String) {
    APP("app"),
    NOTIFICATIONS("notifications");

    companion object {
        fun parse(raw: String): MatrixSessionRole = entries.firstOrNull { it.wire == raw } ?: invalid("role")
    }
}

/**
 * One Matrix session: the plaintext of one `KDV2` blob. Validated at construction. Canonical encoding:
 * `{"access_token":…,"device_id":…,"homeserver_origin":…,"issued_at_ms":N,"pusher_ids":[…],"refresh_token":…,"role":…}`,
 * `refresh_token` omitted when absent, `pusher_ids` sorted and unique, `"` and `\` escaped in the tokens only.
 */
class MatrixSessionRecord(
    val role: MatrixSessionRole,
    val homeserverOrigin: String,
    val deviceId: String,
    val accessToken: String,
    val refreshToken: String?,
    pusherIds: Collection<String>,
    val issuedAtMs: Long,
) {
    /** Sorted and unique. */
    val pusherIds: List<String> = pusherIds.toSortedSet().toList()

    init {
        validateFields(homeserverOrigin, deviceId, accessToken, refreshToken, issuedAtMs)
        if (this.pusherIds.size > VaultIdentifiers.MAX_PUSHERS_PER_SESSION) invalid("pusher_ids")
        for (pusher in this.pusherIds) {
            if (!VaultIdentifiers.isOpaque(pusher, VaultIdentifiers.MAX_PUSHER_ID_BYTES)) invalid("pusher_ids")
        }
    }

    /** A copy with [accessToken] and [refreshToken] replaced; everything else, issue time and pushers included, kept. */
    fun withTokens(accessToken: String, refreshToken: String?): MatrixSessionRecord =
        MatrixSessionRecord(role, homeserverOrigin, deviceId, accessToken, refreshToken, pusherIds, issuedAtMs)

    fun toCanonicalJson(): ByteArray {
        var length = 0
        render { part, token -> length += if (token) part.length + part.count { it == '"' || it == '\\' } else part.length }
        val out = ByteArray(length)
        var at = 0
        render { part, token ->
            for (c in part) {
                if (token && (c == '"' || c == '\\')) out[at++] = '\\'.code.toByte()
                out[at++] = c.code.toByte()
            }
        }
        check(at == length)
        return out
    }

    /** The output pieces in order; `true` marks a token, whose `"` and `\` are escaped. */
    private inline fun render(emit: (String, Boolean) -> Unit) {
        emit("{\"access_token\":\"", false)
        emit(accessToken, true)
        emit("\",\"device_id\":\"", false)
        emit(deviceId, false)
        emit("\",\"homeserver_origin\":\"", false)
        emit(homeserverOrigin, false)
        emit("\",\"issued_at_ms\":", false)
        emit(issuedAtMs.toString(), false)
        emit(",\"pusher_ids\":[", false)
        pusherIds.forEachIndexed { i, pusher ->
            emit(if (i == 0) "\"" else ",\"", false)
            emit(pusher, false)
            emit("\"", false)
        }
        emit("]", false)
        if (refreshToken != null) {
            emit(",\"refresh_token\":\"", false)
            emit(refreshToken, true)
            emit("\"", false)
        }
        emit(",\"role\":\"", false)
        emit(role.wire, false)
        emit("\"}", false)
    }

    override fun toString(): String =
        "MatrixSessionRecord(role=$role, deviceId=$deviceId, tokens=<redacted>, pusherIds=${pusherIds.size}, issuedAtMs=$issuedAtMs)"

    companion object {
        private fun validateFields(origin: String, deviceId: String, access: String, refresh: String?, issuedAtMs: Long) {
            VaultIdentifiers.validateOrigin(origin)
            if (!VaultIdentifiers.isOpaque(deviceId, VaultIdentifiers.MAX_DEVICE_ID_BYTES)) invalid("device_id")
            if (!VaultIdentifiers.isToken(access)) invalid("access_token")
            if (refresh != null && !VaultIdentifiers.isToken(refresh)) invalid("refresh_token")
            if (issuedAtMs !in 0L..VaultIdentifiers.MAX_ISSUED_AT_MS) invalid("issued_at_ms")
        }

        /** Parses the canonical encoding only: any other spelling of the same record is refused. */
        fun fromCanonicalJson(raw: ByteArray): MatrixSessionRecord {
            val map = parseObject(raw, Kdv2SessionVaultCodec.MAX_PLAINTEXT_BYTES)
            onlyKeys(map, RECORD_KEYS, "session_record")
            val role = MatrixSessionRole.parse(string(map, "role"))
            val origin = string(map, "homeserver_origin")
            val deviceId = string(map, "device_id")
            val access = string(map, "access_token")
            val refresh = when (val value = map["refresh_token"]) {
                null -> null
                is MiniJsonVal.Str -> value.value
                else -> invalid("refresh_token")
            }
            val issuedAtMs = (map["issued_at_ms"] as? MiniJsonVal.Num)?.value ?: invalid("issued_at_ms")
            validateFields(origin, deviceId, access, refresh, issuedAtMs)
            val pushers = (map["pusher_ids"] as? MiniJsonVal.Arr)?.items ?: invalid("pusher_ids")
            if (pushers.size > VaultIdentifiers.MAX_PUSHERS_PER_SESSION) invalid("pusher_ids")
            val pusherIds = ArrayList<String>(pushers.size)
            for (pusher in pushers) {
                val id = (pusher as? MiniJsonVal.Str)?.value ?: invalid("pusher_ids")
                if (!VaultIdentifiers.isOpaque(id, VaultIdentifiers.MAX_PUSHER_ID_BYTES)) invalid("pusher_ids")
                // Strictly increasing: sorted and unique.
                if (pusherIds.isNotEmpty() && pusherIds.last() >= id) invalid("pusher_ids")
                pusherIds += id
            }
            val record = MatrixSessionRecord(role, origin, deviceId, access, refresh, pusherIds, issuedAtMs)
            val canonical = record.toCanonicalJson()
            val same = canonical.contentEquals(raw)
            canonical.fill(0)
            if (!same) invalid("session_record")
            return record
        }

        /**
         * Converts the clients' `KDV1` `PersistedMatrixSession` v1 JSON (any key order and JSON spelling;
         * `refresh_token` absent or `null` for none) into an `app` record with no pushers, issued at
         * [issuedAtMs]. The payload's `server_name` and `user_id` must equal [account], and its
         * `device_id` must pass the `KDV1` device rule.
         */
        fun fromKdv1PersistedSessionJson(raw: ByteArray, account: VaultAccount, issuedAtMs: Long): MatrixSessionRecord {
            val map = parseObject(raw, Kdv2SessionVaultCodec.MAX_PLAINTEXT_BYTES)
            onlyKeys(map, KDV1_SESSION_KEYS, "kdv1_session")
            if ((map["version"] as? MiniJsonVal.Num)?.value != KDV1_PERSISTED_SESSION_VERSION) {
                throw VaultV2Failure(VaultV2Error.UNKNOWN_VERSION)
            }
            if (string(map, "server_name") != account.serverName) invalid("server_name")
            if (string(map, "user_id") != account.userId) invalid("user_id")
            val origin = string(map, "homeserver_origin")
            val deviceId = string(map, "device_id")
            if (!Kdv1SessionVaultCodec.isValidVaultDeviceId(deviceId)) invalid("device_id")
            val access = string(map, "access_token")
            val refresh = when (val value = map["refresh_token"]) {
                null, MiniJsonVal.Null -> null
                is MiniJsonVal.Str -> value.value
                else -> invalid("refresh_token")
            }
            return MatrixSessionRecord(MatrixSessionRole.APP, origin, deviceId, access, refresh, emptyList(), issuedAtMs)
        }

        private const val KDV1_PERSISTED_SESSION_VERSION = 1L
        private val RECORD_KEYS = setOf(
            "access_token", "device_id", "homeserver_origin", "issued_at_ms", "pusher_ids", "refresh_token", "role",
        )
        private val KDV1_SESSION_KEYS = setOf(
            "access_token", "device_id", "homeserver_origin", "refresh_token", "server_name", "user_id", "version",
        )
    }
}

private fun parseObject(raw: ByteArray, limit: Int): Map<String, MiniJsonVal> {
    if (raw.size > limit) invalid("json")
    return try {
        MiniFfiJson.parseObject(raw)
    } catch (_: KoderaMobileFfiFailure) {
        invalid("json")
    }
}

private fun onlyKeys(map: Map<String, MiniJsonVal>, allowed: Set<String>, field: String) {
    if (!allowed.containsAll(map.keys)) invalid(field)
}

private fun string(map: Map<String, MiniJsonVal>, key: String): String =
    (map[key] as? MiniJsonVal.Str)?.value ?: invalid(key)

/** The `KDV2` frame: seal, open, and the two one-time `KDV1 -> KDV2` migrations. */
object Kdv2SessionVaultCodec {
    val MAGIC: ByteArray get() = byteArrayOf(0x4B, 0x44, 0x56, 0x32) // "KDV2"
    const val NONCE_BYTES: Int = 12
    const val TAG_BYTES: Int = 16
    const val MAX_PLAINTEXT_BYTES: Int = 262_144
    private const val OVERHEAD = 4 + NONCE_BYTES + TAG_BYTES
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private val AAD_DOMAIN = "kodera-mobile-session-vault-kdv2\u0000".toByteArray(Charsets.US_ASCII)

    enum class Version { V1, V2 }

    /** Classifies a sealed blob by its magic prefix. */
    fun version(sealed: ByteArray): Version {
        if (sealed.size < 4) throw VaultV2Failure(VaultV2Error.TRUNCATED)
        val magic = sealed.copyOfRange(0, 4)
        return when {
            magic.contentEquals(MAGIC) -> Version.V2
            magic.contentEquals(Kdv1SessionVaultCodec.MAGIC) -> Version.V1
            else -> throw VaultV2Failure(VaultV2Error.UNKNOWN_VERSION)
        }
    }

    /** A 32-byte AES key for software use (vectors and tests). Production keys live in the Android Keystore. */
    fun key(material: ByteArray): SecretKey {
        if (material.size != 32) invalid("key")
        return SecretKeySpec(material, "AES")
    }

    /** Canonical domain-separated, length-prefixed AAD binding `(issuer, server_name, user_id)`. */
    fun aad(issuer: String, account: VaultAccount): ByteArray {
        VaultIdentifiers.validateIssuer(issuer)
        val fields = listOf(issuer, account.serverName, account.userId).map { it.toByteArray(Charsets.US_ASCII) }
        val buffer = ByteBuffer.allocate(AAD_DOMAIN.size + 12 + fields.sumOf { it.size }).put(AAD_DOMAIN)
        for (field in fields) buffer.putInt(field.size).put(field)
        return buffer.array()
    }

    /** Checks the version and length bounds of a blob expected to be `KDV2`, without a key. */
    fun checkFrame(sealed: ByteArray) {
        if (version(sealed) != Version.V2) throw VaultV2Failure(VaultV2Error.VERSION_MISMATCH)
        if (sealed.size < OVERHEAD + 1) throw VaultV2Failure(VaultV2Error.TRUNCATED)
        if (sealed.size > OVERHEAD + MAX_PLAINTEXT_BYTES) throw VaultV2Failure(VaultV2Error.CAPACITY)
    }

    /**
     * Seals one session for `(issuer, account)`. [nonce] is null in production: the cipher draws it,
     * as the Android Keystore requires. A fixed nonce exists for the vectors only.
     * @throws VaultKeyOperationException when the key or the cipher provider fails.
     */
    fun seal(plaintext: ByteArray, issuer: String, account: VaultAccount, key: SecretKey, nonce: ByteArray? = null): ByteArray {
        if (plaintext.isEmpty() || plaintext.size > MAX_PLAINTEXT_BYTES) throw VaultV2Failure(VaultV2Error.CAPACITY)
        val aad = aad(issuer, account)
        if (nonce != null && nonce.size != NONCE_BYTES) invalid("nonce")
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            if (nonce != null) cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, nonce))
            else cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            if (iv == null || iv.size != NONCE_BYTES) invalid("nonce")
            cipher.updateAAD(aad)
            val body = cipher.doFinal(plaintext)
            return ByteBuffer.allocate(4 + NONCE_BYTES + body.size).put(MAGIC).put(iv).put(body).array()
        } catch (error: GeneralSecurityException) {
            throw VaultKeyOperationException(error)
        } catch (error: RuntimeException) {
            throw VaultKeyOperationException(error)
        }
    }

    /**
     * Opens a `KDV2` blob under `(issuer, account)`. `KDV1` is refused as a version mismatch.
     * @throws VaultV2Failure when the frame is refused or the tag does not authenticate.
     * @throws VaultKeyOperationException when the key or the cipher provider fails.
     */
    fun open(sealed: ByteArray, issuer: String, account: VaultAccount, key: SecretKey): ByteArray {
        checkFrame(sealed)
        return decrypt(sealed, aad(issuer, account), key)
    }

    /**
     * AES-256-GCM decryption of `magic || nonce || ciphertext || tag` under [aad]. Only a failed tag
     * check is [VaultV2Error.AUTHENTICATION_FAILED]. Any other failure (no cipher, a key the provider
     * refuses at initialisation, a Keystore or provider error during the operation) is a
     * [VaultKeyOperationException]: the Android Keystore reports an operation error that is not a tag
     * mismatch as `IllegalBlockSizeException`, `ProviderException` or `InvalidKeyException`.
     */
    private fun decrypt(sealed: ByteArray, aad: ByteArray, key: SecretKey): ByteArray {
        val cipher = try {
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, sealed, 4, NONCE_BYTES))
                updateAAD(aad)
            }
        } catch (error: GeneralSecurityException) {
            throw VaultKeyOperationException(error)
        } catch (error: RuntimeException) {
            throw VaultKeyOperationException(error)
        }
        return try {
            cipher.doFinal(sealed, 4 + NONCE_BYTES, sealed.size - 4 - NONCE_BYTES)
        } catch (_: AEADBadTagException) {
            throw VaultV2Failure(VaultV2Error.AUTHENTICATION_FAILED)
        } catch (error: GeneralSecurityException) {
            throw VaultKeyOperationException(error)
        } catch (error: RuntimeException) {
            throw VaultKeyOperationException(error)
        }
    }

    /**
     * Opens a `KDV1` blob, refusing `KDV2` as a version mismatch and any other prefix as unknown. Errors
     * are classified as in [open].
     */
    fun openV1Checked(sealed: ByteArray, organisationId: String, deviceId: String, legacyKey: SecretKey): ByteArray {
        if (version(sealed) != Version.V1) throw VaultV2Failure(VaultV2Error.VERSION_MISMATCH)
        // The `KDV1` frame has the same layout and bounds; its AAD binds the organisation and local device.
        if (sealed.size > OVERHEAD + MAX_PLAINTEXT_BYTES) throw VaultV2Failure(VaultV2Error.CAPACITY)
        if (sealed.size < OVERHEAD + 1) throw VaultV2Failure(VaultV2Error.TRUNCATED)
        val aad = try { Kdv1SessionVaultCodec.aad(organisationId, deviceId) } catch (_: KoderaMobileFfiFailure) {
            throw VaultV2Failure(VaultV2Error.INVALID_INPUT, "kdv1")
        }
        return decrypt(sealed, aad, legacyKey)
    }

    /**
     * Raw one-time `KDV1 -> KDV2` migration: re-seals the legacy plaintext bytes unchanged under the
     * `KDV2` binding. The `KDV1` blob is not modified, so a failed migration leaves it readable.
     */
    fun migrateRaw(
        kdv1Sealed: ByteArray, organisationId: String, deviceId: String, legacyKey: SecretKey,
        issuer: String, account: VaultAccount, key: SecretKey, nonce: ByteArray? = null,
    ): ByteArray {
        aad(issuer, account)
        val plaintext = openV1Checked(kdv1Sealed, organisationId, deviceId, legacyKey)
        try {
            return seal(plaintext, issuer, account, key, nonce)
        } finally {
            plaintext.fill(0)
        }
    }

    /**
     * Typed one-time `KDV1 -> KDV2` migration of a `PersistedMatrixSession` v1: the canonical `app`
     * record, with no pushers and issued at [issuedAtMs], sealed under the `KDV2` binding. The `KDV1`
     * blob is not modified, so a failed migration leaves it readable.
     */
    fun migrateSession(
        kdv1Sealed: ByteArray, organisationId: String, deviceId: String, legacyKey: SecretKey,
        issuer: String, account: VaultAccount, key: SecretKey, issuedAtMs: Long, nonce: ByteArray? = null,
    ): ByteArray {
        aad(issuer, account)
        val plaintext = openV1Checked(kdv1Sealed, organisationId, deviceId, legacyKey)
        val canonical = try {
            MatrixSessionRecord.fromKdv1PersistedSessionJson(plaintext, account, issuedAtMs).toCanonicalJson()
        } finally {
            plaintext.fill(0)
        }
        try {
            return seal(canonical, issuer, account, key, nonce)
        } finally {
            canonical.fill(0)
        }
    }
}

/**
 * The vault entry of one issuer: its `installation_id` and its sealed sessions, at most one per
 * [VaultAccount]. Canonical encoding (keys sorted, sessions sorted by `(server_name, user_id)`):
 * `{"installation_id":…,"issuer":…,"sessions":[{"sealed_hex":…,"server_name":…,"user_id":…}],"v":2}`,
 * `installation_id` omitted when absent. No change ever leaves an entry its own parser would refuse.
 */
class IssuerVaultEntry private constructor(
    val issuer: String,
    installationId: String?,
    private val sessions: TreeMap<VaultAccount, ByteArray>,
) {
    var installationId: String? = installationId
        private set

    constructor(issuer: String, installationId: String?) : this(validIssuer(issuer), validId(installationId), TreeMap())

    fun copy(): IssuerVaultEntry =
        IssuerVaultEntry(issuer, installationId, TreeMap<VaultAccount, ByteArray>().also { copy ->
            sessions.forEach { (account, sealed) -> copy[account] = sealed.copyOf() }
        })

    val accounts: List<VaultAccount> get() = sessions.keys.toList()

    fun sealedSession(account: VaultAccount): ByteArray? = sessions[account]?.copyOf()

    /** Sets or retires (null) the `installation_id`. Refused with `CAPACITY`, unchanged, past the size bound. */
    fun setInstallationId(id: String?) {
        validId(id)
        val previous = installationId
        installationId = id
        if (canonicalJsonLength() > MAX_JSON_BYTES) {
            installationId = previous
            throw VaultV2Failure(VaultV2Error.CAPACITY)
        }
    }

    /** Stores an already sealed `KDV2` blob, replacing any blob held for [account]. */
    fun insertSealed(account: VaultAccount, sealed: ByteArray) {
        Kdv2SessionVaultCodec.checkFrame(sealed)
        if (account !in sessions && sessions.size >= MAX_SESSIONS) throw VaultV2Failure(VaultV2Error.CAPACITY)
        val previous = sessions.put(account, sealed.copyOf())
        if (canonicalJsonLength() > MAX_JSON_BYTES) {
            if (previous != null) sessions[account] = previous else sessions.remove(account)
            throw VaultV2Failure(VaultV2Error.CAPACITY)
        }
    }

    fun sealSession(account: VaultAccount, key: SecretKey, record: MatrixSessionRecord, nonce: ByteArray? = null) {
        val plaintext = record.toCanonicalJson()
        try {
            insertSealed(account, Kdv2SessionVaultCodec.seal(plaintext, issuer, account, key, nonce))
        } finally {
            plaintext.fill(0)
        }
    }

    /** The raw plaintext of [account]'s blob, or null when nothing is stored for it. */
    fun openSealed(account: VaultAccount, key: SecretKey): ByteArray? =
        sessions[account]?.let { Kdv2SessionVaultCodec.open(it, issuer, account, key) }

    /** [account]'s blob as a canonical [MatrixSessionRecord], or null when nothing is stored for it. */
    fun openSession(account: VaultAccount, key: SecretKey): MatrixSessionRecord? {
        val plaintext = openSealed(account, key) ?: return null
        try {
            return MatrixSessionRecord.fromCanonicalJson(plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    fun removeSession(account: VaultAccount): Boolean = sessions.remove(account) != null

    /** Length of [toCanonicalJson], computed without rendering it. */
    fun canonicalJsonLength(): Long {
        var length = (FIXED.length + issuer.length).toLong()
        installationId?.let { length += INSTALLATION.length + it.length }
        var first = true
        for ((account, sealed) in sessions) {
            if (!first) length += 1
            first = false
            length += SESSION.length + 2L * sealed.size + account.serverName.length + account.userId.length
        }
        return length
    }

    fun toCanonicalJson(): String {
        val out = StringBuilder(canonicalJsonLength().toInt())
        out.append('{')
        installationId?.let { out.append("\"installation_id\":\"").append(it).append("\",") }
        out.append("\"issuer\":\"").append(issuer).append("\",\"sessions\":[")
        var first = true
        for ((account, sealed) in sessions) {
            if (!first) out.append(',')
            first = false
            out.append("{\"sealed_hex\":\"")
            for (byte in sealed) {
                val v = byte.toInt() and 0xFF
                out.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
            }
            out.append("\",\"server_name\":\"").append(account.serverName)
                .append("\",\"user_id\":\"").append(account.userId).append("\"}")
        }
        out.append("],\"v\":").append(SCHEMA_VERSION).append('}')
        return out.toString()
    }

    fun toCanonicalBytes(): ByteArray = toCanonicalJson().toByteArray(Charsets.US_ASCII)

    override fun toString(): String = "IssuerVaultEntry(issuer=$issuer, sessions=${sessions.size})"

    companion object {
        const val SCHEMA_VERSION: Int = 2
        const val MAX_SESSIONS: Int = 64
        const val MAX_JSON_BYTES: Int = 4 * 1_048_576
        /** Bytes drawn for a new `installation_id`. */
        const val INSTALLATION_ID_BYTES: Int = 16
        private const val HEX = "0123456789abcdef"
        private const val FIXED = "{\"issuer\":\"\",\"sessions\":[],\"v\":2}"
        private const val INSTALLATION = "\"installation_id\":\"\","
        private const val SESSION = "{\"sealed_hex\":\"\",\"server_name\":\"\",\"user_id\":\"\"}"

        private fun validIssuer(issuer: String): String = issuer.also(VaultIdentifiers::validateIssuer)

        private fun validId(id: String?): String? = id?.also(VaultIdentifiers::validateInstallationId)

        fun base64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        /** A fresh `installation_id`: 16 random bytes in unpadded base64url. */
        fun mintInstallationId(random: SecureRandom): String {
            val bytes = ByteArray(INSTALLATION_ID_BYTES)
            random.nextBytes(bytes)
            return base64url(bytes)
        }

        /** Parses the canonical encoding only; every sealed session must be framed as `KDV2`. */
        fun fromCanonicalJson(raw: ByteArray): IssuerVaultEntry {
            val field = "issuer_entry"
            val map = parseObject(raw, MAX_JSON_BYTES)
            onlyKeys(map, setOf("installation_id", "issuer", "sessions", "v"), field)
            if ((map["v"] as? MiniJsonVal.Num)?.value != SCHEMA_VERSION.toLong()) {
                throw VaultV2Failure(VaultV2Error.UNKNOWN_VERSION)
            }
            val installationId = when (val value = map["installation_id"]) {
                null -> null
                is MiniJsonVal.Str -> value.value
                else -> invalid(field)
            }
            val entry = IssuerVaultEntry(string(map, "issuer"), installationId)
            val rows = (map["sessions"] as? MiniJsonVal.Arr)?.items ?: invalid(field)
            if (rows.size > MAX_SESSIONS) throw VaultV2Failure(VaultV2Error.CAPACITY)
            for (row in rows) {
                val obj = (row as? MiniJsonVal.Obj)?.fields ?: invalid(field)
                onlyKeys(obj, setOf("sealed_hex", "server_name", "user_id"), field)
                val account = VaultAccount(string(obj, "server_name"), string(obj, "user_id"))
                val hex = string(obj, "sealed_hex")
                if (hex.length % 2 != 0 || !hex.all { it in '0'..'9' || it in 'a'..'f' }) invalid("sealed_hex")
                val sealed = KoderaMobileFfiBridge.decodeHex(hex)
                Kdv2SessionVaultCodec.checkFrame(sealed)
                if (account in entry.sessions) invalid(field)
                entry.sessions[account] = sealed
            }
            // Order, spacing and escapes are settled here; the size bound already held for `raw`.
            if (!entry.toCanonicalBytes().contentEquals(raw)) invalid(field)
            return entry
        }
    }
}
