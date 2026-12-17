package io.kodera.android.confidential.backup

import io.kodera.android.client.confidential.ConfidentialKeyBackupDiscarded
import io.kodera.android.client.confidential.ConfidentialKeyBackupMetadata
import io.kodera.android.confidential.vault.AtomicConfidentialVaultStore
import io.kodera.android.confidential.vault.ConfidentialAuthorityToken
import io.kodera.android.confidential.vault.ConfidentialBytes
import io.kodera.android.confidential.vault.ConfidentialDeviceRestoreRequest
import io.kodera.android.confidential.vault.ConfidentialPbkdf2
import io.kodera.android.confidential.vault.ConfidentialSecretBytes
import io.kodera.android.confidential.vault.ConfidentialVaultBounds
import io.kodera.android.confidential.vault.ConfidentialVaultError
import io.kodera.android.confidential.vault.ConfidentialVaultException
import io.kodera.android.domain.Kvkb1
import io.kodera.android.domain.Kvkb1Context
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE)
class ConfidentialKeyBackupUnitTests {

    @get:Rule val temporary = TemporaryFolder()
    private val base get() = temporary.root.canonicalFile

    private val orgId = "01950000-0000-7000-8000-0000000000a1"
    private val accountId = "01950000-0000-7000-8000-0000000000b1"
    private val deviceId = "01950000-0000-7000-8000-0000000000c1"
    private val scope = ConfidentialKeyBackupScope(orgId, accountId, deviceId)
    private val directExecutor = Executor { it.run() }

    private fun openStore(name: String = "vault-${UUID.randomUUID()}"): AtomicConfidentialVaultStore =
        AtomicConfidentialVaultStore(base, name, {})

    private class ManualExecutor : Executor {
        private val queue = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { queue.addLast(command) }
        fun drainAll() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private class FakeBackupOperations : ConfidentialKeyBackupOperations {
        var statusOutcome: ConfidentialKeyBackupOutcome<ConfidentialKeyBackupStatus> =
            ConfidentialKeyBackupOutcome.Success(ConfidentialKeyBackupStatus.Absent)
        var prepareRecoveryOutcome: ConfidentialKeyBackupOutcome<ConfidentialPreparedBackup> =
            ConfidentialKeyBackupOutcome.Success(
                ConfidentialPreparedBackup(
                    backupEpoch = 1L,
                    mode = ConfidentialKeyBackupMode.RECOVERY_KEY,
                    iterations = 0,
                    capsuleSha256 = "ab".repeat(32),
                    idempotencyKey = "01950000-0000-7000-8000-0000000000f1",
                    capsule = "KVKB1-fake-capsule-bytes".toByteArray(),
                    signedBody = "{}".toByteArray(),
                    formattedRecoveryKey = "0001-0203-0405-0607-0809-0a0b-0c0d-0e0f-1011-1213-1415-1617-1819-1a1b-1c1d-1e1f-630d",
                )
            )
        var preparePassphraseOutcome: ConfidentialKeyBackupOutcome<ConfidentialPreparedBackup> = prepareRecoveryOutcome
        var publishOutcome: ConfidentialKeyBackupOutcome<ConfidentialKeyBackupMetadata> =
            ConfidentialKeyBackupOutcome.Success(
                ConfidentialKeyBackupMetadata(
                    backupEpoch = 1L,
                    kdfKind = Kvkb1.KDF_KIND_RECOVERY_KEY,
                    iterations = 0L,
                    capsuleSha256 = "ab".repeat(32),
                    sourceDeviceId = "01950000-0000-7000-8000-0000000000c1",
                    publishedAt = "2026-12-17T18:00:00Z",
                )
            )
        var deleteOutcome: ConfidentialKeyBackupOutcome<ConfidentialKeyBackupDiscarded> =
            ConfidentialKeyBackupOutcome.Success(ConfidentialKeyBackupDiscarded(nextBackupEpoch = 2L))
        var restoreRelayOutcome: ConfidentialKeyBackupOutcome<ConfidentialRestoreCompleted> =
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.AuthenticationFailed)
        var restoreFileOutcome: ConfidentialKeyBackupOutcome<ConfidentialRestoreCompleted> =
            ConfidentialKeyBackupOutcome.Failure(
                ConfidentialKeyBackupError.KdfKindMismatch(
                    expected = ConfidentialKeyBackupMode.RECOVERY_KEY,
                    actual = ConfidentialKeyBackupMode.PASSPHRASE,
                )
            )
        var localDeviceExists = false
        var currentSnapshot: ConfidentialPendingBackupSnapshot? = null
        var publishThrowable: Throwable? = null
        val discardCalls = mutableListOf<String?>()

