package io.kodera.android.confidential.backup

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.kodera.android.BuildConfig
import io.kodera.android.R
import io.kodera.android.client.confidential.ConfidentialKeyBackupMetadata
import io.kodera.android.confidential.vault.ConfidentialRelayAppFeatureGate
import io.kodera.android.confidential.vault.ConfidentialSecretBytes
import io.kodera.android.domain.Kvkb1
import io.kodera.android.domain.Kvkb1Failure
import java.util.Arrays
import java.util.concurrent.Executor

sealed interface KeyBackupUiStatus {
    data object Idle : KeyBackupUiStatus
    data object Loading : KeyBackupUiStatus
    data object Absent : KeyBackupUiStatus
    data class Present(val metadata: ConfidentialKeyBackupMetadata) : KeyBackupUiStatus
}

enum class KeyBackupUiNotice(@param:StringRes val messageRes: Int) {
    Published(R.string.key_backup_notice_published),
    Deleted(R.string.key_backup_notice_deleted),
    Restored(R.string.key_backup_notice_restored),
    Exported(R.string.key_backup_notice_exported),
}

enum class KeyBackupUiError(@param:StringRes val messageRes: Int) {
    RelayDisabled(R.string.key_backup_error_disabled),
    SignedOut(R.string.key_backup_error_signed_out),
    BackupNotFound(R.string.key_backup_error_not_found),
    AuthenticationFailed(R.string.key_backup_error_auth_failed),
    KdfMismatchUsePassphrase(R.string.key_backup_error_kdf_mismatch_use_passphrase),
    KdfMismatchUseRecoveryKey(R.string.key_backup_error_kdf_mismatch_use_recovery_key),
    InvalidBackup(R.string.key_backup_error_invalid_backup),
    ScopeMismatch(R.string.key_backup_error_scope_mismatch),
    PassphraseMismatch(R.string.key_backup_error_passphrase_mismatch),
    PassphraseInvalid(R.string.key_backup_error_passphrase_invalid),
    RecoveryKeyInvalid(R.string.key_backup_error_recovery_key_invalid),
    VaultNotEmpty(R.string.key_backup_error_vault_not_empty),
    FenceFailed(R.string.key_backup_error_fence_failed),
    CommittedDuringAbort(R.string.key_backup_error_committed_during_abort),
    Conflict(R.string.key_backup_error_conflict),
    EpochOverflow(R.string.key_backup_error_epoch_overflow),
    NoPendingBackup(R.string.key_backup_error_no_pending),
    NetworkUnavailable(R.string.key_backup_error_network),
    FileIoFailed(R.string.key_backup_error_file_io),
    Unavailable(R.string.key_backup_error_unavailable),
}

/**
 * Release fail-closed entry gate and Debug-only factory seam for Profile/"You" key backup UI.
 * In Release builds (`BuildConfig.DEBUG == false`), [isAvailable] is always `false`,
 * [setDebugModelFactory] is a no-op, and [currentFactory] always returns `null`.
 */
object KeyBackupEntryGate {
    @Volatile
    private var debugModelFactory: (() -> KeyBackupModel?)? = null

    fun isAvailable(flagValue: String? = null): Boolean =
        BuildConfig.DEBUG && ConfidentialRelayAppFeatureGate.create(flagValue).isEnabled

    fun setDebugModelFactory(factory: (() -> KeyBackupModel?)?) {
        if (!BuildConfig.DEBUG) return
        debugModelFactory = factory
    }

    fun currentFactory(): (() -> KeyBackupModel?)? {
        if (!BuildConfig.DEBUG) return null
        return debugModelFactory
    }
}

/**
 * Pure, unit-testable state holder for KVKB1 key backup and fenced restore UI.
 *
 * Security invariants:
 * - Clears [displayedRecoveryKey] immediately at the start of [publishPendingBackup], before any
 *   network I/O completes, and keeps it cleared on error.
 * - Increments monotonic [lifecycleGeneration] in [clearSensitiveState] and checks it after every
 *   async callback so stale completions never repopulate [displayedRecoveryKey] or pending state.
 * - Discards prior pending backup before preparing a replacement so a failed preparation never
 *   leaves mismatched credentials and capsules.
 * - Binds publish-failure snapshot adoption strictly to the original attempt's idempotency key.
 * - Wraps every worker task in a catch-all so unexpected exceptions never leave [busy] stuck true.
 * - Compares passphrase confirmations using exact UTF-8 byte equality.
 */
