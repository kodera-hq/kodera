package io.kodera.android.confidential

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.kodera.android.BuildConfig
import io.kodera.android.client.SessionFence
import io.kodera.android.client.confidential.ConfidentialAttachmentPipeline
import io.kodera.android.client.confidential.ConfidentialAttachmentSealer
import io.kodera.android.client.confidential.ConfidentialBoundaryState
import io.kodera.android.client.confidential.ConfidentialBoundaryTracker
import io.kodera.android.client.confidential.ConfidentialComposerValidationError
import io.kodera.android.client.confidential.ConfidentialComposerValidator
import io.kodera.android.client.confidential.ConfidentialCoordinatorSnapshot
import io.kodera.android.client.confidential.ConfidentialDeliveredMessage
import io.kodera.android.client.confidential.ConfidentialDeviceVerificationState
import io.kodera.android.client.confidential.ConfidentialMessageCodec
import io.kodera.android.client.confidential.ConfidentialMessageDeliveryState
import io.kodera.android.client.confidential.ConfidentialOwnDeviceIdentity
import io.kodera.android.client.confidential.ConfidentialProtocolConstants
import io.kodera.android.client.confidential.ConfidentialQuarantineReason
import io.kodera.android.client.confidential.ConfidentialRelayCoordinator
import io.kodera.android.client.confidential.ConfidentialRelayFeatureGate
import io.kodera.android.client.confidential.ConfidentialRequestedFeature
import io.kodera.android.client.confidential.ConfidentialRoomDevicesState
import io.kodera.android.client.confidential.ConfidentialRoomFailure
import io.kodera.android.client.confidential.ConfidentialRoomPhase
import io.kodera.android.client.confidential.ConfidentialRoomStop
import io.kodera.android.client.confidential.ConfidentialSessionEvidence
import io.kodera.android.client.confidential.ConfidentialStagedAttachment
import io.kodera.android.client.confidential.ConfidentialSurfaceState
import io.kodera.android.client.confidential.ConfidentialTimelineItem
import io.kodera.android.client.confidential.ConfidentialUnsupportedReason
import io.kodera.android.client.confidential.ConfidentialVerificationLevel
import io.kodera.android.client.confidential.ConfidentialVerificationPublishResult
import io.kodera.android.client.confidential.ConfidentialVisibleAttachment
import io.kodera.android.client.confidential.buildRoomDeviceInfoList
import io.kodera.android.confidential.vault.ConfidentialRelayAppFeatureGate
import io.kodera.android.domain.TrustPolicy
import io.kodera.android.domain.UuidV7Identifier
import io.kodera.android.session.ChannelConversationScope
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

sealed interface ConfidentialDeviceStatus {
    data object Locked : ConfidentialDeviceStatus
    data object SetupRequired : ConfidentialDeviceStatus
    data class Ready(val ownDeviceId: String, val signingKey: String) : ConfidentialDeviceStatus
}

sealed interface ConfidentialRoomDiscoveryOutcome {
    data class RelayUnavailable(val retryAfterSeconds: Int? = null) : ConfidentialRoomDiscoveryOutcome
    data class AwaitingKeys(val ownDeviceId: String, val roomExists: Boolean) : ConfidentialRoomDiscoveryOutcome
    data class Unsupported(val reason: ConfidentialUnsupportedReason) : ConfidentialRoomDiscoveryOutcome
    data class Quarantined(val reason: ConfidentialQuarantineReason) : ConfidentialRoomDiscoveryOutcome
    data class TransientError(val failure: ConfidentialRoomFailure) : ConfidentialRoomDiscoveryOutcome
    data class Ready(
        val roomId: String,
        val verification: ConfidentialVerificationLevel,
        val rekeyRequired: Boolean,
        val initialHistory: List<ConfidentialTimelineItem> = emptyList(),
    ) : ConfidentialRoomDiscoveryOutcome
}

sealed interface ConfidentialSyncOutcome {
    data class Ready(
        val verification: ConfidentialVerificationLevel,
        val rekeyRequired: Boolean,
        val newItems: List<ConfidentialTimelineItem> = emptyList(),
    ) : ConfidentialSyncOutcome

    data class AwaitingKeys(val ownDeviceId: String, val roomExists: Boolean) : ConfidentialSyncOutcome
    data class RelayUnavailable(val retryAfterSeconds: Int? = null) : ConfidentialSyncOutcome
    data class TerminalStop(val stop: ConfidentialRoomStop) : ConfidentialSyncOutcome
    data class Quarantined(val reason: ConfidentialQuarantineReason) : ConfidentialSyncOutcome
    data class Unsupported(val reason: ConfidentialUnsupportedReason) : ConfidentialSyncOutcome
    data class TransientError(val failure: ConfidentialRoomFailure) : ConfidentialSyncOutcome
}

sealed interface ConfidentialSendOutcome {
    data class Delivered(val sequence: Long, val savedLocally: Boolean = true) : ConfidentialSendOutcome
    data class Failed(val failure: ConfidentialRoomFailure) : ConfidentialSendOutcome
    data class TerminalStop(val stop: ConfidentialRoomStop) : ConfidentialSendOutcome
    data class Quarantined(val reason: ConfidentialQuarantineReason) : ConfidentialSendOutcome
}

enum class ConfidentialDeviceActionNotice {
    DEVICE_ADDED,
    DEVICE_REMOVED,
    DEVICE_RETIRED,
    DEVICE_REVOKED,
    ROOM_REKEYED,
    BUNDLE_PUBLISHED,
    DEVICE_VERIFIED,
    VERIFICATION_REMOVED,
}

/**
 * Pure Kotlin driver seam between [ConfidentialConversationController] and the G-06 coordinator.
 * Implementations never expose plaintext to ordinary Matrix paths and carry zero native FFI linkage.
 */
interface ConfidentialConversationDriver {
    val canCreateRoom: Boolean get() = true
    val isAdmin: Boolean get() = false
    fun checkDeviceStatus(): ConfidentialDeviceStatus
    fun unlockDevice(): Boolean = false
    fun resolveRoom(organisationId: String, channelId: String): ConfidentialRoomDiscoveryOutcome
    fun createRoom(organisationId: String, channelId: String): ConfidentialRoomDiscoveryOutcome =
        ConfidentialRoomDiscoveryOutcome.TransientError(ConfidentialRoomFailure.UNAUTHORISED)
    fun syncRoom(organisationId: String, channelId: String, roomId: String): ConfidentialSyncOutcome
    fun sendEncrypted(
        organisationId: String,
        channelId: String,
        roomId: String,
        plaintextPayload: ByteArray,
    ): ConfidentialSendOutcome
    fun loadRoomDevices(organisationId: String, channelId: String, roomId: String): ConfidentialRoomDevicesState? = null
    fun publishOwnVerificationBundle(): ConfidentialVerificationPublishResult =
        ConfidentialVerificationPublishResult.Failure(ConfidentialRoomFailure.UNAUTHORISED)
    fun addDevice(targetDeviceId: String): Boolean = false
    fun removeDevice(targetDeviceId: String): Boolean = false
    fun retireParticipant(targetDeviceId: String): Boolean = false
    fun revokeDevice(targetDeviceId: String): Boolean = false
    fun rekeyRoom(retiredOrRevokedDeviceIds: List<String> = emptyList()): Boolean = false
    fun trustDevice(targetDeviceId: String): Boolean = false
    fun untrustDevice(targetDeviceId: String): Boolean = false
    fun close() {}
}

/**
 * Adapter driving [ConfidentialConversationDriver] from G-06's [ConfidentialRelayCoordinator].
 */
