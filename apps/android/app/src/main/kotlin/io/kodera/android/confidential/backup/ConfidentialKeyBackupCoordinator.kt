package io.kodera.android.confidential.backup

import io.kodera.android.BuildConfig
import io.kodera.android.client.confidential.ConfidentialKeyBackupDiscarded
import io.kodera.android.client.confidential.ConfidentialKeyBackupMetadata
import io.kodera.android.client.confidential.ConfidentialProblemTypes
import io.kodera.android.client.confidential.ConfidentialRelayApi
import io.kodera.android.client.confidential.ConfidentialRelayError
import io.kodera.android.client.confidential.ConfidentialRelayFeatureGate
import io.kodera.android.client.confidential.ConfidentialRelayResult
import io.kodera.android.confidential.vault.AtomicConfidentialVaultStore
import io.kodera.android.confidential.vault.ConfidentialAuthorityToken
import io.kodera.android.confidential.vault.ConfidentialDeviceRestoreRequest
import io.kodera.android.confidential.vault.ConfidentialPbkdf2
import io.kodera.android.confidential.vault.ConfidentialRelayAppFeatureGate
import io.kodera.android.confidential.vault.ConfidentialSecretBytes
import io.kodera.android.confidential.vault.ConfidentialVaultError
import io.kodera.android.confidential.vault.ConfidentialVaultException
import io.kodera.android.confidential.vault.ConfidentialVaultNamespace
import io.kodera.android.domain.Kvkb1
import io.kodera.android.domain.Kvkb1Context
import io.kodera.android.domain.Kvkb1Error
import io.kodera.android.domain.Kvkb1Failure
import io.kodera.android.domain.TrustPolicy
import java.util.Arrays
import java.util.UUID

/**
 * Coordinates KVKB1 key backup sealing, idempotent relay publication with single bounded 409
 * auto-reseal, deletion, and DEC-4 authenticate-before-fence restore into [AtomicConfidentialVaultStore].
 *
 * Unconditionally fails closed with [ConfidentialKeyBackupError.RelayDisabled] when
 * `!BuildConfig.DEBUG` (REL-10) or when the runtime feature gate is disabled.
 */