class KeyBackupModel(
    private val coordinator: ConfidentialKeyBackupOperations,
    private val scope: ConfidentialKeyBackupScope,
    private val workerExecutor: Executor,
    private val mainExecutor: Executor,
) {
    var status by mutableStateOf<KeyBackupUiStatus>(KeyBackupUiStatus.Idle)
        private set
    var hasLocalDevice by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var createMode by mutableStateOf(ConfidentialKeyBackupMode.RECOVERY_KEY)
        private set
    var restoreMode by mutableStateOf(ConfidentialKeyBackupMode.RECOVERY_KEY)
        private set
    var displayedRecoveryKey by mutableStateOf<String?>(null)
        private set
    var recoveryKeyHiddenForBackground by mutableStateOf(false)
        private set
    var hasPendingBackup by mutableStateOf(false)
        private set
    var pendingBackupEpoch by mutableStateOf<Long?>(null)
        private set
    var pendingIdempotencyKey by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<KeyBackupUiError?>(null)
        private set
    var notice by mutableStateOf<KeyBackupUiNotice?>(null)
        private set

    private var pendingExportRaw: ByteArray? = null
    var pendingExportData: ByteArray?
        get() = pendingExportRaw?.copyOf()
        private set(value) {
            pendingExportRaw?.let { Arrays.fill(it, 0.toByte()) }
            pendingExportRaw = value?.copyOf()
        }

    @Volatile
    var lifecycleGeneration: Long = 0L
        private set

    fun selectCreateMode(mode: ConfidentialKeyBackupMode) {
        createMode = mode
        error = null
    }

    fun selectRestoreMode(mode: ConfidentialKeyBackupMode) {
        restoreMode = mode
        error = null
    }

    fun onLifecycleVisibilityChanged(isResumed: Boolean) {
        recoveryKeyHiddenForBackground = !isResumed
    }

    fun refreshStatus() {
        val gen = lifecycleGeneration
        status = KeyBackupUiStatus.Loading
        busy = true
        error = null
        runWorker(gen) {
            val localDeviceExists = coordinator.hasLocalDevice()
            val outcome = coordinator.fetchStatus(scope)
            mainExecutor.execute {
                if (lifecycleGeneration != gen) return@execute
                busy = false
                hasLocalDevice = localDeviceExists
                when (outcome) {
                    is ConfidentialKeyBackupOutcome.Success -> {
                        status = when (val value = outcome.value) {
                            ConfidentialKeyBackupStatus.Absent -> KeyBackupUiStatus.Absent
                            is ConfidentialKeyBackupStatus.Present -> KeyBackupUiStatus.Present(value.metadata)
                        }
                    }
                    is ConfidentialKeyBackupOutcome.Failure -> {
                        status = KeyBackupUiStatus.Idle
                        error = mapError(outcome.error, createMode)
                    }
                }
            }
        }
    }

    fun prepareRecoveryKeyBackup() {
        // Discard any earlier pending capsule/recovery key synchronously before preparing a replacement.
        val previousKey = pendingIdempotencyKey
        displayedRecoveryKey = null
        clearPendingUiState()
        if (previousKey != null) coordinator.discardPendingBackup(previousKey) else coordinator.discardPendingBackup()
        val gen = lifecycleGeneration
        busy = true
        error = null
        notice = null
        runWorker(gen) {
            val outcome = coordinator.prepareRecoveryKeyBackup(scope)
            mainExecutor.execute {
                if (lifecycleGeneration != gen) {
                    if (outcome is ConfidentialKeyBackupOutcome.Success) {
                        coordinator.discardPendingBackup(outcome.value.idempotencyKey)
                    }
                    return@execute
                }
                busy = false
                when (outcome) {
                    is ConfidentialKeyBackupOutcome.Success -> {
                        displayedRecoveryKey = outcome.value.formattedRecoveryKey
                        hasPendingBackup = true
                        pendingExportData = outcome.value.capsule
                        pendingBackupEpoch = outcome.value.backupEpoch
                        pendingIdempotencyKey = outcome.value.idempotencyKey
                    }
                    is ConfidentialKeyBackupOutcome.Failure -> {
                        error = mapError(outcome.error, ConfidentialKeyBackupMode.RECOVERY_KEY)
                    }
                }
            }
        }
    }

    fun preparePassphraseBackup(
        passphrase: String,
        confirmPassphrase: String,
        iterations: Int = Kvkb1.DEFAULT_PASSPHRASE_ITERATIONS,
    ) {
        // Discard any earlier pending capsule/recovery key BEFORE validating the replacement passphrase.
        val previousKey = pendingIdempotencyKey
        displayedRecoveryKey = null
        clearPendingUiState()
        if (previousKey != null) coordinator.discardPendingBackup(previousKey) else coordinator.discardPendingBackup()
        error = null
        notice = null
        if (!passphrasesEqualUtf8(passphrase, confirmPassphrase)) {
            error = KeyBackupUiError.PassphraseMismatch
            return
        }
        if (!ConfidentialKeyBackupCoordinator.isValidPassphraseSyntax(passphrase)) {
            error = KeyBackupUiError.PassphraseInvalid
            return
        }
        val gen = lifecycleGeneration
        busy = true
        runWorker(gen) {
            val outcome = coordinator.preparePassphraseBackup(scope, passphrase, iterations)
            mainExecutor.execute {
                if (lifecycleGeneration != gen) {
                    if (outcome is ConfidentialKeyBackupOutcome.Success) {
                        coordinator.discardPendingBackup(outcome.value.idempotencyKey)
                    }
                    return@execute
                }
                busy = false
                when (outcome) {
                    is ConfidentialKeyBackupOutcome.Success -> {
                        displayedRecoveryKey = null
                        hasPendingBackup = true
                        pendingExportData = outcome.value.capsule
                        pendingBackupEpoch = outcome.value.backupEpoch
                        pendingIdempotencyKey = outcome.value.idempotencyKey
                    }
                    is ConfidentialKeyBackupOutcome.Failure -> {
                        error = mapError(outcome.error, ConfidentialKeyBackupMode.PASSPHRASE)
                    }
                }
            }
        }
    }

    fun publishPendingBackup() {
        // Clear recovery key immediately before network I/O begins, and keep cleared on error.
        displayedRecoveryKey = null
        val gen = lifecycleGeneration
        val expectedIdempotencyKey = pendingIdempotencyKey
        busy = true
        error = null
        notice = null
        runWorker(gen) {
            val outcome = coordinator.publishPendingBackup(expectedIdempotencyKey)
            val currentSnapshot = if (outcome is ConfidentialKeyBackupOutcome.Failure &&
                !isTerminalPublishError(outcome.error)) {
                coordinator.currentPendingSnapshot()
            } else {
                null
            }
            mainExecutor.execute {
                if (lifecycleGeneration != gen) return@execute
                busy = false
                when (outcome) {
                    is ConfidentialKeyBackupOutcome.Success -> {
                        if (pendingIdempotencyKey == expectedIdempotencyKey || expectedIdempotencyKey == null) {
                            clearPendingUiState()
                        }
                        status = KeyBackupUiStatus.Present(outcome.value)
                        notice = KeyBackupUiNotice.Published
                    }
                    is ConfidentialKeyBackupOutcome.Failure -> {
                        if (isTerminalPublishError(outcome.error)) {
                            if (pendingIdempotencyKey == expectedIdempotencyKey || expectedIdempotencyKey == null) {
                                clearPendingUiState()
                            }
                        } else if (expectedIdempotencyKey != null && pendingIdempotencyKey == expectedIdempotencyKey) {
                            // Adopt a snapshot ONLY when bound to our original attempt (same key or rotated from it).
                            val boundSnapshot = currentSnapshot?.takeIf { snap ->
                                snap.idempotencyKey == expectedIdempotencyKey ||
                                    snap.rotatedFromIdempotencyKey == expectedIdempotencyKey
                            }
                            if (boundSnapshot != null) {
                                hasPendingBackup = true
                                pendingBackupEpoch = boundSnapshot.backupEpoch
                                pendingIdempotencyKey = boundSnapshot.idempotencyKey
                                pendingExportData = boundSnapshot.capsule
                            } else {
                                // Snapshot is absent or belongs to an unrelated concurrent backup: clear our stale pending UI state.
                                clearPendingUiState()
                            }
                        }
                        error = mapError(outcome.error, createMode)
                    }
                }
            }
        }
    }

    fun deleteBackup() {
        val gen = lifecycleGeneration
        busy = true
        error = null
        notice = null
        runWorker(gen) {
            val outcome = coordinator.deleteBackup(scope)
            mainExecutor.execute {
                if (lifecycleGeneration != gen) return@execute
                busy = false
                when (outcome) {
                    is ConfidentialKeyBackupOutcome.Success -> {
                        displayedRecoveryKey = null
                        clearPendingUiState()
                        status = KeyBackupUiStatus.Absent
                        notice = KeyBackupUiNotice.Deleted
                    }
                    is ConfidentialKeyBackupOutcome.Failure -> {
                        if (outcome.error == ConfidentialKeyBackupError.SignedOut ||
                            outcome.error == ConfidentialKeyBackupError.Forbidden) {
                            displayedRecoveryKey = null
                            clearPendingUiState()
                        }
                        error = mapError(outcome.error, createMode)
                    }
                }
            }
        }
    }

    fun restoreFromRelayWithRecoveryKey(formattedKey: String) {
        val secret = parseRecoveryKeySecret(formattedKey) ?: run {
            error = KeyBackupUiError.RecoveryKeyInvalid
            return
        }
        runRestore(secret) { coordinator.restoreFromRelay(scope, it) }
    }

    fun restoreFromRelayWithPassphrase(passphrase: String) {
        if (!ConfidentialKeyBackupCoordinator.isValidPassphraseSyntax(passphrase)) {
            error = KeyBackupUiError.PassphraseInvalid
            return
        }
        val secret = ConfidentialBackupSecret.Passphrase(passphrase)
        runRestore(secret) { coordinator.restoreFromRelay(scope, it) }
    }

    fun restoreFromFileWithRecoveryKey(capsule: ByteArray, formattedKey: String) {
        val secret = parseRecoveryKeySecret(formattedKey) ?: run {
            error = KeyBackupUiError.RecoveryKeyInvalid
            return
        }
        val copy = capsule.copyOf()
        runRestore(secret) {
            try {
                coordinator.restoreFromFile(scope, copy, it)
            } finally {
                Arrays.fill(copy, 0.toByte())
            }
        }
    }

    fun restoreFromFileWithPassphrase(capsule: ByteArray, passphrase: String) {
        if (!ConfidentialKeyBackupCoordinator.isValidPassphraseSyntax(passphrase)) {
            error = KeyBackupUiError.PassphraseInvalid
            return
        }
        val secret = ConfidentialBackupSecret.Passphrase(passphrase)
        val copy = capsule.copyOf()
        runRestore(secret) {
            try {
                coordinator.restoreFromFile(scope, copy, it)
            } finally {
                Arrays.fill(copy, 0.toByte())
            }
        }
    }

    /** Offloads SAF `.kvkb1` export off the main thread while honoring [lifecycleGeneration]. */
    fun exportPendingWithWriter(write: (ByteArray) -> Boolean) {
        val bytes = pendingExportData ?: run {
            markExportResult(false)
            return
        }
        val gen = lifecycleGeneration
        busy = true
        error = null
        notice = null
        runWorker(gen) {
            val wrote = try {
                // Re-check lifecycleGeneration BEFORE invoking writer(bytes) so dismiss aborts queued writes.
                if (lifecycleGeneration != gen) return@runWorker
                write(bytes)
            } finally {
                Arrays.fill(bytes, 0.toByte())
            }
            mainExecutor.execute {
                if (lifecycleGeneration != gen) return@execute
                busy = false
                markExportResult(wrote)
            }
        }
    }

    /** Offloads SAF `.kvkb1` import off the main thread while honoring [lifecycleGeneration]. */
    fun importCapsuleWithReader(read: () -> ByteArray?, onLoaded: (ByteArray) -> Unit) {
        val gen = lifecycleGeneration
        busy = true
        error = null
        notice = null
        runWorker(gen) {
            if (lifecycleGeneration != gen) return@runWorker
            val loaded = read()
            if (lifecycleGeneration != gen) {
                loaded?.let { Arrays.fill(it, 0.toByte()) }
                return@runWorker
            }
            mainExecutor.execute {
                if (lifecycleGeneration != gen) {
                    loaded?.let { Arrays.fill(it, 0.toByte()) }
                    return@execute
                }
                busy = false
                if (loaded == null) {
                    markImportFailed()
                } else {
                    onLoaded(loaded)
                }
            }
        }
    }

    fun markExportResult(succeeded: Boolean) {
        if (succeeded) {
            error = null
            notice = KeyBackupUiNotice.Exported
        } else {
            notice = null
            error = KeyBackupUiError.FileIoFailed
        }
    }

    fun markImportFailed() {
        notice = null
        error = KeyBackupUiError.FileIoFailed
    }

    fun discardPendingBackup() {
        displayedRecoveryKey = null
        clearPendingUiState()
        coordinator.discardPendingBackup()
    }

    fun clearSensitiveState() {
        lifecycleGeneration += 1L
        displayedRecoveryKey = null
        recoveryKeyHiddenForBackground = false
        clearPendingUiState()
        busy = false
        coordinator.discardPendingBackup()
    }

    private fun runWorker(gen: Long, block: () -> Unit) {
        try {
            workerExecutor.execute {
                try {
                    block()
                } catch (_: Throwable) {
                    mainExecutor.execute {
                        if (lifecycleGeneration != gen) return@execute
                        busy = false
                        error = KeyBackupUiError.Unavailable
                    }
                }
            }
        } catch (_: Throwable) {
            if (lifecycleGeneration == gen) {
                busy = false
                error = KeyBackupUiError.Unavailable
            }
        }
    }

    private fun runRestore(
        secret: ConfidentialBackupSecret,
        operation: (ConfidentialBackupSecret) -> ConfidentialKeyBackupOutcome<ConfidentialRestoreCompleted>,
    ) {
        val gen = lifecycleGeneration
        val mode = secret.mode
        busy = true
        error = null
        notice = null
        try {
            workerExecutor.execute {
                val outcome = try {
                    operation(secret)
                } catch (_: Throwable) {
                    ConfidentialKeyBackupOutcome.Failure(ConfidentialKeyBackupError.StorageUnavailable)
                } finally {
                    secret.zeroize()
                }
                mainExecutor.execute {
                    if (lifecycleGeneration != gen) return@execute
                    busy = false
                    when (outcome) {
                        is ConfidentialKeyBackupOutcome.Success -> {
                            hasLocalDevice = true
                            notice = KeyBackupUiNotice.Restored
                        }
                        is ConfidentialKeyBackupOutcome.Failure -> {
                            if (outcome.error == ConfidentialKeyBackupError.VaultNotEmpty ||
                                outcome.error == ConfidentialKeyBackupError.CommittedDuringAbort) {
                                hasLocalDevice = true
                            }
                            error = mapError(outcome.error, mode)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            secret.zeroize()
            if (lifecycleGeneration == gen) {
                busy = false
                error = KeyBackupUiError.Unavailable
            }
        }
    }

    private fun parseRecoveryKeySecret(formattedKey: String): ConfidentialBackupSecret.RecoveryKey? {
        val raw = try {
            Kvkb1.parseRecoveryKey(formattedKey.trim())
        } catch (_: Kvkb1Failure) {
            return null
        }
        return try {
            ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(raw))
        } catch (_: Exception) {
            null
        } finally {
            Arrays.fill(raw, 0.toByte())
        }
    }

    private fun clearPendingUiState() {
        hasPendingBackup = false
        pendingExportData = null
        pendingBackupEpoch = null
        pendingIdempotencyKey = null
    }

    private fun isTerminalPublishError(error: ConfidentialKeyBackupError): Boolean =
        error == ConfidentialKeyBackupError.EpochOverflow ||
            error == ConfidentialKeyBackupError.SignedOut ||
            error == ConfidentialKeyBackupError.Forbidden ||
            error == ConfidentialKeyBackupError.NoPendingBackup

    private fun mapError(
        error: ConfidentialKeyBackupError,
        mode: ConfidentialKeyBackupMode,
    ): KeyBackupUiError = when (error) {
        ConfidentialKeyBackupError.RelayDisabled -> KeyBackupUiError.RelayDisabled
        ConfidentialKeyBackupError.SignedOut -> KeyBackupUiError.SignedOut
        ConfidentialKeyBackupError.BackupNotFound -> KeyBackupUiError.BackupNotFound
        ConfidentialKeyBackupError.AuthenticationFailed -> KeyBackupUiError.AuthenticationFailed
        is ConfidentialKeyBackupError.KdfKindMismatch -> when (error.actual) {
            ConfidentialKeyBackupMode.PASSPHRASE -> KeyBackupUiError.KdfMismatchUsePassphrase
            ConfidentialKeyBackupMode.RECOVERY_KEY -> KeyBackupUiError.KdfMismatchUseRecoveryKey
        }
        ConfidentialKeyBackupError.InvalidBackup -> KeyBackupUiError.InvalidBackup
        ConfidentialKeyBackupError.InvalidSecret -> when (mode) {
            ConfidentialKeyBackupMode.RECOVERY_KEY -> KeyBackupUiError.RecoveryKeyInvalid
            ConfidentialKeyBackupMode.PASSPHRASE -> KeyBackupUiError.PassphraseInvalid
        }
        ConfidentialKeyBackupError.ScopeMismatch -> KeyBackupUiError.ScopeMismatch
        ConfidentialKeyBackupError.VaultNotEmpty -> KeyBackupUiError.VaultNotEmpty
        ConfidentialKeyBackupError.FenceFailed, ConfidentialKeyBackupError.FenceVerificationFailed ->
            KeyBackupUiError.FenceFailed
        ConfidentialKeyBackupError.CommittedDuringAbort -> KeyBackupUiError.CommittedDuringAbort
        is ConfidentialKeyBackupError.Conflict -> KeyBackupUiError.Conflict
        ConfidentialKeyBackupError.EpochOverflow -> KeyBackupUiError.EpochOverflow
        ConfidentialKeyBackupError.NoPendingBackup -> KeyBackupUiError.NoPendingBackup
        ConfidentialKeyBackupError.NetworkUnavailable -> KeyBackupUiError.NetworkUnavailable
        ConfidentialKeyBackupError.Forbidden,
        ConfidentialKeyBackupError.PublishAlreadyInProgress,
        ConfidentialKeyBackupError.RestoreAlreadyInProgress,
        ConfidentialKeyBackupError.StaleOwnerTombstonePresent,
        ConfidentialKeyBackupError.BackupTooLarge,
        is ConfidentialKeyBackupError.RateLimited,
        ConfidentialKeyBackupError.ServiceUnavailable,
        ConfidentialKeyBackupError.CipherUnavailable,
        ConfidentialKeyBackupError.StorageUnavailable,
        ConfidentialKeyBackupError.ProtocolViolation,
        ConfidentialKeyBackupError.InvalidInput,
        ConfidentialKeyBackupError.Cancelled -> KeyBackupUiError.Unavailable
    }

    companion object {
        internal fun passphrasesEqualUtf8(passphrase: String, confirm: String): Boolean {
            val left = passphrase.toByteArray(Charsets.UTF_8)
            val right = confirm.toByteArray(Charsets.UTF_8)
            return try {
                left.contentEquals(right)
            } finally {
                Arrays.fill(left, 0.toByte())
                Arrays.fill(right, 0.toByte())
            }
        }
    }
}
