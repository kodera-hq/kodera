package io.kodera.android.client

import io.kodera.android.domain.IssuerVaultEntry
import io.kodera.android.domain.Kdv1SessionVaultCodec
import io.kodera.android.domain.MatrixSessionRecord
import io.kodera.android.domain.MatrixSessionRole
import io.kodera.android.domain.VaultAccount
import io.kodera.android.domain.VaultV2Failure
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Software stand-ins for the Android Keystore keys: one per issuer entry, and the legacy one. */
internal class VaultTestKeys {
    @Volatile var failDestroy = false
    @Volatile var failRead = false
    val legacy = Soft()
    private val issuers = HashMap<String, Soft>()

    inner class Soft : SessionKeys {
        @Volatile var key: SecretKey? = null
        override fun existing(): SecretKey? {
            if (failRead) throw GeneralSecurityException("keystore unavailable")
            return key
        }
        override fun getOrCreate(): SecretKey = existing() ?: generate().also { key = it }
        override fun destroy() {
            if (failDestroy) throw RuntimeException("keystore locked")
            key = null
        }
    }

    fun keys(name: String): Soft = synchronized(issuers) { issuers.getOrPut(name) { Soft() } }

    fun issuerKey(issuer: String): SecretKey? = keys(RustSessionVault.accountName(issuer)).key

    fun vault(root: File, clock: () -> Long = { NOW }): RustSessionVault = RustSessionVault(
        directory = File(root, "session/vault-v2"),
        issuerKeys = ::keys,
        legacyFile = File(root, "session/rust-vault.bin"),
        legacyKeys = legacy,
        clockMs = clock,
    )

    companion object {
        const val ISSUER = "https://id.kodera.test/realms/acme"
        const val SUBJECT = "01935800-0000-7000-8000-0000000000aa"
        const val NOW = 1_732_320_000_000L

        fun generate(): SecretKey = KeyGenerator.getInstance("AES").run { init(256); generateKey() }

        fun binding(
            organisationId: String,
            deviceId: String,
            slug: String = "acme",
            subject: String = SUBJECT,
            issuer: String = ISSUER,
        ): SessionVaultBinding {
            val server = "$slug.kodera.test"
            return SessionVaultBinding(issuer, VaultAccount(server, "@$subject:$server"), organisationId, deviceId)
        }

        /** A `PersistedMatrixSession` v1 payload as the transport writes it (Gson, HTML-escaping included). */
        fun persisted(
            binding: SessionVaultBinding,
            access: String,
            refresh: String? = "syr_$access",
            device: String = "DEV01",
        ): ByteArray = PersistedMatrixSession(
            homeserverOrigin = "https://matrix.${binding.account.serverName}",
            serverName = binding.account.serverName,
            userId = binding.account.userId,
            deviceId = device,
            accessToken = access,
            refreshToken = refresh,
        ).encodeVaultBytes()
    }
}

class RustSessionVaultTests {
    private val root: File = Files.createTempDirectory("kdv2-vault").toFile()
    private val orgA = "00000000-0000-4000-8000-00000000000a"
    private val orgB = "00000000-0000-4000-8000-00000000000b"
    private val device = "01935800-0000-7000-8000-000000000042"
    private val keys = VaultTestKeys()
    private val vault = keys.vault(root)
    private val legacyFile = File(root, "session/rust-vault.bin")
    private val entries = File(root, "session/vault-v2")

    @After fun cleanUp() { root.deleteRecursively() }

    private fun entryFile(issuer: String = VaultTestKeys.ISSUER) =
        File(entries, RustSessionVault.accountName(issuer) + RustSessionVault.ENTRY_SUFFIX)

    /** Writes the `KDV1` item an earlier version left for [binding]'s workspace and local device. */
    private fun writeLegacy(binding: SessionVaultBinding, payload: ByteArray): SecretKey {
        val key = VaultTestKeys.generate()
        keys.legacy.key = key
        legacyFile.parentFile.mkdirs()
        legacyFile.writeBytes(Kdv1SessionVaultCodec.sealWithSecretKey(binding.organisationId, binding.deviceId, key, plaintext = payload))
        return key
    }