        override fun hasLocalDevice() = localDeviceExists
        override fun currentPendingSnapshot() = currentSnapshot
        override fun fetchStatus(scope: ConfidentialKeyBackupScope) = statusOutcome
        override fun prepareRecoveryKeyBackup(scope: ConfidentialKeyBackupScope) = prepareRecoveryOutcome
        override fun preparePassphraseBackup(scope: ConfidentialKeyBackupScope, passphrase: String, iterations: Int) = preparePassphraseOutcome
        override fun publishPendingBackup(expectedIdempotencyKey: String?): ConfidentialKeyBackupOutcome<ConfidentialKeyBackupMetadata> {
            publishThrowable?.let { throw it }
            return publishOutcome
        }
        override fun deleteBackup(scope: ConfidentialKeyBackupScope) = deleteOutcome
        override fun restoreFromRelay(scope: ConfidentialKeyBackupScope, secret: ConfidentialBackupSecret) = restoreRelayOutcome
        override fun restoreFromFile(scope: ConfidentialKeyBackupScope, capsule: ByteArray, secret: ConfidentialBackupSecret) = restoreFileOutcome
        override fun discardPendingBackup(expectedIdempotencyKey: String?) { discardCalls.add(expectedIdempotencyKey) }
        override fun clearSensitiveState() { discardPendingBackup(null) }
    }

    @Test fun mobilePbkdf2PlusKvkb1SealOpensByteCompatiblyWithOpenKvkb1WithPassphrase() {
        val passphrases = listOf("Public ASCII passphrase 2026", "Public café 🔐 passphrase")
        val plaintext = "mobile-pbkdf2-cross-client-payload".toByteArray(Charsets.UTF_8)
        for ((idx, passphrase) in passphrases.withIndex()) {
            val ctx = Kvkb1Context(orgId, accountId, (idx + 1).toLong())
            val salt = Kvkb1.generateSalt()
            val derived = ConfidentialPbkdf2.derive(passphrase, salt, Kvkb1.DEFAULT_PASSPHRASE_ITERATIONS)
            val capsule = try {
                derived.withBytes { keyBytes ->
                    Kvkb1.sealKvkb1WithDerivedSecret(
                        plaintext = plaintext,
                        context = ctx,
                        derivedSecret = keyBytes,
                        kdfKind = Kvkb1.KDF_KIND_PASSPHRASE,
                        iterations = Kvkb1.DEFAULT_PASSPHRASE_ITERATIONS,
                        salt = salt,
                    )
                }
            } finally {
                derived.zeroize()
            }
            assertTrue(derived.isZeroized)
            val opened = Kvkb1.openKvkb1WithPassphrase(capsule, ctx, passphrase, Kvkb1.capsuleSha256(capsule))
            assertArrayEquals(passphrase, plaintext, opened)
        }
    }

