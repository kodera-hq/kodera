package io.kodera.android.confidential.backup

import android.view.WindowManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.kodera.android.client.confidential.ConfidentialKeyBackupDiscarded
import io.kodera.android.client.confidential.ConfidentialKeyBackupMetadata
import io.kodera.android.domain.Kvkb1
import io.kodera.android.session.MemberState
import io.kodera.android.ui.screens.KeyBackupSheet
import io.kodera.android.ui.screens.YouScreen
import io.kodera.android.ui.theme.KoderaTheme
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeyBackupSheetDebugTests {

    @get:Rule val compose = createComposeRule()

    private val orgId = "01950000-0000-7000-8000-0000000000a1"
    private val accountId = "01950000-0000-7000-8000-0000000000b1"
    private val deviceId = "01950000-0000-7000-8000-0000000000c1"
    private val scope = ConfidentialKeyBackupScope(orgId, accountId, deviceId)
    private val directExecutor = Executor { it.run() }

    private class FakeBackupOperations : ConfidentialKeyBackupOperations {
        var localDeviceExists = false
        val discardCalls = mutableListOf<String?>()
        override fun hasLocalDevice() = localDeviceExists
        override fun fetchStatus(scope: ConfidentialKeyBackupScope) =
            ConfidentialKeyBackupOutcome.Success(ConfidentialKeyBackupStatus.Absent)
        override fun prepareRecoveryKeyBackup(scope: ConfidentialKeyBackupScope) =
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
        override fun preparePassphraseBackup(scope: ConfidentialKeyBackupScope, passphrase: String, iterations: Int) =
            prepareRecoveryKeyBackup(scope)
        override fun publishPendingBackup(expectedIdempotencyKey: String?) =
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
        override fun deleteBackup(scope: ConfidentialKeyBackupScope) =
            ConfidentialKeyBackupOutcome.Success(ConfidentialKeyBackupDiscarded(nextBackupEpoch = 2L))
        override fun restoreFromRelay(scope: ConfidentialKeyBackupScope, secret: ConfidentialBackupSecret) =
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.AuthenticationFailed)
        override fun restoreFromFile(scope: ConfidentialKeyBackupScope, capsule: ByteArray, secret: ConfidentialBackupSecret) =
            ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.AuthenticationFailed)
        override fun discardPendingBackup(expectedIdempotencyKey: String?) { discardCalls.add(expectedIdempotencyKey) }
        override fun clearSensitiveState() { discardPendingBackup(null) }
    }

    @After fun resetDebugFactory() {
        KeyBackupEntryGate.setDebugModelFactory(null)
    }

    @Test fun keyBackupSheetRedactsRecoveryKeyOnBackgroundLifecycleAndWiresExportAndFileImport() {
        val ops = FakeBackupOperations()
        val model = KeyBackupModel(ops, scope, directExecutor, directExecutor)
        val fakeOwner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        var exportedBytes: ByteArray? = null
        val importedFixture = "KVKB1-imported-file".toByteArray()

        compose.setContent {
            KoderaTheme {
                CompositionLocalProvider(LocalLifecycleOwner provides fakeOwner) {
                    KeyBackupSheet(
                        model = model,
                        onDismissRequest = {},
                        onExportFile = { bytes, done ->
                            exportedBytes = bytes.copyOf()
                            done(true)
                        },
                        onImportFile = { deliver -> deliver(importedFixture) },
                    )
                }
            }
        }

        // ModalBottomSheet's own dialog window MUST carry FLAG_SECURE via SecureFlagPolicy.SecureOn!
        val sheetDialog = ShadowDialog.getLatestDialog()
        assertNotNull("Expected ModalBottomSheet dialog window", sheetDialog)
        val sheetWindowFlags = sheetDialog!!.window!!.attributes.flags
        assertTrue(
            "KeyBackupSheet window must set FLAG_SECURE",
            (sheetWindowFlags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
        )

        // Generate recovery key -> visible while RESUMED.
        compose.onNodeWithTag("key-backup-prepare-recovery").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("key-backup-recovery-key-value").performScrollTo().assertIsDisplayed()

        // ON_PAUSE hides/redacts BOTH generated AND manually entered recovery key fields from composition.
        compose.runOnUiThread {
            fakeOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        }
        compose.waitForIdle()
        compose.onNodeWithTag("key-backup-recovery-key-redacted").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("key-backup-recovery-key-value").assertDoesNotExist()
        compose.onNodeWithTag("key-backup-restore-recovery-redacted").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("key-backup-restore-recovery-input").assertDoesNotExist()

        // ON_RESUME restores visibility.
        compose.runOnUiThread {
            fakeOwner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
        compose.waitForIdle()
        compose.onNodeWithTag("key-backup-recovery-key-value").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("key-backup-restore-recovery-input").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("key-backup-restore-recovery-toggle").performScrollTo().assertIsDisplayed()

        // Offline .kvkb1 export hook works.
        compose.onNodeWithTag("key-backup-export-file").performScrollTo().performClick()
        compose.waitForIdle()
        assertArrayEquals("KVKB1-fake-capsule-bytes".toByteArray(), exportedBytes)
        assertEquals(KeyBackupUiNotice.Exported, model.notice)

        // Offline file import hook works.
        compose.onNodeWithTag("key-backup-import-file").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("key-backup-imported-file-ready").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("key-backup-restore-file").performScrollTo().assertIsDisplayed()
    }

    @Test fun keyBackupSheetHidesRestoreActionsWhenLocalDeviceAlreadyExists() {
        val ops = FakeBackupOperations().apply { localDeviceExists = true }
        val model = KeyBackupModel(ops, scope, directExecutor, directExecutor)
        compose.setContent {
            KoderaTheme {
                KeyBackupSheet(model = model, onDismissRequest = {})
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("key-backup-restore-blocked-local-device").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("key-backup-restore-relay").assertDoesNotExist()
        compose.onNodeWithTag("key-backup-import-file").assertDoesNotExist()
    }

    @Test fun debugYouScreenShowsKeyBackupEntryWhenFactoryIsConfigured() {
        val ops = FakeBackupOperations()
        KeyBackupEntryGate.setDebugModelFactory { KeyBackupModel(ops, scope, directExecutor, directExecutor) }
        compose.setContent {
            KoderaTheme {
                YouScreen(
                    member = MemberState.Loaded("Ada Martin", "Kodera"),
                    onRetry = {},
                    onCheckAgain = {},
                    onSignOut = {},
                )
            }
        }
        compose.onNodeWithText("Key backup").assertIsDisplayed()
    }
}