    @Test fun matchingLegacySessionMigratesOnceAndReopensIdempotently() {
        val binding = VaultTestKeys.binding(orgA, device)
        // Gson writes `=` as =; the record keeps the token byte for byte.
        val legacyKey = writeLegacy(binding, VaultTestKeys.persisted(binding, "syt_legacy==", refresh = "syr_legacy="))

        val slot = checkNotNull(vault.open(binding))
        val record = checkNotNull(slot.session)
        assertEquals("syt_legacy==", record.accessToken)
        assertEquals("syr_legacy=", record.refreshToken)
        assertEquals("DEV01", record.deviceId)
        assertEquals("https://matrix.acme.kodera.test", record.homeserverOrigin)
        assertEquals(MatrixSessionRole.APP, record.role)
        assertEquals(VaultTestKeys.NOW, record.issuedAtMs)
        assertTrue(record.pusherIds.isEmpty())
        assertEquals(22, slot.installationId.length)
        // Committed, then retired: the legacy ciphertext and its key are gone.
        assertFalse(legacyFile.exists())
        assertNull(keys.legacy.key)
        assertNotNull(legacyKey)

        val committed = entryFile().readBytes()
        val entry = IssuerVaultEntry.fromCanonicalJson(committed)
        assertEquals(listOf(binding.account), entry.accounts)
        assertEquals(slot.installationId, entry.installationId)
        // A second open neither migrates again nor rewrites the entry.
        val again = checkNotNull(vault.open(binding))
        assertEquals(slot.installationId, again.installationId)
        assertArrayEquals(record.toCanonicalJson(), checkNotNull(again.session).toCanonicalJson())
        assertArrayEquals(committed, entryFile().readBytes())
    }