    @Test fun vaultRestoreDevicePreservesGenerationsVerbatimAndRefusesNonEmptyOrInvalid() {
        val store = openStore()
        val authority = ConfidentialAuthorityToken()
        val cp = ConfidentialBytes("device-checkpoint-42".toByteArray())
        val http = ConfidentialBytes("http-record-42".toByteArray())
        val kmve = ConfidentialBytes("KMVE1-42".toByteArray())

        for ((host, native) in listOf(0uL to 0uL, 5uL to 0uL, 3uL to 4uL)) {
            try {
                store.restoreDevice(ConfidentialDeviceRestoreRequest(host, native, cp, http, kmve), authority)
                fail("Expected InvalidInput for host=$host native=$native")
            } catch (e: ConfidentialVaultException) {
                assertEquals(ConfidentialVaultError.InvalidInput, e.error)
            }
        }
        try {
            store.restoreDevice(
                ConfidentialDeviceRestoreRequest(
                    hostGen = 1uL,
                    nativeGen = 1uL,
                    checkpoint = ConfidentialBytes(ByteArray(ConfidentialVaultBounds.MAX_DEVICE_CHECKPOINT_BYTES + 1)),
                    httpRecord = http,
                ),
                authority,
            )
            fail("Expected Capacity")
        } catch (e: ConfidentialVaultException) {
            assertEquals(ConfidentialVaultError.Capacity, e.error)
        }
        assertNull(store.loadSnapshot().device)

        val req = ConfidentialDeviceRestoreRequest(42uL, 17uL, cp, http, kmve)
        assertEquals("[REDACTED]", req.toString())
        val ack = store.restoreDevice(req, authority)
        assertEquals(42uL, ack.hostGen)
        assertEquals(17uL, ack.nativeGen)

        val reloadedDevice = AtomicConfidentialVaultStore(base, store.vaultId, {}).loadSnapshot().device!!
        assertEquals(42uL, reloadedDevice.hostGen)
        assertEquals(17uL, reloadedDevice.nativeGen)
        assertEquals(cp, reloadedDevice.checkpoint)
        assertEquals(http, reloadedDevice.httpRecord)
        assertEquals(kmve, reloadedDevice.kmve1)

        try {
            store.restoreDevice(ConfidentialDeviceRestoreRequest(50uL, 20uL, cp, http, kmve), authority)
            fail("Expected HostStorageConflict")
        } catch (e: ConfidentialVaultException) {
            assertEquals(ConfidentialVaultError.HostStorageConflict, e.error)
        }
    }

    @Test fun secretBytesThreadSafeConcurrentReadAndZeroizeAndRedaction() {
        val secret = ConfidentialSecretBytes(ByteArray(32) { 0x5A })
        assertEquals("[REDACTED]", secret.toString())
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val failures = AtomicInteger(0)
        val futures = (0 until 3).map {
            pool.submit {
                start.await(2, TimeUnit.SECONDS)
                repeat(200) {
                    try {
                        secret.withBytes { bytes ->
                            if (bytes.size != 32 || !bytes.all { b -> b == 0x5A.toByte() }) {
                                failures.incrementAndGet()
                            }
                        }
                    } catch (_: IllegalStateException) {
                        // Expected once zeroized.
                    }
                }
            }
        }
        val zeroizer = pool.submit {
            start.await(2, TimeUnit.SECONDS)
            Thread.sleep(2)
            secret.zeroize()
        }
        start.countDown()
        futures.forEach { it.get(5, TimeUnit.SECONDS) }
        zeroizer.get(5, TimeUnit.SECONDS)
        pool.shutdownNow()
        assertEquals(0, failures.get())
        assertTrue(secret.isZeroized)

        val passSecret = ConfidentialBackupSecret.Passphrase("Very secret passphrase!")
        assertEquals("ConfidentialBackupSecret.Passphrase([REDACTED])", passSecret.toString())
        passSecret.zeroize()
        assertTrue(passSecret.isZeroized)
    }

    @Test fun publishClearsDisplayedRecoveryKeyImmediatelyBeforeNetworkAndKeepsClearedOnError() {
        val ops = FakeBackupOperations()
        val worker = ManualExecutor()
        val main = ManualExecutor()
        val model = KeyBackupModel(ops, scope, worker, main)

        model.prepareRecoveryKeyBackup()
        worker.drainAll()
        main.drainAll()
        assertNotNull(model.displayedRecoveryKey)
        assertTrue(model.hasPendingBackup)
        assertNotNull(model.pendingExportData)

        ops.currentSnapshot = ConfidentialPendingBackupSnapshot(
            backupEpoch = 1L,
            idempotencyKey = "01950000-0000-7000-8000-0000000000f1",
            capsule = "KVKB1-fake-capsule-bytes".toByteArray(),
        )
        ops.publishOutcome = ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.NetworkUnavailable)
        model.publishPendingBackup()
        assertNull(model.displayedRecoveryKey)
        assertTrue(model.busy)

