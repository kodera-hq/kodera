package io.kodera.android.auth

import io.kodera.android.client.EncryptedFileTokenStore
import io.kodera.android.client.EncryptedMultiIssuerOidcStore
import io.kodera.android.client.KnownSpace
import io.kodera.android.client.KnownSpaceDirectory
import io.kodera.android.client.OidcIssuerKey
import io.kodera.android.client.SessionKeys
import io.kodera.android.client.TokenStoreException
import io.kodera.android.client.orderKnownSpaces
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The sealed session must sit where the backup and device-transfer rules exclude it. The rules are the
 * real resource files (the test runs in the :app module directory), the path the real store resolves.
 */
class SessionStorageTests {
    private val filesDir = File("build/session-storage-test/files")
    private val rules = File("src/main/res/xml")

    private fun excludes(element: Element, path: String): Boolean {
        val nodes = element.getElementsByTagName("exclude")
        return (0 until nodes.length).map { nodes.item(it) as Element }
            .any { it.getAttribute("domain") == "file" && it.getAttribute("path") == path }
    }

    private fun document(name: String): Element {
        val file = File(rules, name)
        assertTrue("${file.absolutePath} is missing", file.isFile)
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
    }

    @Test fun testTheSessionFileResolvesUnderFilesDir() {
        val file = SessionStorage.sessionFile(filesDir)
        val fileDir = checkNotNull(file.parentFile)
        assertEquals(filesDir.canonicalFile, checkNotNull(fileDir.parentFile).canonicalFile)
        assertEquals("core-session.bin", file.name)

        val rustVault = SessionStorage.rustVaultFile(filesDir)
        assertEquals(fileDir.canonicalFile, checkNotNull(rustVault.parentFile).canonicalFile)
        assertEquals("rust-vault.bin", rustVault.name)

        val sessionDir = SessionStorage.sessionDirectory(filesDir)
        assertEquals(fileDir.canonicalFile, sessionDir.canonicalFile)
        assertEquals(sessionDir.canonicalFile, checkNotNull(SessionStorage.vaultDeviceIdFile(sessionDir).parentFile).canonicalFile)
        assertEquals(sessionDir.canonicalFile, checkNotNull(SessionStorage.pushDeviceIdFile(sessionDir).parentFile).canonicalFile)
        assertEquals(sessionDir.canonicalFile, checkNotNull(SessionStorage.pushStateFile(filesDir).parentFile).canonicalFile)
        assertEquals(sessionDir.canonicalFile, checkNotNull(SessionStorage.pushPromptFile(filesDir).parentFile).canonicalFile)
        assertEquals(sessionDir.canonicalFile, checkNotNull(SessionStorage.pushCleanupDirectory(filesDir).parentFile).canonicalFile)
        assertEquals(sessionDir.canonicalFile, checkNotNull(SessionStorage.unwipedMarkerFile(sessionDir).parentFile).canonicalFile)
    }

    @Test fun testTheBackupAndTransferRulesExcludeTheSessionDirectory() {
        val excluded = checkNotNull(SessionStorage.sessionFile(filesDir).parentFile).relativeTo(filesDir).path
        val extraction = document("data_extraction_rules.xml")
        assertEquals("data-extraction-rules", extraction.tagName)
        for (section in listOf("cloud-backup", "device-transfer")) {
            val sections = extraction.getElementsByTagName(section)
            assertEquals(section, 1, sections.length)
            assertTrue("$section carries $excluded", excludes(sections.item(0) as Element, excluded))
        }
        val backup = document("backup_rules.xml")
        assertEquals("full-backup-content", backup.tagName)
        assertTrue("full backup carries $excluded", excludes(backup, excluded))
    }

    /** Every rule section the platform reads: Android 11 and earlier, then Android 12+ cloud and transfer. */
    private fun sections(): List<Pair<String, Element>> {
        val extraction = document("data_extraction_rules.xml")
        return listOf("full-backup-content" to document("backup_rules.xml")) +
            listOf("cloud-backup", "device-transfer").map { name ->
                val nodes = extraction.getElementsByTagName(name)
                assertEquals(name, 1, nodes.length)
                name to nodes.item(0) as Element
            }
    }

    /**
     * IC-9: the KDV2 vault (each issuer's `installation_id` and sealed sessions), the legacy KDV1 item and
     * every identifier file stay on this device. Each store is excluded by name in every section, and no
     * section includes anything, which would turn its excludes into exceptions of an allow-list.
     */
    @Test fun everySessionStoreIsExcludedByNameFromBackupAndTransfer() {
        val stores = listOf(
            SessionStorage.sessionFile(filesDir),
            SessionStorage.oidcIssuersDirectory(filesDir),
            SessionStorage.knownSpacesFile(filesDir),
            SessionStorage.signOutDirectory(filesDir),
            SessionStorage.rustVaultFile(filesDir),
            SessionStorage.vaultV2Directory(filesDir),
            SessionStorage.vaultDeviceIdFile(SessionStorage.sessionDirectory(filesDir)),
            SessionStorage.pushDeviceIdFile(SessionStorage.sessionDirectory(filesDir)),
            SessionStorage.pushStateFile(filesDir),
            SessionStorage.pushPromptFile(filesDir),
            SessionStorage.pushCleanupDirectory(filesDir),
            SessionStorage.unwipedMarkerFile(SessionStorage.sessionDirectory(filesDir)),
        ).map { it.relativeTo(filesDir).invariantSeparatorsPath }
        assertEquals((listOf(SessionStorage.SESSION_DIRECTORY) + stores).sorted(), SessionStorage.BACKUP_EXCLUDED_STORES.sorted())
        for ((name, section) in sections()) {
            assertEquals("$name includes nothing", 0, section.getElementsByTagName("include").length)
            for (store in SessionStorage.BACKUP_EXCLUDED_STORES) {
                assertTrue("$name excludes $store", excludes(section, store))
            }
        }
    }

