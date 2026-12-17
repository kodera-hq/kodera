package io.kodera.android.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.kodera.android.R
import io.kodera.android.confidential.backup.ConfidentialKeyBackupMode
import io.kodera.android.confidential.backup.KeyBackupModel
import io.kodera.android.confidential.backup.KeyBackupUiStatus
import io.kodera.android.domain.Kvkb1
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonSize
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KCard
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.kit.KTextField
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens
import java.io.ByteArrayOutputStream
import java.util.Arrays

@Composable
internal fun KeyBackupSheet(
    model: KeyBackupModel,
    onDismissRequest: () -> Unit,
    onExportFile: ((ByteArray, (Boolean) -> Unit) -> Unit)? = null,
    onImportFile: (((ByteArray?) -> Unit) -> Unit)? = null,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val palette = LocalKoderaPalette.current

    var passphrase by remember(model) { mutableStateOf("") }
    var confirmPassphrase by remember(model) { mutableStateOf("") }
    var restoreRecoveryKey by remember(model) { mutableStateOf("") }
    var showRestoreRecoveryKey by remember(model) { mutableStateOf(false) }
    var restorePassphrase by remember(model) { mutableStateOf("") }
    var importedCapsule by remember(model) { mutableStateOf<ByteArray?>(null) }

    fun clearImportedCapsule() {
        importedCapsule?.let { Arrays.fill(it, 0.toByte()) }
        importedCapsule = null
    }

    fun clearLocalInputs() {
        passphrase = ""
        confirmPassphrase = ""
        restoreRecoveryKey = ""
        showRestoreRecoveryKey = false
        restorePassphrase = ""
        clearImportedCapsule()
    }

    // Protect backup and recovery secrets against screenshots and recents snapshots while open.
    DisposableEffect(context) {
        val window = context.findHostActivity()?.window
        val hadFlagSecure = window != null &&
            (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            if (window != null && !hadFlagSecure) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }

    // Hide/redact both generated and entered recovery keys whenever the screen is not resumed.
    DisposableEffect(lifecycleOwner, model) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    showRestoreRecoveryKey = false
                    model.onLifecycleVisibilityChanged(isResumed = false)
                }
                Lifecycle.Event.ON_RESUME ->
                    model.onLifecycleVisibilityChanged(isResumed = true)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(model) {
        onDispose {
            clearLocalInputs()
            model.clearSensitiveState()
        }
    }

    LaunchedEffect(model) {
        if (model.status == KeyBackupUiStatus.Idle) {
            model.refreshStatus()
        }
    }

    // Offload SAF file writes off the UI thread while honoring lifecycleGeneration.
    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        model.exportPendingWithWriter { bytes -> writeBytesToUri(context, uri, bytes) }
    }

    // Offload bounded SAF file reads off the UI thread while honoring lifecycleGeneration.
    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        model.importCapsuleWithReader(
            read = { readBoundedCapsuleFromUri(context, uri) },
            onLoaded = { loaded ->
                clearImportedCapsule()
                importedCapsule = loaded
            },
        )
    }

    val dismiss = {
        if (!model.busy) {
            clearLocalInputs()
            model.clearSensitiveState()
            onDismissRequest()
        }
    }

    KSheet(
        onDismissRequest = dismiss,
        title = stringResource(R.string.key_backup_title),
        subtitle = stringResource(R.string.key_backup_subtitle),
        skipPartiallyExpanded = true,
        securePolicy = SecureFlagPolicy.SecureOn,
    ) {
        KeyBackupStatusCard(model)

        model.notice?.let { notice ->
            KBanner(
                message = stringResource(notice.messageRes),
                tone = KBannerTone.Info,
                modifier = Modifier.fillMaxWidth()
                    .testTag("key-backup-notice")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        model.error?.let { error ->
            KBanner(
                message = stringResource(error.messageRes),
                tone = KBannerTone.Warn,
                modifier = Modifier.fillMaxWidth()
                    .testTag("key-backup-error")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        // Create backup section
        KCard(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(R.string.key_backup_create_section),
                style = NativeTypography.mobile.headline,
                color = palette.ink,
            )
            ModeSelectorRow(
                selected = model.createMode,
                enabled = !model.busy,
                tagPrefix = "create",
                onSelect = { mode ->
                    passphrase = ""
                    confirmPassphrase = ""
                    model.selectCreateMode(mode)
                },
            )
            when (model.createMode) {
                ConfidentialKeyBackupMode.RECOVERY_KEY -> {
                    KButton(
                        label = stringResource(R.string.key_backup_prepare_recovery),
                        onClick = { model.prepareRecoveryKeyBackup() },
                        loading = model.busy,
                        enabled = !model.busy,
                        fullWidth = true,
                        modifier = Modifier.testTag("key-backup-prepare-recovery"),
                    )
                }
                ConfidentialKeyBackupMode.PASSPHRASE -> {
                    KTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        label = stringResource(R.string.key_backup_passphrase_label),
                        enabled = !model.busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false,
                        ),
                        modifier = Modifier.fillMaxWidth().testTag("key-backup-create-passphrase"),
                    )
                    KTextField(
                        value = confirmPassphrase,
                        onValueChange = { confirmPassphrase = it },
                        label = stringResource(R.string.key_backup_passphrase_confirm_label),
                        enabled = !model.busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false,
                        ),
                        modifier = Modifier.fillMaxWidth().testTag("key-backup-create-passphrase-confirm"),
                    )
                    KButton(
                        label = stringResource(R.string.key_backup_prepare_passphrase),
                        onClick = {
                            val p = passphrase
                            val c = confirmPassphrase
                            passphrase = ""
                            confirmPassphrase = ""
                            model.preparePassphraseBackup(p, c)
                        },
                        loading = model.busy,
                        enabled = !model.busy && passphrase.isNotEmpty() && confirmPassphrase.isNotEmpty(),
                        fullWidth = true,
                        modifier = Modifier.testTag("key-backup-prepare-passphrase"),
                    )
                }
            }

            val recoveryKey = model.displayedRecoveryKey
            if (recoveryKey != null) {
                Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                    Text(
                        text = stringResource(R.string.key_backup_recovery_key_label),
                        style = NativeTypography.mobile.footnote,
                        color = palette.ink2,
                    )
                    if (model.recoveryKeyHiddenForBackground) {
                        Text(
                            text = stringResource(R.string.key_backup_recovery_key_hidden),
                            style = NativeTypography.mobile.bodyCompact,
                            color = palette.ink3,
                            modifier = Modifier.testTag("key-backup-recovery-key-redacted"),
                        )
                    } else {
                        Text(
                            text = recoveryKey,
                            style = NativeTypography.mobile.bodyCompact,
                            color = palette.ink,
                            modifier = Modifier.testTag("key-backup-recovery-key-value"),
                        )
                    }
                }
            }

            if (model.hasPendingBackup) {
                KButton(
                    label = stringResource(R.string.key_backup_publish_action),
                    onClick = { model.publishPendingBackup() },
                    loading = model.busy,
                    enabled = !model.busy,
                    fullWidth = true,
                    modifier = Modifier.testTag("key-backup-publish"),
                )
                KButton(
                    label = stringResource(R.string.key_backup_export_file_action),
                    onClick = {
                        val bytes = model.pendingExportData
                        if (bytes == null) {
                            model.markExportResult(false)
                        } else if (onExportFile != null) {
                            onExportFile(bytes) { ok ->
                                Arrays.fill(bytes, 0.toByte())
                                model.markExportResult(ok)
                            }
                        } else {
                            Arrays.fill(bytes, 0.toByte())
                            val epoch = model.pendingBackupEpoch ?: 1L
                            createDocumentLauncher.launch("kodera-backup-v$epoch.kvkb1")
                        }
                    },
                    variant = KButtonVariant.Secondary,
                    enabled = !model.busy,
                    fullWidth = true,
                    modifier = Modifier.testTag("key-backup-export-file"),
                )
                KButton(
                    label = stringResource(R.string.key_backup_discard_pending_action),
                    onClick = { model.discardPendingBackup() },
                    variant = KButtonVariant.Tertiary,
                    enabled = !model.busy,
                    fullWidth = true,
                    modifier = Modifier.testTag("key-backup-discard-pending"),
                )
            }
        }

        // Restore backup section — disabled/hidden when a local device already exists in the vault.
        KCard(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(R.string.key_backup_restore_section),
                style = NativeTypography.mobile.headline,
                color = palette.ink,
            )
            if (model.hasLocalDevice) {
                Text(
                    text = stringResource(R.string.key_backup_error_vault_not_empty),
                    style = NativeTypography.mobile.footnote,
                    color = palette.ink2,
                    modifier = Modifier.testTag("key-backup-restore-blocked-local-device"),
                )
            } else {
                ModeSelectorRow(
                    selected = model.restoreMode,
                    enabled = !model.busy,
                    tagPrefix = "restore",
                    onSelect = { mode ->
                        restoreRecoveryKey = ""
                        showRestoreRecoveryKey = false
                        restorePassphrase = ""
                        model.selectRestoreMode(mode)
                    },
                )
                when (model.restoreMode) {
                    ConfidentialKeyBackupMode.RECOVERY_KEY -> {
                        if (model.recoveryKeyHiddenForBackground) {
                            Text(
                                text = stringResource(R.string.key_backup_recovery_key_hidden),
                                style = NativeTypography.mobile.bodyCompact,
                                color = palette.ink3,
                                modifier = Modifier.testTag("key-backup-restore-recovery-redacted"),
                            )
                        } else {
                            KTextField(
                                value = restoreRecoveryKey,
                                onValueChange = { restoreRecoveryKey = it },
                                label = stringResource(R.string.key_backup_restore_recovery_label),
                                enabled = !model.busy,
                                visualTransformation = if (showRestoreRecoveryKey) {
                                    VisualTransformation.None
                                } else {
                                    PasswordVisualTransformation()
                                },
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Password,
                                    autoCorrectEnabled = false,
                                ),
                                modifier = Modifier.fillMaxWidth().testTag("key-backup-restore-recovery-input"),
                            )
                            KButton(
                                label = stringResource(
                                    if (showRestoreRecoveryKey) {
                                        R.string.key_backup_hide_recovery_key
                                    } else {
                                        R.string.key_backup_show_recovery_key
                                    }
                                ),
                                onClick = { showRestoreRecoveryKey = !showRestoreRecoveryKey },
                                variant = KButtonVariant.Tertiary,
                                size = KButtonSize.Sm,
                                enabled = !model.busy,
                                modifier = Modifier.testTag("key-backup-restore-recovery-toggle"),
                            )
                        }
                    }
                    ConfidentialKeyBackupMode.PASSPHRASE -> {
                        KTextField(
                            value = restorePassphrase,
                            onValueChange = { restorePassphrase = it },
                            label = stringResource(R.string.key_backup_restore_passphrase_label),
                            enabled = !model.busy,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Password,
                                autoCorrectEnabled = false,
                            ),
                            modifier = Modifier.fillMaxWidth().testTag("key-backup-restore-passphrase-input"),
                        )
                    }
                }

                val hasRestoreInput = when (model.restoreMode) {
                    ConfidentialKeyBackupMode.RECOVERY_KEY -> restoreRecoveryKey.isNotBlank()
                    ConfidentialKeyBackupMode.PASSPHRASE -> restorePassphrase.isNotEmpty()
                }

                KButton(
                    label = stringResource(R.string.key_backup_restore_from_server),
                    onClick = {
                        when (model.restoreMode) {
                            ConfidentialKeyBackupMode.RECOVERY_KEY -> {
                                val key = restoreRecoveryKey
                                restoreRecoveryKey = ""
                                showRestoreRecoveryKey = false
                                model.restoreFromRelayWithRecoveryKey(key)
                            }
                            ConfidentialKeyBackupMode.PASSPHRASE -> {
                                val pass = restorePassphrase
                                restorePassphrase = ""
                                model.restoreFromRelayWithPassphrase(pass)
                            }
                        }
                    },
                    variant = KButtonVariant.Secondary,
                    loading = model.busy,
                    enabled = !model.busy && hasRestoreInput,
                    fullWidth = true,
                    modifier = Modifier.testTag("key-backup-restore-relay"),
                )

                KButton(
                    label = stringResource(R.string.key_backup_import_file_action),
                    onClick = {
                        if (onImportFile != null) {
                            onImportFile { loaded ->
                                if (loaded == null) {
                                    model.markImportFailed()
                                } else {
                                    clearImportedCapsule()
                                    importedCapsule = loaded.copyOf()
                                }
                            }
                        } else {
                            openDocumentLauncher.launch(arrayOf("application/octet-stream", "*/*"))
                        }
                    },
                    variant = KButtonVariant.Secondary,
                    enabled = !model.busy,
                    fullWidth = true,
                    modifier = Modifier.testTag("key-backup-import-file"),
                )

                val loadedFile = importedCapsule
                if (loadedFile != null) {
                    Text(
                        text = stringResource(R.string.key_backup_imported_file_ready),
                        style = NativeTypography.mobile.footnote,
                        color = palette.ink2,
                        modifier = Modifier.testTag("key-backup-imported-file-ready"),
                    )
                    KButton(
                        label = stringResource(R.string.key_backup_restore_from_file),
                        onClick = {
                            val bytes = loadedFile.copyOf()
                            clearImportedCapsule()
                            try {
                                when (model.restoreMode) {
                                    ConfidentialKeyBackupMode.RECOVERY_KEY -> {
                                        val key = restoreRecoveryKey
                                        restoreRecoveryKey = ""
                                        showRestoreRecoveryKey = false
                                        model.restoreFromFileWithRecoveryKey(bytes, key)
                                    }
                                    ConfidentialKeyBackupMode.PASSPHRASE -> {
                                        val pass = restorePassphrase
                                        restorePassphrase = ""
                                        model.restoreFromFileWithPassphrase(bytes, pass)
                                    }
                                }
                            } finally {
                                Arrays.fill(bytes, 0.toByte())
                            }
                        },
                        loading = model.busy,
                        enabled = !model.busy && hasRestoreInput,
                        fullWidth = true,
                        modifier = Modifier.testTag("key-backup-restore-file"),
                    )
                }
            }
        }

        if (model.status is KeyBackupUiStatus.Present) {
            KButton(
                label = stringResource(R.string.key_backup_delete_action),
                onClick = { model.deleteBackup() },
                variant = KButtonVariant.Destructive,
                loading = model.busy,
                enabled = !model.busy,
                fullWidth = true,
                modifier = Modifier.testTag("key-backup-delete"),
            )
        }

        KButton(
            label = stringResource(R.string.kit_sheet_close),
            onClick = dismiss,
            variant = KButtonVariant.Secondary,
            enabled = !model.busy,
            fullWidth = true,
        )
    }
}