        worker.drainAll()
        main.drainAll()
        assertFalse(model.busy)
        assertNull(model.displayedRecoveryKey)
        assertEquals(KeyBackupUiError.NetworkUnavailable, model.error)
        assertTrue(model.hasPendingBackup)
    }

    @Test fun publishFailureNeverAdoptsUnrelatedConcurrentSnapshot() {
        val ops = FakeBackupOperations()
        val model = KeyBackupModel(ops, scope, directExecutor, directExecutor)

        model.prepareRecoveryKeyBackup()
        assertEquals("01950000-0000-7000-8000-0000000000f1", model.pendingIdempotencyKey)

        // Simulate an unrelated concurrent backup replacing coordinator's snapshot before our publish returns.
        ops.currentSnapshot = ConfidentialPendingBackupSnapshot(
            backupEpoch = 9L,
            idempotencyKey = "01950000-0000-7000-8000-0000000000ff",
            rotatedFromIdempotencyKey = "01950000-0000-7000-8000-0000000000ee",
            capsule = "KVKB1-unrelated-capsule".toByteArray(),
        )
        ops.publishOutcome = ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.ServiceUnavailable)
        model.publishPendingBackup()

        // MUST NOT adopt the unrelated snapshot; clears stale pending UI state cleanly.
        assertFalse(model.hasPendingBackup)
        assertNull(model.pendingIdempotencyKey)
        assertNull(model.pendingExportData)
        assertEquals(KeyBackupUiError.Unavailable, model.error)
    }

    @Test fun failedReplacementPreparationClearsEarlierPendingStateAndWorkerThrowNeverSticksBusy() {
        val ops = FakeBackupOperations()
        val model = KeyBackupModel(ops, scope, directExecutor, directExecutor)

        model.prepareRecoveryKeyBackup()
        assertNotNull(model.displayedRecoveryKey)
        assertTrue(model.hasPendingBackup)

        // Replacement preparation fails -> earlier recovery key & pending backup MUST be cleared!
        ops.prepareRecoveryOutcome = ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.StorageUnavailable)
        model.prepareRecoveryKeyBackup()
        assertNull(model.displayedRecoveryKey)
        assertFalse(model.hasPendingBackup)
        assertNull(model.pendingExportData)
        assertEquals(KeyBackupUiError.Unavailable, model.error)

        // Unexpected worker throw -> busy MUST reset to false and surface Unavailable.
        ops.publishThrowable = IllegalStateException("unexpected worker crash")
        model.publishPendingBackup()
        assertFalse(model.busy)
        assertEquals(KeyBackupUiError.Unavailable, model.error)
    }

    @Test fun offMainThreadSafImportAndExportRespectLifecycleGeneration() {
        val ops = FakeBackupOperations()
        val worker = ManualExecutor()
        val main = ManualExecutor()
        val model = KeyBackupModel(ops, scope, worker, main)

        var delivered: ByteArray? = null
        val loadedBytes = "KVKB1-imported".toByteArray()
        model.importCapsuleWithReader(
            read = { loadedBytes },
            onLoaded = { delivered = it },
        )
        assertTrue(model.busy)
        worker.drainAll()
        model.clearSensitiveState()
        main.drainAll()

        // Stale completion after dismiss MUST be dropped and buffer zeroized!
        assertNull(delivered)
        assertTrue(loadedBytes.all { it == 0.toByte() })

        // Queued SAF export MUST NOT invoke writer(bytes) if clearSensitiveState() ran before worker executes!
        model.prepareRecoveryKeyBackup()
        worker.drainAll()
        main.drainAll()
        assertTrue(model.hasPendingBackup)

        var writerCalled = false
        model.exportPendingWithWriter {
            writerCalled = true
            true
        }
        model.clearSensitiveState()
        worker.drainAll()
        main.drainAll()
        assertFalse("Queued SAF export must not call writer after clearSensitiveState", writerCalled)
    }

    @Test fun failedPassphraseReplacementDiscardsPriorPendingBeforeValidationAndDeleteAuthLossWipesUiState() {
        val ops = FakeBackupOperations()
        val model = KeyBackupModel(ops, scope, directExecutor, directExecutor)

        // Prepare a recovery-key backup first.
        model.prepareRecoveryKeyBackup()
        assertNotNull(model.displayedRecoveryKey)
        assertTrue(model.hasPendingBackup)
        val priorKey = model.pendingIdempotencyKey

        // Attempt replacement passphrase with mismatch -> MUST discard prior pending backup BEFORE validation early-return!
        model.preparePassphraseBackup("first passphrase 123", "different passphrase 456")
        assertEquals(KeyBackupUiError.PassphraseMismatch, model.error)
        assertNull(model.displayedRecoveryKey)
        assertFalse(model.hasPendingBackup)
        assertNull(model.pendingExportData)
        assertNull(model.pendingIdempotencyKey)
        assertTrue(ops.discardCalls.contains(priorKey))

        // Delete failing with SignedOut (401) or Forbidden (403) wipes UI pending state & recovery key!
        for (authError in listOf(ConfidentialKeyBackupError.SignedOut, ConfidentialKeyBackupError.Forbidden)) {
            model.prepareRecoveryKeyBackup()
            assertNotNull(model.displayedRecoveryKey)
            assertTrue(model.hasPendingBackup)
            ops.deleteOutcome = ConfidentialKeyBackupOutcome.Failure(authError)
            model.deleteBackup()
            assertNull(model.displayedRecoveryKey)
            assertFalse(model.hasPendingBackup)
            assertNull(model.pendingExportData)
        }
    }

    @Test fun clearSensitiveStateDropsStaleSealAndDiscardsLateOrphanedCapsuleByIdempotencyKey() {
        val ops = FakeBackupOperations()
        val worker = ManualExecutor()
        val main = ManualExecutor()
        val model = KeyBackupModel(ops, scope, worker, main)

        val genBefore = model.lifecycleGeneration
        model.prepareRecoveryKeyBackup()
        worker.drainAll()
        // Dismiss before main callback delivers the sealed backup.
        model.clearSensitiveState()
        assertEquals(genBefore + 1L, model.lifecycleGeneration)
        assertEquals(listOf<String?>(null, null), ops.discardCalls)

        // Drain stale callback: MUST NOT repopulate UI AND MUST discard the late capsule by its exact idempotencyKey!
        main.drainAll()
        assertNull(model.displayedRecoveryKey)
        assertFalse(model.hasPendingBackup)
        assertNull(model.pendingExportData)
        assertEquals(listOf<String?>(null, null, "01950000-0000-7000-8000-0000000000f1"), ops.discardCalls)
    }

    @Test fun deleteSuccessAndTerminal409OverflowClearPendingState() {
        val ops = FakeBackupOperations()
        val model = KeyBackupModel(ops, scope, directExecutor, directExecutor)

        model.prepareRecoveryKeyBackup()
        assertTrue(model.hasPendingBackup)
        assertNotNull(model.pendingExportData)

        ops.publishOutcome = ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.EpochOverflow)
        model.publishPendingBackup()
        assertFalse(model.hasPendingBackup)
        assertNull(model.pendingExportData)
        assertEquals(KeyBackupUiError.EpochOverflow, model.error)

        model.prepareRecoveryKeyBackup()
        assertTrue(model.hasPendingBackup)
        model.deleteBackup()
        assertFalse(model.hasPendingBackup)
        assertNull(model.pendingExportData)
        assertNull(model.displayedRecoveryKey)
        assertEquals(KeyBackupUiStatus.Absent, model.status)
        assertEquals(KeyBackupUiNotice.Deleted, model.notice)
    }

    @Test fun passphraseConfirmationUsesExactUtf8ByteEqualityAndKdfMismatchHasDedicatedUiError() {
        val ops = FakeBackupOperations()
        val model = KeyBackupModel(ops, scope, directExecutor, directExecutor)

        // Composed U+00E9 vs decomposed 'e' + U+0301 differ in UTF-8 bytes and MUST be rejected.
        model.preparePassphraseBackup("caf\u00E9 passphrase!", "cafe\u0301 passphrase!")
        assertEquals(KeyBackupUiError.PassphraseMismatch, model.error)
        assertFalse(model.hasPendingBackup)

        model.preparePassphraseBackup("caf\u00E9 passphrase!", "caf\u00E9 passphrase!")
        assertNull(model.error)
        assertTrue(model.hasPendingBackup)

        // Dedicated KDF mismatch UI error (distinct from generic InvalidBackup).
        val formattedKey = Kvkb1.formatRecoveryKey(ByteArray(32) { it.toByte() })
        model.restoreFromFileWithRecoveryKey(ByteArray(64), formattedKey)
        assertEquals(KeyBackupUiError.KdfMismatchUsePassphrase, model.error)
    }
}