class CoordinatorBackedConfidentialDriver(
    private val ownDeviceId: String,
    private val signingKey: String,
    private val roomId: String,
    private val coordinator: ConfidentialRelayCoordinator,
    private val evidenceProvider: (ConfidentialCoordinatorSnapshot) -> ConfidentialSessionEvidence? = { null },
    private val pendingDeliveredMessages: () -> List<ConfidentialDeliveredMessage> = { emptyList() },
    private val onClose: () -> Unit = {},
    override val isAdmin: Boolean = false,
) : ConfidentialConversationDriver {
    @Volatile private var closed = false
    @Volatile private var ownPublishedSecurityCode: String? = null
    @Volatile private var ownPublishedRevision: Long? = null
    val isClosed: Boolean get() = closed

    override fun checkDeviceStatus(): ConfidentialDeviceStatus =
        if (closed) ConfidentialDeviceStatus.Locked
        else ConfidentialDeviceStatus.Ready(ownDeviceId = ownDeviceId, signingKey = signingKey)

    override fun resolveRoom(organisationId: String, channelId: String): ConfidentialRoomDiscoveryOutcome {
        if (closed) return ConfidentialRoomDiscoveryOutcome.TransientError(ConfidentialRoomFailure.SIGNED_OUT)
        return when (val synced = syncRoom(organisationId, channelId, roomId)) {
            is ConfidentialSyncOutcome.Ready -> ConfidentialRoomDiscoveryOutcome.Ready(
                roomId = roomId,
                verification = synced.verification,
                rekeyRequired = synced.rekeyRequired,
                initialHistory = synced.newItems,
            )
            is ConfidentialSyncOutcome.AwaitingKeys ->
                ConfidentialRoomDiscoveryOutcome.AwaitingKeys(synced.ownDeviceId, synced.roomExists)
            is ConfidentialSyncOutcome.RelayUnavailable ->
                ConfidentialRoomDiscoveryOutcome.RelayUnavailable(synced.retryAfterSeconds)
            is ConfidentialSyncOutcome.Quarantined ->
                ConfidentialRoomDiscoveryOutcome.Quarantined(synced.reason)
            is ConfidentialSyncOutcome.Unsupported ->
                ConfidentialRoomDiscoveryOutcome.Unsupported(synced.reason)
            is ConfidentialSyncOutcome.TransientError ->
                ConfidentialRoomDiscoveryOutcome.TransientError(synced.failure)
            is ConfidentialSyncOutcome.TerminalStop ->
                ConfidentialRoomDiscoveryOutcome.TransientError(
                    when (synced.stop) {
                        ConfidentialRoomStop.RE_ADMISSION_REQUIRED -> ConfidentialRoomFailure.RE_ADMISSION_REQUIRED
                        ConfidentialRoomStop.CATCH_UP_REQUIRED -> ConfidentialRoomFailure.CATCH_UP_REQUIRED
                    }
                )
        }
    }

    override fun syncRoom(organisationId: String, channelId: String, roomId: String): ConfidentialSyncOutcome {
        if (closed) return ConfidentialSyncOutcome.TransientError(ConfidentialRoomFailure.SIGNED_OUT)
        val snap = coordinator.sync()
        snap.terminalStop?.let { return ConfidentialSyncOutcome.TerminalStop(it) }
        if (snap.channelMismatch || snap.failure == ConfidentialRoomFailure.CHANNEL_MISMATCH) {
            return ConfidentialSyncOutcome.Quarantined(ConfidentialQuarantineReason.CHANNEL_MISMATCH)
        }
        val items = pendingDeliveredMessages().map { delivered ->
            ConfidentialConversationController.decodeDeliveredItem(delivered, ownDeviceId)
        }
        return when (snap.phase) {
            ConfidentialRoomPhase.READY -> {
                val evidence = evidenceProvider(snap) ?: snap.takeIf { it.discoveredDevices.isNotEmpty() }?.let {
                    ConfidentialSessionEvidence(
                        sessionReady = true,
                        rekeyRequired = it.rekeyRequired,
                        roster = it.roster,
                        devices = it.discoveredDevices,
                        trustedMasterKeys = it.trustedMasterKeys,
                        own = ConfidentialOwnDeviceIdentity(ownDeviceId, signingKey),
                    )
                }
                val verification = if (evidence != null &&
                    ConfidentialBoundaryTracker.classifySession(evidence) == ConfidentialBoundaryState.ConfidentialVerified
                ) {
                    ConfidentialVerificationLevel.VERIFIED
                } else {
                    ConfidentialVerificationLevel.UNVERIFIED
                }
                ConfidentialSyncOutcome.Ready(
                    verification = verification,
                    rekeyRequired = snap.rekeyRequired,
                    newItems = items,
                )
            }
            ConfidentialRoomPhase.AWAITING_WELCOME ->
                ConfidentialSyncOutcome.AwaitingKeys(ownDeviceId = ownDeviceId, roomExists = true)
            ConfidentialRoomPhase.IDLE, ConfidentialRoomPhase.OPENING ->
                ConfidentialSyncOutcome.TransientError(snap.failure ?: ConfidentialRoomFailure.NOT_READY)
            ConfidentialRoomPhase.ERROR -> {
                when (val failure = snap.failure) {
                    ConfidentialRoomFailure.RE_ADMISSION_REQUIRED ->
                        ConfidentialSyncOutcome.TerminalStop(ConfidentialRoomStop.RE_ADMISSION_REQUIRED)
                    ConfidentialRoomFailure.CATCH_UP_REQUIRED ->
                        ConfidentialSyncOutcome.TerminalStop(ConfidentialRoomStop.CATCH_UP_REQUIRED)
                    ConfidentialRoomFailure.CHANNEL_MISMATCH ->
                        ConfidentialSyncOutcome.Quarantined(ConfidentialQuarantineReason.CHANNEL_MISMATCH)
                    else -> ConfidentialSyncOutcome.TransientError(failure ?: ConfidentialRoomFailure.NETWORK)
                }
            }
        }
    }

    override fun sendEncrypted(
        organisationId: String,
        channelId: String,
        roomId: String,
        plaintextPayload: ByteArray,
    ): ConfidentialSendOutcome {
        if (closed) return ConfidentialSendOutcome.Failed(ConfidentialRoomFailure.SIGNED_OUT)
        val accepted = coordinator.sendApplication(plaintextPayload)
        if (accepted != null) {
            return ConfidentialSendOutcome.Delivered(sequence = accepted.sequence, savedLocally = true)
        }
        val snap = coordinator.snapshot()
        snap.terminalStop?.let { return ConfidentialSendOutcome.TerminalStop(it) }
        if (snap.channelMismatch || snap.failure == ConfidentialRoomFailure.CHANNEL_MISMATCH) {
            return ConfidentialSendOutcome.Quarantined(ConfidentialQuarantineReason.CHANNEL_MISMATCH)
        }
        return when (val failure = snap.failure) {
            ConfidentialRoomFailure.RE_ADMISSION_REQUIRED ->
                ConfidentialSendOutcome.TerminalStop(ConfidentialRoomStop.RE_ADMISSION_REQUIRED)
            ConfidentialRoomFailure.CATCH_UP_REQUIRED ->
                ConfidentialSendOutcome.TerminalStop(ConfidentialRoomStop.CATCH_UP_REQUIRED)
            else -> ConfidentialSendOutcome.Failed(failure ?: ConfidentialRoomFailure.NETWORK)
        }
    }

    override fun loadRoomDevices(organisationId: String, channelId: String, roomId: String): ConfidentialRoomDevicesState? {
        if (closed) return null
        coordinator.refreshDiscovery()
        val snap = coordinator.snapshot()
        val devices = buildRoomDeviceInfoList(
            ownDeviceId = ownDeviceId,
            roster = snap.roster,
            discoveredDevices = snap.discoveredDevices,
            trustedMasterKeys = snap.trustedMasterKeys,
        )
        val ownEntry = devices.firstOrNull { it.isOwn }
        val ownCode = ownEntry?.takeIf { it.verificationState == ConfidentialDeviceVerificationState.SIGNED }?.securityCode
            ?: ownPublishedSecurityCode
        val ownRev = ownEntry?.revision ?: ownPublishedRevision
        return ConfidentialRoomDevicesState(
            ownDeviceId = ownDeviceId,
            ownSecurityCode = ownCode,
            ownBundleRevision = ownRev,
            rekeyRequired = snap.rekeyRequired,
            devices = devices,
        )
    }

    override fun publishOwnVerificationBundle(): ConfidentialVerificationPublishResult {
        if (closed) return ConfidentialVerificationPublishResult.Failure(ConfidentialRoomFailure.SIGNED_OUT)
        val nextRev = ((ownPublishedRevision ?: 0L) + 1L).coerceAtLeast(1L)
        val result = coordinator.publishOwnVerificationBundle(nextRev)
        if (result is ConfidentialVerificationPublishResult.Success) {
            ownPublishedSecurityCode = result.securityCode
            ownPublishedRevision = result.revision
            coordinator.refreshDiscovery()
        }
        return result
    }

    override fun addDevice(targetDeviceId: String): Boolean {
        if (closed) return false
        return coordinator.addDevice(targetDeviceId)
    }

    override fun removeDevice(targetDeviceId: String): Boolean {
        if (closed) return false
        return coordinator.removeDevice(targetDeviceId)
    }

    override fun retireParticipant(targetDeviceId: String): Boolean {
        if (closed) return false
        return coordinator.retireParticipant(targetDeviceId)
    }

    override fun revokeDevice(targetDeviceId: String): Boolean {
        if (closed) return false
        return coordinator.revokeDevice(targetDeviceId)
    }

    override fun rekeyRoom(retiredOrRevokedDeviceIds: List<String>): Boolean {
        if (closed) return false
        return coordinator.rekeyRoom(retiredOrRevokedDeviceIds)
    }

    override fun trustDevice(targetDeviceId: String): Boolean {
        if (closed) return false
        return coordinator.trustDevice(targetDeviceId)
    }

    override fun untrustDevice(targetDeviceId: String): Boolean {
        if (closed) return false
        return coordinator.untrustDevice(targetDeviceId)
    }

    override fun close() {
        if (!closed) {
            closed = true
            ownPublishedSecurityCode = null
            ownPublishedRevision = null
            runCatching { onClose() }
        }
    }
}