class ConfidentialKeyBackupCoordinator internal constructor(
    private val relayApi: ConfidentialRelayApi,
    private val vaultStore: AtomicConfidentialVaultStore,
    private val engine: ConfidentialKeyBackupEngine,
    private val fence: ConfidentialPriorIncarnationFence,
    private val authority: ConfidentialAuthorityToken,
    private val staleOwnerTombstonePresent: () -> Boolean,
    featureGate: ConfidentialRelayFeatureGate,
    private val idempotencyKeyGenerator: () -> String = { UUID.randomUUID().toString() },
    private val recoveryKeyGenerator: () -> ByteArray = Kvkb1::generateRecoveryKey,
    private val saltGenerator: () -> ByteArray = Kvkb1::generateSalt,
) : ConfidentialKeyBackupOperations {

    /** Unconditionally disabled in Release builds (`BuildConfig.DEBUG == false`). */
    val featureGate: ConfidentialRelayFeatureGate =
        if (!BuildConfig.DEBUG) ConfidentialRelayAppFeatureGate.releaseDisabled() else featureGate

    /** Production constructor: binds feature gate to [BuildConfig.DEBUG] and requires explicit tombstone predicate. */
    constructor(
        relayApi: ConfidentialRelayApi,
        vaultStore: AtomicConfidentialVaultStore,
        engine: ConfidentialKeyBackupEngine,
        fence: ConfidentialPriorIncarnationFence,
        authority: ConfidentialAuthorityToken,
        staleOwnerTombstonePresent: () -> Boolean,
        flagValue: String? = null,
    ) : this(
        relayApi = relayApi,
        vaultStore = vaultStore,
        engine = engine,
        fence = fence,
        authority = authority,
        staleOwnerTombstonePresent = staleOwnerTombstonePresent,
        featureGate = ConfidentialRelayAppFeatureGate.create(flagValue),
    )

    private class PendingCapsule(
        val scope: ConfidentialKeyBackupScope,
        val backupEpoch: Long,
        val mode: ConfidentialKeyBackupMode,
        val iterations: Int,
        val capsuleSha256: String,
        val idempotencyKey: String,
        val rotatedFromIdempotencyKey: String? = null,
        val capsule: ByteArray,
        val signedBody: ByteArray,
    ) {
        fun zeroize() {
            Arrays.fill(capsule, 0.toByte())
            Arrays.fill(signedBody, 0.toByte())
        }
    }

    private class ResealBox(
        val scope: ConfidentialKeyBackupScope,
        val secret: ConfidentialBackupSecret,
        var boundIdempotencyKey: String,
        var boundCapsuleSha256: String,
    ) {
        fun matches(idempotencyKey: String, capsuleSha256: String): Boolean =
            boundIdempotencyKey == idempotencyKey && boundCapsuleSha256 == capsuleSha256

        fun copySecret(): ConfidentialBackupSecret = when (secret) {
            is ConfidentialBackupSecret.RecoveryKey -> secret.copySecret()
            is ConfidentialBackupSecret.Passphrase -> secret.copySecret()
        }

        fun zeroize() = secret.zeroize()
    }

    private val stateLock = Any()
    private var nextBackupEpoch: Long = 1L
    private var remoteEpochExhausted: Boolean = false
    private var pendingBackup: PendingCapsule? = null
    private var resealBox: ResealBox? = null
    private var publishInFlight: Boolean = false
    private var restoreInFlight: Boolean = false

    internal fun currentNextBackupEpoch(): Long = synchronized(stateLock) { nextBackupEpoch }
    internal fun isRemoteEpochExhausted(): Boolean = synchronized(stateLock) { remoteEpochExhausted }
    internal fun hasPendingBackup(): Boolean = synchronized(stateLock) { pendingBackup != null }
    internal fun hasResealSecret(): Boolean = synchronized(stateLock) { resealBox != null }

    override fun hasLocalDevice(): Boolean {
        if (!featureGate.isEnabled) return true
        return try {
            !vaultStore.isEmpty()
        } catch (_: ConfidentialVaultException) {
            true
        }
    }

    override fun currentPendingSnapshot(): ConfidentialPendingBackupSnapshot? = synchronized(stateLock) {
        pendingBackup?.let {
            ConfidentialPendingBackupSnapshot(
                backupEpoch = it.backupEpoch,
                idempotencyKey = it.idempotencyKey,
                rotatedFromIdempotencyKey = it.rotatedFromIdempotencyKey,
                capsule = it.capsule,
            )
        }
    }

    private fun recordObservedRemoteEpochLocked(observedEpoch: Long) {
        if (observedEpoch >= Kvkb1.MAX_MOBILE_SEAL_EPOCH) {
            remoteEpochExhausted = true
            nextBackupEpoch = maxOf(nextBackupEpoch, Kvkb1.MAX_MOBILE_SEAL_EPOCH + 1L)
        } else if (observedEpoch >= 1L) {
            nextBackupEpoch = maxOf(nextBackupEpoch, observedEpoch + 1L)
        }
    }

    private fun recordNextEpochHintLocked(hintedNextEpoch: Long) {
        if (hintedNextEpoch !in 1L..Kvkb1.MAX_EPOCH) return
        if (hintedNextEpoch > Kvkb1.MAX_MOBILE_SEAL_EPOCH) {
            remoteEpochExhausted = true
            nextBackupEpoch = maxOf(nextBackupEpoch, Kvkb1.MAX_MOBILE_SEAL_EPOCH + 1L)
        } else {
            nextBackupEpoch = maxOf(nextBackupEpoch, hintedNextEpoch)
        }
    }

    override fun fetchStatus(
        scope: ConfidentialKeyBackupScope,
    ): ConfidentialKeyBackupOutcome<ConfidentialKeyBackupStatus> {
        if (!featureGate.isEnabled) return failure(ConfidentialKeyBackupError.RelayDisabled)
        if (!authority.isCurrent()) return failure(ConfidentialKeyBackupError.Cancelled)
        if (!TrustPolicy.canonicalNonNilUUID(scope.organisationId) ||
            !TrustPolicy.canonicalNonNilUUID(scope.accountId)) {
            return failure(ConfidentialKeyBackupError.InvalidInput)
        }
        return when (val result = relayApi.getKeyBackup(scope.organisationId)) {
            is ConfidentialRelayResult.Success -> {
                val metadata = result.value.metadata
                synchronized(stateLock) {
                    recordObservedRemoteEpochLocked(metadata.backupEpoch)
                }
                ConfidentialKeyBackupOutcome.Success(ConfidentialKeyBackupStatus.Present(metadata))
            }
            is ConfidentialRelayResult.Failure -> {
                if (isNotFound(result.error)) {
                    if (hasMalformedNextBackupEpoch(result.error)) {
                        return failure(ConfidentialKeyBackupError.ProtocolViolation)
                    }
                    extractNextBackupEpoch(result.error)?.let { hint ->
                        synchronized(stateLock) { recordNextEpochHintLocked(hint) }
                    }
                    ConfidentialKeyBackupOutcome.Success(ConfidentialKeyBackupStatus.Absent)
                } else {
                    failure(mapRelayError(result.error))
                }
            }
        }
    }

    override fun prepareRecoveryKeyBackup(
        scope: ConfidentialKeyBackupScope,
    ): ConfidentialKeyBackupOutcome<ConfidentialPreparedBackup> {
        if (!featureGate.isEnabled) return failure(ConfidentialKeyBackupError.RelayDisabled)
        if (!authority.isCurrent()) return failure(ConfidentialKeyBackupError.Cancelled)
        if (staleOwnerTombstonePresent()) return failure(ConfidentialKeyBackupError.StaleOwnerTombstonePresent)
        if (!isValidPublishScope(scope)) return failure(ConfidentialKeyBackupError.InvalidInput)

        val rawKey = try {
            recoveryKeyGenerator()
        } catch (_: Exception) {
            return failure(ConfidentialKeyBackupError.CipherUnavailable)
        }
        val secret = try {
            ConfidentialBackupSecret.RecoveryKey(ConfidentialSecretBytes(rawKey))
        } catch (_: ConfidentialVaultException) {
            return failure(ConfidentialKeyBackupError.InvalidSecret)
        } finally {
            Arrays.fill(rawKey, 0.toByte())
        }
        return prepareBackupWithSecret(scope, secret)
    }

    override fun preparePassphraseBackup(
        scope: ConfidentialKeyBackupScope,
        passphrase: String,
        iterations: Int,
    ): ConfidentialKeyBackupOutcome<ConfidentialPreparedBackup> {
        if (!featureGate.isEnabled) return failure(ConfidentialKeyBackupError.RelayDisabled)
        if (!authority.isCurrent()) return failure(ConfidentialKeyBackupError.Cancelled)
        if (staleOwnerTombstonePresent()) return failure(ConfidentialKeyBackupError.StaleOwnerTombstonePresent)
        if (!isValidPublishScope(scope)) return failure(ConfidentialKeyBackupError.InvalidInput)
        if (iterations !in Kvkb1.MIN_PASSPHRASE_ITERATIONS..Kvkb1.MAX_PASSPHRASE_ITERATIONS) {
            return failure(ConfidentialKeyBackupError.InvalidInput)
        }
        if (!isValidPassphraseSyntax(passphrase)) {
            return failure(ConfidentialKeyBackupError.InvalidSecret)
        }
        val secret = ConfidentialBackupSecret.Passphrase(passphrase, iterations)
        return prepareBackupWithSecret(scope, secret)
    }

    private fun prepareBackupWithSecret(
        scope: ConfidentialKeyBackupScope,
        secret: ConfidentialBackupSecret,
    ): ConfidentialKeyBackupOutcome<ConfidentialPreparedBackup> {
        var ownedForReseal: ConfidentialBackupSecret? = null
        try {
            val epoch = synchronized(stateLock) {
                if (remoteEpochExhausted) return failure(ConfidentialKeyBackupError.EpochOverflow)
                nextBackupEpoch
            }
            if (epoch !in 1L..Kvkb1.MAX_MOBILE_SEAL_EPOCH) {
                return failure(ConfidentialKeyBackupError.EpochOverflow)
            }
            val sealed = sealCapsuleForPublish(scope, epoch, secret)
            val prepared = when (sealed) {
                is ConfidentialKeyBackupOutcome.Success -> sealed.value
                is ConfidentialKeyBackupOutcome.Failure -> return sealed
            }
            val resealCopy = when (secret) {
                is ConfidentialBackupSecret.RecoveryKey -> secret.copySecret()
                is ConfidentialBackupSecret.Passphrase -> secret.copySecret()
            }
            ownedForReseal = resealCopy
            synchronized(stateLock) {
                pendingBackup?.zeroize()
                resealBox?.zeroize()
                pendingBackup = PendingCapsule(
                    scope = scope,
                    backupEpoch = prepared.backupEpoch,
                    mode = prepared.mode,
                    iterations = prepared.iterations,
                    capsuleSha256 = prepared.capsuleSha256,
                    idempotencyKey = prepared.idempotencyKey,
                    capsule = prepared.capsule,
                    signedBody = prepared.signedBody,
                )
                resealBox = ResealBox(
                    scope = scope,
                    secret = resealCopy,
                    boundIdempotencyKey = prepared.idempotencyKey,
                    boundCapsuleSha256 = prepared.capsuleSha256,
                )
                ownedForReseal = null
            }
            return ConfidentialKeyBackupOutcome.Success(prepared)
        } finally {
            secret.zeroize()
            ownedForReseal?.zeroize()
        }
    }

    override fun publishPendingBackup(
        expectedIdempotencyKey: String?,
    ): ConfidentialKeyBackupOutcome<ConfidentialKeyBackupMetadata> {
        if (!featureGate.isEnabled) return failure(ConfidentialKeyBackupError.RelayDisabled)
        if (!authority.isCurrent()) return failure(ConfidentialKeyBackupError.Cancelled)
        if (staleOwnerTombstonePresent()) return failure(ConfidentialKeyBackupError.StaleOwnerTombstonePresent)

        val initialAttempt: PendingCapsule
        val originalIdempotencyKey: String
        var activeIdempotencyKey: String
        synchronized(stateLock) {
            if (publishInFlight) return failure(ConfidentialKeyBackupError.PublishAlreadyInProgress)
            val current = pendingBackup ?: return failure(ConfidentialKeyBackupError.NoPendingBackup)
            if (expectedIdempotencyKey != null && current.idempotencyKey != expectedIdempotencyKey) {
                return failure(ConfidentialKeyBackupError.NoPendingBackup)
            }
            initialAttempt = PendingCapsule(
                scope = current.scope,
                backupEpoch = current.backupEpoch,
                mode = current.mode,
                iterations = current.iterations,
                capsuleSha256 = current.capsuleSha256,
                idempotencyKey = current.idempotencyKey,
                rotatedFromIdempotencyKey = current.rotatedFromIdempotencyKey,
                capsule = current.capsule.copyOf(),
                signedBody = current.signedBody.copyOf(),
            )
            originalIdempotencyKey = current.idempotencyKey
            activeIdempotencyKey = current.idempotencyKey
            publishInFlight = true
        }

        var currentAttempt = initialAttempt
        var autoResealed = false
        try {
            while (true) {
                val reply = relayApi.publishKeyBackup(
                    organisationId = currentAttempt.scope.organisationId,
                    signedBody = currentAttempt.signedBody.copyOf(),
                    idempotencyKey = currentAttempt.idempotencyKey,
                )
                when (reply) {
                    is ConfidentialRelayResult.Success -> {
                        val receipt = reply.value
                        if (!receiptMatches(receipt, currentAttempt)) {
                            // Fail closed without advancing local epoch.
                            return failure(ConfidentialKeyBackupError.ProtocolViolation)
                        }
                        synchronized(stateLock) {
                            recordObservedRemoteEpochLocked(receipt.backupEpoch)
                            if (pendingBackup?.idempotencyKey == activeIdempotencyKey &&
                                pendingBackup?.capsuleSha256 == currentAttempt.capsuleSha256) {
                                pendingBackup?.zeroize()
                                pendingBackup = null
                            }
                            if (resealBox?.matches(activeIdempotencyKey, currentAttempt.capsuleSha256) == true) {
                                resealBox?.zeroize()
                                resealBox = null
                            }
                        }
                        return ConfidentialKeyBackupOutcome.Success(receipt)
                    }
                    is ConfidentialRelayResult.Failure -> {
                        val error = reply.error
                        if (!isConflict(error)) {
                            val mapped = mapRelayError(error)
                            if (mapped == ConfidentialKeyBackupError.SignedOut ||
                                mapped == ConfidentialKeyBackupError.Forbidden) {
                                // Auth loss / revocation: wipe matching pending backup and reseal secret.
                                synchronized(stateLock) {
                                    if (pendingBackup?.idempotencyKey == activeIdempotencyKey &&
                                        pendingBackup?.capsuleSha256 == currentAttempt.capsuleSha256) {
                                        pendingBackup?.zeroize()
                                        pendingBackup = null
                                    }
                                    if (resealBox?.matches(activeIdempotencyKey, currentAttempt.capsuleSha256) == true) {
                                        resealBox?.zeroize()
                                        resealBox = null
                                    }
                                }
                            }
                            // Preserve resealBox and pendingBackup across retryable/non-terminal failures.
                            return failure(mapped)
                        }
                        if (hasMalformedNextBackupEpoch(error)) {
                            // Server sent an unparseable or > MAX_EPOCH X-Kodera-Next-Backup-Epoch header.
                            return failure(ConfidentialKeyBackupError.ProtocolViolation)
                        }
                        val hintedNextEpoch = extractNextBackupEpoch(error)
                        if (hintedNextEpoch != null && hintedNextEpoch > Kvkb1.MAX_EPOCH) {
                            // Server violated wire epoch upper bound: protocol violation, preserve local state.
                            return failure(ConfidentialKeyBackupError.ProtocolViolation)
                        }
                        if (error is ConfidentialRelayError.Problem &&
                            error.problem.type == ConfidentialProblemTypes.IDEMPOTENCY_CONFLICT) {
                            return failure(ConfidentialKeyBackupError.Conflict(nextBackupEpoch = error.problem.nextBackupEpoch))
                        }
                        if (hintedNextEpoch != null && hintedNextEpoch > Kvkb1.MAX_MOBILE_SEAL_EPOCH) {
                            // Terminal 409 epoch overflow in (UInt32.max, MAX_EPOCH]: discard matching pending capsule & resealBox.
                            synchronized(stateLock) {
                                recordNextEpochHintLocked(hintedNextEpoch)
                                if (pendingBackup?.idempotencyKey == activeIdempotencyKey &&
                                    pendingBackup?.capsuleSha256 == currentAttempt.capsuleSha256) {
                                    pendingBackup?.zeroize()
                                    pendingBackup = null
                                }
                                if (resealBox?.matches(activeIdempotencyKey, currentAttempt.capsuleSha256) == true) {
                                    resealBox?.zeroize()
                                    resealBox = null
                                }
                            }
                            return failure(ConfidentialKeyBackupError.EpochOverflow)
                        }
                        if (hintedNextEpoch != null && hintedNextEpoch <= currentAttempt.backupEpoch) {
                            return failure(ConfidentialKeyBackupError.ProtocolViolation)
                        }
                        if (hintedNextEpoch == null) {
                            return failure(ConfidentialKeyBackupError.Conflict(nextBackupEpoch = null))
                        }

                        // Advance local epoch floor and attempt at most ONE bounded auto-reseal if resealBox exists.
                        val copiedSecret: ConfidentialBackupSecret? = synchronized(stateLock) {
                            recordNextEpochHintLocked(hintedNextEpoch)
                            if (autoResealed ||
                                pendingBackup?.idempotencyKey != activeIdempotencyKey ||
                                pendingBackup?.capsuleSha256 != currentAttempt.capsuleSha256) {
                                null
                            } else {
                                resealBox?.takeIf {
                                    it.scope == currentAttempt.scope &&
                                        it.matches(activeIdempotencyKey, currentAttempt.capsuleSha256)
                                }?.copySecret()
                            }
                        }
                        if (copiedSecret == null) {
                            return failure(ConfidentialKeyBackupError.Conflict(nextBackupEpoch = hintedNextEpoch))
                        }

                        // Recheck authority & tombstone before auto-resealing and before the second POST.
                        if (!authority.isCurrent()) {
                            copiedSecret.zeroize()
                            return failure(ConfidentialKeyBackupError.Cancelled)
                        }
                        if (staleOwnerTombstonePresent()) {
                            copiedSecret.zeroize()
                            return failure(ConfidentialKeyBackupError.StaleOwnerTombstonePresent)
                        }

                        autoResealed = true
                        val resealedOutcome = try {
                            sealCapsuleForPublish(currentAttempt.scope, hintedNextEpoch, copiedSecret)
                        } finally {
                            copiedSecret.zeroize()
                        }
                        val resealed = when (resealedOutcome) {
                            is ConfidentialKeyBackupOutcome.Success -> resealedOutcome.value
                            is ConfidentialKeyBackupOutcome.Failure -> return resealedOutcome
                        }

                        if (!authority.isCurrent()) return failure(ConfidentialKeyBackupError.Cancelled)
                        if (staleOwnerTombstonePresent()) return failure(ConfidentialKeyBackupError.StaleOwnerTombstonePresent)

                        val replaced = synchronized(stateLock) {
                            if (pendingBackup?.idempotencyKey != activeIdempotencyKey ||
                                pendingBackup?.capsuleSha256 != currentAttempt.capsuleSha256) {
                                false
                            } else {
                                pendingBackup?.zeroize()
                                pendingBackup = PendingCapsule(
                                    scope = currentAttempt.scope,
                                    backupEpoch = resealed.backupEpoch,
                                    mode = resealed.mode,
                                    iterations = resealed.iterations,
                                    capsuleSha256 = resealed.capsuleSha256,
                                    idempotencyKey = resealed.idempotencyKey,
                                    rotatedFromIdempotencyKey = originalIdempotencyKey,
                                    capsule = resealed.capsule,
                                    signedBody = resealed.signedBody,
                                )
                                resealBox?.takeIf { it.matches(activeIdempotencyKey, currentAttempt.capsuleSha256) }?.let {
                                    it.boundIdempotencyKey = resealed.idempotencyKey
                                    it.boundCapsuleSha256 = resealed.capsuleSha256
                                }
                                activeIdempotencyKey = resealed.idempotencyKey
                                true
                            }
                        }
                        if (!replaced) {
                            return failure(ConfidentialKeyBackupError.Cancelled)
                        }
                        currentAttempt.zeroize()
                        currentAttempt = PendingCapsule(
                            scope = currentAttempt.scope,
                            backupEpoch = resealed.backupEpoch,
                            mode = resealed.mode,
                            iterations = resealed.iterations,
                            capsuleSha256 = resealed.capsuleSha256,
                            idempotencyKey = resealed.idempotencyKey,
                            rotatedFromIdempotencyKey = originalIdempotencyKey,
                            capsule = resealed.capsule,
                            signedBody = resealed.signedBody,
                        )
                    }
                }
            }
        } finally {
            currentAttempt.zeroize()
            synchronized(stateLock) {
                publishInFlight = false
            }
        }
    }

    override fun deleteBackup(
        scope: ConfidentialKeyBackupScope,
    ): ConfidentialKeyBackupOutcome<ConfidentialKeyBackupDiscarded> {
        if (!featureGate.isEnabled) return failure(ConfidentialKeyBackupError.RelayDisabled)
        if (!authority.isCurrent()) return failure(ConfidentialKeyBackupError.Cancelled)
        if (!TrustPolicy.canonicalNonNilUUID(scope.organisationId) ||
            !TrustPolicy.canonicalNonNilUUID(scope.accountId)) {
            return failure(ConfidentialKeyBackupError.InvalidInput)
        }
        return when (val result = relayApi.discardKeyBackup(scope.organisationId)) {
            is ConfidentialRelayResult.Success -> {
                val discarded = result.value
                synchronized(stateLock) {
                    recordNextEpochHintLocked(discarded.nextBackupEpoch)
                    pendingBackup?.zeroize()
                    pendingBackup = null
                    resealBox?.zeroize()
                    resealBox = null
                }
                ConfidentialKeyBackupOutcome.Success(discarded)
            }
            is ConfidentialRelayResult.Failure -> {
                val mapped = mapRelayError(result.error)
                if (mapped == ConfidentialKeyBackupError.SignedOut ||
                    mapped == ConfidentialKeyBackupError.Forbidden) {
                    discardPendingBackup(null)
                }
                failure(mapped)
            }
        }
    }

    override fun restoreFromRelay(
        scope: ConfidentialKeyBackupScope,
        secret: ConfidentialBackupSecret,
    ): ConfidentialKeyBackupOutcome<ConfidentialRestoreCompleted> {
        try {
            if (!featureGate.isEnabled) return failure(ConfidentialKeyBackupError.RelayDisabled)
            if (!authority.isCurrent()) return failure(ConfidentialKeyBackupError.Cancelled)
            if (staleOwnerTombstonePresent()) return failure(ConfidentialKeyBackupError.StaleOwnerTombstonePresent)
            if (!isValidRestoreScope(scope)) return failure(ConfidentialKeyBackupError.InvalidInput)

            val archive = when (val result = relayApi.getKeyBackup(scope.organisationId)) {
                is ConfidentialRelayResult.Success -> result.value
                is ConfidentialRelayResult.Failure -> return failure(mapRelayError(result.error))
            }
            val capsule = archive.capsule
            try {
                val relayContext = Kvkb1Context(
                    organisationId = scope.organisationId,
                    accountId = scope.accountId,
                    backupEpoch = archive.metadata.backupEpoch,
                )
                val header = try {
                    Kvkb1.validateRelayKvkb1Capsule(capsule, relayContext)
                } catch (e: Kvkb1Failure) {
                    return failure(mapKvkb1Error(e.reason, secret.mode, null, isRestore = true))
                }
                if (header.kdfKind != archive.metadata.kdfKind ||
                    header.iterations.toLong() != archive.metadata.iterations) {
                    return failure(ConfidentialKeyBackupError.ProtocolViolation)
                }
                return restoreBackup(
                    scope = scope,
                    capsule = capsule,
                    secret = secret,
                    maxCapsuleBytes = Kvkb1.MAX_RELAY_CAPSULE_BYTES,
                    expectedCapsuleSha256 = archive.metadata.capsuleSha256,
                    expectedSourceDeviceId = archive.metadata.sourceDeviceId,
                    advanceRemoteEpoch = true,
                )
            } finally {
                Arrays.fill(capsule, 0.toByte())
            }
        } finally {
            secret.zeroize()
        }
    }

    override fun restoreFromFile(
        scope: ConfidentialKeyBackupScope,
        capsule: ByteArray,
        secret: ConfidentialBackupSecret,
    ): ConfidentialKeyBackupOutcome<ConfidentialRestoreCompleted> {
        val capsuleCopy = capsule.copyOf()
        return try {
            restoreBackup(
                scope = scope,
                capsule = capsuleCopy,
                secret = secret,
                maxCapsuleBytes = Kvkb1.MAX_PLAINTEXT_BYTES + 4096,
                expectedCapsuleSha256 = null,
                expectedSourceDeviceId = null,
                advanceRemoteEpoch = false,
            )
        } finally {
            Arrays.fill(capsuleCopy, 0.toByte())
            secret.zeroize()
        }
    }

    /**
     * DEC-4 Authenticate-BEFORE-Fence Restore:
     * 1. Inspect KVKB1 header and verify KDF kind matches the chosen restore method.
     * 2. Validate secret syntax & derive key bytes with `try { ... } finally { secret.zeroize() }`.
     * 3. Decrypt & authenticate the capsule IN MEMORY FIRST (ZERO vault write, ZERO device activation).
     * 4. Verify `organisationId`, `accountId`, non-blank canonical `deviceId` & `membershipId`,
     *    pre-validate restored device blobs/generations, and preflight read-only empty vault check.
     * 5. ONLY AFTER authentication and preflight succeed, recheck authority & tombstone and invoke
     *    `fence.establishPriorIncarnationFence(...)` with the authenticated `deviceId` & `membershipId`.
     * 6. Verify `fenceReceipt.fenced == true` AND exact non-blank matches for all 4 identity fields.
     * 7. Atomically commit into an EMPTY vault via `AtomicConfidentialVaultStore.restoreDevice(...)`,
     *    preserving `hostGeneration` and `nativeGeneration` verbatim on disk.
     */
    private fun restoreBackup(
        scope: ConfidentialKeyBackupScope,
        capsule: ByteArray,
        secret: ConfidentialBackupSecret,
        maxCapsuleBytes: Int = Kvkb1.MAX_PLAINTEXT_BYTES + 4096,
        expectedCapsuleSha256: String? = null,
        expectedSourceDeviceId: String? = null,
        advanceRemoteEpoch: Boolean = false,
    ): ConfidentialKeyBackupOutcome<ConfidentialRestoreCompleted> {
        var enteredRestore = false
        var acquiredVaultLease = false
        try {
            if (!featureGate.isEnabled) return failure(ConfidentialKeyBackupError.RelayDisabled)
            if (!authority.isCurrent()) return failure(ConfidentialKeyBackupError.Cancelled)
            if (staleOwnerTombstonePresent()) return failure(ConfidentialKeyBackupError.StaleOwnerTombstonePresent)
            if (!isValidRestoreScope(scope)) return failure(ConfidentialKeyBackupError.InvalidInput)
            if (expectedSourceDeviceId != null && !TrustPolicy.canonicalNonNilUUID(expectedSourceDeviceId)) {
                return failure(ConfidentialKeyBackupError.InvalidInput)
            }

            synchronized(stateLock) {
                if (restoreInFlight) return failure(ConfidentialKeyBackupError.RestoreAlreadyInProgress)
                if (!vaultStore.tryAcquireRestoreLease()) {
                    return failure(ConfidentialKeyBackupError.RestoreAlreadyInProgress)
                }
                acquiredVaultLease = true
                restoreInFlight = true
                enteredRestore = true
            }

            // Step 1: Inspect KVKB1 header and verify KDF kind matches the chosen restore method.
            val header = try {
                Kvkb1.parseKvkb1Capsule(capsule, maxCapsuleBytes)
            } catch (e: Kvkb1Failure) {
                return failure(mapKvkb1Error(e.reason, secret.mode, null, isRestore = true))
            }
            val actualMode = ConfidentialKeyBackupMode.fromWireKdfKind(header.kdfKind)
                ?: return failure(ConfidentialKeyBackupError.InvalidBackup)
            if (actualMode != secret.mode) {
                return failure(ConfidentialKeyBackupError.KdfKindMismatch(expected = secret.mode, actual = actualMode))
            }
            if (header.context.organisationId != scope.organisationId ||
                header.context.accountId != scope.accountId) {
                return failure(ConfidentialKeyBackupError.ScopeMismatch)
            }
            if (expectedCapsuleSha256 != null && Kvkb1.capsuleSha256(capsule) != expectedCapsuleSha256) {
                return failure(ConfidentialKeyBackupError.AuthenticationFailed)
            }

            // Step 2: Validate secret syntax & derive key bytes (always zeroized in finally).
            val derivedSecret = when (secret) {
                is ConfidentialBackupSecret.RecoveryKey -> {
                    try {
                        secret.withKeyBytes { ConfidentialSecretBytes(it) }
                    } catch (_: Exception) {
                        return failure(ConfidentialKeyBackupError.InvalidSecret)
                    }
                }
                is ConfidentialBackupSecret.Passphrase -> {
                    try {
                        secret.withPassphrase { pass ->
                            if (!isValidPassphraseSyntax(pass)) {
                                throw InvalidPassphraseSyntaxException()
                            }
                            ConfidentialPbkdf2.derive(pass, header.salt, header.iterations)
                        }
                    } catch (_: InvalidPassphraseSyntaxException) {
                        return failure(ConfidentialKeyBackupError.InvalidSecret)
                    } catch (e: ConfidentialVaultException) {
                        return failure(
                            if (e.error == ConfidentialVaultError.HostCipherUnavailable) {
                                ConfidentialKeyBackupError.CipherUnavailable
                            } else {
                                ConfidentialKeyBackupError.InvalidSecret
                            }
                        )
                    } catch (_: IllegalStateException) {
                        return failure(ConfidentialKeyBackupError.InvalidSecret)
                    }
                }
            }

            // Step 3: Open/decrypt & authenticate the capsule IN MEMORY FIRST (ZERO vault write, ZERO device activation).
            val plaintext = try {
                derivedSecret.withBytes { derivedBytes ->
                    Kvkb1.openKvkb1WithDerivedSecret(
                        capsule = capsule,
                        context = header.context,
                        derivedSecret = derivedBytes,
                        expectedKdfKind = secret.mode.wireKdfKind,
                        expectedCapsuleSha256 = expectedCapsuleSha256,
                    )
                }
            } catch (e: Kvkb1Failure) {
                return failure(mapKvkb1Error(e.reason, secret.mode, actualMode, isRestore = true))
            } finally {
                derivedSecret.zeroize()
            }

            val restored = try {
                engine.openRestoredIdentityInMemory(plaintext, scope)
            } catch (_: Exception) {
                return failure(ConfidentialKeyBackupError.InvalidBackup)
            } finally {
                Arrays.fill(plaintext, 0.toByte())
            }

            try {
                // Step 4: Verify organisationId, accountId, non-blank canonical deviceId & membershipId,
                // pre-validate restored device blobs, and verify the local vault is empty BEFORE fencing.
                if (!isAuthenticatedIdentityValid(restored, scope, expectedSourceDeviceId)) {
                    return failure(ConfidentialKeyBackupError.ScopeMismatch)
                }
                if (restored.nativeGeneration < 1uL || restored.hostGeneration < restored.nativeGeneration) {
                    return failure(ConfidentialKeyBackupError.InvalidBackup)
                }
                val restoreRequest = ConfidentialDeviceRestoreRequest(
                    hostGen = restored.hostGeneration,
                    nativeGen = restored.nativeGeneration,
                    checkpoint = restored.toDeviceCheckpoint(),
                    httpRecord = restored.toDeviceHttpRecord(),
                    kmve1 = restored.toKmve1(),
                )
                try {
                    vaultStore.validateRestoreDeviceRequest(restoreRequest)
                    if (!vaultStore.isEmpty()) {
                        return failure(ConfidentialKeyBackupError.VaultNotEmpty)
                    }
                } catch (e: ConfidentialVaultException) {
                    return failure(mapVaultError(e.error))
                }

                // Step 5: ONLY AFTER authentication and preflight succeed, establish prior-incarnation fence.
                if (!authority.isCurrent()) return failure(ConfidentialKeyBackupError.Cancelled)
                if (staleOwnerTombstonePresent()) return failure(ConfidentialKeyBackupError.StaleOwnerTombstonePresent)

                val fenceReceipt = try {
                    fence.establishPriorIncarnationFence(
                        organisationId = restored.organisationId,
                        accountId = restored.accountId,
                        deviceId = restored.deviceId,
                        membershipId = restored.membershipId,
                    )
                } catch (_: Exception) {
                    return failure(ConfidentialKeyBackupError.FenceFailed)
                }

                // Step 6: Verify fenceReceipt.fenced == true AND exact non-blank matches for all 4 fields.
                if (!isFenceReceiptValid(fenceReceipt, restored)) {
                    return failure(ConfidentialKeyBackupError.FenceVerificationFailed)
                }

                // Step 7: Atomically commit into an EMPTY vault via restoreDevice, preserving generations verbatim.
                if (!authority.isCurrent()) return failure(ConfidentialKeyBackupError.Cancelled)
                if (staleOwnerTombstonePresent()) return failure(ConfidentialKeyBackupError.StaleOwnerTombstonePresent)

                val ack = try {
                    vaultStore.restoreDevice(restoreRequest, authority)
                } catch (e: ConfidentialVaultException) {
                    return failure(mapVaultError(e.error))
                }

                if (advanceRemoteEpoch) {
                    synchronized(stateLock) {
                        recordObservedRemoteEpochLocked(header.context.backupEpoch)
                    }
                }
                return ConfidentialKeyBackupOutcome.Success(
                    ConfidentialRestoreCompleted(
                        identity = restored.summary(),
                        backupEpoch = header.context.backupEpoch,
                        fenceReceipt = fenceReceipt,
                        deviceAck = ack,
                    )
                )
            } finally {
                restored.zeroize()
            }
        } finally {
            secret.zeroize()
            if (enteredRestore) {
                synchronized(stateLock) {
                    restoreInFlight = false
                }
            }
            if (acquiredVaultLease) {
                vaultStore.releaseRestoreLease()
            }
        }
    }

    override fun discardPendingBackup(expectedIdempotencyKey: String?) {
        synchronized(stateLock) {
            if (expectedIdempotencyKey != null) {
                if (pendingBackup?.idempotencyKey == expectedIdempotencyKey) {
                    pendingBackup?.zeroize()
                    pendingBackup = null
                }
                if (resealBox?.boundIdempotencyKey == expectedIdempotencyKey) {
                    resealBox?.zeroize()
                    resealBox = null
                }
            } else {
                pendingBackup?.zeroize()
                pendingBackup = null
                resealBox?.zeroize()
                resealBox = null
            }
        }
    }

    override fun clearSensitiveState() {
        discardPendingBackup()
    }

    private fun sealCapsuleForPublish(
        scope: ConfidentialKeyBackupScope,
        backupEpoch: Long,
        secret: ConfidentialBackupSecret,
    ): ConfidentialKeyBackupOutcome<ConfidentialPreparedBackup> {
        if (backupEpoch !in 1L..Kvkb1.MAX_MOBILE_SEAL_EPOCH) {
            return failure(ConfidentialKeyBackupError.EpochOverflow)
        }
        val plaintext = try {
            engine.exportBackupPlaintext(scope)
        } catch (_: Exception) {
            return failure(ConfidentialKeyBackupError.StorageUnavailable)
        }
        val salt = saltGenerator()
        val context = Kvkb1Context(
            organisationId = scope.organisationId,
            accountId = scope.accountId,
            backupEpoch = backupEpoch,
        )
        var derived: ConfidentialSecretBytes? = null
        var formattedRecoveryKey: String? = null
        try {
            if (plaintext.isEmpty() || plaintext.size > Kvkb1.MAX_PLAINTEXT_BYTES) {
                return failure(ConfidentialKeyBackupError.BackupTooLarge)
            }
            val iterations: Int
            when (secret) {
                is ConfidentialBackupSecret.RecoveryKey -> {
                    iterations = 0
                    derived = secret.withKeyBytes { keyBytes ->
                        formattedRecoveryKey = Kvkb1.formatRecoveryKey(keyBytes)
                        ConfidentialSecretBytes(keyBytes)
                    }
                }
                is ConfidentialBackupSecret.Passphrase -> {
                    iterations = secret.iterations
                    derived = try {
                        secret.withPassphrase { pass ->
                            if (!isValidPassphraseSyntax(pass)) throw InvalidPassphraseSyntaxException()
                            ConfidentialPbkdf2.derive(pass, salt, iterations)
                        }
                    } catch (_: InvalidPassphraseSyntaxException) {
                        return failure(ConfidentialKeyBackupError.InvalidSecret)
                    } catch (e: ConfidentialVaultException) {
                        return failure(
                            if (e.error == ConfidentialVaultError.HostCipherUnavailable) {
                                ConfidentialKeyBackupError.CipherUnavailable
                            } else {
                                ConfidentialKeyBackupError.InvalidSecret
                            }
                        )
                    }
                }
            }
            val capsule = try {
                derived.withBytes { derivedBytes ->
                    Kvkb1.sealKvkb1WithDerivedSecret(
                        plaintext = plaintext,
                        context = context,
                        derivedSecret = derivedBytes,
                        kdfKind = secret.mode.wireKdfKind,
                        iterations = iterations,
                        salt = salt,
                    )
                }
            } catch (e: Kvkb1Failure) {
                return failure(mapKvkb1Error(e.reason, secret.mode, secret.mode, isRestore = false))
            }
            if (capsule.size > Kvkb1.MAX_RELAY_CAPSULE_BYTES) {
                Arrays.fill(capsule, 0.toByte())
                return failure(ConfidentialKeyBackupError.BackupTooLarge)
            }
            try {
                Kvkb1.validateRelayKvkb1Capsule(capsule, context)
            } catch (e: Kvkb1Failure) {
                Arrays.fill(capsule, 0.toByte())
                return failure(mapKvkb1Error(e.reason, secret.mode, secret.mode, isRestore = false))
            }
            val capsuleSha256 = Kvkb1.capsuleSha256(capsule)
            val signedBody = try {
                engine.signPublishKeyBackup(scope, backupEpoch, capsule.copyOf())
            } catch (_: Exception) {
                Arrays.fill(capsule, 0.toByte())
                return failure(ConfidentialKeyBackupError.CipherUnavailable)
            }
            val idempotencyKey = idempotencyKeyGenerator()
            if (!TrustPolicy.canonicalNonNilUUID(idempotencyKey)) {
                Arrays.fill(capsule, 0.toByte())
                Arrays.fill(signedBody, 0.toByte())
                return failure(ConfidentialKeyBackupError.InvalidInput)
            }
            val prepared = ConfidentialPreparedBackup(
                backupEpoch = backupEpoch,
                mode = secret.mode,
                iterations = iterations,
                capsuleSha256 = capsuleSha256,
                idempotencyKey = idempotencyKey,
                capsule = capsule,
                signedBody = signedBody,
                formattedRecoveryKey = formattedRecoveryKey,
            )
            Arrays.fill(capsule, 0.toByte())
            Arrays.fill(signedBody, 0.toByte())
            return ConfidentialKeyBackupOutcome.Success(prepared)
        } finally {
            Arrays.fill(plaintext, 0.toByte())
            Arrays.fill(salt, 0.toByte())
            derived?.zeroize()
        }
    }

    private fun receiptMatches(receipt: ConfidentialKeyBackupMetadata, attempt: PendingCapsule): Boolean =
        receipt.backupEpoch == attempt.backupEpoch &&
            receipt.capsuleSha256 == attempt.capsuleSha256 &&
            receipt.kdfKind == attempt.mode.wireKdfKind &&
            receipt.iterations == attempt.iterations.toLong()

    private fun isValidPublishScope(scope: ConfidentialKeyBackupScope): Boolean =
        TrustPolicy.canonicalNonNilUUID(scope.organisationId) &&
            TrustPolicy.canonicalNonNilUUID(scope.accountId) &&
            scope.deviceId != null &&
            TrustPolicy.canonicalNonNilUUID(scope.deviceId)

    private fun isValidRestoreScope(scope: ConfidentialKeyBackupScope): Boolean =
        TrustPolicy.canonicalNonNilUUID(scope.organisationId) &&
            TrustPolicy.canonicalNonNilUUID(scope.accountId) &&
            (scope.deviceId == null || TrustPolicy.canonicalNonNilUUID(scope.deviceId)) &&
            (scope.membershipId == null || TrustPolicy.canonicalNonNilUUID(scope.membershipId))

    private fun isAuthenticatedIdentityValid(
        restored: ConfidentialRestoredIdentity,
        scope: ConfidentialKeyBackupScope,
        expectedSourceDeviceId: String?,
    ): Boolean {
        if (restored.organisationId.isBlank() || restored.accountId.isBlank() ||
            restored.deviceId.isBlank() || restored.membershipId.isBlank()) {
            return false
        }
        if (!TrustPolicy.canonicalNonNilUUID(restored.organisationId) ||
            !TrustPolicy.canonicalNonNilUUID(restored.accountId) ||
            !TrustPolicy.canonicalNonNilUUID(restored.deviceId) ||
            !TrustPolicy.canonicalNonNilUUID(restored.membershipId)) {
            return false
        }
        try {
            ConfidentialVaultNamespace.validateId(restored.deviceId)
            ConfidentialVaultNamespace.validateId(restored.membershipId)
        } catch (_: ConfidentialVaultException) {
            return false
        }
        if (restored.organisationId != scope.organisationId || restored.accountId != scope.accountId) {
            return false
        }
        if (scope.deviceId != null && restored.deviceId != scope.deviceId) {
            return false
        }
        if (scope.membershipId != null && restored.membershipId != scope.membershipId) {
            return false
        }
        if (expectedSourceDeviceId != null && restored.deviceId != expectedSourceDeviceId) {
            return false
        }
        return true
    }

    private fun isFenceReceiptValid(
        receipt: ConfidentialPriorIncarnationFenceReceipt,
        restored: ConfidentialRestoredIdentity,
    ): Boolean {
        if (!receipt.fenced) return false
        if (receipt.organisationId.isBlank() || receipt.accountId.isBlank() ||
            receipt.deviceId.isBlank() || receipt.membershipId.isBlank()) {
            return false
        }
        return receipt.organisationId == restored.organisationId &&
            receipt.accountId == restored.accountId &&
            receipt.deviceId == restored.deviceId &&
            receipt.membershipId == restored.membershipId
    }

    private fun isNotFound(error: ConfidentialRelayError): Boolean = when (error) {
        is ConfidentialRelayError.Problem ->
            error.problem.status == 404 || error.problem.type == ConfidentialProblemTypes.NOT_FOUND
        is ConfidentialRelayError.HttpStatus -> error.status == 404
        else -> false
    }

    private fun isConflict(error: ConfidentialRelayError): Boolean = when (error) {
        is ConfidentialRelayError.Problem -> error.problem.status == 409
        is ConfidentialRelayError.HttpStatus -> error.status == 409
        else -> false
    }

    private fun extractNextBackupEpoch(error: ConfidentialRelayError): Long? = when (error) {
        is ConfidentialRelayError.Problem -> error.problem.nextBackupEpoch
        else -> null
    }

    private fun hasMalformedNextBackupEpoch(error: ConfidentialRelayError): Boolean = when (error) {
        is ConfidentialRelayError.Problem -> error.problem.nextBackupEpochMalformed
        is ConfidentialRelayError.HttpStatus -> error.nextBackupEpochMalformed
        else -> false
    }

    private fun mapRelayError(error: ConfidentialRelayError): ConfidentialKeyBackupError = when (error) {
        ConfidentialRelayError.FeatureDisabled -> ConfidentialKeyBackupError.RelayDisabled
        ConfidentialRelayError.SignedOut -> ConfidentialKeyBackupError.SignedOut
        ConfidentialRelayError.IdentityUnavailable -> ConfidentialKeyBackupError.ServiceUnavailable
        is ConfidentialRelayError.Transport -> ConfidentialKeyBackupError.NetworkUnavailable
        ConfidentialRelayError.PayloadTooLarge -> ConfidentialKeyBackupError.BackupTooLarge
        ConfidentialRelayError.ResponseTooLarge, ConfidentialRelayError.ProtocolViolation ->
            ConfidentialKeyBackupError.ProtocolViolation
        ConfidentialRelayError.InvalidInput -> ConfidentialKeyBackupError.InvalidInput
        is ConfidentialRelayError.HttpStatus -> when (error.status) {
            401 -> ConfidentialKeyBackupError.SignedOut
            403 -> ConfidentialKeyBackupError.Forbidden
            404 -> ConfidentialKeyBackupError.BackupNotFound
            409 -> ConfidentialKeyBackupError.Conflict(nextBackupEpoch = null)
            413 -> ConfidentialKeyBackupError.BackupTooLarge
            429 -> ConfidentialKeyBackupError.RateLimited(error.retryAfterSeconds)
            in 500..599 -> ConfidentialKeyBackupError.ServiceUnavailable
            else -> ConfidentialKeyBackupError.ProtocolViolation
        }
        is ConfidentialRelayError.Problem -> when {
            error.problem.status == 401 || error.problem.type == ConfidentialProblemTypes.UNAUTHENTICATED ->
                ConfidentialKeyBackupError.SignedOut
            error.problem.status == 403 || error.problem.type == ConfidentialProblemTypes.FORBIDDEN ->
                ConfidentialKeyBackupError.Forbidden
            error.problem.status == 404 || error.problem.type == ConfidentialProblemTypes.NOT_FOUND ->
                ConfidentialKeyBackupError.BackupNotFound
            error.problem.status == 409 ->
                ConfidentialKeyBackupError.Conflict(nextBackupEpoch = error.problem.nextBackupEpoch)
            error.problem.status == 413 || error.problem.type == ConfidentialProblemTypes.PAYLOAD_TOO_LARGE ->
                ConfidentialKeyBackupError.BackupTooLarge
            error.problem.status == 429 || error.problem.type == ConfidentialProblemTypes.RATE_LIMITED ->
                ConfidentialKeyBackupError.RateLimited(error.problem.retryAfterSeconds)
            error.problem.status in 500..599 || error.problem.type == ConfidentialProblemTypes.SERVICE_UNAVAILABLE ->
                ConfidentialKeyBackupError.ServiceUnavailable
            else -> ConfidentialKeyBackupError.InvalidInput
        }
    }

    private fun mapKvkb1Error(
        reason: Kvkb1Error,
        expectedMode: ConfidentialKeyBackupMode,
        actualMode: ConfidentialKeyBackupMode?,
        isRestore: Boolean,
    ): ConfidentialKeyBackupError = when (reason) {
        Kvkb1Error.AUTHENTICATION_FAILED -> ConfidentialKeyBackupError.AuthenticationFailed
        Kvkb1Error.KDF_KIND_MISMATCH -> ConfidentialKeyBackupError.KdfKindMismatch(
            expected = expectedMode,
            actual = actualMode ?: if (expectedMode == ConfidentialKeyBackupMode.PASSPHRASE) {
                ConfidentialKeyBackupMode.RECOVERY_KEY
            } else {
                ConfidentialKeyBackupMode.PASSPHRASE
            },
        )
        Kvkb1Error.ORGANISATION_MISMATCH, Kvkb1Error.ACCOUNT_MISMATCH ->
            ConfidentialKeyBackupError.ScopeMismatch
        Kvkb1Error.CIPHER_UNAVAILABLE -> ConfidentialKeyBackupError.CipherUnavailable
        Kvkb1Error.INVALID_EPOCH ->
            if (isRestore) ConfidentialKeyBackupError.InvalidBackup else ConfidentialKeyBackupError.EpochOverflow
        else -> ConfidentialKeyBackupError.InvalidBackup
    }

    private fun mapVaultError(error: ConfidentialVaultError): ConfidentialKeyBackupError = when (error) {
        ConfidentialVaultError.HostStorageConflict -> ConfidentialKeyBackupError.VaultNotEmpty
        ConfidentialVaultError.CommittedDuringAbort -> ConfidentialKeyBackupError.CommittedDuringAbort
        ConfidentialVaultError.Cancelled -> ConfidentialKeyBackupError.Cancelled
        ConfidentialVaultError.HostCipherUnavailable -> ConfidentialKeyBackupError.CipherUnavailable
        ConfidentialVaultError.InvalidInput, ConfidentialVaultError.Capacity ->
            ConfidentialKeyBackupError.InvalidBackup
        else -> ConfidentialKeyBackupError.StorageUnavailable
    }

    private class InvalidPassphraseSyntaxException : RuntimeException()

    companion object {
        internal fun isValidPassphraseSyntax(passphrase: String): Boolean {
            if (passphrase.length !in Kvkb1.MIN_PASSPHRASE_CHARS..Kvkb1.MAX_PASSPHRASE_CHARS) return false
            var offset = 0
            while (offset < passphrase.length) {
                val c = passphrase[offset]
                if (c.isHighSurrogate()) {
                    if (offset + 1 >= passphrase.length || !passphrase[offset + 1].isLowSurrogate()) return false
                    offset += 2
                } else {
                    if (c.isLowSurrogate()) return false
                    offset++
                }
            }
            return true
        }

        private fun <T> failure(error: ConfidentialKeyBackupError): ConfidentialKeyBackupOutcome<T> =
            ConfidentialKeyBackupOutcome.Failure(error)
    }
}