    /** The vault's keys are non-exportable Android Keystore keys, one per issuer entry, never a software key. */
    @Test fun vaultKeysLiveInTheAndroidKeystore() {
        val name = io.kodera.android.client.RustSessionVault.accountName(url("https", "id.kodera.test/realms/acme"))
        val issuer = SessionStorage.vaultV2Keys(name) as KeystoreSessionKeys
        assertEquals(SessionStorage.VAULT_V2_KEY_ALIAS_PREFIX + name, issuer.alias)
        assertTrue(issuer.alias.startsWith("io.kodera.app.session_vault_v2."))
        val signOut = SessionStorage.signOutKeys() as KeystoreSessionKeys
        assertEquals("io.kodera.app.sign_out_intents", signOut.alias)
        assertEquals("sign-out-intents", SessionStorage.signOutDirectory(filesDir).name)
        assertEquals(SessionStorage.sessionDirectory(filesDir), SessionStorage.signOutDirectory(filesDir).parentFile)
        val legacy = SessionStorage.legacyVaultKeys() as KeystoreSessionKeys
        assertEquals("io.kodera.app.rust_vault", legacy.alias)
        assertFalse(issuer.alias == legacy.alias)
        assertEquals("AndroidKeyStore", KeystoreSessionKeys.PROVIDER)
        assertEquals("vault-v2", SessionStorage.vaultV2Directory(filesDir).name)
        val issuerHash = OidcIssuerKey.sha256Hex(url("https", "id.kodera.test/realms/acme-sa"))
        val oidcKey = SessionStorage.oidcIssuerKeys(issuerHash) as KeystoreSessionKeys
        assertEquals(SessionStorage.OIDC_ISSUER_KEY_ALIAS_PREFIX + issuerHash, oidcKey.alias)
        assertTrue(oidcKey.alias.startsWith("io.kodera.app.oidc_issuer."))
        val knownSpacesKey = SessionStorage.knownSpacesKeys() as KeystoreSessionKeys
        assertEquals("io.kodera.app.known_spaces", knownSpacesKey.alias)
        val pushStateKey = SessionStorage.pushStateKeys() as KeystoreSessionKeys
        assertEquals("io.kodera.app.push_state", pushStateKey.alias)
        val pushCleanupKey = SessionStorage.pushCleanupKeys() as KeystoreSessionKeys
        assertEquals("io.kodera.app.push_cleanup", pushCleanupKey.alias)
        assertEquals("oidc-issuers", SessionStorage.oidcIssuersDirectory(filesDir).name)
        assertEquals("known-spaces.bin", SessionStorage.knownSpacesFile(filesDir).name)
        assertEquals("push-state.bin", SessionStorage.pushStateFile(filesDir).name)
        assertEquals("push-prompt.txt", SessionStorage.pushPromptFile(filesDir).name)
        assertEquals("push-cleanup", SessionStorage.pushCleanupDirectory(filesDir).name)
    }
    @Test fun unknownAdmissionsShareTheEncryptedDirectoryExcludedFromEveryBackupAndTransfer() {
        val directory = SessionStorage.signOutDirectory(filesDir)
        val key = javax.crypto.KeyGenerator.getInstance("AES").run { init(256); generateKey() }
        val keys = object : io.kodera.android.client.SessionKeys {
            override fun existing() = key
            override fun getOrCreate() = key
            override fun destroy() {}
        }
        val client = io.kodera.android.client.MatrixSessionExchangeClient(io.kodera.android.client.MatrixHttpStub {
            throw java.io.IOException("offline")
        }, { 0L }, { _, _ -> }, { 0.0 })
        val store = io.kodera.android.client.SignOutIntentStore(directory, keys, client)
        try {
            store.admit(io.kodera.android.client.SignOutIntent(url("https", "id.kodera.test/realms/acme"), "member",
                url("https", "acme.kodera.test"), "acme.kodera.test",
                url("https", "acme.kodera.test/_kodera/matrix/session/sign-out"), "installation"))
            val admission = directory.listFiles()!!.single { it.extension == "admission" }
            assertEquals(directory, admission.parentFile)
            assertFalse(admission.readText().contains("installation"))
            val excluded = directory.relativeTo(filesDir).invariantSeparatorsPath
            for ((name, section) in sections()) assertTrue(name, excludes(section, excluded))
        } finally { directory.deleteRecursively() }
    }

    private class SoftwareKeyRing : SessionKeys {
        var key: SecretKey? = null
        var destroyed = 0
        override fun existing(): SecretKey? = key
        override fun getOrCreate(): SecretKey =
            key ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
        override fun destroy() { destroyed++; key = null }
    }

