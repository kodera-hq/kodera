package io.kodera.android.domain

import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class Kvkb1Tests {
    private val org = "01950000-0000-7000-8000-0000000000a1"
    private val account = "01950000-0000-7000-8000-0000000000b1"
    private fun context(epoch: Long = 1) = Kvkb1Context(org, account, epoch)
    private val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .first { File(it, "packages/kodera-rs/vectors/kvkb1-v1.json").isFile }
    private fun fixtures() = File(root, "apps/android/domain/src/test/resources/kvkb1-web-v1.tsv")
        .readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('\t') }
    private fun hex(value: String) = KoderaMobileFfiBridge.decodeHex(value)
    private fun frame(header: ByteArray, ciphertext: ByteArray = ByteArray(17) { 0xaa.toByte() }): ByteArray =
        ByteBuffer.allocate(9 + header.size + ciphertext.size).put("KVKB1".toByteArray()).putInt(header.size).put(header).put(ciphertext).array()
    private fun rewrite(capsule: ByteArray, transform: (String) -> String): ByteArray {
        val h = Kvkb1.parseKvkb1Capsule(capsule)
        return frame(transform(capsule.copyOfRange(9, h.ciphertextOffset).toString(Charsets.UTF_8)).toByteArray(Charsets.UTF_8), capsule.copyOfRange(h.ciphertextOffset, capsule.size))
    }

    @Test fun everyAuthoritativeRelayVector() {
        val corpus = File(root, "packages/kodera-rs/vectors/kvkb1-v1.json").readText()
        // Fixture-only extraction of the flat corpus records; never used to parse capsules.
        val records = Regex("\\{[^{}]*}").findAll(corpus).toList()
        assertEquals(11, records.size)
        for ((index, record) in records.withIndex()) {
            fun string(name: String): String = Regex("\"$name\": \"((?:\\\\.|[^\"\\\\])*)\"")
                .find(record.value)!!.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\")
            fun number(name: String) = Regex("\"$name\": ([0-9]+)").find(record.value)!!.groupValues[1].toLong()
            val name = string("name")
            val capsule = Base64.getDecoder().decode(string("capsuleBase64"))
            val c = Kvkb1Context(string("organisationId"), string("accountId"), number("backupEpoch"))
            if (index < 2) {
                val h = Kvkb1.validateRelayKvkb1Capsule(capsule, c)
                assertEquals(name, string("aadJson"), h.aadBytes.toString(Charsets.UTF_8))
                assertEquals(name, string("kdfKind"), h.kdfKind)
                assertEquals(name, number("iterations"), h.iterations.toLong())
                assertEquals(name, string("capsuleSha256"), Kvkb1.capsuleSha256(capsule))
            } else assertThrows(name, Kvkb1Failure::class.java) { Kvkb1.validateRelayKvkb1Capsule(capsule, c) }
        }
    }

    @Test fun webCryptoGoldenVectorsOpenAndSealByteForByte() {
        assertEquals(File(root, "apps/ios/fixtures/kvkb1-web-v1.tsv").readText(), File(root, "apps/android/domain/src/test/resources/kvkb1-web-v1.tsv").readText())
        for (f in fixtures()) {
            val secret = hex(f[4]); val plaintext = hex(f[5]); val capsule = Base64.getDecoder().decode(f[6])
            val c = context(f[3].toLong())
            assertArrayEquals(f[0], capsule, Kvkb1.seal(plaintext, c, secret, f[1], f[2].toInt(), ByteArray(16) { it.toByte() }, ByteArray(12) { (it + 16).toByte() }))
            assertEquals(f[7], Kvkb1.capsuleSha256(capsule))
            val opened = if (f[1] == "recovery-key") {
                assertEquals(f[8], Kvkb1.formatRecoveryKey(secret))
                assertArrayEquals(secret, Kvkb1.parseRecoveryKey(f[8].uppercase()))
                assertThrows(Kvkb1Failure::class.java) { Kvkb1.parseRecoveryKey(f[8].dropLast(1) + "0") }
                Kvkb1.openKvkb1WithRecoveryKey(capsule, c, secret, f[7])
            } else Kvkb1.openKvkb1WithPassphrase(capsule, c, secret.toString(Charsets.UTF_8), f[7])
            assertArrayEquals(f[0], plaintext, opened)
        }
    }

    @Test fun wrongCredentialsBindingsDigestAndEveryRecoveryFrameByteFailClosed() {
        val f = fixtures().first(); val capsule = Base64.getDecoder().decode(f[6]); val secret = hex(f[4])
        assertThrows(Kvkb1Failure::class.java) { Kvkb1.openKvkb1WithRecoveryKey(capsule, context(), ByteArray(32) { 0xff.toByte() }) }
        assertThrows(Kvkb1Failure::class.java) { Kvkb1.openKvkb1WithRecoveryKey(capsule, context(), secret, "0".repeat(64)) }
        for (c in listOf(Kvkb1Context(account, account, 1), Kvkb1Context(org, org, 1), context(2))) {
            assertThrows(Kvkb1Failure::class.java) { Kvkb1.openKvkb1WithRecoveryKey(capsule, c, secret) }
        }
        for (index in capsule.indices) {
            val mutated = capsule.copyOf(); mutated[index] = (mutated[index].toInt() xor 1).toByte()
            assertThrows("byte $index", Kvkb1Failure::class.java) { Kvkb1.openKvkb1WithRecoveryKey(mutated, context(), secret) }
        }
        val tampered = rewrite(capsule) { it.replace("\",1,\"recovery-key", "\",2,\"recovery-key") }
        assertThrows(Kvkb1Failure::class.java) { Kvkb1.openKvkb1WithRecoveryKey(tampered, context(2), secret) }
        val pass = fixtures().first { it[0] == "passphrase" }; val passCapsule = Base64.getDecoder().decode(pass[6])
        assertThrows(Kvkb1Failure::class.java) { Kvkb1.openKvkb1WithPassphrase(passCapsule, context(2), "Wrong public passphrase") }
        assertThrows(Kvkb1Failure::class.java) { Kvkb1.openKvkb1WithRecoveryKey(passCapsule, context(2), secret) }
    }

    @Test fun structuralBoundsAndCanonicalRefusals() {
        val capsule = Base64.getDecoder().decode(fixtures().first()[6]); val h = Kvkb1.parseKvkb1Capsule(capsule)
        val header = capsule.copyOfRange(9, h.ciphertextOffset).toString(Charsets.UTF_8)
        val maximumEpoch = rewrite(capsule) { it.replace("\",1,\"recovery-key", "\",9007199254740991,\"recovery-key") }
        assertEquals(Kvkb1.MAX_EPOCH, Kvkb1.validateRelayKvkb1Capsule(maximumEpoch, context(Kvkb1.MAX_EPOCH)).context.backupEpoch)
        val malformed = listOf(
            header.replace("[\"", "[ \""),
            header.replace("\",1,\"recovery-key", "\",01,\"recovery-key"),
            header.replace("\",1,\"recovery-key", "\",1.0,\"recovery-key"),
            header.replace("\",1,\"recovery-key", "\",0,\"recovery-key"),
            header.replace("\",1,\"recovery-key", "\",9007199254740992,\"recovery-key"),
            header.replace("recovery-key\",0", "passphrase\",599999"),
            header.replace("recovery-key\",0", "passphrase\",2000001"),
            header.replace("recovery-key", "unknown"),
            header.replace(org, "\\u0030" + org.drop(1)),
            header.replace(org, " $org"),
            header.replace(org, "a".repeat(257)),
            header.replace("AAECAwQFBgcICQoLDA0ODw==", "AAECAwQFBgcICQoLDA0ODx=="),
            header.replace("EBESExQVFhcYGRob", "EBESExQVFhcYGRo="),
            header + "\n", header.dropLast(1) + ",null]",
        )
        for (value in malformed) assertThrows(value, Kvkb1Failure::class.java) { Kvkb1.parseKvkb1Capsule(frame(value.toByteArray())) }
        for (size in listOf(0, 1, 41, h.ciphertextOffset - 1, h.ciphertextOffset, h.ciphertextOffset + 16)) {
            assertThrows(Kvkb1Failure::class.java) { Kvkb1.parseKvkb1Capsule(capsule.copyOf(size)) }
        }
        for (size in listOf(0, 2049, -1)) {
            val mutated = capsule.copyOf(); ByteBuffer.wrap(mutated, 5, 4).putInt(size)
            assertThrows(Kvkb1Failure::class.java) { Kvkb1.parseKvkb1Capsule(mutated) }
        }
        assertThrows(Kvkb1Failure::class.java) { Kvkb1.parseKvkb1Capsule(capsule, capsule.size - 1) }
        assertThrows(Kvkb1Failure::class.java) { Kvkb1.validateRelayKvkb1Capsule(ByteArray(262_145), context()) }
        for (id in listOf("", org.uppercase(), "00000000-0000-0000-0000-000000000000", "not-a-uuid")) {
            assertThrows(Kvkb1Failure::class.java) { Kvkb1.validateRelayKvkb1Capsule(capsule, Kvkb1Context(id, account, 1)) }
        }
        val invalidUtf8 = header.toByteArray(); invalidUtf8[2] = 0xff.toByte()
        assertThrows(Kvkb1Failure::class.java) { Kvkb1.parseKvkb1Capsule(frame(invalidUtf8)) }
        val bomHeader = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + header.toByteArray(Charsets.UTF_8)
        assertEquals(Kvkb1Error.INVALID_HEADER,
            assertThrows(Kvkb1Failure::class.java) { Kvkb1.parseKvkb1Capsule(frame(bomHeader)) }.reason)
        val generic = rewrite(capsule) { it.replace(org, "tenant,example") }
        assertEquals("tenant,example", Kvkb1.parseKvkb1Capsule(generic).context.organisationId)
        assertThrows(Kvkb1Failure::class.java) { Kvkb1.validateRelayKvkb1Capsule(generic, context()) }
    }

    @Test fun productionRandomnessRoundTripsAndInputBounds() {
        val secret = ByteArray(32) { it.toByte() }; val plaintext = "public vault bytes".toByteArray()
        val a = Kvkb1.sealKvkb1WithRecoveryKey(plaintext, context(), secret)
        val b = Kvkb1.sealKvkb1WithRecoveryKey(plaintext, context(), secret)
        assertFalse(a.contentEquals(b))
        assertArrayEquals(plaintext, Kvkb1.openKvkb1WithRecoveryKey(a, context(), secret))
        val passphrase = "Public roundtrip passphrase"
        val p = Kvkb1.sealKvkb1WithPassphrase(plaintext, context(), passphrase)
        assertArrayEquals(plaintext, Kvkb1.openKvkb1WithPassphrase(p, context(), passphrase))
        assertArrayEquals(ByteArray(32) { it.toByte() }, secret)
        for (value in listOf(byteArrayOf(), ByteArray(Kvkb1.MAX_PLAINTEXT_BYTES + 1))) {
            assertThrows(Kvkb1Failure::class.java) { Kvkb1.sealKvkb1WithRecoveryKey(value, context(), secret) }
        }
        assertThrows(Kvkb1Failure::class.java) { Kvkb1.sealKvkb1WithRecoveryKey(plaintext, context(), ByteArray(31)) }
        for (count in listOf(0, 599_999, 2_000_001)) {
            assertThrows(Kvkb1Failure::class.java) { Kvkb1.sealKvkb1WithPassphrase(plaintext, context(), passphrase, count) }
        }
        for (value in listOf("short", "x".repeat(1025))) {
            assertThrows(Kvkb1Failure::class.java) { Kvkb1.sealKvkb1WithPassphrase(plaintext, context(), value) }
        }
    }

    @Test fun mobileSealingClampsToUInt32WhileRestoreAcceptsUpToMaxSafeInteger() {
        val secret = ByteArray(32) { (it + 3).toByte() }
        val plaintext = "mobile-vs-web-epoch".toByteArray()
        val maxMobile = Kvkb1.MAX_MOBILE_SEAL_EPOCH
        assertEquals(0xFFFF_FFFFL, maxMobile)

        val mobileSealed = Kvkb1.sealKvkb1WithRecoveryKey(plaintext, context(maxMobile), secret)
        assertArrayEquals(plaintext, Kvkb1.openKvkb1WithRecoveryKey(mobileSealed, context(maxMobile), secret))

        val overflowContext = context(maxMobile + 1L)
        assertEquals(
            Kvkb1Error.INVALID_EPOCH,
            assertThrows(Kvkb1Failure::class.java) {
                Kvkb1.sealKvkb1WithRecoveryKey(plaintext, overflowContext, secret)
            }.reason,
        )
        assertEquals(
            Kvkb1Error.INVALID_EPOCH,
            assertThrows(Kvkb1Failure::class.java) {
                Kvkb1.sealKvkb1WithPassphrase(plaintext, overflowContext, "Valid long passphrase 123")
            }.reason,
        )
        assertEquals(
            Kvkb1Error.INVALID_EPOCH,
            assertThrows(Kvkb1Failure::class.java) {
                Kvkb1.sealKvkb1WithDerivedSecret(
                    plaintext, overflowContext, secret, Kvkb1.KDF_KIND_RECOVERY_KEY, 0, Kvkb1.generateSalt()
                )
            }.reason,
        )

        // Restore accepts Web-sealed capsules up to 2^53 - 1 (MAX_EPOCH).
        val webMaxContext = context(Kvkb1.MAX_EPOCH)
        val webCapsule = Kvkb1.seal(
            plaintext,
            webMaxContext,
            secret,
            Kvkb1.KDF_KIND_RECOVERY_KEY,
            0,
            ByteArray(16) { it.toByte() },
            ByteArray(12) { (it + 16).toByte() },
            maxEpoch = Kvkb1.MAX_EPOCH,
        )
        assertArrayEquals(plaintext, Kvkb1.openKvkb1WithRecoveryKey(webCapsule, webMaxContext, secret))
        assertArrayEquals(
            plaintext,
            Kvkb1.openKvkb1WithDerivedSecret(webCapsule, webMaxContext, secret, Kvkb1.KDF_KIND_RECOVERY_KEY),
        )
    }

    @Test fun kdfKindMismatchAndAuthFailureAreDistinctTypedErrors() {
        val secret = ByteArray(32) { (it + 5).toByte() }
        val plaintext = "kdf-mismatch-check".toByteArray()
        val recoveryCapsule = Kvkb1.sealKvkb1WithRecoveryKey(plaintext, context(1), secret)
        val passCapsule = Kvkb1.sealKvkb1WithPassphrase(plaintext, context(2), "Distinct passphrase 2026")

        assertEquals(
            Kvkb1Error.KDF_KIND_MISMATCH,
            assertThrows(Kvkb1Failure::class.java) {
                Kvkb1.openKvkb1WithPassphrase(recoveryCapsule, context(1), "Distinct passphrase 2026")
            }.reason,
        )
        assertEquals(
            Kvkb1Error.KDF_KIND_MISMATCH,
            assertThrows(Kvkb1Failure::class.java) {
                Kvkb1.openKvkb1WithRecoveryKey(passCapsule, context(2), secret)
            }.reason,
        )
        assertEquals(
            Kvkb1Error.KDF_KIND_MISMATCH,
            assertThrows(Kvkb1Failure::class.java) {
                Kvkb1.openKvkb1WithDerivedSecret(passCapsule, context(2), secret, Kvkb1.KDF_KIND_RECOVERY_KEY)
            }.reason,
        )
        assertEquals(
            Kvkb1Error.AUTHENTICATION_FAILED,
            assertThrows(Kvkb1Failure::class.java) {
                Kvkb1.openKvkb1WithRecoveryKey(recoveryCapsule, context(1), ByteArray(32) { 0x99.toByte() })
            }.reason,
        )
        assertEquals(
            Kvkb1Error.AUTHENTICATION_FAILED,
            assertThrows(Kvkb1Failure::class.java) {
                Kvkb1.openKvkb1WithPassphrase(passCapsule, context(2), "Wrong distinct passphrase")
            }.reason,
        )
    }
}
