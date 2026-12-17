package io.kodera.android.confidential.vault

import io.kodera.android.client.confidential.ConfidentialAuthorityInvalidatedException
import io.kodera.android.client.confidential.ConfidentialDeviceVerificationState
import io.kodera.android.client.confidential.ConfidentialDiscoveredDevice
import io.kodera.android.client.confidential.ConfidentialRosterEntry
import io.kodera.android.client.confidential.ConfidentialTrustScope
import io.kodera.android.client.confidential.ConfidentialTrustStorageException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE)
class FileConfidentialTrustStoreTests {
    @get:Rule val temporary = TemporaryFolder()

    private val orgA = "01950000-0000-7000-8000-0000000000a1"
    private val orgB = "01950000-0000-7000-8000-0000000000b1"
    private val memberA = "01950000-0000-7000-8000-0000000000a2"
    private val ownDevice = "01950000-0000-7000-8000-0000000000a4"
    private val peerDevice = "01950000-0000-7000-8000-0000000000a5"
    private val keyA = Base64.getEncoder().encodeToString(ByteArray(32) { 0x11 })
    private val keyB = Base64.getEncoder().encodeToString(ByteArray(32) { 0x22 })
    private val signingKeyBytes = ByteArray(32) { 0x33 }
    private val signingKeyB64 = Base64.getEncoder().encodeToString(signingKeyBytes)

    @Test fun pinsPersistAtomicallyAcrossReopenWithStrictScopeIsolationAndVerificationGuards() {
        val baseDir = temporary.root.canonicalFile
        val store = AtomicConfidentialVaultStore(baseDir, "trust-vault", checkNotMainThread = {})
        val authority = ConfidentialAuthorityToken()
        val scopeA = ConfidentialTrustScope(orgA, memberA, ownDevice)
        val scopeB = ConfidentialTrustScope(orgB, memberA, ownDevice)

        val trustStore = FileConfidentialTrustStore(store.vaultDir, authority, checkNotMainThread = {})
        val rosterEntry = ConfidentialRosterEntry(peerDevice, signingKeyB64, signingKeyBytes)
        val signedPeer = ConfidentialDiscoveredDevice(
            deviceId = peerDevice,
            state = ConfidentialDeviceVerificationState.SIGNED,
            signingKey = signingKeyB64,
            masterKey = keyA,
            revision = 1L,
        )

        assertTrue(trustStore.pinVerifiedDevice(scopeA, signedPeer, rosterEntry))
        assertEquals(mapOf(peerDevice to keyA), trustStore.read(scopeA))
        assertTrue(trustStore.read(scopeB).isEmpty())

        // Reopen fresh instance from disk -> durable pin survives restart!
        val reopened = FileConfidentialTrustStore(store.vaultDir, authority, checkNotMainThread = {})
        assertEquals(mapOf(peerDevice to keyA), reopened.read(scopeA))
        assertTrue(reopened.read(scopeB).isEmpty())

        // Updating pinned key persists atomically; unpinning clears cleanly.
        reopened.pin(scopeA, peerDevice, keyB)
        assertEquals(mapOf(peerDevice to keyB), FileConfidentialTrustStore(store.vaultDir, authority, checkNotMainThread = {}).read(scopeA))
        assertTrue(reopened.unpin(scopeA, peerDevice))
        assertTrue(reopened.read(scopeA).isEmpty())
    }

    @Test fun authorityInvalidationAndCorruptJsonFailClosedAndWipeHooksErasePins() {
        val baseDir = temporary.root.canonicalFile
        val store = AtomicConfidentialVaultStore(baseDir, "trust-wipe-vault", checkNotMainThread = {})
        val authority = ConfidentialAuthorityToken()
        val scope = ConfidentialTrustScope(orgA, memberA, ownDevice)
        val trustStore = FileConfidentialTrustStore(store.vaultDir, authority, checkNotMainThread = {})

        trustStore.pin(scope, peerDevice, keyA)
        val pinsFile = File(File(store.vaultDir, FileConfidentialTrustStore.DIRECTORY_NAME), FileConfidentialTrustStore.FILE_NAME)
        assertTrue(pinsFile.exists())

        // Sign-out / account erasure helper deletes persisted pins under baseDir.
        assertTrue(FileConfidentialTrustStore.wipeAllUnderBaseDir(baseDir))
        assertFalse(pinsFile.exists())
        assertTrue(trustStore.read(scope).isEmpty())

        // Corrupt JSON fails closed with ConfidentialTrustStorageException.
        trustStore.pin(scope, peerDevice, keyA)
        pinsFile.writeText("{not-json")
        try {
            trustStore.read(scope)
            fail("Expected ConfidentialTrustStorageException on corrupt JSON")
        } catch (_: ConfidentialTrustStorageException) {
            // Expected.
        }
        trustStore.wipeAll()
        assertTrue(trustStore.read(scope).isEmpty())

        // Invalidated authority fails closed immediately.
        authority.invalidate()
        try {
            trustStore.pin(scope, peerDevice, keyA)
            fail("Expected ConfidentialAuthorityInvalidatedException")
        } catch (_: ConfidentialAuthorityInvalidatedException) {
            // Expected.
        }
    }

    @Test fun symlinkTrustStoreDirectoryIsRejectedFailClosed() {
        val baseDir = temporary.root.canonicalFile
        val vaultDir = File(baseDir, "fake-vault").apply { mkdirs() }
        val outside = File(baseDir, "outside").apply { mkdirs() }
        val link = File(vaultDir, FileConfidentialTrustStore.DIRECTORY_NAME)
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        val authority = ConfidentialAuthorityToken()
        val trustStore = FileConfidentialTrustStore(vaultDir, authority, checkNotMainThread = {})
        val scope = ConfidentialTrustScope(orgA, memberA, ownDevice)
        try {
            trustStore.read(scope)
            fail("Expected symlink refusal")
        } catch (_: ConfidentialTrustStorageException) {
            // Expected.
        }
    }

    @Test fun wipeAllSucceedsAfterAuthorityInvalidationUnderOsLockAndWipeAllUnderBaseDirCleansLockFile() {
        val baseDir = temporary.root.canonicalFile
        val store = AtomicConfidentialVaultStore(baseDir, "trust-lock-wipe", checkNotMainThread = {})
        val authority = ConfidentialAuthorityToken()
        val scope = ConfidentialTrustScope(orgA, memberA, ownDevice)
        val trustStore = FileConfidentialTrustStore(store.vaultDir, authority, checkNotMainThread = {})

        trustStore.pin(scope, peerDevice, keyA)
        val trustDir = File(store.vaultDir, FileConfidentialTrustStore.DIRECTORY_NAME)
        val pinsFile = File(trustDir, FileConfidentialTrustStore.FILE_NAME)
        val lockFile = File(trustDir, ".pins.lock")
        assertTrue(pinsFile.exists())
        assertTrue(lockFile.exists())

        // Even after authority is invalidated (teardown path), wipeAll() acquires OS lock and deletes pins.json!
        authority.invalidate()
        trustStore.wipeAll()
        assertFalse("pins.json must be deleted by wipeAll() after authority invalidation", pinsFile.exists())

        // wipeAllUnderBaseDir acquires lockFile when present and cleans up lockFile + directory cleanly.
        assertTrue(FileConfidentialTrustStore.wipeAllUnderBaseDir(baseDir))
        assertFalse(lockFile.exists())
        assertFalse(trustDir.exists())
    }
}
