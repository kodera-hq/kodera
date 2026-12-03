package io.kodera.android.domain

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

enum class Kvkb1Error {
    CAPSULE_BOUNDS, INVALID_MAGIC, INVALID_HEADER, INVALID_PRINCIPAL, INVALID_EPOCH,
    INVALID_KDF_PARAMETERS, INVALID_ENCODING, CIPHERTEXT_TOO_SHORT,
    ORGANISATION_MISMATCH, ACCOUNT_MISMATCH, EPOCH_MISMATCH, AUTHENTICATION_FAILED,
}
class Kvkb1Failure(val reason: Kvkb1Error) : Exception(reason.name)
data class Kvkb1Context(val organisationId: String, val accountId: String, val backupEpoch: Long)
data class ParsedKvkb1Header(
    val context: Kvkb1Context, val kdfKind: String, val iterations: Int,
    val salt: ByteArray, val iv: ByteArray, val aadBytes: ByteArray,
    val ciphertextOffset: Int, val ciphertextLength: Int,
)

/** Wire-identical to the Rust relay and browser worker; salt and IV are outside the AAD. */
object Kvkb1 {
    const val MAX_RELAY_CAPSULE_BYTES = 262_144
    const val MAX_PLAINTEXT_BYTES = 20 * 1024 * 1024
    const val MAX_EPOCH = 9_007_199_254_740_991L
    private val headerPattern = Regex("""\A\["kodera-zk-key-backup",1,"([^"\\\x00-\x1f]*)","([^"\\\x00-\x1f]*)",(0|[1-9][0-9]*),"([^"\\\x00-\x1f]*)",(0|[1-9][0-9]*),"([^"\\\x00-\x1f]*)","([^"\\\x00-\x1f]*)"\]\z""")
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private fun fail(reason: Kvkb1Error): Nothing = throw Kvkb1Failure(reason)
    private fun principal(s: String) = s.isNotEmpty() && s.length <= 256 && s.all { it.code in 0x21..0x7e && it != '"' && it != '\\' }
    private fun canonicalUuid(s: String) = uuid.matches(s) && s != "00000000-0000-0000-0000-000000000000"
    private fun validKdf(kind: String, count: Int) = (kind == "recovery-key" && count == 0) || (kind == "passphrase" && count in 600_000..2_000_000)
    private fun context(c: Kvkb1Context, relay: Boolean = false) {
        if (!principal(c.organisationId) || !principal(c.accountId) || (relay && (!canonicalUuid(c.organisationId) || !canonicalUuid(c.accountId)))) fail(Kvkb1Error.INVALID_PRINCIPAL)
        if (c.backupEpoch !in 1..MAX_EPOCH) fail(Kvkb1Error.INVALID_EPOCH)
    }
    private fun aad(c: Kvkb1Context, kind: String, count: Int) = "[\"kodera-zk-key-backup\",1,\"${c.organisationId}\",\"${c.accountId}\",${c.backupEpoch},\"$kind\",$count]".toByteArray(Charsets.UTF_8)
    private fun base64(s: String, size: Int): ByteArray {
        val bytes = try { Base64.getDecoder().decode(s) } catch (_: IllegalArgumentException) { fail(Kvkb1Error.INVALID_ENCODING) }
        if (bytes.size != size || Base64.getEncoder().encodeToString(bytes) != s) fail(Kvkb1Error.INVALID_ENCODING)
        return bytes
    }
    fun parseKvkb1Capsule(capsule: ByteArray, maxCapsuleBytes: Int = MAX_RELAY_CAPSULE_BYTES): ParsedKvkb1Header {
        if (capsule.size < 42 || capsule.size > maxCapsuleBytes) fail(Kvkb1Error.CAPSULE_BOUNDS)
        if (!capsule.copyOfRange(0, 5).contentEquals("KVKB1".toByteArray())) fail(Kvkb1Error.INVALID_MAGIC)
        val size = ByteBuffer.wrap(capsule, 5, 4).int.toLong() and 0xffffffffL
        if (size !in 1..2048 || capsule.size < 9 + size) fail(Kvkb1Error.INVALID_HEADER)
        val offset = 9 + size.toInt()
        if (capsule.size - offset < 17) fail(Kvkb1Error.CIPHERTEXT_TOO_SHORT)
        val header = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(capsule, 9, size.toInt())).toString()
        } catch (_: Exception) { fail(Kvkb1Error.INVALID_HEADER) }
        val fields = headerPattern.matchEntire(header)?.groupValues ?: fail(Kvkb1Error.INVALID_HEADER)
        val org = fields[1]; val account = fields[2]; val kind = fields[4]
        if (!principal(org) || !principal(account)) fail(Kvkb1Error.INVALID_PRINCIPAL)
        val epoch = fields[3].toULongOrNull() ?: fail(Kvkb1Error.INVALID_HEADER)
        if (epoch !in 1uL..MAX_EPOCH.toULong()) fail(Kvkb1Error.INVALID_EPOCH)
        val count = fields[5].toULongOrNull() ?: fail(Kvkb1Error.INVALID_HEADER)
        if (count > Int.MAX_VALUE.toULong() || !validKdf(kind, count.toInt())) fail(Kvkb1Error.INVALID_KDF_PARAMETERS)
        val c = Kvkb1Context(org, account, epoch.toLong())
        return ParsedKvkb1Header(c, kind, count.toInt(), base64(fields[6], 16), base64(fields[7], 12), aad(c, kind, count.toInt()), offset, capsule.size - offset)
    }
    private fun bound(h: ParsedKvkb1Header, c: Kvkb1Context): ParsedKvkb1Header {
        if (h.context.organisationId != c.organisationId) fail(Kvkb1Error.ORGANISATION_MISMATCH)
        if (h.context.accountId != c.accountId) fail(Kvkb1Error.ACCOUNT_MISMATCH)
        if (h.context.backupEpoch != c.backupEpoch) fail(Kvkb1Error.EPOCH_MISMATCH)
        return h
    }
    fun validateRelayKvkb1Capsule(capsule: ByteArray, context: Kvkb1Context): ParsedKvkb1Header {
        context(context, true)
        val h = parseKvkb1Capsule(capsule)
        context(h.context, true)
        return bound(h, context)
    }
    private fun random(size: Int) = ByteArray(size).also { SecureRandom().nextBytes(it) }
    fun sealKvkb1WithRecoveryKey(plaintext: ByteArray, context: Kvkb1Context, recoveryKey: ByteArray): ByteArray =
        seal(plaintext, context, recoveryKey, "recovery-key", 0, random(16), random(12))
    fun sealKvkb1WithPassphrase(plaintext: ByteArray, context: Kvkb1Context, passphrase: String, iterations: Int = 600_000): ByteArray {
        val secret = passphraseBytes(passphrase)
        try { return seal(plaintext, context, secret, "passphrase", iterations, random(16), random(12)) } finally { secret.fill(0) }
    }
    fun openKvkb1WithRecoveryKey(capsule: ByteArray, context: Kvkb1Context, recoveryKey: ByteArray, expectedCapsuleSha256: String? = null): ByteArray =
        open(capsule, context, recoveryKey, "recovery-key", expectedCapsuleSha256)
    fun openKvkb1WithPassphrase(capsule: ByteArray, context: Kvkb1Context, passphrase: String, expectedCapsuleSha256: String? = null): ByteArray {
        val secret = passphraseBytes(passphrase)
        try { return open(capsule, context, secret, "passphrase", expectedCapsuleSha256) } finally { secret.fill(0) }
    }
    /** Relay metadata hashes the complete opaque capsule, not the plaintext. */
    fun capsuleSha256(capsule: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(capsule))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    fun formatRecoveryKey(key: ByteArray): String {
        if (key.size != 32) fail(Kvkb1Error.INVALID_ENCODING)
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        try { return (hex(key) + hex(digest.copyOfRange(0, 2))).chunked(4).joinToString("-") } finally { digest.fill(0) }
    }
    fun parseRecoveryKey(value: String): ByteArray {
        if (!Regex("[0-9a-fA-F]{4}(?:-[0-9a-fA-F]{4}){16}").matches(value)) fail(Kvkb1Error.INVALID_ENCODING)
        val compact = value.replace("-", "").lowercase()
        val key = ByteArray(32) { compact.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        if (formatRecoveryKey(key) != value.lowercase()) { key.fill(0); fail(Kvkb1Error.INVALID_ENCODING) }
        return key
    }
    private fun passphraseBytes(value: String): ByteArray {
        if (value.length !in 12..1024) fail(Kvkb1Error.INVALID_ENCODING)
        // Match TextEncoder's UTF-8 replacement of unpaired UTF-16 surrogates.
        val encoder = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPLACE).replaceWith(byteArrayOf(0xef.toByte(), 0xbf.toByte(), 0xbd.toByte()))
        val encoded = encoder.encode(java.nio.CharBuffer.wrap(value))
        return ByteArray(encoded.remaining()).also { encoded.get(it); encoded.array().fill(0) }
    }
    private fun derive(secret: ByteArray, salt: ByteArray, info: ByteArray, kind: String, count: Int): ByteArray {
        if (kind == "recovery-key" && secret.size != 32) fail(Kvkb1Error.INVALID_ENCODING)
        var hardened: ByteArray? = null
        var prk: ByteArray? = null
        try {
            hardened = if (kind == "passphrase") {
                // PBEKeySpec uses UTF-8 in the platform PBKDF2 provider. Input was normalized as TextEncoder bytes.
                val chars = secret.toString(Charsets.UTF_8).toCharArray()
                val spec = PBEKeySpec(chars, salt, count, 256)
                chars.fill('\u0000')
                try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512").generateSecret(spec).encoded } finally { spec.clearPassword() }
            } else secret.copyOf()
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(salt, "HmacSHA256"))
            prk = mac.doFinal(hardened)
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(info)
            return mac.doFinal(byteArrayOf(1))
        } finally { hardened?.fill(0); prk?.fill(0) }
    }
    // Internal deterministic seam; public sealing always uses fresh random salt and IV.
    internal fun seal(plaintext: ByteArray, c: Kvkb1Context, secret: ByteArray, kind: String, count: Int, salt: ByteArray, iv: ByteArray): ByteArray {
        context(c)
        if (plaintext.isEmpty() || plaintext.size > MAX_PLAINTEXT_BYTES) fail(Kvkb1Error.CAPSULE_BOUNDS)
        if (!validKdf(kind, count)) fail(Kvkb1Error.INVALID_KDF_PARAMETERS)
        if (salt.size != 16 || iv.size != 12) fail(Kvkb1Error.INVALID_ENCODING)
        val aad = aad(c, kind, count)
        val key = derive(secret, salt, aad, kind, count)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            val ciphertext = cipher.doFinal(plaintext)
            val header = (aad.toString(Charsets.UTF_8).dropLast(1) + ",\"${Base64.getEncoder().encodeToString(salt)}\",\"${Base64.getEncoder().encodeToString(iv)}\"]").toByteArray(Charsets.UTF_8)
            return ByteBuffer.allocate(9 + header.size + ciphertext.size).put("KVKB1".toByteArray()).putInt(header.size).put(header).put(ciphertext).array()
        } finally { key.fill(0) }
    }
    private fun open(input: ByteArray, c: Kvkb1Context, secret: ByteArray, kind: String, digest: String?): ByteArray {
        context(c)
        if (input.size < 42 || input.size > MAX_PLAINTEXT_BYTES + 4096) fail(Kvkb1Error.CAPSULE_BOUNDS)
        val capsule = input.copyOf()
        try {
            val h = bound(parseKvkb1Capsule(capsule, MAX_PLAINTEXT_BYTES + 4096), c)
            if (h.kdfKind != kind) fail(Kvkb1Error.INVALID_KDF_PARAMETERS)
            if (digest != null && digest != capsuleSha256(capsule)) fail(Kvkb1Error.AUTHENTICATION_FAILED)
            val key = derive(secret, h.salt, h.aadBytes, kind, h.iterations)
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, h.iv))
                cipher.updateAAD(h.aadBytes)
                val plaintext = try { cipher.doFinal(capsule, h.ciphertextOffset, h.ciphertextLength) } catch (_: Exception) { fail(Kvkb1Error.AUTHENTICATION_FAILED) }
                if (plaintext.isEmpty() || plaintext.size > MAX_PLAINTEXT_BYTES) { plaintext.fill(0); fail(Kvkb1Error.CAPSULE_BOUNDS) }
                return plaintext
            } finally { key.fill(0) }
        } finally { capsule.fill(0) }
    }
}
