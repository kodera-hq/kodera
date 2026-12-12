package io.kodera.android.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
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
        assertEquals(filesDir.canonicalFile, file.parentFile.parentFile.canonicalFile)
        assertEquals("core-session.bin", file.name)

        val rustVault = SessionStorage.rustVaultFile(filesDir)
        assertEquals(file.parentFile.canonicalFile, rustVault.parentFile.canonicalFile)
        assertEquals("rust-vault.bin", rustVault.name)

        val sessionDir = SessionStorage.sessionDirectory(filesDir)
        assertEquals(checkNotNull(file.parentFile).canonicalFile, sessionDir.canonicalFile)
        assertEquals(sessionDir.canonicalFile, checkNotNull(SessionStorage.vaultDeviceIdFile(sessionDir).parentFile).canonicalFile)
        assertEquals(sessionDir.canonicalFile, checkNotNull(SessionStorage.pushDeviceIdFile(sessionDir).parentFile).canonicalFile)
        assertEquals(sessionDir.canonicalFile, checkNotNull(SessionStorage.unwipedMarkerFile(sessionDir).parentFile).canonicalFile)
    }

    @Test fun testTheBackupAndTransferRulesExcludeTheSessionDirectory() {
        val excluded = SessionStorage.sessionFile(filesDir).parentFile.relativeTo(filesDir).path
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
            SessionStorage.signOutDirectory(filesDir),
            SessionStorage.rustVaultFile(filesDir),
            SessionStorage.vaultV2Directory(filesDir),
            SessionStorage.vaultDeviceIdFile(SessionStorage.sessionDirectory(filesDir)),
            SessionStorage.pushDeviceIdFile(SessionStorage.sessionDirectory(filesDir)),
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

}