/**
 * Session-fenced, generation-fenced controller for a confidential channel conversation.
 *
 * Security invariants:
 * 1. In Release builds (`!BuildConfig.DEBUG`), unconditionally clamped to [ConfidentialSurfaceState.ReleaseDisabled]
 *    with zero plaintext fallback and zero composer.
 * 2. Never touches ordinary Matrix plaintext timelines or plaintext attachment upload routes.
 * 3. Immediately wipes all in-memory decrypted messages and zero-fills staged attachment bytes on
 *    channel switch, close, org switch, `ACCESS_ENDED`, sign-out, quarantine, or fence invalidation.
 * 4. Caps retained timeline history to [ConfidentialProtocolConstants.MAX_HISTORY_ITEMS] (`200`).
 */
class ConfidentialConversationController internal constructor(
    val scope: ChannelConversationScope,
    private val boundaryTracker: ConfidentialBoundaryTracker = ConfidentialBoundaryTracker(),
    featureGate: ConfidentialRelayFeatureGate = ConfidentialRelayAppFeatureGate.create(),
    private val driver: ConfidentialConversationDriver? = null,
    private val attachmentSealer: ConfidentialAttachmentSealer? = null,
    val fence: SessionFence = SessionFence(),
    private val mainExecutor: Executor = Executor { it.run() },
    private val workerExecutor: Executor = Executor { it.run() },
    initialStateOverride: ConfidentialSurfaceState? = null,
    private val onMainThread: () -> Boolean = {
        runCatching { android.os.Looper.getMainLooper()?.isCurrentThread == true }.getOrDefault(true)
    },
) {
    /**
     * Unconditional Release clamp: even if an internal caller passes a debug-configured gate,
     * Release builds ALWAYS force the gate disabled.
     */
    val effectiveFeatureGate: ConfidentialRelayFeatureGate =
        if (!BuildConfig.DEBUG) ConfidentialRelayAppFeatureGate.releaseDisabled() else featureGate

    private val lock = Any()
    private val controllerFence = SessionFence()
    private val generation = AtomicLong(1L)
    @Volatile private var closed = false
    @Volatile private var latchedTerminalStop: ConfidentialRoomStop? = null
    @Volatile private var latchedQuarantine: ConfidentialQuarantineReason? = null
    private var activeRoomId: String? = null
    private var activeOwnDeviceId: String? = null
    private var localSendCounter: Long = 0L
    private val inFlightBuffers = HashSet<ByteArray>()
    private val inFlightAttachments = HashSet<ConfidentialStagedAttachment>()

    val isClosed: Boolean get() = closed || fence.isInvalidated || controllerFence.isInvalidated

    var surfaceState by mutableStateOf<ConfidentialSurfaceState>(resolveInitialState(initialStateOverride))
        private set

    var timelineItems by mutableStateOf<List<ConfidentialTimelineItem>>(emptyList())
        private set

    var composerText by mutableStateOf("")
        private set

    var stagedAttachments by mutableStateOf<List<ConfidentialStagedAttachment>>(emptyList())
        private set

    var composerValidationError by mutableStateOf<ConfidentialComposerValidationError?>(null)
        private set

    var attachmentUploadUnavailable by mutableStateOf(false)
        private set

    var isBusy by mutableStateOf(false)
        private set

    var accessEnded by mutableStateOf(false)
        private set

    var unsupportedNotice by mutableStateOf<ConfidentialUnsupportedReason?>(null)
        private set

    var roomDevices by mutableStateOf<ConfidentialRoomDevicesState?>(null)
        private set

    var isDeviceActionBusy by mutableStateOf(false)
        private set

    var deviceActionError by mutableStateOf<ConfidentialRoomFailure?>(null)
        private set

    var deviceActionNotice by mutableStateOf<ConfidentialDeviceActionNotice?>(null)
        private set

    val canCreateRoom: Boolean
        get() = BuildConfig.DEBUG && effectiveFeatureGate.isEnabled && (driver?.canCreateRoom == true)

    val canManageDevices: Boolean
        get() = BuildConfig.DEBUG &&
            effectiveFeatureGate.isEnabled &&
            !isClosed &&
            !accessEnded &&
            (driver?.isAdmin == true)

    val canInspectDevices: Boolean
        get() = BuildConfig.DEBUG &&
            effectiveFeatureGate.isEnabled &&
            !isClosed &&
            !accessEnded &&
            driver != null &&
            surfaceState is ConfidentialSurfaceState.Ready

    val canUnlockDevice: Boolean
        get() = BuildConfig.DEBUG && effectiveFeatureGate.isEnabled && driver != null

    val canSend: Boolean
        get() = BuildConfig.DEBUG &&
            effectiveFeatureGate.isEnabled &&
            !isClosed &&
            !accessEnded &&
            !isBusy &&
            surfaceState.canSendMessages &&
            (composerText.trim().isNotEmpty() || stagedAttachments.isNotEmpty())

    val canStageAttachment: Boolean
        get() = BuildConfig.DEBUG &&
            effectiveFeatureGate.isEnabled &&
            !isClosed &&
            !accessEnded &&
            surfaceState.canSendMessages &&
            stagedAttachments.size < ConfidentialProtocolConstants.MAX_ATTACHMENTS_PER_MESSAGE

    init {
        if (scope.isConfidential == true) {
            boundaryTracker.markProtected(scope.key)
        }
        when (val initial = surfaceState) {
            is ConfidentialSurfaceState.Quarantined -> latchedQuarantine = initial.reason
            is ConfidentialSurfaceState.TerminalStop -> latchedTerminalStop = initial.stop
            else -> Unit
        }
        fence.registerCancellation {
            controllerFence.invalidate()
            wipeDecryptedState(markClosed = true)
        }
    }

    private fun resolveInitialState(override: ConfidentialSurfaceState?): ConfidentialSurfaceState {
        if (!BuildConfig.DEBUG) return ConfidentialSurfaceState.ReleaseDisabled
        if (override != null) return override
        boundaryTracker.quarantineReason(scope.key)?.let { return ConfidentialSurfaceState.Quarantined(it) }
        if (!effectiveFeatureGate.isEnabled) return ConfidentialSurfaceState.FeatureDisabled
        if (driver == null) return ConfidentialSurfaceState.FeatureDisabled
        return ConfidentialSurfaceState.Resolving
    }

    /** Begins resolving device status and confidential room discovery (no-op in Release). */
    fun start() {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return
        if (latchedQuarantine != null || latchedTerminalStop != null) return
        if (surfaceState is ConfidentialSurfaceState.Quarantined ||
            surfaceState is ConfidentialSurfaceState.TerminalStop ||
            surfaceState is ConfidentialSurfaceState.UnsupportedFeature
        ) {
            return
        }
        val activeDriver = driver ?: run {
            surfaceState = ConfidentialSurfaceState.FeatureDisabled
            return
        }
        // Serialize load/retry tasks by advancing generation so superseded responses are dropped.
        val capturedGen = generation.incrementAndGet()
        isBusy = true
        surfaceState = ConfidentialSurfaceState.Resolving
        workerExecutor.execute {
            if (!isActiveGeneration(capturedGen)) return@execute
            val deviceStatus = runCatching { activeDriver.checkDeviceStatus() }
                .getOrElse { ConfidentialDeviceStatus.SetupRequired }
            when (deviceStatus) {
                ConfidentialDeviceStatus.Locked -> {
                    postIfActive(capturedGen) {
                        isBusy = false
                        surfaceState = ConfidentialSurfaceState.DeviceLocked
                    }
                    return@execute
                }
                ConfidentialDeviceStatus.SetupRequired -> {
                    postIfActive(capturedGen) {
                        isBusy = false
                        surfaceState = ConfidentialSurfaceState.DeviceSetupRequired
                    }
                    return@execute
                }
                is ConfidentialDeviceStatus.Ready -> {
                    synchronized(lock) { activeOwnDeviceId = deviceStatus.ownDeviceId }
                    val discovery = runCatching {
                        activeDriver.resolveRoom(scope.organisationId, scope.channelId)
                    }.getOrElse {
                        ConfidentialRoomDiscoveryOutcome.TransientError(ConfidentialRoomFailure.NETWORK)
                    }
                    postOutcome(capturedGen, isTerminal = isTerminalDiscovery(discovery)) {
                        isBusy = false
                        applyDiscoveryOutcome(discovery)
                    }
                }
            }
        }
    }

    fun unlockDevice() {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return
        if (latchedQuarantine != null || latchedTerminalStop != null) return
        val activeDriver = driver ?: return
        val capturedGen = generation.incrementAndGet()
        isBusy = true
        workerExecutor.execute {
            if (!isActiveGeneration(capturedGen)) return@execute
            val unlocked = runCatching { activeDriver.unlockDevice() }.getOrDefault(false)
            postIfActive(capturedGen) {
                isBusy = false
                if (unlocked) {
                    start()
                } else {
                    surfaceState = ConfidentialSurfaceState.DeviceLocked
                }
            }
        }
    }

    fun createRoom() {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return
        if (latchedQuarantine != null || latchedTerminalStop != null) return
        val current = surfaceState
        if (current !is ConfidentialSurfaceState.AwaitingKeys || current.roomExists) return
        val activeDriver = driver ?: return
        val capturedGen = generation.incrementAndGet()
        isBusy = true
        workerExecutor.execute {
            if (!isActiveGeneration(capturedGen)) return@execute
            val outcome = runCatching {
                activeDriver.createRoom(scope.organisationId, scope.channelId)
            }.getOrElse {
                ConfidentialRoomDiscoveryOutcome.TransientError(ConfidentialRoomFailure.NETWORK)
            }
            postOutcome(capturedGen, isTerminal = isTerminalDiscovery(outcome)) {
                isBusy = false
                applyDiscoveryOutcome(outcome)
            }
        }
    }

    /** Retries discovery or room sync. Strictly ignored on terminal stops, quarantine, and Release. */
    fun retry() {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return
        if (latchedQuarantine != null || latchedTerminalStop != null) return
        if (surfaceState is ConfidentialSurfaceState.TerminalStop ||
            surfaceState is ConfidentialSurfaceState.Quarantined ||
            surfaceState is ConfidentialSurfaceState.UnsupportedFeature ||
            surfaceState is ConfidentialSurfaceState.ReleaseDisabled ||
            surfaceState is ConfidentialSurfaceState.FeatureDisabled
        ) {
            return
        }
        val roomId = synchronized(lock) { activeRoomId }
        if (roomId == null) {
            start()
            return
        }
        val activeDriver = driver ?: return
        val capturedGen = generation.incrementAndGet()
        isBusy = true
        workerExecutor.execute {
            if (!isActiveGeneration(capturedGen)) return@execute
            val outcome = runCatching {
                activeDriver.syncRoom(scope.organisationId, scope.channelId, roomId)
            }.getOrElse {
                ConfidentialSyncOutcome.TransientError(ConfidentialRoomFailure.NETWORK)
            }
            postOutcome(capturedGen, isTerminal = isTerminalSync(outcome)) {
                isBusy = false
                applySyncOutcome(outcome)
            }
        }
    }

    fun updateComposerText(value: String) {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return
        composerText = value
        attachmentUploadUnavailable = false
        composerValidationError = if (value.isEmpty()) {
            null
        } else {
            ConfidentialComposerValidator.validateText(value, hasAttachments = stagedAttachments.isNotEmpty())
                .takeIf { it != ConfidentialComposerValidationError.EMPTY_MESSAGE }
        }
    }

    fun stageAttachment(fileName: String, mimeType: String, plaintext: ByteArray): Boolean {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return false
        if (!surfaceState.canSendMessages) return false
        attachmentUploadUnavailable = false
        if (stagedAttachments.size >= ConfidentialProtocolConstants.MAX_ATTACHMENTS_PER_MESSAGE) {
            composerValidationError = ConfidentialComposerValidationError.TOO_MANY_ATTACHMENTS
            return false
        }
        val sizeError = ConfidentialComposerValidator.validateAttachmentSize(plaintext.size.toLong())
        if (sizeError != null) {
            composerValidationError = sizeError
            return false
        }
        val staged = ConfidentialStagedAttachment(
            id = UuidV7Identifier.mint().toString(),
            fileName = ConfidentialComposerValidator.normaliseFileName(fileName),
            mimeType = ConfidentialComposerValidator.normaliseMime(mimeType),
            plaintext = plaintext,
        )
        stagedAttachments = stagedAttachments + staged
        composerValidationError = null
        return true
    }

    fun removeStagedAttachment(index: Int) {
        if (isClosed) return
        if (index !in stagedAttachments.indices) return
        stagedAttachments[index].wipe()
        stagedAttachments = stagedAttachments.filterIndexed { i, _ -> i != index }
        composerValidationError = null
        attachmentUploadUnavailable = false
    }

    /**
     * Validates plaintext bounds & lone surrogates BEFORE sealing, seals any attachments with
     * zero plaintext fallback, and sends strictly through [ConfidentialConversationDriver.sendEncrypted].
     */
    fun sendMessage(): Boolean {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return false
        if (!surfaceState.canSendMessages) return false
        val activeDriver = driver ?: return false
        val roomId = synchronized(lock) { activeRoomId } ?: return false

        val text = composerText
        val attachmentsToSend = stagedAttachments
        val validation = ConfidentialComposerValidator.validateMessage(
            text = text,
            attachmentSizes = attachmentsToSend.map { it.sizeBytes },
        )
        if (validation != null) {
            composerValidationError = validation
            return false
        }
        composerValidationError = null
        attachmentUploadUnavailable = false

        val ownId = synchronized(lock) { activeOwnDeviceId } ?: "self"
        val localKey = "local:${++localSendCounter}"
        val visibleAttachments = attachmentsToSend.map {
            ConfidentialVisibleAttachment(
                attachmentId = it.id,
                name = it.fileName,
                mime = it.mimeType,
                sizeBytes = it.sizeBytes,
            )
        }
        val optimistic = ConfidentialTimelineItem(
            key = localKey,
            sequence = null,
            senderDeviceId = ownId,
            isOwn = true,
            deliveryState = ConfidentialMessageDeliveryState.SENDING,
            text = text,
            attachments = visibleAttachments,
            timestampMs = System.currentTimeMillis(),
        )
        appendTimelineItems(listOf(optimistic))
        composerText = ""
        stagedAttachments = emptyList()

        val capturedGen = generation.get()
        synchronized(lock) {
            inFlightAttachments.addAll(attachmentsToSend)
        }
        workerExecutor.execute {
            // Pre-seal fence recheck: abort cleanly before sealing/uploading if closed, quarantined, or stopped.
            if (!canProceedWithSend()) {
                wipeAndUnregisterAttachments(attachmentsToSend)
                return@execute
            }
            val prepared = try {
                ConfidentialAttachmentPipeline.sealAndUploadAll(
                    organisationId = scope.organisationId,
                    channelId = scope.channelId,
                    roomId = roomId,
                    staged = attachmentsToSend,
                    sealer = attachmentSealer,
                    isCancelled = { !canProceedWithSend() },
                    registerBuffer = { buf -> synchronized(lock) { inFlightBuffers.add(buf) } },
                    unregisterBuffer = { buf ->
                        synchronized(lock) {
                            inFlightBuffers.remove(buf)
                            buf.fill(0)
                        }
                    },
                )
            } finally {
                wipeAndUnregisterAttachments(attachmentsToSend)
            }
            when (prepared) {
                is ConfidentialAttachmentPipeline.PrepareOutcome.Failed -> {
                    postIfActive(capturedGen) {
                        updateItemDelivery(localKey, ConfidentialMessageDeliveryState.FAILED, sequence = null)
                        if (prepared.error != null) {
                            composerValidationError = prepared.error
                        } else if (prepared.unavailable) {
                            attachmentUploadUnavailable = true
                        }
                    }
                    return@execute
                }
                is ConfidentialAttachmentPipeline.PrepareOutcome.Ready -> {
                    // Pre-send fence recheck: closure/quarantine/terminal-stop during sealing aborts without network dispatch.
                    if (!canProceedWithSend()) {
                        return@execute
                    }
                    val payload = ConfidentialMessageCodec.encode(text, prepared.descriptors)
                    synchronized(lock) {
                        if (!canProceedWithSend()) {
                            payload.fill(0)
                            return@execute
                        }
                        inFlightBuffers.add(payload)
                    }
                    val outcome = try {
                        if (!canProceedWithSend()) {
                            return@execute
                        }
                        runCatching {
                            activeDriver.sendEncrypted(scope.organisationId, scope.channelId, roomId, payload)
                        }.getOrElse {
                            ConfidentialSendOutcome.Failed(ConfidentialRoomFailure.NETWORK)
                        }
                    } finally {
                        synchronized(lock) {
                            inFlightBuffers.remove(payload)
                            payload.fill(0)
                        }
                    }
                    val terminalSend = outcome is ConfidentialSendOutcome.TerminalStop ||
                        outcome is ConfidentialSendOutcome.Quarantined
                    postOutcome(capturedGen, isTerminal = terminalSend) {
                        when (outcome) {
                            is ConfidentialSendOutcome.Delivered -> {
                                val nextState = if (outcome.savedLocally) {
                                    ConfidentialMessageDeliveryState.DELIVERED
                                } else {
                                    ConfidentialMessageDeliveryState.UNSAVED
                                }
                                updateItemDelivery(localKey, nextState, sequence = outcome.sequence)
                            }
                            is ConfidentialSendOutcome.Failed -> {
                                updateItemDelivery(localKey, ConfidentialMessageDeliveryState.FAILED, sequence = null)
                                if (outcome.failure == ConfidentialRoomFailure.REKEY_REQUIRED &&
                                    surfaceState is ConfidentialSurfaceState.Ready
                                ) {
                                    surfaceState = ConfidentialSurfaceState.Ready(
                                        verification = ConfidentialVerificationLevel.UNVERIFIED,
                                        rekeyRequired = true,
                                    )
                                }
                            }
                            is ConfidentialSendOutcome.TerminalStop -> {
                                updateItemDelivery(localKey, ConfidentialMessageDeliveryState.FAILED, sequence = null)
                                latchTerminalStop(outcome.stop)
                            }
                            is ConfidentialSendOutcome.Quarantined -> {
                                quarantine(outcome.reason)
                            }
                        }
                    }
                }
            }
        }
        return true
    }

    /** Appends a delivered decrypted message (or marks UNDECRYPTABLE on decode failure), capped at 200 items. */
    fun ingestDeliveredMessage(delivered: ConfidentialDeliveredMessage, savedLocally: Boolean = true) {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return
        val ownId = synchronized(lock) { activeOwnDeviceId } ?: ""
        val item = decodeDeliveredItem(delivered, ownId, savedLocally)
        appendTimelineItems(listOf(item))
    }

    /** Records an undecryptable message entry without ever exposing raw ciphertext. */
    fun ingestUndecryptableMessage(sequence: Long, senderDeviceId: String) {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return
        val ownId = synchronized(lock) { activeOwnDeviceId } ?: ""
        val item = ConfidentialTimelineItem(
            key = "seq:$sequence",
            sequence = sequence,
            senderDeviceId = senderDeviceId,
            isOwn = senderDeviceId == ownId,
            deliveryState = ConfidentialMessageDeliveryState.UNDECRYPTABLE,
            text = null,
            attachments = emptyList(),
        )
        appendTimelineItems(listOf(item))
    }

    /** Clean refusal per D-G5: never starts an unencrypted voice/video call on a confidential channel. */
    fun requestVoiceCall(): ConfidentialUnsupportedReason {
        val refusal = ConfidentialBoundaryTracker.checkFeatureSupport(
            isConfidentialOrQuarantined = true,
            requestedFeature = ConfidentialRequestedFeature.VOICE_OR_VIDEO_CALL,
        ) ?: ConfidentialUnsupportedReason.CONFIDENTIAL_CALLS
        unsupportedNotice = refusal
        return refusal
    }

    /** Clean refusal per D-G5 / KDE1: never opens a plaintext Page on a confidential channel. */
    fun requestOpenPages(): ConfidentialUnsupportedReason {
        val refusal = ConfidentialBoundaryTracker.checkFeatureSupport(
            isConfidentialOrQuarantined = true,
            requestedFeature = ConfidentialRequestedFeature.PAGES_DOCUMENT,
        ) ?: ConfidentialUnsupportedReason.CONFIDENTIAL_PAGES
        unsupportedNotice = refusal
        return refusal
    }

    fun dismissUnsupportedNotice() {
        unsupportedNotice = null
    }

    fun clearDeviceActionFeedback() {
        deviceActionError = null
        deviceActionNotice = null
    }

    /** Refreshes locally verified room devices & pinned trust state (no-op in Release). */
    fun refreshDevices() {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return
        if (latchedQuarantine != null || latchedTerminalStop != null) return
        val activeDriver = driver ?: return
        val roomId = synchronized(lock) { activeRoomId } ?: return
        val capturedGen = generation.get()
        isDeviceActionBusy = true
        deviceActionError = null
        workerExecutor.execute {
            if (!isActiveGeneration(capturedGen)) return@execute
            val loaded = runCatching {
                activeDriver.loadRoomDevices(scope.organisationId, scope.channelId, roomId)
            }.getOrNull()
            postIfActive(capturedGen) {
                isDeviceActionBusy = false
                if (loaded != null) {
                    roomDevices = loaded
                } else {
                    deviceActionError = ConfidentialRoomFailure.NETWORK
                }
            }
        }
    }

    /** Publishes this device's cross-signing verification bundle and refreshes device state. */
    fun publishOwnVerificationBundle() {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return
        if (latchedQuarantine != null || latchedTerminalStop != null) return
        val activeDriver = driver ?: return
        val roomId = synchronized(lock) { activeRoomId } ?: return
        val capturedGen = generation.get()
        isDeviceActionBusy = true
        deviceActionError = null
        deviceActionNotice = null
        workerExecutor.execute {
            if (!isActiveGeneration(capturedGen)) return@execute
            val result = runCatching { activeDriver.publishOwnVerificationBundle() }
                .getOrElse { ConfidentialVerificationPublishResult.Failure(ConfidentialRoomFailure.NETWORK) }
            val loaded = if (result is ConfidentialVerificationPublishResult.Success) {
                runCatching { activeDriver.loadRoomDevices(scope.organisationId, scope.channelId, roomId) }.getOrNull()
            } else {
                null
            }
            postIfActive(capturedGen) {
                isDeviceActionBusy = false
                when (result) {
                    is ConfidentialVerificationPublishResult.Success -> {
                        if (loaded != null) roomDevices = loaded
                        deviceActionNotice = ConfidentialDeviceActionNotice.BUNDLE_PUBLISHED
                    }
                    is ConfidentialVerificationPublishResult.Failure -> {
                        deviceActionError = result.failure
                    }
                }
            }
        }
    }

    /** Admin: admit a peer device by canonical UUID into the confidential room. */
    fun addDevice(targetDeviceId: String) {
        if (!canManageDevices) return
        if (latchedQuarantine != null || latchedTerminalStop != null) return
        val trimmed = targetDeviceId.trim()
        if (!TrustPolicy.canonicalNonNilUUID(trimmed)) {
            deviceActionError = ConfidentialRoomFailure.PROTOCOL_VIOLATION
            return
        }
        runRoomDeviceMutation(
            notice = ConfidentialDeviceActionNotice.DEVICE_ADDED,
            action = { it.addDevice(trimmed) },
        )
    }

    /** Admin: remove a peer device from the confidential room roster and rekey. */
    fun removeDevice(targetDeviceId: String) {
        if (!canManageDevices) return
        if (latchedQuarantine != null || latchedTerminalStop != null) return
        if (!TrustPolicy.canonicalNonNilUUID(targetDeviceId)) {
            deviceActionError = ConfidentialRoomFailure.PROTOCOL_VIOLATION
            return
        }
        runRoomDeviceMutation(
            notice = ConfidentialDeviceActionNotice.DEVICE_REMOVED,
            action = { it.removeDevice(targetDeviceId) },
        )
    }

    /** Retires a participant device from the room (self-retire or admin retire). */
    fun retireParticipant(targetDeviceId: String) {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return
        if (latchedQuarantine != null || latchedTerminalStop != null) return
        if (!TrustPolicy.canonicalNonNilUUID(targetDeviceId)) {
            deviceActionError = ConfidentialRoomFailure.PROTOCOL_VIOLATION
            return
        }
        val ownId = synchronized(lock) { activeOwnDeviceId } ?: roomDevices?.ownDeviceId
        val isSelf = ownId != null && targetDeviceId == ownId
        if (!isSelf && !canManageDevices) {
            deviceActionError = ConfidentialRoomFailure.FORBIDDEN
            return
        }
        val activeDriver = driver ?: return
        val roomId = synchronized(lock) { activeRoomId } ?: return
        val capturedGen = generation.get()
        isDeviceActionBusy = true
        deviceActionError = null
        deviceActionNotice = null
        workerExecutor.execute {
            if (!isActiveGeneration(capturedGen)) return@execute
            val ok = runCatching { activeDriver.retireParticipant(targetDeviceId) }.getOrDefault(false)
            if (!ok) {
                postIfActive(capturedGen) {
                    isDeviceActionBusy = false
                    deviceActionError = ConfidentialRoomFailure.NETWORK
                }
                return@execute
            }
            if (isSelf) {
                postIfActive(capturedGen) {
                    isDeviceActionBusy = false
                    wipeAndClose()
                    surfaceState = ConfidentialSurfaceState.TransientFailure(ConfidentialRoomFailure.UNAUTHORISED)
                }
                return@execute
            }
            val synced = runCatching { activeDriver.syncRoom(scope.organisationId, scope.channelId, roomId) }.getOrNull()
            val loaded = runCatching { activeDriver.loadRoomDevices(scope.organisationId, scope.channelId, roomId) }.getOrNull()
            postIfActive(capturedGen) {
                isDeviceActionBusy = false
                if (synced != null) applySyncOutcome(synced)
                if (loaded != null) roomDevices = loaded
                deviceActionNotice = ConfidentialDeviceActionNotice.DEVICE_RETIRED
            }
        }
    }

    /** Revokes an own-membership device; self-revocation wipes local state and fences this controller. */
    fun revokeDevice(targetDeviceId: String) {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return
        if (latchedQuarantine != null || latchedTerminalStop != null) return
        if (!TrustPolicy.canonicalNonNilUUID(targetDeviceId)) {
            deviceActionError = ConfidentialRoomFailure.PROTOCOL_VIOLATION
            return
        }
        val activeDriver = driver ?: return
        val roomId = synchronized(lock) { activeRoomId }
        val ownId = synchronized(lock) { activeOwnDeviceId } ?: roomDevices?.ownDeviceId
        val isSelf = ownId != null && targetDeviceId == ownId
        val capturedGen = generation.get()
        isDeviceActionBusy = true
        deviceActionError = null
        deviceActionNotice = null
        workerExecutor.execute {
            if (!isActiveGeneration(capturedGen)) return@execute
            val ok = runCatching { activeDriver.revokeDevice(targetDeviceId) }.getOrDefault(false)
            if (!ok) {
                postIfActive(capturedGen) {
                    isDeviceActionBusy = false
                    deviceActionError = ConfidentialRoomFailure.NETWORK
                }
                return@execute
            }
            if (isSelf) {
                postIfActive(capturedGen) {
                    isDeviceActionBusy = false
                    wipeAndClose()
                    surfaceState = ConfidentialSurfaceState.DeviceSetupRequired
                }
                return@execute
            }
            val loaded = roomId?.let {
                runCatching { activeDriver.loadRoomDevices(scope.organisationId, scope.channelId, it) }.getOrNull()
            }
            postIfActive(capturedGen) {
                isDeviceActionBusy = false
                if (loaded != null) roomDevices = loaded
                deviceActionNotice = ConfidentialDeviceActionNotice.DEVICE_REVOKED
            }
        }
    }

    /** Admin remediation when `rekeyRequired == true`: rotates keys / removes retired devices and refreshes state. */
    fun rekeyRoom(retiredOrRevokedDeviceIds: List<String> = emptyList()) {
        if (!canManageDevices) return
        if (latchedQuarantine != null || latchedTerminalStop != null) return
        runRoomDeviceMutation(
            notice = ConfidentialDeviceActionNotice.ROOM_REKEYED,
            action = { it.rekeyRoom(retiredOrRevokedDeviceIds) },
        )
    }

    /** Pins a peer device's locally verified master key in `ConfidentialTrustStore`. */
    fun trustDevice(targetDeviceId: String) {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return
        if (latchedQuarantine != null || latchedTerminalStop != null) return
        if (!TrustPolicy.canonicalNonNilUUID(targetDeviceId)) return
        runRoomDeviceMutation(
            notice = ConfidentialDeviceActionNotice.DEVICE_VERIFIED,
            action = { it.trustDevice(targetDeviceId) },
        )
    }

    /** Removes a previously pinned master key from `ConfidentialTrustStore`. */
    fun untrustDevice(targetDeviceId: String) {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed || accessEnded) return
        if (latchedQuarantine != null || latchedTerminalStop != null) return
        if (!TrustPolicy.canonicalNonNilUUID(targetDeviceId)) return
        runRoomDeviceMutation(
            notice = ConfidentialDeviceActionNotice.VERIFICATION_REMOVED,
            action = { it.untrustDevice(targetDeviceId) },
        )
    }

    private fun runRoomDeviceMutation(
        notice: ConfidentialDeviceActionNotice,
        action: (ConfidentialConversationDriver) -> Boolean,
    ) {
        val activeDriver = driver ?: return
        val roomId = synchronized(lock) { activeRoomId } ?: return
        val capturedGen = generation.get()
        isDeviceActionBusy = true
        deviceActionError = null
        deviceActionNotice = null
        workerExecutor.execute {
            if (!isActiveGeneration(capturedGen)) return@execute
            val ok = runCatching { action(activeDriver) }.getOrDefault(false)
            if (!ok) {
                postIfActive(capturedGen) {
                    isDeviceActionBusy = false
                    deviceActionError = ConfidentialRoomFailure.CONFLICT
                }
                return@execute
            }
            val synced = runCatching { activeDriver.syncRoom(scope.organisationId, scope.channelId, roomId) }.getOrNull()
            val loaded = runCatching { activeDriver.loadRoomDevices(scope.organisationId, scope.channelId, roomId) }.getOrNull()
            postOutcome(capturedGen, isTerminal = synced != null && isTerminalSync(synced)) {
                isDeviceActionBusy = false
                if (synced != null) applySyncOutcome(synced)
                if (loaded != null) roomDevices = loaded
                deviceActionNotice = notice
            }
        }
    }

    /** Transitions into sticky quarantine, invalidates internal fence, wipes all decrypted content, and closes driver. */
    fun quarantine(reason: ConfidentialQuarantineReason) {
        boundaryTracker.quarantine(scope.key, reason)
        if (latchedQuarantine == null) {
            latchedQuarantine = reason
        }
        controllerFence.invalidate()
        wipeDecryptedState(markClosed = true)
        runCatching { driver?.close() }
        surfaceState = if (!BuildConfig.DEBUG) {
            ConfidentialSurfaceState.ReleaseDisabled
        } else {
            ConfidentialSurfaceState.Quarantined(latchedQuarantine ?: reason)
        }
    }

    /** Latches a monotone terminal stop: cancels in-flight responses, closes driver, hides composer, preserves read-only history. */
    private fun latchTerminalStop(stop: ConfidentialRoomStop) {
        if (latchedQuarantine != null) return
        val effectiveStop = latchedTerminalStop ?: stop.also { latchedTerminalStop = it }
        generation.incrementAndGet()
        isBusy = false
        composerText = ""
        composerValidationError = null
        attachmentUploadUnavailable = false
        wipeStagedAttachments()
        zeroInFlightBuffersAndAttachments()
        runCatching { driver?.close() }
        surfaceState = if (!BuildConfig.DEBUG) {
            ConfidentialSurfaceState.ReleaseDisabled
        } else {
            ConfidentialSurfaceState.TerminalStop(effectiveStop)
        }
    }

    /** Called on workspace `ACCESS_ENDED`: wipes decrypted messages immediately and closes driver. */
    fun onAccessEnded() {
        accessEnded = true
        controllerFence.invalidate()
        wipeDecryptedState(markClosed = true)
        runCatching { driver?.close() }
    }

    /** Immediately wipes all decrypted messages, composer draft, and staged bytes, and closes the driver. */
    fun wipeAndClose() {
        controllerFence.invalidate()
        wipeDecryptedState(markClosed = true)
        runCatching { driver?.close() }
    }

    /** Test/debug helper to inspect current state directly without bypassing Release clamp or sticky latches. */
    internal fun applySurfaceStateForTesting(state: ConfidentialSurfaceState) {
        if (!BuildConfig.DEBUG) {
            surfaceState = ConfidentialSurfaceState.ReleaseDisabled
            return
        }
        latchedQuarantine?.let {
            surfaceState = ConfidentialSurfaceState.Quarantined(it)
            return
        }
        // Quarantine always preempts TerminalStop.
        if (state is ConfidentialSurfaceState.Quarantined) {
            quarantine(state.reason)
            return
        }
        latchedTerminalStop?.let {
            surfaceState = ConfidentialSurfaceState.TerminalStop(it)
            return
        }
        when (state) {
            is ConfidentialSurfaceState.TerminalStop -> latchTerminalStop(state.stop)
            else -> surfaceState = state
        }
    }

    internal fun seedHistoryForTesting(items: List<ConfidentialTimelineItem>) {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed) return
        timelineItems = items.takeLast(ConfidentialProtocolConstants.MAX_HISTORY_ITEMS)
    }

    internal fun seedRoomDevicesForTesting(state: ConfidentialRoomDevicesState?, roomId: String? = null) {
        if (!BuildConfig.DEBUG || !effectiveFeatureGate.isEnabled || isClosed) return
        roomDevices = state
        if (roomId != null) {
            synchronized(lock) {
                activeRoomId = roomId
                activeOwnDeviceId = state?.ownDeviceId
            }
        }
    }

    private fun applyDiscoveryOutcome(outcome: ConfidentialRoomDiscoveryOutcome) {
        if (!BuildConfig.DEBUG) {
            surfaceState = ConfidentialSurfaceState.ReleaseDisabled
            return
        }
        if (latchedQuarantine != null) return
        // Quarantine ALWAYS preempts a previously latched TerminalStop.
        if (outcome is ConfidentialRoomDiscoveryOutcome.Quarantined) {
            quarantine(outcome.reason)
            return
        }
        if (outcome is ConfidentialRoomDiscoveryOutcome.TransientError &&
            outcome.failure == ConfidentialRoomFailure.CHANNEL_MISMATCH
        ) {
            quarantine(ConfidentialQuarantineReason.CHANNEL_MISMATCH)
            return
        }
        if (latchedTerminalStop != null) return
        when (outcome) {
            is ConfidentialRoomDiscoveryOutcome.RelayUnavailable ->
                surfaceState = ConfidentialSurfaceState.RelayUnavailable(outcome.retryAfterSeconds)
            is ConfidentialRoomDiscoveryOutcome.AwaitingKeys ->
                surfaceState = ConfidentialSurfaceState.AwaitingKeys(outcome.ownDeviceId, outcome.roomExists)
            is ConfidentialRoomDiscoveryOutcome.Unsupported ->
                surfaceState = ConfidentialSurfaceState.UnsupportedFeature(outcome.reason)
            is ConfidentialRoomDiscoveryOutcome.TransientError -> {
                applyFailureSurface(outcome.failure)
            }
            is ConfidentialRoomDiscoveryOutcome.Ready -> {
                synchronized(lock) { activeRoomId = outcome.roomId }
                appendTimelineItems(outcome.initialHistory)
                surfaceState = ConfidentialSurfaceState.Ready(
                    verification = outcome.verification,
                    rekeyRequired = outcome.rekeyRequired,
                )
            }
            is ConfidentialRoomDiscoveryOutcome.Quarantined -> Unit
        }
    }

    private fun applySyncOutcome(outcome: ConfidentialSyncOutcome) {
        if (!BuildConfig.DEBUG) {
            surfaceState = ConfidentialSurfaceState.ReleaseDisabled
            return
        }
        if (latchedQuarantine != null) return
        // Quarantine ALWAYS preempts a previously latched TerminalStop.
        if (outcome is ConfidentialSyncOutcome.Quarantined) {
            quarantine(outcome.reason)
            return
        }
        if (outcome is ConfidentialSyncOutcome.TransientError &&
            outcome.failure == ConfidentialRoomFailure.CHANNEL_MISMATCH
        ) {
            quarantine(ConfidentialQuarantineReason.CHANNEL_MISMATCH)
            return
        }
        if (latchedTerminalStop != null) return
        when (outcome) {
            is ConfidentialSyncOutcome.Ready -> {
                appendTimelineItems(outcome.newItems)
                surfaceState = ConfidentialSurfaceState.Ready(
                    verification = outcome.verification,
                    rekeyRequired = outcome.rekeyRequired,
                )
            }
            is ConfidentialSyncOutcome.AwaitingKeys ->
                surfaceState = ConfidentialSurfaceState.AwaitingKeys(outcome.ownDeviceId, outcome.roomExists)
            is ConfidentialSyncOutcome.RelayUnavailable ->
                surfaceState = ConfidentialSurfaceState.RelayUnavailable(outcome.retryAfterSeconds)
            is ConfidentialSyncOutcome.TerminalStop -> {
                latchTerminalStop(outcome.stop)
            }
            is ConfidentialSyncOutcome.Unsupported ->
                surfaceState = ConfidentialSurfaceState.UnsupportedFeature(outcome.reason)
            is ConfidentialSyncOutcome.TransientError -> {
                applyFailureSurface(outcome.failure)
            }
            is ConfidentialSyncOutcome.Quarantined -> Unit
        }
    }

    private fun applyFailureSurface(failure: ConfidentialRoomFailure) {
        when (failure) {
            ConfidentialRoomFailure.RE_ADMISSION_REQUIRED ->
                latchTerminalStop(ConfidentialRoomStop.RE_ADMISSION_REQUIRED)
            ConfidentialRoomFailure.CATCH_UP_REQUIRED ->
                latchTerminalStop(ConfidentialRoomStop.CATCH_UP_REQUIRED)
            ConfidentialRoomFailure.CHANNEL_MISMATCH ->
                quarantine(ConfidentialQuarantineReason.CHANNEL_MISMATCH)
            ConfidentialRoomFailure.FEATURE_DISABLED ->
                surfaceState = if (!BuildConfig.DEBUG) ConfidentialSurfaceState.ReleaseDisabled else ConfidentialSurfaceState.FeatureDisabled
            else ->
                surfaceState = ConfidentialSurfaceState.TransientFailure(failure)
        }
    }

    private fun appendTimelineItems(incoming: List<ConfidentialTimelineItem>) {
        if (incoming.isEmpty()) return
        val byKey = LinkedHashMap<String, ConfidentialTimelineItem>(timelineItems.size + incoming.size)
        for (existing in timelineItems) {
            byKey[existing.key] = existing
        }
        for (item in incoming) {
            // Avoid duplicating an already-acknowledged sequence from an optimistic send.
            val seq = item.sequence
            if (seq != null && byKey.values.any { it.sequence == seq && it.key != item.key }) {
                continue
            }
            byKey[item.key] = item
        }
        val merged = byKey.values.toList()
        timelineItems = if (merged.size > ConfidentialProtocolConstants.MAX_HISTORY_ITEMS) {
            merged.subList(merged.size - ConfidentialProtocolConstants.MAX_HISTORY_ITEMS, merged.size)
        } else {
            merged
        }
    }

    private fun updateItemDelivery(
        localKey: String,
        newState: ConfidentialMessageDeliveryState,
        sequence: Long?,
    ) {
        timelineItems = timelineItems.map { item ->
            if (item.key == localKey) {
                item.copy(
                    key = sequence?.let { "seq:$it" } ?: item.key,
                    sequence = sequence ?: item.sequence,
                    deliveryState = newState,
                )
            } else {
                item
            }
        }
    }

    private fun wipeStagedAttachments() {
        val current = stagedAttachments
        stagedAttachments = emptyList()
        current.forEach { it.wipe() }
    }

    private fun wipeAndUnregisterAttachments(attachments: List<ConfidentialStagedAttachment>) {
        synchronized(lock) {
            for (item in attachments) {
                inFlightAttachments.remove(item)
                item.wipe()
            }
        }
    }

    private fun zeroInFlightBuffersAndAttachments() {
        synchronized(lock) {
            for (buffer in inFlightBuffers) {
                buffer.fill(0)
            }
            inFlightBuffers.clear()
            for (item in inFlightAttachments) {
                item.wipe()
            }
            inFlightAttachments.clear()
        }
    }

    private fun clearVisibleDecryptedState() {
        timelineItems = emptyList()
        composerText = ""
        composerValidationError = null
        attachmentUploadUnavailable = false
        unsupportedNotice = null
        roomDevices = null
        deviceActionError = null
        deviceActionNotice = null
        isDeviceActionBusy = false
        isBusy = false
    }

    private fun wipeDecryptedState(markClosed: Boolean) {
        generation.incrementAndGet()
        if (markClosed) {
            closed = true
        }
        synchronized(lock) {
            activeRoomId = null
            activeOwnDeviceId = null
        }
        zeroInFlightBuffersAndAttachments()
        wipeStagedAttachments()
        if (onMainThread()) {
            // Synchronous main-thread wipe: zero decrypted content survives after return.
            clearVisibleDecryptedState()
        } else {
            runCatching {
                mainExecutor.execute { clearVisibleDecryptedState() }
            }
        }
    }

    private fun canProceedWithSend(): Boolean =
        !isClosed && !accessEnded && latchedQuarantine == null && latchedTerminalStop == null

    private fun isActiveGeneration(capturedGen: Long): Boolean =
        !isClosed && !accessEnded && latchedQuarantine == null && latchedTerminalStop == null && generation.get() == capturedGen

    private fun isTerminalFailure(failure: ConfidentialRoomFailure): Boolean =
        failure == ConfidentialRoomFailure.RE_ADMISSION_REQUIRED ||
            failure == ConfidentialRoomFailure.CATCH_UP_REQUIRED ||
            failure == ConfidentialRoomFailure.CHANNEL_MISMATCH

    private fun isTerminalDiscovery(outcome: ConfidentialRoomDiscoveryOutcome): Boolean = when (outcome) {
        is ConfidentialRoomDiscoveryOutcome.Quarantined -> true
        is ConfidentialRoomDiscoveryOutcome.TransientError -> isTerminalFailure(outcome.failure)
        else -> false
    }

    private fun isTerminalSync(outcome: ConfidentialSyncOutcome): Boolean = when (outcome) {
        is ConfidentialSyncOutcome.TerminalStop,
        is ConfidentialSyncOutcome.Quarantined -> true
        is ConfidentialSyncOutcome.TransientError -> isTerminalFailure(outcome.failure)
        else -> false
    }

    private fun postIfActive(capturedGen: Long, block: () -> Unit) {
        mainExecutor.execute {
            if (isActiveGeneration(capturedGen)) {
                block()
            }
        }
    }

    /**
     * Posts a result to the main thread. Terminal stops and quarantines are ALWAYS latched as long
     * as the controller has not been closed/switched away, even if a concurrent refresh bumped
     * [generation]; non-terminal results are discarded on superseded generations.
     */
    private fun postOutcome(capturedGen: Long, isTerminal: Boolean, block: () -> Unit) {
        mainExecutor.execute {
            if (isTerminal) {
                if (!isClosed && !accessEnded) {
                    block()
                }
            } else if (isActiveGeneration(capturedGen)) {
                block()
            }
        }
    }

    companion object {
        fun createDefault(
            scope: ChannelConversationScope,
            boundary: ConfidentialBoundaryState,
            boundaryTracker: ConfidentialBoundaryTracker,
            fence: SessionFence,
            mainExecutor: Executor,
            workerExecutor: Executor,
            featureGate: ConfidentialRelayFeatureGate = ConfidentialRelayAppFeatureGate.create(),
            unsupportedReason: ConfidentialUnsupportedReason? = null,
        ): ConfidentialConversationController {
            val initialOverride = when {
                !BuildConfig.DEBUG -> ConfidentialSurfaceState.ReleaseDisabled
                boundary is ConfidentialBoundaryState.Quarantined -> ConfidentialSurfaceState.Quarantined(boundary.reason)
                unsupportedReason != null -> ConfidentialSurfaceState.UnsupportedFeature(unsupportedReason)
                !featureGate.isEnabled -> ConfidentialSurfaceState.FeatureDisabled
                else -> ConfidentialSurfaceState.FeatureDisabled
            }
            return ConfidentialConversationController(
                scope = scope,
                boundaryTracker = boundaryTracker,
                featureGate = featureGate,
                driver = null,
                attachmentSealer = null,
                fence = fence,
                mainExecutor = mainExecutor,
                workerExecutor = workerExecutor,
                initialStateOverride = initialOverride,
            )
        }

        fun decodeDeliveredItem(
            delivered: ConfidentialDeliveredMessage,
            ownDeviceId: String,
            savedLocally: Boolean = true,
        ): ConfidentialTimelineItem {
            val payload = delivered.plaintextPayload
            val decoded = try {
                ConfidentialMessageCodec.decode(payload)
            } finally {
                payload.fill(0)
            }
            val isOwn = delivered.senderDeviceId == ownDeviceId
            if (decoded == null) {
                return ConfidentialTimelineItem(
                    key = "seq:${delivered.sequence}",
                    sequence = delivered.sequence,
                    senderDeviceId = delivered.senderDeviceId,
                    isOwn = isOwn,
                    deliveryState = ConfidentialMessageDeliveryState.UNDECRYPTABLE,
                    text = null,
                    attachments = emptyList(),
                )
            }
            return ConfidentialTimelineItem(
                key = "seq:${delivered.sequence}",
                sequence = delivered.sequence,
                senderDeviceId = delivered.senderDeviceId,
                isOwn = isOwn,
                deliveryState = if (savedLocally) {
                    ConfidentialMessageDeliveryState.DELIVERED
                } else {
                    ConfidentialMessageDeliveryState.UNSAVED
                },
                text = decoded.text,
                attachments = decoded.attachments,
            )
        }
    }
}