    @Test fun legacySessionOfAnotherWorkspaceOrAccountStaysUntilItsOwnWorkspaceOpens() {
        val owner = VaultTestKeys.binding(orgA, device)
        val legacyKey = writeLegacy(owner, VaultTestKeys.persisted(owner, "syt_owner"))
        val legacyBytes = legacyFile.readBytes()
        val otherWorkspace = VaultTestKeys.binding(orgB, device, slug = "beta")
        val otherAccount = VaultTestKeys.binding(orgA, device, subject = "01935800-0000-7000-8000-0000000000bb")
        val otherDevice = VaultTestKeys.binding(orgA, "01935800-0000-7000-8000-000000000099")

        // KDV1 binds the organisation and local device, and its payload names the Matrix account; the
        // organisation alone determines the issuer, so these are every way a binding can differ.
        for (binding in listOf(otherWorkspace, otherAccount, otherDevice)) {
            val slot = checkNotNull(vault.open(binding))
            assertNull(slot.session)
            assertArrayEquals(legacyBytes, legacyFile.readBytes())
            assertEquals(legacyKey, keys.legacy.key)
        }
        // The other workspace keeps working: it signs in and seals its own session.
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(otherWorkspace, "syt_beta"), otherWorkspace) { true })
        assertArrayEquals(legacyBytes, legacyFile.readBytes())

        val migrated = checkNotNull(vault.open(owner))
        assertEquals("syt_owner", migrated.session?.accessToken)
        assertFalse(legacyFile.exists())
        // Both workspaces of the issuer share its entry and its installation ID.
        assertEquals("syt_beta", vault.open(otherWorkspace)?.session?.accessToken)
        assertEquals(migrated.installationId, vault.open(otherWorkspace)?.installationId)
        assertEquals(2, IssuerVaultEntry.fromCanonicalJson(entryFile().readBytes()).accounts.size)
    }

    @Test fun unreadableLegacyItemNeverBlocksAndStaysInPlace() {
        val binding = VaultTestKeys.binding(orgA, device)
        writeLegacy(binding, VaultTestKeys.persisted(binding, "syt_x"))
        legacyFile.writeBytes("KDV1 corrupted".toByteArray())
        assertNull(checkNotNull(vault.open(binding)).session)
        assertTrue(legacyFile.exists())
        assertNotNull(keys.legacy.key)
        // Without its key, the legacy item cannot be read either; it waits.
        writeLegacy(binding, VaultTestKeys.persisted(binding, "syt_y"))
        keys.legacy.key = null
        assertNull(checkNotNull(vault.open(binding)).session)
        assertTrue(legacyFile.exists())
    }

    @Test fun failedCommitKeepsTheLegacyItemReadableAndARetryMigrates() {
        val binding = VaultTestKeys.binding(orgA, device)
        val payload = VaultTestKeys.persisted(binding, "syt_retry")
        val legacyKey = writeLegacy(binding, payload)
        // The entry directory cannot be created: the commit fails, so nothing is retired.
        entries.parentFile.mkdirs()
        entries.writeText("not a directory")
        assertThrows(TokenStoreException::class.java) { vault.open(binding) }
        assertArrayEquals(payload, Kdv1SessionVaultCodec.openWithSecretKey(orgA, device, legacyKey, legacyFile.readBytes()))
        assertEquals(legacyKey, keys.legacy.key)

        entries.delete()
        assertEquals("syt_retry", vault.open(binding)?.session?.accessToken)
        assertFalse(legacyFile.exists())
    }

    @Test fun interruptedRetirementRetiresOnlyAnAuthenticatedDuplicate() {
        val binding = VaultTestKeys.binding(orgA, device)
        val payload = VaultTestKeys.persisted(binding, "syt_dup")
        val legacyKey = writeLegacy(binding, payload)
        val legacyBytes = legacyFile.readBytes()
        val first = checkNotNull(vault.open(binding))
        val committed = entryFile().readBytes()

        // The deletion was interrupted: the same legacy item is still there on the next open.
        legacyFile.writeBytes(legacyBytes)
        keys.legacy.key = legacyKey
        val retry = checkNotNull(vault.open(binding))
        assertFalse(legacyFile.exists())
        assertArrayEquals(committed, entryFile().readBytes())
        assertEquals(first.installationId, retry.installationId)

        // A legacy item that no longer matches the slot (the session was refreshed since) is never retired
        // by this path, and never overwrites the slot.
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_rotated"), binding) { true })
        legacyFile.writeBytes(legacyBytes)
        keys.legacy.key = legacyKey
        assertEquals("syt_rotated", vault.open(binding)?.session?.accessToken)
        assertTrue(legacyFile.exists())
    }

    @Test fun storageAndKeystoreErrorsFailClosed() {
        val binding = VaultTestKeys.binding(orgA, device)
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_io"), binding) { true })
        val good = entryFile().readBytes()

        entryFile().writeText("{\"issuer\":")
        assertThrows(TokenStoreException::class.java) { vault.open(binding) }
        assertThrows(TokenStoreException::class.java) {
            vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_overwrite"), binding) { true }
        }
        assertEquals("{\"issuer\":", entryFile().readText())

        entryFile().writeBytes(good)
        keys.failRead = true
        assertThrows(TokenStoreException::class.java) { vault.open(binding) }
        keys.failRead = false

        // An entry filed under another issuer's name is refused, not adopted.
        val other = "https://id.other.test/realms/acme"
        File(entries, RustSessionVault.accountName(other) + RustSessionVault.ENTRY_SUFFIX).writeBytes(good)
        assertThrows(TokenStoreException::class.java) { vault.open(VaultTestKeys.binding(orgA, device, issuer = other)) }

        assertEquals("syt_io", vault.open(binding)?.session?.accessToken)
    }

    @Test fun unreadableSlotIsReplacedByAFreshSignInWithoutTouchingTheRest() {
        val alice = VaultTestKeys.binding(orgA, device)
        val beta = VaultTestKeys.binding(orgB, device, slug = "beta")
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(alice, "syt_alice"), alice) { true })
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(beta, "syt_beta"), beta) { true })
        val installationId = checkNotNull(vault.open(alice)).installationId

        // Swap Alice's blob for Beta's: still a well-formed KDV2 frame, but bound to another account.
        val entry = IssuerVaultEntry.fromCanonicalJson(entryFile().readBytes())
        entry.insertSealed(alice.account, checkNotNull(entry.sealedSession(beta.account)))
        entryFile().writeBytes(entry.toCanonicalBytes())
        val unreadable = checkNotNull(vault.open(alice))
        assertNull(unreadable.session)
        assertEquals(installationId, unreadable.installationId)

        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(alice, "syt_fresh", device = "DEV02"), alice) { true })
        assertEquals("syt_fresh", vault.open(alice)?.session?.accessToken)
        assertEquals("syt_beta", vault.open(beta)?.session?.accessToken)
        assertEquals(installationId, vault.open(beta)?.installationId)

        // A lost entry key makes every slot unreadable; a fresh sign-in starts over under a new key.
        keys.keys(RustSessionVault.accountName(alice.issuer)).key = null
        assertNull(checkNotNull(vault.open(alice)).session)
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(alice, "syt_rekeyed"), alice) { true })
        assertEquals("syt_rekeyed", vault.open(alice)?.session?.accessToken)
        assertEquals(installationId, vault.open(alice)?.installationId)
    }

    @Test fun refreshOnTheSameDeviceKeepsIssueTimeAndPushers() {
        val binding = VaultTestKeys.binding(orgA, device)
        var clock = VaultTestKeys.NOW
        val timed = keys.vault(root) { clock }
        checkNotNull(timed.open(binding))
        // A session registered with pushers (as a later slice records them).
        val key = checkNotNull(keys.issuerKey(binding.issuer))
        val entry = IssuerVaultEntry.fromCanonicalJson(entryFile().readBytes())
        entry.sealSession(binding.account, key, MatrixSessionRecord(MatrixSessionRole.APP, "https://matrix.acme.kodera.test",
            "DEV01", "syt_old", "syr_old", listOf("pusher-b", "pusher-a"), 1_000L))
        entryFile().writeBytes(entry.toCanonicalBytes())

        clock += 60_000
        assertTrue(timed.sealIfActive(VaultTestKeys.persisted(binding, "syt_new"), binding) { true })
        val refreshed = checkNotNull(timed.open(binding)?.session)
        assertEquals("syt_new", refreshed.accessToken)
        assertEquals("syr_syt_new", refreshed.refreshToken)
        assertEquals(1_000L, refreshed.issuedAtMs)
        assertEquals(listOf("pusher-a", "pusher-b"), refreshed.pusherIds)

        // A new Matrix device is a new session: fresh issue time, no pushers.
        assertTrue(timed.sealIfActive(VaultTestKeys.persisted(binding, "syt_other", device = "DEV02"), binding) { true })
        val replaced = checkNotNull(timed.open(binding)?.session)
        assertEquals(clock, replaced.issuedAtMs)
        assertTrue(replaced.pusherIds.isEmpty())
    }

    @Test fun inactiveFenceOrForeignPayloadWritesNothing() {
        val binding = VaultTestKeys.binding(orgA, device)
        assertFalse(vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_late"), binding) { false })
        assertNull(vault.open(binding) { false })
        assertFalse(entries.exists())
        val other = VaultTestKeys.binding(orgB, device, slug = "beta")
        assertThrows(VaultV2Failure::class.java) {
            vault.sealIfActive(VaultTestKeys.persisted(other, "syt_other"), binding) { true }
        }
        assertFalse(entries.exists())
    }

    @Test fun issuersHaveTheirOwnEntryInstallationIdAndKeyAndWipeOneAtATime() {
        val a = VaultTestKeys.binding(orgA, device)
        val other = "https://id.other.test/realms/acme"
        val b = VaultTestKeys.binding(orgA, device, issuer = other)
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(a, "syt_a"), a) { true })
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(b, "syt_b"), b) { true })
        val idA = checkNotNull(vault.open(a)).installationId
        val idB = checkNotNull(vault.open(b)).installationId
        assertNotEquals(idA, idB)
        assertNotEquals(keys.issuerKey(a.issuer), keys.issuerKey(b.issuer))
        writeLegacy(VaultTestKeys.binding(orgB, device, slug = "beta"), VaultTestKeys.persisted(VaultTestKeys.binding(orgB, device, slug = "beta"), "syt_l"))

        vault.retireAndWipe(a.issuer)
        assertFalse(entryFile().exists())
        assertNull(keys.issuerKey(a.issuer))
        assertFalse(legacyFile.exists())
        assertEquals("syt_b", vault.open(b)?.session?.accessToken)
        assertEquals(idB, vault.open(b)?.installationId)
        // The issuer starts over with a new installation ID.
        assertNotEquals(idA, checkNotNull(vault.open(a)).installationId)

        vault.retireAndWipe()
        assertTrue(entries.list().isNullOrEmpty())
        assertNull(keys.issuerKey(b.issuer))
    }
}
