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
        /** This key alone refuses destruction. */
        @Volatile var refuseDestroy = false
        override fun existing(): SecretKey? {
            if (failRead) throw GeneralSecurityException("keystore unavailable")
            return key
        }
        override fun getOrCreate(): SecretKey = existing() ?: generate().also { key = it }
        override fun destroy() {
            if (failDestroy || refuseDestroy) throw RuntimeException("keystore locked")
            key = null
        }
    }

    fun keys(name: String): Soft = synchronized(issuers) { issuers.getOrPut(name) { Soft() } }

    fun issuerKey(issuer: String): SecretKey? = keys(RustSessionVault.accountName(issuer)).key

    fun vault(root: File, clock: () -> Long = { NOW }, sync: (File) -> Unit = RustSessionVault::fsync): RustSessionVault =
        RustSessionVault(
            directory = File(root, "session/vault-v2"),
            issuerKeys = ::keys,
            legacyFile = File(root, "session/rust-vault.bin"),
            legacyKeys = legacy,
            clockMs = clock,
            sync = sync,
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

/**
 * A Keystore key handle whose provider fails, as the Android Keystore can, while the stored bytes are
 * intact. [mode] picks where: building the cipher (the key's material cannot be obtained), or inside the
 * operation, where the Keystore reports `ProviderException` or `IllegalBlockSizeException`.
 */
internal class FailingKeystoreKey(val real: SecretKey, val mode: Mode) : SecretKey {
    enum class Mode { INIT_PROVIDER_EXCEPTION, INIT_INVALID_KEY, OPERATION_PROVIDER_EXCEPTION, OPERATION_BLOCK_SIZE }
    override fun getAlgorithm(): String = "AES"
    /** Not "RAW": the platform's AES provider declines the key, so [FailingCipherProvider] is chosen. */
    override fun getFormat(): String = "FAILING-KEYSTORE"
    override fun getEncoded(): ByteArray = when (mode) {
        Mode.INIT_PROVIDER_EXCEPTION -> throw java.security.ProviderException("keystore busy")
        Mode.INIT_INVALID_KEY -> ByteArray(7)
        else -> real.encoded
    }
}

/** Serves `AES/GCM/NoPadding` for [FailingKeystoreKey] only; every other key goes to the platform provider. */
internal object FailingCipherProvider : java.security.Provider("KoderaFailingKeystoreTest", "1.0", "test only") {
    private fun readResolve(): Any = FailingCipherProvider
    init {
        putService(Service(this, "Cipher", "AES/GCM/NoPadding", Spi::class.java.name, null,
            mapOf("SupportedKeyClasses" to FailingKeystoreKey::class.java.name)))
    }

    class Spi : javax.crypto.CipherSpi() {
        private var key: FailingKeystoreKey? = null
        override fun engineSetMode(mode: String?) {}
        override fun engineSetPadding(padding: String?) {}
        override fun engineGetBlockSize(): Int = 16
        override fun engineGetOutputSize(inputLen: Int): Int = inputLen + 16
        override fun engineGetIV(): ByteArray = ByteArray(12)
        override fun engineGetParameters(): java.security.AlgorithmParameters? = null
        override fun engineInit(opmode: Int, key: java.security.Key?, random: java.security.SecureRandom?) = bind(key)
        override fun engineInit(opmode: Int, key: java.security.Key?, params: java.security.spec.AlgorithmParameterSpec?,
            random: java.security.SecureRandom?) = bind(key)
        override fun engineInit(opmode: Int, key: java.security.Key?, params: java.security.AlgorithmParameters?,
            random: java.security.SecureRandom?) = bind(key)
        private fun bind(key: java.security.Key?) {
            val failing = key as? FailingKeystoreKey ?: throw java.security.InvalidKeyException("not a test key")
            if (failing.getEncoded().size != 32) throw java.security.InvalidKeyException("key unusable")
            this.key = failing
        }
        override fun engineUpdateAAD(src: ByteArray?, offset: Int, len: Int) {}
        override fun engineUpdate(input: ByteArray?, inputOffset: Int, inputLen: Int): ByteArray = ByteArray(0)
        override fun engineUpdate(input: ByteArray?, inputOffset: Int, inputLen: Int, output: ByteArray?, outputOffset: Int): Int = 0
        override fun engineDoFinal(input: ByteArray?, inputOffset: Int, inputLen: Int): ByteArray = fail()
        override fun engineDoFinal(input: ByteArray?, inputOffset: Int, inputLen: Int, output: ByteArray?, outputOffset: Int): Int = fail()
        private fun fail(): Nothing = when (key?.mode) {
            FailingKeystoreKey.Mode.OPERATION_BLOCK_SIZE -> throw javax.crypto.IllegalBlockSizeException("keystore operation failed")
            else -> throw java.security.ProviderException("keystore operation failed")
        }
    }

    /** Installs the provider for [block] only. */
    fun <T> installed(block: () -> T): T {
        java.security.Security.insertProviderAt(this, 1)
        try { return block() } finally { java.security.Security.removeProvider(name) }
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
        val timed = keys.vault(root, clock = { clock })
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

        vault.retireAndWipe(a.issuer, listOf(orgA), device)
        assertFalse(entryFile().exists())
        assertNull(keys.issuerKey(a.issuer))
        // The legacy item is another workspace's: an issuer-scoped wipe leaves it for that workspace.
        assertTrue(legacyFile.exists())
        assertNotNull(keys.legacy.key)
        assertEquals("syt_b", vault.open(b)?.session?.accessToken)
        assertEquals(idB, vault.open(b)?.installationId)
        // The issuer starts over with a new installation ID.
        assertNotEquals(idA, checkNotNull(vault.open(a)).installationId)

        vault.retireAndWipe()
        assertTrue(entries.list().isNullOrEmpty())
        assertNull(keys.issuerKey(b.issuer))
        // A global wipe (the issuer is unknown) takes the legacy item whoever it belongs to.
        assertFalse(legacyFile.exists())
        assertNull(keys.legacy.key)
        assertFalse(vault.holdsLegacyItem())
    }

    private fun tombstone(issuer: String = VaultTestKeys.ISSUER) =
        File(entries, RustSessionVault.accountName(issuer) + RustSessionVault.KEY_TOMBSTONE_SUFFIX)

    private val legacyTombstone get() = File(entries, RustSessionVault.LEGACY_KEY_TOMBSTONE)

    /**
     * A Keystore or provider failure is not a corrupt slot: open and seal fail closed with
     * [TokenStoreException], nothing is overwritten, and once the provider recovers the original session
     * opens intact. Only a failed GCM tag reads as an absent session.
     */
    @Test fun keystoreAndProviderFailuresFailClosedAndRecoveryRestoresTheIntactSession() {
        val binding = VaultTestKeys.binding(orgA, device)
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_intact"), binding) { true })
        val installationId = checkNotNull(vault.open(binding)).installationId
        val committed = entryFile().readBytes()
        val slot = keys.keys(RustSessionVault.accountName(binding.issuer))
        val real = checkNotNull(slot.key)

        fun assertFailsClosedThenRecovers(what: String) {
            assertThrows(what, TokenStoreException::class.java) { vault.open(binding) }
            assertThrows(what, TokenStoreException::class.java) {
                vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_overwrite", device = "DEV09"), binding) { true }
            }
            assertArrayEquals(what, committed, entryFile().readBytes())
            slot.key = real
            keys.failRead = false
            val recovered = checkNotNull(vault.open(binding))
            assertEquals(what, "syt_intact", recovered.session?.accessToken)
            assertEquals(what, installationId, recovered.installationId)
        }

        // Key lookup fails.
        keys.failRead = true
        assertFailsClosedThenRecovers("key lookup")
        FailingCipherProvider.installed {
            for (mode in FailingKeystoreKey.Mode.entries) {
                slot.key = FailingKeystoreKey(real, mode)
                assertFailsClosedThenRecovers(mode.name)
            }
        }

        // A wrong key fails the GCM tag: the slot reads as absent, and the entry and its ID are kept.
        slot.key = VaultTestKeys.generate()
        val unreadable = checkNotNull(vault.open(binding))
        assertNull(unreadable.session)
        assertEquals(installationId, unreadable.installationId)
        assertArrayEquals(committed, entryFile().readBytes())
    }

    /** A provider failure while a legacy item is read keeps it and its key; the next open migrates it. */
    @Test fun providerFailureDuringMigrationKeepsTheLegacyItemForTheNextOpen() {
        val binding = VaultTestKeys.binding(orgA, device)
        val legacyKey = writeLegacy(binding, VaultTestKeys.persisted(binding, "syt_legacy"))
        val legacyBytes = legacyFile.readBytes()
        FailingCipherProvider.installed {
            for (mode in FailingKeystoreKey.Mode.entries) {
                keys.legacy.key = FailingKeystoreKey(legacyKey, mode)
                assertThrows(mode.name, TokenStoreException::class.java) { vault.open(binding) }
                assertArrayEquals(mode.name, legacyBytes, legacyFile.readBytes())
                assertFalse(mode.name, legacyTombstone.exists())
            }
        }
        keys.legacy.key = legacyKey
        assertEquals("syt_legacy", vault.open(binding)?.session?.accessToken)
        assertFalse(legacyFile.exists())
        assertNull(keys.legacy.key)
    }

    /**
     * A retirement decided at sign-out and run late never wipes what a later sign-in of the same issuer
     * stored: that sign-in's first open runs it first, and the late run finds it done.
     */
    @Test fun aLateRetirementNeverWipesTheReplacementSessionOfItsIssuer() {
        val binding = VaultTestKeys.binding(orgA, device)
        val other = VaultTestKeys.binding(orgA, device, issuer = "https://id.other.test/realms/acme")
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_old"), binding) { true })
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(other, "syt_other"), other) { true })
        val oldId = checkNotNull(vault.open(binding)).installationId
        val oldKey = checkNotNull(keys.issuerKey(binding.issuer))
        var fenced = 0

        val retirement = vault.beginRetirement(binding.issuer, listOf(orgA)) { fenced++ }
        // The sign-out still reads the ending session for its logout; nothing is retired yet.
        val withLogout = vault.beginRetirement(binding.issuer, listOf(orgA), binding.account)
        assertEquals("syt_old", vault.sessionBeforeRetirement(withLogout)?.accessToken)
        assertNull("a retirement without a logout account reads nothing", vault.sessionBeforeRetirement(retirement))
        assertTrue(entryFile().exists())
        // Another issuer's open does not run it.
        assertEquals("syt_other", vault.open(other)?.session?.accessToken)
        assertEquals(0, fenced)

        // The replacement sign-in opens the same issuer first: the old entry and key go, then it starts afresh.
        val replacement = checkNotNull(vault.open(binding))
        assertEquals(1, fenced)
        assertNull(replacement.session)
        assertNotEquals(oldId, replacement.installationId)
        assertNotEquals(oldKey, keys.issuerKey(binding.issuer))
        assertNull(vault.sessionBeforeRetirement(retirement))
        // The open that ran it kept the ending session for its sign-out's logout: handed out once.
        assertFalse(vault.isPending(withLogout))
        assertEquals("syt_old", vault.sessionBeforeRetirement(withLogout)?.accessToken)
        assertNull(vault.sessionBeforeRetirement(withLogout))
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_new"), binding) { true })
        val newKey = checkNotNull(keys.issuerKey(binding.issuer))

        // The old sign-out's clean-up finally runs: it finds its retirement done and touches nothing.
        assertFalse(vault.retire(retirement, device))
        assertEquals(1, fenced)
        assertEquals("syt_new", vault.open(binding)?.session?.accessToken)
        assertEquals(replacement.installationId, vault.open(binding)?.installationId)
        assertEquals(newKey, keys.issuerKey(binding.issuer))
        assertEquals("syt_other", vault.open(other)?.session?.accessToken)

        // A seal of the ending session that arrives after its fence ran writes nothing.
        val ended = vault.beginRetirement(binding.issuer)
        val fence = java.util.concurrent.atomic.AtomicBoolean(true)
        val late = vault.beginRetirement(binding.issuer) { fence.set(false) }
        assertFalse(vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_late"), binding) { fence.get() })
        assertFalse(entryFile().exists())
        assertFalse(vault.retire(ended))
        assertFalse(vault.retire(late))
    }

    /** open B, sign out B, open A: B's sign-out keeps A's unmatched legacy item, which then migrates intact. */
    @Test fun signingOutOfAnotherWorkspaceKeepsAnUnmatchedLegacyItemForItsOwnWorkspace() {
        val a = VaultTestKeys.binding(orgA, device)
        val b = VaultTestKeys.binding(orgB, device, slug = "beta", issuer = "https://id.beta.test/realms/beta")
        val legacyKey = writeLegacy(a, VaultTestKeys.persisted(a, "syt_a_legacy"))
        val legacyBytes = legacyFile.readBytes()
        assertNull(checkNotNull(vault.open(b)).session)
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(b, "syt_b"), b) { true })

        vault.retireAndWipe(b.issuer, listOf(orgB), device)
        assertNull(keys.issuerKey(b.issuer))
        assertArrayEquals(legacyBytes, legacyFile.readBytes())
        assertEquals(legacyKey, keys.legacy.key)
        assertTrue(vault.holdsLegacyItem())

        assertEquals("syt_a_legacy", vault.open(a)?.session?.accessToken)
        assertFalse(legacyFile.exists())
        assertFalse(vault.holdsLegacyItem())
    }

    /** open A, sign out A, migrate B: the item of B, on the same issuer, survives A's sign-out. */
    @Test fun signingOutOfOneWorkspaceKeepsTheLegacyItemOfAnotherWorkspaceOfTheSameIssuer() {
        val a = VaultTestKeys.binding(orgA, device)
        val b = VaultTestKeys.binding(orgB, device, slug = "beta")
        val legacyKey = writeLegacy(b, VaultTestKeys.persisted(b, "syt_b_legacy"))
        val legacyBytes = legacyFile.readBytes()
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(a, "syt_a"), a) { true })

        // Without the device binding the item's ownership cannot be shown: it stays.
        vault.retireAndWipe(a.issuer, listOf(orgA), null)
        assertArrayEquals(legacyBytes, legacyFile.readBytes())
        vault.retireAndWipe(a.issuer, listOf(orgA), device)
        assertArrayEquals(legacyBytes, legacyFile.readBytes())
        assertEquals(legacyKey, keys.legacy.key)

        assertEquals("syt_b_legacy", vault.open(b)?.session?.accessToken)
        assertFalse(legacyFile.exists())
        assertNull(keys.legacy.key)
    }

    /** A sign-out of the workspace that owns the legacy item retires it with its key. */
    @Test fun signingOutOfTheOwningWorkspaceRetiresItsLegacyItem() {
        val a = VaultTestKeys.binding(orgA, device)
        writeLegacy(a, VaultTestKeys.persisted(a, "syt_a_legacy"))
        // The ended member belonged to both organisations; the item authenticates as A's.
        vault.retireAndWipe(a.issuer, listOf(orgB, orgA), device)
        assertFalse(legacyFile.exists())
        assertNull(keys.legacy.key)
        // A provider failure while ownership is checked fails the wipe and keeps the item.
        val legacyKey = writeLegacy(a, VaultTestKeys.persisted(a, "syt_again"))
        FailingCipherProvider.installed {
            keys.legacy.key = FailingKeystoreKey(legacyKey, FailingKeystoreKey.Mode.OPERATION_PROVIDER_EXCEPTION)
            assertThrows(TokenStoreException::class.java) { vault.retireAndWipe(a.issuer, listOf(orgA), device) }
        }
        assertTrue(legacyFile.exists())
    }

    /** A vault directory that exists but cannot be listed fails a global wipe, which leaves every session intact. */
    @Test fun anUnlistableVaultDirectoryFailsTheGlobalWipe() {
        val binding = VaultTestKeys.binding(orgA, device)
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_listed"), binding) { true })
        assertTrue(entries.setReadable(false))
        try {
            org.junit.Assume.assumeTrue("the test runs as a user that permissions apply to", entries.list() == null)
            assertThrows(TokenStoreException::class.java) { vault.retireAndWipe() }
            assertNotNull(keys.issuerKey(binding.issuer))
        } finally {
            entries.setReadable(true)
        }
        assertEquals("syt_listed", vault.open(binding)?.session?.accessToken)
        vault.retireAndWipe()
        assertNull(keys.issuerKey(binding.issuer))
        assertTrue(entries.list().isNullOrEmpty())
    }

    /**
     * A key whose destruction fails keeps a durable record after its entry file is deleted, so a later
     * vault instance's global wipe, or the issuer's next open, destroys it.
     */
    @Test fun aFailedKeyDestructionOnWipeIsRetriedByALaterInstance() {
        val binding = VaultTestKeys.binding(orgA, device)
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_w"), binding) { true })
        val slot = keys.keys(RustSessionVault.accountName(binding.issuer))
        slot.refuseDestroy = true
        assertThrows(TokenStoreException::class.java) { vault.retireAndWipe(binding.issuer) }
        assertFalse(entryFile().exists())
        assertTrue(tombstone().exists())
        assertNotNull(slot.key)
        // Still refused: a global retry reports failure instead of success.
        assertThrows(TokenStoreException::class.java) { keys.vault(root).retireAndWipe() }
        assertTrue(tombstone().exists())

        slot.refuseDestroy = false
        keys.vault(root).retireAndWipe()
        assertNull(slot.key)
        assertFalse(tombstone().exists())
        assertTrue(entries.list().isNullOrEmpty())

        // The issuer's next open finishes an outstanding retirement before it uses the issuer again.
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_x"), binding) { true })
        val surviving = checkNotNull(slot.key)
        slot.refuseDestroy = true
        assertThrows(TokenStoreException::class.java) { vault.retireAndWipe(binding.issuer) }
        assertThrows(TokenStoreException::class.java) { keys.vault(root).open(binding) }
        slot.refuseDestroy = false
        val reopened = checkNotNull(keys.vault(root).open(binding))
        assertNull(reopened.session)
        assertNotEquals(surviving, slot.key)
        assertFalse(tombstone().exists())
    }

    /** A legacy key whose destruction fails after migration keeps a record that a later open retries. */
    @Test fun aFailedLegacyKeyDestructionOnMigrationIsRetriedByALaterInstance() {
        val binding = VaultTestKeys.binding(orgA, device)
        writeLegacy(binding, VaultTestKeys.persisted(binding, "syt_m"))
        keys.legacy.refuseDestroy = true
        assertEquals("syt_m", vault.open(binding)?.session?.accessToken)
        assertFalse(legacyFile.exists())
        assertNotNull(keys.legacy.key)
        assertTrue(legacyTombstone.exists())
        // A refused retry changes nothing and does not fail the open.
        assertEquals("syt_m", keys.vault(root).open(binding)?.session?.accessToken)
        assertTrue(legacyTombstone.exists())

        keys.legacy.refuseDestroy = false
        assertEquals("syt_m", keys.vault(root).open(binding)?.session?.accessToken)
        assertNull(keys.legacy.key)
        assertFalse(legacyTombstone.exists())

        // The same record drives a wipe's retry.
        writeLegacy(binding, VaultTestKeys.persisted(binding, "syt_n"))
        keys.legacy.refuseDestroy = true
        assertThrows(TokenStoreException::class.java) { vault.retireAndWipe() }
        assertFalse(legacyFile.exists())
        assertTrue(legacyTombstone.exists())
        keys.legacy.refuseDestroy = false
        keys.vault(root).retireAndWipe(binding.issuer)
        assertNull(keys.legacy.key)
        assertFalse(legacyTombstone.exists())
    }

    /**
     * The migrated entry is synced (file, then directory, then the directories it created) before the
     * legacy item is retired. A failed sync keeps the legacy item; the next open completes the migration.
     */
    @Test fun aFailedSyncKeepsTheLegacyItemAndTheNextOpenCompletesTheMigration() {
        val binding = VaultTestKeys.binding(orgA, device)
        val legacyKey = writeLegacy(binding, VaultTestKeys.persisted(binding, "syt_sync"))
        val legacyBytes = legacyFile.readBytes()
        for (failDirectory in listOf(false, true)) {
            val synced = java.util.Collections.synchronizedList(ArrayList<File>())
            val failing = keys.vault(root, sync = { file ->
                // A file sync fails at once; a directory sync fails once the entry itself is renamed into place.
                val fail = if (failDirectory) file.isDirectory && synced.any { it.name.endsWith(".kdv2.pending") } else !file.isDirectory
                if (fail) throw java.io.IOException("sync failed")
                synced += file
            })
            assertThrows(TokenStoreException::class.java) { failing.open(binding) }
            assertArrayEquals(legacyBytes, legacyFile.readBytes())
            assertEquals(legacyKey, keys.legacy.key)
            assertTrue(entries.list().orEmpty().none { it.endsWith(".pending") })
            // A failed file sync leaves no entry; a failed directory sync leaves the renamed entry in place.
            assertEquals(failDirectory, entryFile().exists())
        }

        val synced = java.util.Collections.synchronizedList(ArrayList<String>())
        val tracked = keys.vault(root, sync = { file ->
            synced += if (file.isDirectory) "dir:${file.name}" else "file:${file.name}"
            RustSessionVault.fsync(file)
        })
        assertEquals("syt_sync", tracked.open(binding)?.session?.accessToken)
        assertFalse(legacyFile.exists())

        // A fresh vault directory: the parents first, then the key announcement, the entry, and their
        // directory; the announcement goes once the entry is committed.
        val fresh = Files.createTempDirectory("kdv2-sync").toFile()
        try {
            val order = java.util.Collections.synchronizedList(ArrayList<String>())
            val created = keys.vault(fresh, sync = { file ->
                order += if (file.isDirectory) "dir:${file.name}" else "file:${file.name}"
            })
            checkNotNull(created.open(VaultTestKeys.binding(orgA, device, issuer = "https://id.fresh.test/realms/acme")))
            val name = RustSessionVault.accountName("https://id.fresh.test/realms/acme")
            assertEquals(listOf("dir:${fresh.name}", "dir:session", "file:$name.key-init.pending", "dir:vault-v2",
                "file:$name.kdv2.pending", "dir:vault-v2", "dir:vault-v2"), order)
            assertEquals(listOf("$name.kdv2"), File(fresh, "session/vault-v2").list()?.toList())
        } finally {
            fresh.deleteRecursively()
        }
    }

    /**
     * A failed sync of the directory that gained `vault-v2` is never forgotten: a retry in the same
     * process, or a later instance that finds `vault-v2` without a committed file, syncs it again, and
     * the legacy item is retired only once that sync has succeeded.
     */
    @Test fun aRetriedMigrationSyncsTheParentOfTheVaultDirectoryBeforeRetiringTheLegacyItem() {
        val binding = VaultTestKeys.binding(orgA, device)
        val legacyKey = writeLegacy(binding, VaultTestKeys.persisted(binding, "syt_parent"))
        val legacyBytes = legacyFile.readBytes()
        val session = legacyFile.parentFile
        var failParent = true
        var parentSyncedWithLegacy = false
        val synced = java.util.Collections.synchronizedList(ArrayList<String>())
        val sync: (File) -> Unit = { file ->
            if (file == session) {
                if (failParent) throw java.io.IOException("sync failed")
                parentSyncedWithLegacy = legacyFile.exists()
            }
            synced += if (file.isDirectory) "dir:${file.name}" else "file:${file.name}"
            RustSessionVault.fsync(file)
        }
        val first = keys.vault(root, sync = sync)
        assertThrows(TokenStoreException::class.java) { first.open(binding) }
        assertTrue("the vault directory was created", entries.isDirectory)
        // The sync still fails: neither a retry nor a later instance retires the legacy item.
        assertThrows(TokenStoreException::class.java) { first.open(binding) }
        assertThrows(TokenStoreException::class.java) { keys.vault(root, sync = sync).open(binding) }
        assertArrayEquals(legacyBytes, legacyFile.readBytes())
        assertEquals(legacyKey, keys.legacy.key)
        assertFalse(entryFile().exists())

        failParent = false
        assertEquals("syt_parent", keys.vault(root, sync = sync).open(binding)?.session?.accessToken)
        assertTrue("session/ was synced while the legacy item was still there", parentSyncedWithLegacy)
        assertFalse(legacyFile.exists())

        // In one process: a parent whose sync failed when it gained a directory is synced at the retry,
        // although the directory it gained now exists and holds a committed file.
        val fresh = Files.createTempDirectory("kdv2-parent").toFile()
        try {
            var failRoot = true
            val order = java.util.Collections.synchronizedList(ArrayList<String>())
            val vault = keys.vault(fresh, sync = { file ->
                if (file == fresh && failRoot) throw java.io.IOException("sync failed")
                order += if (file.isDirectory) "dir:${file.name}" else "file:${file.name}"
            })
            val other = VaultTestKeys.binding(orgA, device, issuer = "https://id.parent.test/realms/acme")
            assertThrows(TokenStoreException::class.java) { vault.open(other) }
            File(fresh, "session/vault-v2/${"x".repeat(43)}.kdv2").writeText("{}")
            failRoot = false
            order.clear()
            checkNotNull(vault.open(other))
            assertEquals("the failed parent is synced first", "dir:${fresh.name}", order.first())
            order.clear()
            checkNotNull(vault.sealIfActive(VaultTestKeys.persisted(other, "syt_once"), other) { true })
            assertFalse("once synced, it is not owed again", order.contains("dir:${fresh.name}"))
        } finally {
            fresh.deleteRecursively()
        }
    }

    /**
     * A tombstone renamed into place whose directory sync failed is not yet a durable record: the entry
     * it stands for stays while that sync keeps failing, and is deleted only after a sync succeeds.
     */
    @Test fun anUnsyncedTombstoneIsSyncedBeforeTheEntryItStandsForIsDeleted() {
        val binding = VaultTestKeys.binding(orgA, device)
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_t"), binding) { true })
        val committed = entryFile().readBytes()
        val slot = keys.keys(RustSessionVault.accountName(binding.issuer))
        slot.refuseDestroy = true
        var failEntries = true
        var entriesSynced = 0
        var entryPresentAtSync = false
        val failing = keys.vault(root, sync = { file ->
            if (file == entries) {
                entriesSynced++
                if (failEntries) throw java.io.IOException("sync failed")
                entryPresentAtSync = entryFile().exists()
            }
            RustSessionVault.fsync(file)
        })
        assertThrows(TokenStoreException::class.java) { failing.retireAndWipe(binding.issuer) }
        assertTrue("the tombstone was renamed into place", tombstone().exists())
        assertArrayEquals(committed, entryFile().readBytes())

        // The key and the sync are still refused: the existing tombstone is synced again, and fails.
        val before = entriesSynced
        assertThrows(TokenStoreException::class.java) { failing.retireAndWipe(binding.issuer) }
        assertTrue("the existing tombstone's directory was synced again", entriesSynced > before)
        assertArrayEquals("the entry stays while its tombstone is not durable", committed, entryFile().readBytes())
        assertThrows(TokenStoreException::class.java) { failing.retireAndWipe() }
        assertArrayEquals(committed, entryFile().readBytes())

        failEntries = false
        assertThrows(TokenStoreException::class.java) { failing.retireAndWipe(binding.issuer) }
        assertTrue("the tombstone was made durable before the entry went", entryPresentAtSync)
        assertFalse(entryFile().exists())
        assertTrue(tombstone().exists())
        assertNotNull(slot.key)

        slot.refuseDestroy = false
        failing.retireAndWipe()
        assertNull(slot.key)
        assertTrue(entries.list().isNullOrEmpty())
    }

    /**
     * A legacy item whose retirement is outstanding (`kdv1.key-retire`) is being erased: an open never
     * migrates it, and fails while its ciphertext cannot be removed.
     */
    @Test fun anOpenNeverMigratesALegacyItemWhoseRetirementIsOutstanding() {
        val a = VaultTestKeys.binding(orgA, device)
        val other = VaultTestKeys.binding(orgB, device, slug = "beta", issuer = "https://id.beta.test/realms/beta")
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(other, "syt_other"), other) { true })
        writeLegacy(a, VaultTestKeys.persisted(a, "syt_erased"))
        val legacyBytes = legacyFile.readBytes()
        val session = checkNotNull(legacyFile.parentFile)
        keys.legacy.refuseDestroy = true
        assertTrue(session.setWritable(false))
        try {
            org.junit.Assume.assumeFalse("the test runs as a user that permissions apply to", session.canWrite())
            // A's sign-out owns the item: its key refuses destruction and its ciphertext cannot be deleted.
            assertThrows(TokenStoreException::class.java) { vault.retireAndWipe(a.issuer, listOf(orgA), device) }
            assertTrue(legacyTombstone.exists())
            assertArrayEquals(legacyBytes, legacyFile.readBytes())
            // Still undeletable: the open fails rather than migrate it.
            assertThrows(TokenStoreException::class.java) { vault.open(a) }
            assertArrayEquals(legacyBytes, legacyFile.readBytes())
        } finally {
            session.setWritable(true)
        }
        assertFalse(entryFile().exists())

        // Directory access recovers before the key: the next open finishes erasing, and migrates nothing.
        val reopened = checkNotNull(keys.vault(root).open(a))
        assertNull("the session being erased was restored", reopened.session)
        assertFalse(legacyFile.exists())
        assertTrue("the surviving key keeps its record", legacyTombstone.exists())
        assertNull(IssuerVaultEntry.fromCanonicalJson(entryFile().readBytes()).sealedSession(a.account))

        keys.legacy.refuseDestroy = false
        assertNull(checkNotNull(keys.vault(root).open(a)).session)
        assertNull(keys.legacy.key)
        assertFalse(legacyTombstone.exists())
        assertEquals("syt_other", vault.open(other)?.session?.accessToken)

        // The key goes first while the ciphertext still resists: the tombstone outlives the ciphertext.
        writeLegacy(a, VaultTestKeys.persisted(a, "syt_erased_again"))
        assertTrue(legacyTombstone.createNewFile())
        assertTrue(session.setWritable(false))
        try {
            assertThrows(TokenStoreException::class.java) { keys.vault(root).open(a) }
            assertNull(keys.legacy.key)
            assertTrue("the tombstone outlives a ciphertext that resists", legacyTombstone.exists())
            assertTrue(legacyFile.exists())
        } finally {
            session.setWritable(true)
        }
        assertNull(checkNotNull(keys.vault(root).open(a)).session)
        assertFalse(legacyFile.exists())
        assertFalse(legacyTombstone.exists())
    }

    /**
     * A new issuer key is announced before it is created: when its first entry is never committed, a
     * later global wipe still finds and destroys the alias.
     */
    @Test fun aGlobalWipeDestroysAnIssuerKeyWhoseFirstEntryWasNeverCommitted() {
        val binding = VaultTestKeys.binding(orgA, device)
        val failing = keys.vault(root, sync = { file ->
            if (file.name.endsWith(".kdv2.pending")) throw java.io.IOException("sync failed")
            RustSessionVault.fsync(file)
        })
        assertThrows(TokenStoreException::class.java) { failing.open(binding) }
        assertFalse(entryFile().exists())
        val created = checkNotNull(keys.issuerKey(binding.issuer))
        assertNotNull(created)
        assertTrue(File(entries, RustSessionVault.accountName(binding.issuer) + RustSessionVault.KEY_INIT_SUFFIX).exists())

        keys.vault(root).retireAndWipe()
        assertNull("the alias created before the failed first write was destroyed", keys.issuerKey(binding.issuer))
        assertTrue(entries.list().isNullOrEmpty())

        // A committed first write leaves no announcement behind.
        checkNotNull(vault.open(binding))
        assertTrue(entryFile().exists())
        assertEquals(listOf(entryFile().name), entries.list()?.toList())
    }

    /**
     * When an interrupted migration's legacy tombstone was renamed while its directory sync failed, a
     * retry whose directory sync still fails must not trust the tombstone to destroy the legacy key.
     */
    @Test fun retryLegacyKeyRetirementSyncsDirectoryBeforeDestroyingLegacyKey() {
        val a = VaultTestKeys.binding(orgA, device)
        writeLegacy(a, VaultTestKeys.persisted(a, "syt_sync_gate"))
        val legacyBytes = legacyFile.readBytes()
        var failVaultDir = true
        val failing = keys.vault(root, sync = { file ->
            if (file == entries && failVaultDir && entryFile().exists()) throw java.io.IOException("entries sync failed")
            RustSessionVault.fsync(file)
        })
        // Open #1: KDV2 entry rename succeeds, its directory sync fails.
        assertThrows(TokenStoreException::class.java) { failing.open(a) }
        assertTrue("entry holds migrated copy", entryFile().exists())
        assertFalse(legacyTombstone.exists())

        // Open #2: sees matching copy, renames legacy tombstone, and fails its directory sync.
        assertThrows(TokenStoreException::class.java) { failing.open(a) }
        assertTrue("tombstone rename landed without dir sync", legacyTombstone.exists())
        assertNotNull("legacy key survived un-synced tombstone", keys.legacy.key)

        // Open #3 while vault directory sync still fails: key MUST survive.
        assertThrows(TokenStoreException::class.java) { failing.open(a) }
        assertNotNull("open #3 preserved legacy key while sync failed", keys.legacy.key)
        assertArrayEquals(legacyBytes, legacyFile.readBytes())

        // Once vault directory sync succeeds, migration completes cleanly and retires legacy item + key.
        failVaultDir = false
        assertEquals("syt_sync_gate", checkNotNull(failing.open(a)).session?.accessToken)
        assertNull(keys.legacy.key)
        assertFalse(legacyFile.exists())
        assertFalse(legacyTombstone.exists())
    }

    /**
     * When drain captures the ending Matrix session and key destruction fails (leaving the retirement
     * pending with the entry file already deleted), sessionBeforeRetirement still hands out that
     * captured session once.
     */
    @Test fun sessionBeforeRetirementReturnsCapturedSessionWhileRetirementRemainsPending() {
        val a = VaultTestKeys.binding(orgA, device)
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(a, "syt_pending_logout"), a) { true })
        val retirement = vault.beginRetirement(a.issuer, listOf(orgA), a.account)
        keys.keys(RustSessionVault.accountName(a.issuer)).refuseDestroy = true

        assertThrows(TokenStoreException::class.java) { vault.open(a) }
        assertTrue("retirement stays pending until key destruction succeeds", vault.isPending(retirement))
        assertFalse("retirement already erased the entry file", entryFile().exists())
        assertEquals("syt_pending_logout", vault.sessionBeforeRetirement(retirement)?.accessToken)
        assertNull("captured copy is handed out once", vault.sessionBeforeRetirement(retirement))
    }

    /**
     * A transient key lookup failure during drain's logout capture aborts drain before erasing the
     * entry, so after provider recovery the retirement still reads the ending session.
     */
    @Test fun drainPreservesPendingEntryWhenLogoutCaptureLookupFails() {
        val a = VaultTestKeys.binding(orgA, device)
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(a, "syt_capture_retry"), a) { true })
        var failExisting = false
        val splitVault = RustSessionVault(
            directory = entries,
            issuerKeys = { name ->
                val delegate = keys.keys(name)
                object : SessionKeys {
                    override fun existing(): SecretKey? {
                        if (failExisting) throw GeneralSecurityException("transient lookup outage")
                        return delegate.existing()
                    }
                    override fun getOrCreate(): SecretKey = delegate.getOrCreate()
                    override fun destroy() = delegate.destroy()
                }
            },
            legacyFile = legacyFile,
            legacyKeys = keys.legacy,
            clockMs = { VaultTestKeys.NOW },
        )
        val retirement = splitVault.beginRetirement(a.issuer, listOf(orgA), a.account)
        failExisting = true
        assertThrows(TokenStoreException::class.java) { splitVault.open(a) }
        assertTrue("retirement remained pending on capture lookup failure", splitVault.isPending(retirement))
        assertTrue("entry was preserved when capture failed", entryFile().exists())

        failExisting = false
        assertEquals("syt_capture_retry", splitVault.sessionBeforeRetirement(retirement)?.accessToken)
    }

    /**
     * Across a process restart after creating multiple directories whose outer parent sync failed, a
     * fresh vault instance still syncs the outer parent before committing.
     */
    @Test fun freshVaultInstanceSyncsOuterParentCreatedBeforeRestart() {
        val fresh = Files.createTempDirectory("kdv2-restart-outer").toFile()
        try {
            var failFresh = true
            val failingFirst = keys.vault(fresh, sync = { file ->
                if (file == fresh && failFresh) throw java.io.IOException("outer sync failed")
                RustSessionVault.fsync(file)
            })
            val binding = VaultTestKeys.binding(orgA, device)
            assertThrows(TokenStoreException::class.java) { failingFirst.open(binding) }
            assertTrue(File(fresh, "session/vault-v2").isDirectory)

            failFresh = false
            val synced = ArrayList<File>()
            val second = keys.vault(fresh, sync = { file ->
                if (file.isDirectory) synced += file
                RustSessionVault.fsync(file)
            })
            checkNotNull(second.open(binding))
            assertTrue("fresh instance synced outer parent filesDir", fresh in synced)
            assertTrue("fresh instance synced outer parent before vault-v2/ dir",
                synced.indexOf(fresh) < synced.indexOf(File(fresh, "session")))
        } finally {
            fresh.deleteRecursively()
        }
    }

    /**
     * A refresh token Matrix answered for is dropped from the stored session only while the realm session holds,
     * and only from the session it belongs to: a replacement stored meanwhile keeps its own.
     */
    @Test fun aSpentRefreshTokenIsDroppedOnlyFromItsOwnSessionAndOnlyWhileActive() {
        val binding = VaultTestKeys.binding(orgA, device)
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_old"), binding) { true })
        assertFalse("not once the realm session ended", vault.stripRefreshTokenIfMatching(binding, "syt_old") { false })
        assertEquals("syr_syt_old", vault.open(binding)?.session?.refreshToken)
        assertTrue(vault.stripRefreshTokenIfMatching(binding, "syt_old") { true })
        val stripped = checkNotNull(vault.open(binding)?.session)
        assertEquals("syt_old", stripped.accessToken)
        assertNull(stripped.refreshToken)
        assertTrue("already without it", vault.stripRefreshTokenIfMatching(binding, "syt_old") { true })
        assertTrue(vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_newer"), binding) { true })
        assertTrue(vault.stripRefreshTokenIfMatching(binding, "syt_old") { true })
        val replacement = checkNotNull(vault.open(binding)?.session)
        assertEquals("syt_newer", replacement.accessToken)
        assertEquals("a replacement keeps its own refresh token", "syr_syt_newer", replacement.refreshToken)
    }
    @Test fun signOutSnapshotIsDurableBeforeTheInstallationAndItsKeyCanRetire() {
        val binding = VaultTestKeys.binding(orgA, device)
        vault.sealIfActive(VaultTestKeys.persisted(binding, "syt_old"), binding) { true }
        val old = checkNotNull(vault.open(binding)).installationId
        var writable = false
        var recorded: String? = null
        val retirement = vault.beginRetirement(binding.issuer, sealSignOut = { installation, records ->
            assertNotNull(keys.issuerKey(binding.issuer))
            assertEquals("syt_old", records.single { it.first == binding.account }.second.accessToken)
            if (!writable) throw TokenStoreException("disk unavailable")
            recorded = installation
        })
        assertThrows(TokenStoreException::class.java) { vault.retire(retirement) }
        assertTrue(entryFile().exists())
        assertNotNull(keys.issuerKey(binding.issuer))
        writable = true
        assertTrue(vault.retire(retirement))
        assertEquals(old, recorded)
        assertNull(keys.issuerKey(binding.issuer))
        assertNotEquals(old, vault.open(binding)?.installationId)
    }

    @Test fun retirementSkipsAnUnauthenticSlotAndKeepsEveryReadableLegacyAndCurrentRecord() {
        val binding = VaultTestKeys.binding(orgA, device)
        val other = VaultTestKeys.binding(orgB, device, slug = "other")
        vault.sealIfActive(VaultTestKeys.persisted(binding, "current"), binding) { true }
        vault.sealIfActive(VaultTestKeys.persisted(other, "corrupt"), other) { true }
        val entry = IssuerVaultEntry.fromCanonicalJson(entryFile().readBytes())
        val sealed = checkNotNull(entry.sealedSession(other.account))
        sealed[sealed.lastIndex] = (sealed.last() + 1).toByte()
        entry.insertSealed(other.account, sealed)
        entryFile().writeBytes(entry.toCanonicalBytes())
        writeLegacy(binding, VaultTestKeys.persisted(binding, "legacy"))
        val snapshot = ArrayList<String>()
        val retirement = vault.beginRetirement(binding.issuer, listOf(orgA), sealSignOut = { _, records ->
            snapshot += records.map { it.second.accessToken }
        })
        assertTrue(vault.retire(retirement, device))
        assertEquals(listOf("current", "legacy"), snapshot)
        assertFalse(entryFile().exists())
        assertFalse(legacyFile.exists())
        assertNull(keys.issuerKey(binding.issuer))
    }

    @Test fun markerRecoverySnapshotsTheReadableLegacyRecordBeforeDestroyingItsKey() {
        val binding = VaultTestKeys.binding(orgA, device)
        writeLegacy(binding, VaultTestKeys.persisted(binding, "legacy-only"))
        val snapshots = ArrayList<String>()
        val recovery = RustSessionVault(File(root, "session/vault-v2"), keys::keys, legacyFile, keys.legacy,
            sealBeforeWipe = { _, _, records ->
                assertNotNull(keys.legacy.key)
                snapshots += records.map { it.second.accessToken }
            })
        recovery.retireAndWipe(null, listOf(orgA), device)
        assertEquals(listOf("legacy-only"), snapshots)
        assertNull(keys.legacy.key)
    }

}