    @Test fun multiIssuerSaveLoadDeleteIsolationAndOwnerOnlyPermissions() {
        val root = Files.createTempDirectory("kodera-oidc-store").toFile()
        try {
            val issuerA = url("https", "id.kodera.test/realms/community")
            val issuerB = url("https", "id.kodera.test/realms/acme-sa")
            val keysByHash = HashMap<String, SoftwareKeyRing>()
            val knownSpacesKeys = SoftwareKeyRing()
            val store = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { hash -> keysByHash.getOrPut(hash) { SoftwareKeyRing() } },
                knownSpacesFile = SessionStorage.knownSpacesFile(root),
                knownSpacesKeys = knownSpacesKeys,
                legacyFile = SessionStorage.sessionFile(root),
                legacyKeys = SoftwareKeyRing(),
            )
            val payloadA = """{"version":1,"issuer":"$issuerA","state":"secret-token-A"}""".toByteArray()
            val payloadB = """{"version":1,"issuer":"$issuerB","state":"secret-token-B"}""".toByteArray()
            store.save(issuerA, payloadA)
            store.save(issuerB, payloadB)

            assertArrayEquals(payloadA, store.load(issuerA))
            assertArrayEquals(payloadB, store.load(issuerB))
            // Canonical equivalence: uppercase host + default :443 + trailing slash map to the same slot.
            assertArrayEquals(payloadA, store.load(url("HTTPS", "ID.KODERA.TEST:443/realms/community/")))

            val fileA = File(SessionStorage.oidcIssuersDirectory(root), "${OidcIssuerKey.sha256Hex(issuerA)}.bin")
            val fileB = File(SessionStorage.oidcIssuersDirectory(root), "${OidcIssuerKey.sha256Hex(issuerB)}.bin")
            assertTrue(fileA.isFile)
            assertTrue(fileB.isFile)
            assertFalse(String(fileA.readBytes(), Charsets.ISO_8859_1).contains("secret-token-A"))
            assertFalse(String(fileB.readBytes(), Charsets.ISO_8859_1).contains("secret-token-B"))
            // Owner-only 0600 permissions
            val permsA = Files.getPosixFilePermissions(fileA.toPath())
            assertEquals(PosixFilePermissions.fromString("rw-------"), permsA)

            // Deleting issuer A destroys only issuer A's key and file; issuer B remains intact.
            store.wipe(issuerA)
            assertFalse(fileA.exists())
            assertNull(store.load(issuerA))
            assertEquals(1, keysByHash.getValue(OidcIssuerKey.sha256Hex(issuerA)).destroyed)
            assertTrue(fileB.exists())
            assertArrayEquals(payloadB, store.load(issuerB))
            assertEquals(0, keysByHash.getValue(OidcIssuerKey.sha256Hex(issuerB)).destroyed)

            // Full wipeAll clears everything.
            store.wipeAll()
            assertFalse(fileB.exists())
            assertNull(store.load(issuerB))
            assertEquals(1, keysByHash.getValue(OidcIssuerKey.sha256Hex(issuerB)).destroyed)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun crossIssuerAadTamperRejectionFailsClosed() {
        val root = Files.createTempDirectory("kodera-oidc-aad").toFile()
        try {
            val issuerA = url("https", "id.kodera.test/realms/alpha")
            val issuerB = url("https", "id.kodera.test/realms/beta-sa")
            // Deliberately share the EXACT SAME AES key across both issuers to prove AEAD AAD
            // alone rejects cross-issuer file swap / replay fail-closed!
            val sharedKey = SoftwareKeyRing()
            val store = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { sharedKey },
                knownSpacesFile = SessionStorage.knownSpacesFile(root),
                knownSpacesKeys = SoftwareKeyRing(),
            )
            val payloadA = """{"version":1,"issuer":"$issuerA","state":"grant-A"}""".toByteArray()
            store.save(issuerA, payloadA)
            val fileA = File(SessionStorage.oidcIssuersDirectory(root), "${OidcIssuerKey.sha256Hex(issuerA)}.bin")
            val fileB = File(SessionStorage.oidcIssuersDirectory(root), "${OidcIssuerKey.sha256Hex(issuerB)}.bin")
            fileB.writeBytes(fileA.readBytes())

            // Original issuer still opens cleanly.
            assertArrayEquals(payloadA, store.load(issuerA))
            // Swapped file under issuer B MUST fail closed on GCM AAD verification!
            try {
                store.load(issuerB)
                fail("Cross-issuer swapped ciphertext must be rejected by AEAD AAD")
            } catch (_: TokenStoreException) {
                // Expected fail-closed rejection.
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun idempotentMigrationFromLegacyCoreSessionBinPreservesSessionAndCleansUpSafely() {
        val root = Files.createTempDirectory("kodera-oidc-migrate").toFile()
        try {
            val issuer = url("https", "id.kodera.test/realms/community")
            val legacyKeys = SoftwareKeyRing()
            val legacyFile = SessionStorage.sessionFile(root)
            val legacyBytes = """{"version":1,"issuer":"$issuer","state":"legacy-grant-1"}""".toByteArray()
            EncryptedFileTokenStore(legacyFile, legacyKeys).save(legacyBytes)
            assertTrue(legacyFile.isFile)

            val issuerKeys = HashMap<String, SoftwareKeyRing>()
            val store = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { hash -> issuerKeys.getOrPut(hash) { SoftwareKeyRing() } },
                knownSpacesFile = SessionStorage.knownSpacesFile(root),
                knownSpacesKeys = SoftwareKeyRing(),
                legacyFile = legacyFile,
                legacyKeys = legacyKeys,
            )

            // First open migrates legacy core-session.bin -> session/oidc-issuers/<sha256>.bin and cleans legacy.
            store.migrateLegacyIfNeeded()
            assertFalse("Legacy file removed only after durable per-issuer write", legacyFile.exists())
            assertEquals(1, legacyKeys.destroyed)
            assertArrayEquals(legacyBytes, store.load(issuer))
            assertEquals(OidcIssuerKey.canonicalize(issuer), store.activeIssuer())

            // Second open is strictly idempotent and preserves the migrated session.
            store.migrateLegacyIfNeeded()
            assertArrayEquals(legacyBytes, store.load(issuer))

            // Crash-window simulation: orphaned unreadable legacy file left behind after key destruction
            // while per-issuer file already exists is cleaned up without losing the migrated session.
            legacyFile.writeBytes(ByteArray(40) { 0x5A })
            store.migrateLegacyIfNeeded()
            assertFalse(legacyFile.exists())
            assertArrayEquals(legacyBytes, store.load(issuer))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun knownSpacesDirectoryIsSealedOrderedAndRejectsAuthorityFields() {
        val root = Files.createTempDirectory("kodera-known-spaces").toFile()
        try {
            val knownKeys = SoftwareKeyRing()
            val knownFile = SessionStorage.knownSpacesFile(root)
            val store = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { SoftwareKeyRing() },
                knownSpacesFile = knownFile,
                knownSpacesKeys = knownKeys,
            )
            val issuerA = url("https", "id.kodera.test/realms/community")
            val issuerB = url("https", "id.kodera.test/realms/beta-sa")
            val spaces = listOf(
                KnownSpace("01935800-0000-7000-8000-000000000002", "zeta-org", "Zeta Org", issuerB, "beta-sa", false, 3, false),
                KnownSpace("01935800-0000-7000-8000-000000000003", "alpha-org", "Alpha Org", issuerA, "community", false, 0, true),
                KnownSpace("01935800-0000-7000-8000-000000000001", "community", "Community", issuerA, "community", true, 0, false),
            )
            store.saveKnownSpaces(KnownSpaceDirectory(issuerA, "01935800-0000-7000-8000-000000000001", spaces))
            assertTrue(knownFile.isFile)
            assertFalse(String(knownFile.readBytes(), Charsets.ISO_8859_1).contains("Zeta Org"))
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(knownFile.toPath()))

            val loaded = store.loadKnownSpaces()
            assertEquals(OidcIssuerKey.canonicalize(issuerA), loaded.activeIssuer)
            assertEquals(listOf("community", "alpha-org", "zeta-org"), loaded.spaces.map { it.slug })
            assertEquals(3, loaded.spaces.last().lastKnownUnreadCount)
            assertTrue(loaded.spaces[1].needsReauth)
            assertNotNull(orderKnownSpaces(spaces).first().takeIf { it.isCommunity })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun migrationWriteFailurePreservesLegacyGrantUntilDurableRetrySucceeds() {
        val root = Files.createTempDirectory("kodera-oidc-migrate-fail").toFile()
        try {
            val issuer = url("https", "id.kodera.test/realms/community")
            val legacyKeys = SoftwareKeyRing()
            val legacyFile = SessionStorage.sessionFile(root)
            val legacyBytes = """{"version":1,"issuer":"$issuer","state":"legacy-recoverable"}""".toByteArray()
            EncryptedFileTokenStore(legacyFile, legacyKeys).save(legacyBytes)

            var failSync = true
            val issuerKeys = HashMap<String, SoftwareKeyRing>()
            val store = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { hash -> issuerKeys.getOrPut(hash) { SoftwareKeyRing() } },
                knownSpacesFile = SessionStorage.knownSpacesFile(root),
                knownSpacesKeys = SoftwareKeyRing(),
                legacyFile = legacyFile,
                legacyKeys = legacyKeys,
                syncDir = { if (failSync) throw java.io.IOException("injected disk sync failure") },
            )
            // First migration attempt fails transiently -> legacy file and key MUST remain untouched!
            try {
                store.migrateLegacyIfNeeded()
                fail("Expected transient TokenStoreException")
            } catch (error: TokenStoreException) {
                assertTrue("Write/sync failure must be classified transient", error.isTransient)
            }
            assertTrue("Legacy file preserved on interrupted migration", legacyFile.isFile)
            assertNotNull("Legacy key preserved on interrupted migration", legacyKeys.existing())
            assertArrayEquals(legacyBytes, EncryptedFileTokenStore(legacyFile, legacyKeys).load())

            // Once storage recovers, retrying migration succeeds cleanly and retires legacy.
            failSync = false
            store.migrateLegacyIfNeeded()
            assertFalse(legacyFile.exists())
            assertArrayEquals(legacyBytes, store.load(issuer))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun malformedDirectoryEntryAndLongEmojiOrgNameDoNotLockOutSiblingSpaces() {
        val root = Files.createTempDirectory("kodera-known-spaces-fault-iso").toFile()
        try {
            val knownKeys = SoftwareKeyRing()
            val knownFile = SessionStorage.knownSpacesFile(root)
            val store = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { SoftwareKeyRing() },
                knownSpacesFile = knownFile,
                knownSpacesKeys = knownKeys,
            )
            val issuerA = url("https", "id.kodera.test/realms/community")
            val issuerB = url("https", "id.kodera.test/realms/beta-sa")
            // 150 rocket emojis = 300 UTF-16 code units, 150 Unicode scalars (valid per Core /me <= 200 scalars).
            val emojiOrgName = "\uD83D\uDE80".repeat(150)
            val rawJson = """
                {
                  "version": 2,
                  "active_issuer": "$issuerA",
                  "active_organisation_id": "01935800-0000-7000-8000-000000000001",
                  "spaces": [
                    {
                      "organisation_id": "01935800-0000-7000-8000-000000000001",
                      "slug": "community",
                      "name": "$emojiOrgName",
                      "issuer": "$issuerA",
                      "realm": "community",
                      "is_default_community": true,
                      "last_known_unread_count": 0,
                      "needs_reauth": false
                    },
                    {
                      "organisation_id": "01935800-0000-7000-8000-000000000099",
                      "slug": "tampered-org",
                      "name": "Tampered",
                      "issuer": "$issuerB",
                      "realm": "beta-sa",
                      "is_default_community": false,
                      "last_known_unread_count": 0,
                      "needs_reauth": false,
                      "capabilities": ["admin"]
                    },
                    {
                      "organisation_id": "01935800-0000-7000-8000-000000000002",
                      "slug": "beta-org",
                      "name": "Beta Healthy",
                      "issuer": "$issuerB",
                      "realm": "beta-sa",
                      "is_default_community": false,
                      "last_known_unread_count": 2,
                      "needs_reauth": false
                    }
                  ],
                  "signed_out_space_keys": [],
                  "known_issuers": ["$issuerA", "$issuerB"]
                }
            """.trimIndent().toByteArray(Charsets.UTF_8)
            // Seal the raw payload directly with the known-spaces key + AAD to simulate persisted disk data.
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, knownKeys.getOrCreate())
            cipher.updateAAD("io.kodera.app known-spaces v1".toByteArray(Charsets.US_ASCII))
            val sealed = byteArrayOf(1, 12) + cipher.iv + cipher.doFinal(rawJson)
            knownFile.parentFile?.mkdirs()
            knownFile.writeBytes(sealed)

            val loaded = store.loadKnownSpaces()
            // Only the tampered entry with unexpected "capabilities" is skipped; both emoji org AND sibling survive!
            assertEquals(listOf("community", "beta-org"), loaded.spaces.map { it.slug })
            assertEquals(emojiOrgName, loaded.spaces.first().name)
            assertEquals("Beta Healthy", loaded.spaces.last().name)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun transientLegacyAndReplacementKeystoreErrorsPreserveBothCopiesWithoutDestruction() {
        val root = Files.createTempDirectory("kodera-oidc-transient-migrate").toFile()
        try {
            val issuer = url("https", "id.kodera.test/realms/community")
            val hash = OidcIssuerKey.sha256Hex(issuer)
            val legacyBytes = """{"version":1,"issuer":"$issuer","state":"legacy-grant"}""".toByteArray()
            val replacementBytes = """{"version":1,"issuer":"$issuer","state":"newer-grant"}""".toByteArray()
            val legacyFile = SessionStorage.sessionFile(root)
            val legacyBacking = SoftwareKeyRing()
            val targetBacking = SoftwareKeyRing()
            var failLegacyKeystore = true
            var failTargetKeystore = false
            val flakyLegacyKeys = object : SessionKeys {
                override fun existing() = if (failLegacyKeystore) throw java.security.GeneralSecurityException("keystore locked") else legacyBacking.existing()
                override fun getOrCreate() = legacyBacking.getOrCreate()
                override fun destroy() = legacyBacking.destroy()
            }
            val flakyTargetKeys = object : SessionKeys {
                override fun existing() = if (failTargetKeystore) throw java.security.GeneralSecurityException("keystore locked") else targetBacking.existing()
                override fun getOrCreate() = targetBacking.getOrCreate()
                override fun destroy() = targetBacking.destroy()
            }
            EncryptedFileTokenStore(legacyFile, legacyBacking).save(legacyBytes)
            val store = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { h -> if (h == hash) flakyTargetKeys else SoftwareKeyRing() },
                knownSpacesFile = SessionStorage.knownSpacesFile(root),
                knownSpacesKeys = SoftwareKeyRing(),
                legacyFile = legacyFile,
                legacyKeys = flakyLegacyKeys,
            )
            // Seed a healthy newer replacement grant under the per-issuer target slot too.
            store.save(issuer, replacementBytes)

            // 1. Transient Keystore outage on legacy read MUST propagate as isTransient=true and preserve legacy + replacement!
            try {
                store.migrateLegacyIfNeeded()
                fail("Expected transient TokenStoreException on legacy Keystore outage")
            } catch (error: TokenStoreException) {
                assertTrue("Legacy Keystore outage must be transient", error.isTransient)
            }
            assertTrue("Legacy file preserved", legacyFile.isFile)
            assertEquals(0, legacyBacking.destroyed)
            assertArrayEquals(replacementBytes, store.load(issuer))

            // 2. Legacy readable, but transient Keystore outage on existing replacement read MUST propagate
            //    as isTransient=true and NEVER overwrite the healthy replacement or wipe legacy!
            failLegacyKeystore = false
            failTargetKeystore = true
            try {
                store.migrateLegacyIfNeeded()
                fail("Expected transient TokenStoreException on replacement Keystore outage")
            } catch (error: TokenStoreException) {
                assertTrue("Replacement Keystore outage must be transient", error.isTransient)
            }
            assertTrue("Legacy file preserved while replacement unreadable", legacyFile.isFile)
            assertEquals(0, legacyBacking.destroyed)

            // 3. Once Keystore recovers, migration verifies healthy replacement and retires legacy cleanly WITHOUT overwriting replacement!
            failTargetKeystore = false
            store.migrateLegacyIfNeeded()
            assertFalse("Legacy retired once replacement authenticated", legacyFile.exists())
            assertArrayEquals("Healthy newer replacement preserved", replacementBytes, store.load(issuer))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun strictWipeAllAggregatesKeyDestroyAndSyncFailuresAndRetriesCleanly() {
        val root = Files.createTempDirectory("kodera-oidc-strict-wipeall").toFile()
        try {
            val issuerA = url("https", "id.kodera.test/realms/community")
            val hashA = OidcIssuerKey.sha256Hex(issuerA)
            val backingA = SoftwareKeyRing()
            val knownBacking = SoftwareKeyRing()
            var failKeyDestroy = true
            var failDirSync = false
            val flakyKeyA = object : SessionKeys {
                override fun existing() = backingA.existing()
                override fun getOrCreate() = backingA.getOrCreate()
                override fun destroy() {
                    if (failKeyDestroy) throw java.security.GeneralSecurityException("keystore destroy refused")
                    backingA.destroy()
                }
            }
            val store = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { h -> if (h == hashA) flakyKeyA else SoftwareKeyRing() },
                knownSpacesFile = SessionStorage.knownSpacesFile(root),
                knownSpacesKeys = knownBacking,
                syncDir = { if (failDirSync) throw java.io.IOException("injected fsync failure") },
            )
            store.save(issuerA, """{"version":1,"issuer":"$issuerA","state":"secret"}""".toByteArray())

            // 1. Keystore alias destruction failure MUST fail wipeAll() and leave durable .key-retire retry marker.
            try {
                store.wipeAll()
                fail("wipeAll must fail when Keystore alias destruction fails")
            } catch (error: TokenStoreException) {
                assertTrue(error.isTransient)
            }
            assertTrue(
                "Durable key-retire retry record preserved",
                File(SessionStorage.oidcIssuersDirectory(root), "$hashA.key-retire").isFile,
            )

            // 2. Keystore recovers, but directory fsync fails -> wipeAll MUST still report failure!
            failKeyDestroy = false
            failDirSync = true
            try {
                store.wipeAll()
                fail("wipeAll must fail when directory fsync fails")
            } catch (error: TokenStoreException) {
                assertTrue(error.isTransient)
            }
            assertEquals("Surviving alias destroyed on retry via .key-retire", 1, backingA.destroyed)

            // 3. Once sync recovers, wipeAll completes cleanly with zero leftover files.
            failDirSync = false
            store.wipeAll()
            assertFalse(store.hasAnyStoredGrantFile())
            assertTrue(SessionStorage.oidcIssuersDirectory(root).listFiles().orEmpty().isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun saveKnownSpacesTransactionallyPreservesStoredKnownIssuersInventory() {
        val root = Files.createTempDirectory("kodera-oidc-inventory-merge").toFile()
        try {
            val issuerA = url("https", "id.kodera.test/realms/community")
            val issuerB = url("https", "id.kodera.test/realms/beta-sa")
            val keysByHash = HashMap<String, SoftwareKeyRing>()
            val store = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { h -> keysByHash.getOrPut(h) { SoftwareKeyRing() } },
                knownSpacesFile = SessionStorage.knownSpacesFile(root),
                knownSpacesKeys = SoftwareKeyRing(),
            )
            store.save(issuerA, """{"version":1,"issuer":"$issuerA","state":"a"}""".toByteArray())
            store.save(issuerB, """{"version":1,"issuer":"$issuerB","state":"b"}""".toByteArray())
            assertEquals(setOf(issuerA, issuerB), store.storedIssuers())

            // Save a directory snapshot mentioning ONLY issuerA (e.g., before issuerB's space was merged).
            store.saveKnownSpaces(
                KnownSpaceDirectory(
                    activeIssuer = issuerA,
                    activeOrganisationId = "01935800-0000-7000-8000-000000000001",
                    spaces = listOf(
                        KnownSpace("01935800-0000-7000-8000-000000000001", "community", "Community", issuerA, "community", true)
                    ),
                    knownIssuers = setOf(issuerA),
                )
            )
            // On-disk issuerB still has a .bin grant file -> transactional merge MUST preserve it in knownIssuers!
            assertEquals(setOf(issuerA, issuerB), store.storedIssuers())
            assertTrue(issuerB in store.loadKnownSpaces().knownIssuers)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun markerSyncFailureRetainsOriginalBinAndScopedAndLegacyWipesAggregateAllErrors() {
        val root = Files.createTempDirectory("kodera-oidc-strict-r4").toFile()
        try {
            val issuerA = url("https", "id.kodera.test/realms/community")
            val hashA = OidcIssuerKey.sha256Hex(issuerA)
            val backingA = SoftwareKeyRing()
            val knownBacking = SoftwareKeyRing()
            var failKeyDestroy = true
            var failDirSync = false
            var failKnownRead = false
            val flakyKeyA = object : SessionKeys {
                override fun existing() = backingA.existing()
                override fun getOrCreate() = backingA.getOrCreate()
                override fun destroy() {
                    if (failKeyDestroy) throw java.security.GeneralSecurityException("destroy refused")
                    backingA.destroy()
                }
            }
            val flakyKnownKeys = object : SessionKeys {
                override fun existing() = if (failKnownRead) throw java.security.GeneralSecurityException("keystore locked") else knownBacking.existing()
                override fun getOrCreate() = knownBacking.getOrCreate()
                override fun destroy() = knownBacking.destroy()
            }
            val store = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { h -> if (h == hashA) flakyKeyA else SoftwareKeyRing() },
                knownSpacesFile = SessionStorage.knownSpacesFile(root),
                knownSpacesKeys = flakyKnownKeys,
                syncDir = { if (failDirSync) throw java.io.IOException("sync refused") },
            )
            store.save(issuerA, """{"version":1,"issuer":"$issuerA","state":"secret"}""".toByteArray())
            val binA = File(SessionStorage.oidcIssuersDirectory(root), "$hashA.bin")
            assertTrue(binA.isFile)

            // 1. When key destruction fails AND dir fsync fails while recording .key-retire, the
            //    marker is NOT durable, so wipeAll() MUST retain the original .bin!
            failDirSync = true
            try {
                store.wipeAll()
                fail("wipeAll must fail when key destroy and marker sync fail")
            } catch (error: TokenStoreException) {
                assertTrue(error.isTransient)
            }
            assertTrue("Original .bin retained when .key-retire marker was not durably synced", binA.isFile)

            // 2. Scoped wipe() must aggregate directory read failures into TokenStoreException!
            failKeyDestroy = false
            failDirSync = false
            // Re-save grant + known-spaces.bin first so known-spaces.bin exists on disk before injecting read failure.
            store.save(issuerA, """{"version":1,"issuer":"$issuerA","state":"secret-2"}""".toByteArray())
            store.setActiveIssuer(issuerA)
            failKnownRead = true
            try {
                store.wipe(issuerA)
                fail("Scoped wipe must fail when known-spaces directory update cannot read")
            } catch (error: TokenStoreException) {
                assertTrue(error.isTransient)
            }
            failKnownRead = false

            // 3. Legacy EncryptedFileTokenStore.wipe() must aggregate .pending unlink failures!
            val legacyFile = File(root, "legacy/core-session.bin")
            val legacyStore = EncryptedFileTokenStore(legacyFile, SoftwareKeyRing())
            legacyStore.save("""{"version":1,"issuer":"$issuerA","state":"legacy"}""".toByteArray())
            val stuckPending = File(legacyFile.parentFile, legacyFile.name + ".pending")
            assertTrue(stuckPending.mkdirs() && File(stuckPending, "pinned").createNewFile())
            try {
                legacyStore.wipe()
                fail("Legacy wipe must fail when .pending file cannot be deleted")
            } catch (error: TokenStoreException) {
                assertTrue(error.isTransient)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun encryptedMultiIssuerSaveAndActivateRollsBackOnDirectoryFailure() {
        val root = Files.createTempDirectory("kodera-save-activate-rollback").toFile()
        try {
            val issuerA = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/community")
            val issuerB = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/beta-sa")
            val knownBacking = SoftwareKeyRing()
            var failKnownWrite = false
            val flakyKnownKeys = object : SessionKeys {
                override fun existing() = knownBacking.existing()
                override fun getOrCreate() = if (failKnownWrite) throw java.security.GeneralSecurityException("keystore busy") else knownBacking.getOrCreate()
                override fun destroy() = knownBacking.destroy()
            }
            val keyRings = HashMap<String, SoftwareKeyRing>()
            val store = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { h -> keyRings.getOrPut(h) { SoftwareKeyRing() } },
                knownSpacesFile = SessionStorage.knownSpacesFile(root),
                knownSpacesKeys = flakyKnownKeys,
            )
            val id1Payload = """{"version":1,"issuer":"$issuerA","state":"identity-1"}""".toByteArray()
            val id2Payload = """{"version":1,"issuer":"$issuerA","state":"identity-2"}""".toByteArray()
            val betaPayload = """{"version":1,"issuer":"$issuerB","state":"beta-1"}""".toByteArray()
            store.saveAndActivate(issuerA, id1Payload)
            assertArrayEquals(id1Payload, store.load(issuerA))

            // 1. Overwrite existing issuer A while directory write fails -> MUST roll back to identity-1!
            failKnownWrite = true
            try {
                store.saveAndActivate(issuerA, id2Payload)
                fail("saveAndActivate must fail when directory update fails")
            } catch (error: TokenStoreException) {
                assertTrue(error.isTransient)
            }
            assertArrayEquals("Identity 1 restored after failed active-pointer commit", id1Payload, store.load(issuerA))

            // 2. Save brand-new issuer B while directory write fails -> MUST remove B's .bin!
            try {
                store.saveAndActivate(issuerB, betaPayload)
                fail("saveAndActivate must fail when directory update fails")
            } catch (error: TokenStoreException) {
                assertTrue(error.isTransient)
            }
            assertFalse("Brand-new issuer B must not persist on failed saveAndActivate", store.hasStoredGrant(issuerB))
            val hashB = OidcIssuerKey.sha256Hex(issuerB)
            assertFalse("Brand-new issuer B .bin deleted on rollback", File(SessionStorage.oidcIssuersDirectory(root), "$hashB.bin").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun ebadfDirectorySyncFailureIsNotSwallowedOnMarkerDurability() {
        val root = Files.createTempDirectory("kodera-ebadf-marker").toFile()
        try {
            val issuerA = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/community")
            val hashA = OidcIssuerKey.sha256Hex(issuerA)
            val backingA = SoftwareKeyRing()
            var failDestroy = false
            var throwEbadf = false
            val flakyKeyA = object : SessionKeys {
                override fun existing() = backingA.existing()
                override fun getOrCreate() = backingA.getOrCreate()
                override fun destroy() {
                    if (failDestroy) throw java.security.GeneralSecurityException("keystore locked")
                    backingA.destroy()
                }
            }
            val store = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { h -> if (h == hashA) flakyKeyA else SoftwareKeyRing() },
                knownSpacesFile = SessionStorage.knownSpacesFile(root),
                knownSpacesKeys = SoftwareKeyRing(),
                syncDir = { if (throwEbadf) throw java.io.IOException("Bad file descriptor") },
            )
            store.save(issuerA, """{"version":1,"issuer":"$issuerA","state":"secret"}""".toByteArray())
            val binA = File(SessionStorage.oidcIssuersDirectory(root), "$hashA.bin")
            assertTrue(binA.isFile)

            failDestroy = true
            throwEbadf = true
            try {
                store.wipeAll()
                fail("EBADF on directory fsync must NEVER be swallowed as unsupported")
            } catch (error: TokenStoreException) {
                assertTrue(error.isTransient)
            }
            assertTrue("Original .bin retained when EBADF prevented durable marker fsync", binA.isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun saveAndActivatePostRenameFsyncFailureRollsBackExistingAndNewIssuerAndFlagsUnconfirmedRollback() {
        val root = Files.createTempDirectory("kodera-post-rename-rollback").toFile()
        try {
            val issuerA = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/community")
            val issuerB = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/beta-sa")
            val hashB = OidcIssuerKey.sha256Hex(issuerB)
            val keyRings = HashMap<String, SoftwareKeyRing>()
            var failNextSyncCalls = 0
            var alwaysFailSync = false
            val store = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { h -> keyRings.getOrPut(h) { SoftwareKeyRing() } },
                knownSpacesFile = SessionStorage.knownSpacesFile(root),
                knownSpacesKeys = SoftwareKeyRing(),
                syncDir = {
                    if (alwaysFailSync) throw java.io.IOException("disk offline")
                    if (failNextSyncCalls > 0) {
                        failNextSyncCalls--
                        throw java.io.IOException("post-rename fsync failed")
                    }
                },
            )
            val id1 = """{"version":1,"issuer":"$issuerA","state":"id-1"}""".toByteArray()
            val id2 = """{"version":1,"issuer":"$issuerA","state":"id-2"}""".toByteArray()
            val betaPayload = """{"version":1,"issuer":"$issuerB","state":"beta-1"}""".toByteArray()
            store.saveAndActivate(issuerA, id1)
            store.saveKnownSpaces(
                store.loadKnownSpaces().copy(
                    activeIssuer = issuerA,
                    activeOrganisationId = "11111111-1111-4111-8111-111111111111",
                )
            )

            // 1. Existing issuer A: post-rename fsync fails during saveCanonicalLocked -> rollback restores id-1!
            failNextSyncCalls = 1
            try {
                store.saveAndActivate(issuerA, id2)
                fail("Expected post-rename fsync failure")
            } catch (error: TokenStoreException) {
                assertTrue(error.isTransient)
                assertFalse("Rollback succeeded so rollbackUnconfirmed is false", error.rollbackUnconfirmed)
            }
            assertArrayEquals("Identity 1 restored after post-rename fsync failure", id1, store.load(issuerA))

            // 2. Brand-new issuer B: post-rename fsync fails during saveCanonicalLocked -> rollback deletes B .bin!
            failNextSyncCalls = 1
            try {
                store.saveAndActivate(issuerB, betaPayload)
                fail("Expected post-rename fsync failure for new issuer")
            } catch (error: TokenStoreException) {
                assertTrue(error.isTransient)
                assertFalse(error.rollbackUnconfirmed)
            }
            assertFalse("New issuer B removed after post-rename fsync failure", store.hasStoredGrant(issuerB))
            assertFalse("New issuer B .bin unlinked", File(SessionStorage.oidcIssuersDirectory(root), "$hashB.bin").exists())
            assertEquals("Active org preserved on unchanged issuer A", "11111111-1111-4111-8111-111111111111", store.loadKnownSpaces().activeOrganisationId)

            // 3. When issuer changes cleanly via saveAndActivate(issuerB), activeOrganisationId MUST be cleared!
            store.saveAndActivate(issuerB, betaPayload)
            assertEquals(issuerB, store.activeIssuer())
            assertNull("Changing activeIssuer clears previous issuer's activeOrganisationId", store.loadKnownSpaces().activeOrganisationId)

            // 4. Permanent sync failure during both write AND rollback -> throws rollbackUnconfirmed = true!
            alwaysFailSync = true
            try {
                store.saveAndActivate(issuerA, id2)
                fail("Expected unconfirmed rollback exception")
            } catch (error: TokenStoreException) {
                assertTrue(error.isTransient)
                assertTrue("Unconfirmed rollback MUST be surfaced explicitly", error.rollbackUnconfirmed)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun scopedRetirementPendingFenceVaultMarkersAndKeyRetireSweepSurviveColdRestart() {
        val root = Files.createTempDirectory("kodera-cold-retire-durability").toFile()
        try {
            val issuerA = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/community")
            val issuerB = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/beta-sa")
            val orgA = "11111111-1111-4111-8111-111111111111"
            val hashA = OidcIssuerKey.sha256Hex(issuerA)
            val hashB = OidcIssuerKey.sha256Hex(issuerB)
            val backingA = SoftwareKeyRing()
            val backingB = SoftwareKeyRing()
            val knownBacking = SoftwareKeyRing()
            var failDestroyA = true
            val flakyKeyA = object : SessionKeys {
                override fun existing() = backingA.existing()
                override fun getOrCreate() = backingA.getOrCreate()
                override fun destroy() {
                    if (failDestroyA) throw java.security.GeneralSecurityException("keystore locked")
                    backingA.destroy()
                }
            }
            fun openStore() = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { h ->
                    when (h) {
                        hashA -> flakyKeyA
                        hashB -> backingB
                        else -> SoftwareKeyRing()
                    }
                },
                knownSpacesFile = SessionStorage.knownSpacesFile(root),
                knownSpacesKeys = knownBacking,
            )

            // Process 1: save issuerA + issuerB, then scoped wipe(issuerA) fails on key destruction.
            val store1 = openStore()
            store1.saveAndActivate(issuerB, """{"version":1,"issuer":"$issuerB","state":"b-tok"}""".toByteArray())
            store1.saveAndActivate(issuerA, """{"version":1,"issuer":"$issuerA","state":"a-tok"}""".toByteArray())
            store1.markPendingVaultRetirement(issuerA, orgA)
            try {
                store1.wipe(issuerA)
                fail("Expected wipe(issuerA) to fail when keystore destroy fails")
            } catch (error: TokenStoreException) {
                assertTrue(error.isTransient)
            }
            assertTrue(File(SessionStorage.oidcIssuersDirectory(root), "$hashA.key-retire").isFile)
            assertTrue(File(SessionStorage.oidcIssuersDirectory(root), "$hashA.retire").isFile)
            assertTrue(File(SessionStorage.oidcIssuersDirectory(root), "$hashA.vault-retire").isFile)
            assertTrue("Sibling issuer B must stay intact", store1.hasStoredGrant(issuerB))

            // Process 2 (cold restart, keystore still locked): pending retirement & vault markers survive!
            val store2 = openStore()
            assertEquals(setOf(issuerA), store2.pendingRetireIssuers())
            assertEquals(mapOf(issuerA to setOf(orgA)), store2.pendingVaultRetirements())
            assertFalse("Key-retire sweep returns false while keystore is locked", store2.sweepPendingKeyRetires())
            assertTrue(File(SessionStorage.oidcIssuersDirectory(root), "$hashA.key-retire").isFile)

            // Process 3 (keystore recovers): cold sweep destroys alias A without calling wipeAll(),
            // and scoped retry clears issuerA markers while preserving sibling issuer B!
            failDestroyA = false
            val store3 = openStore()
            assertTrue("Cold sweep destroys orphaned key alias", store3.sweepPendingKeyRetires())
            assertEquals("Keystore alias A destroyed by cold sweep", 1, backingA.destroyed)
            assertFalse(File(SessionStorage.oidcIssuersDirectory(root), "$hashA.key-retire").exists())
            store3.wipe(issuerA)
            assertTrue(store3.pendingRetireIssuers().isEmpty())
            assertTrue(store3.clearPendingVaultRetirement(issuerA))
            assertTrue(store3.pendingVaultRetirements().isEmpty())
            assertTrue("Sibling issuer B untouched across cold retirement recovery", store3.hasStoredGrant(issuerB))
            assertEquals(0, backingB.destroyed)

            // 4. Plain save() (token refresh) must NOT erase pending .retire/.vault-retire markers,
            //    whereas committed saveAndActivate() atomically clears them; sweepPendingKeyRetires()
            //    returns false if a .key-retire remains beside a live .bin.
            assertTrue(store3.markPendingVaultRetirement(issuerA, orgA))
            assertTrue(File(SessionStorage.oidcIssuersDirectory(root), "$hashA.vault-retire").isFile)
            store3.save(issuerA, """{"version":1,"issuer":"$issuerA","state":"a-refreshed"}""".toByteArray())
            assertTrue("Plain save() must never erase pending .vault-retire marker", File(SessionStorage.oidcIssuersDirectory(root), "$hashA.vault-retire").isFile)
            store3.saveAndActivate(issuerA, """{"version":1,"issuer":"$issuerA","state":"a-fresh"}""".toByteArray())
            assertFalse(File(SessionStorage.oidcIssuersDirectory(root), "$hashA.vault-retire").exists())
            assertTrue(store3.pendingVaultRetirements().isEmpty())
            val strayKeyRetire = File(SessionStorage.oidcIssuersDirectory(root), "$hashB.key-retire")
            strayKeyRetire.writeBytes(byteArrayOf(0x31))
            assertFalse("sweepPendingKeyRetires must return false while .key-retire remains beside live .bin", store3.sweepPendingKeyRetires())
            assertTrue(strayKeyRetire.delete())
        } finally {
            root.deleteRecursively()
        }
    }

}