@Composable
private fun KeyBackupStatusCard(model: KeyBackupModel) {
    val palette = LocalKoderaPalette.current
    KCard(modifier = Modifier.fillMaxWidth()) {
        val text = when (val status = model.status) {
            KeyBackupUiStatus.Idle, KeyBackupUiStatus.Loading ->
                stringResource(R.string.key_backup_status_loading)
            KeyBackupUiStatus.Absent ->
                stringResource(R.string.key_backup_status_absent)
            is KeyBackupUiStatus.Present ->
                stringResource(R.string.key_backup_status_present, status.metadata.backupEpoch)
        }
        Text(
            text = text,
            style = NativeTypography.mobile.bodyCompact,
            color = palette.ink,
            modifier = Modifier.testTag("key-backup-status"),
        )
    }
}

@Composable
private fun ModeSelectorRow(
    selected: ConfidentialKeyBackupMode,
    enabled: Boolean,
    tagPrefix: String,
    onSelect: (ConfidentialKeyBackupMode) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        KButton(
            label = stringResource(R.string.key_backup_mode_recovery_key),
            onClick = { onSelect(ConfidentialKeyBackupMode.RECOVERY_KEY) },
            variant = if (selected == ConfidentialKeyBackupMode.RECOVERY_KEY) {
                KButtonVariant.Primary
            } else {
                KButtonVariant.Secondary
            },
            size = KButtonSize.Sm,
            enabled = enabled,
            modifier = Modifier.weight(1f).testTag("key-backup-$tagPrefix-mode-recovery"),
        )
        KButton(
            label = stringResource(R.string.key_backup_mode_passphrase),
            onClick = { onSelect(ConfidentialKeyBackupMode.PASSPHRASE) },
            variant = if (selected == ConfidentialKeyBackupMode.PASSPHRASE) {
                KButtonVariant.Primary
            } else {
                KButtonVariant.Secondary
            },
            size = KButtonSize.Sm,
            enabled = enabled,
            modifier = Modifier.weight(1f).testTag("key-backup-$tagPrefix-mode-passphrase"),
        )
    }
}

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}

private fun writeBytesToUri(context: Context, uri: Uri, bytes: ByteArray): Boolean = try {
    val out = context.contentResolver.openOutputStream(uri, "wt") ?: return false
    out.use { stream ->
        stream.write(bytes)
        stream.flush()
    }
    true
} catch (_: Exception) {
    false
}

private fun readBoundedCapsuleFromUri(context: Context, uri: Uri): ByteArray? = try {
    val maxBytes = Kvkb1.MAX_PLAINTEXT_BYTES + 4096
    val input = context.contentResolver.openInputStream(uri) ?: return null
    input.use { stream ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8_192)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        out.toByteArray().takeIf { it.isNotEmpty() }
    }
} catch (_: Exception) {
    null
}
