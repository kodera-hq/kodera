package io.kodera.android.confidential.vault

import java.util.Arrays
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** RFC 2898, one SHA-512 block truncated to 32 bytes, using Web-compatible UTF-8. */
object ConfidentialPbkdf2 {
    fun derive(passphrase: String, salt: ByteArray, iterations: Int, derivedKeyLength: Int = 32): ConfidentialSecretBytes {
        valid(iterations in 600_000..2_000_000 && salt.size in 16..64 && derivedKeyLength == 32)
        // Bound before allocating UTF-8 (each UTF-16 code unit produces at least one byte).
        capacity(passphrase.length <= 4_096)
        val password = passphrase.toByteArray(Charsets.UTF_8)
        val first = ByteArray(salt.size + 4)
        val u = ByteArray(64)
        val result = ByteArray(64)
        val derived = ByteArray(32)
        try {
            valid(password.isNotEmpty())
            capacity(password.size <= 4_096)
            // Reject unpaired UTF-16 surrogates rather than silently replacing them.
            var offset = 0
            while (offset < passphrase.length) {
                val char = passphrase[offset]
                if (char.isHighSurrogate()) {
                    valid(offset + 1 < passphrase.length && passphrase[offset + 1].isLowSurrogate())
                    offset += 2
                } else { valid(!char.isLowSurrogate()); offset++ }
            }
            val mac = Mac.getInstance("HmacSHA512")
            mac.init(SecretKeySpec(password, "HmacSHA512"))
            salt.copyInto(first)
            first[first.lastIndex] = 1
            mac.update(first)
            mac.doFinal(u, 0)
            u.copyInto(result)
            repeat(iterations - 1) {
                mac.update(u)
                mac.doFinal(u, 0)
                for (i in result.indices) result[i] = (result[i].toInt() xor u[i].toInt()).toByte()
            }
            result.copyInto(derived, endIndex = 32)
            return ConfidentialSecretBytes(derived)
        } catch (_: java.security.GeneralSecurityException) {
            refuse(ConfidentialVaultError.HostCipherUnavailable)
        } finally {
            listOf(password, first, u, result, derived).forEach { Arrays.fill(it, 0.toByte()) }
        }
    }
}
