package io.kodera.android.session

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import io.kodera.android.R
import io.kodera.android.confidential.ConfidentialConversationController
import io.kodera.android.confidential.ConfidentialConversationScreen
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.client.AttachmentUploadPayload
import io.kodera.android.client.ChannelConversationTransport
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MatrixClientException
import io.kodera.android.client.MatrixDeliveryStatus
import io.kodera.android.client.MatrixRawTimelineEvent
import io.kodera.android.client.MatrixReactionSummary
import io.kodera.android.client.MatrixRoomClient
import io.kodera.android.client.MatrixSyncBatch
import io.kodera.android.client.MatrixTimelineMessage
import io.kodera.android.client.MatrixTimelineReducer
import io.kodera.android.client.SessionFence
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.domain.AttachmentMetadataRef
import io.kodera.android.domain.AttachmentMimeType
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.domain.DirectConversations
import io.kodera.android.domain.DirectSummary
import io.kodera.android.domain.MessageSearchMatcher
import io.kodera.android.domain.MessageSearchResult
import io.kodera.android.domain.ReactionKeyValidator
import io.kodera.android.domain.SearchableMessage
import io.kodera.android.domain.TrustPolicy
import io.kodera.android.domain.UuidV7Identifier
import io.kodera.android.ui.kit.KAvatar
import io.kodera.android.ui.kit.KAvatarSize
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonSize
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KEmptyState
import io.kodera.android.ui.kit.KIcon
import io.kodera.android.ui.kit.KIconButton
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KIconSize
import io.kodera.android.ui.kit.KMentionBadge
import io.kodera.android.ui.kit.KSkeleton
import io.kodera.android.ui.kit.KToast
import io.kodera.android.ui.kit.kFormatBadgeCount
import io.kodera.android.ui.kit.kHitTarget
import io.kodera.android.ui.screens.AttachmentPreviewSheet
import io.kodera.android.ui.screens.AttachmentPreviewState
import io.kodera.android.ui.screens.ConversationDayBucket
import io.kodera.android.ui.screens.ConversationJumpState
import io.kodera.android.ui.screens.ConversationTimelineItem
import io.kodera.android.ui.screens.MessageActionSheet
import io.kodera.android.ui.kit.KTextField
import io.kodera.android.ui.screens.acknowledgedKeys
import io.kodera.android.ui.screens.appendedAcknowledgedCount
import io.kodera.android.ui.screens.buildConversationTimelineItems
import io.kodera.android.ui.screens.formatConversationDateHeader
import io.kodera.android.ui.screens.formatConversationMessageTime
import io.kodera.android.ui.screens.reduceJumpState
import io.kodera.android.ui.theme.KoderaMotion
import io.kodera.android.ui.theme.LocalKoderaElevation
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.LocalKoderaReduceMotion
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.android.ui.theme.nativeElevation
import io.kodera.tokens.KoderaTokens
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.Executor
import kotlin.math.roundToInt

data class ChannelConversationScope(
    val organisationId: String,
    val channelId: String,
    val channelName: String,
    val channelTopic: String,
    val kind: ChannelKind,
    val roomState: ChannelRoomState,
    val isConfidential: Boolean? = null,
    val directRoomId: String? = null,
    val canInvite: Boolean = false,
    val allowLinkPreviews: Boolean = false,
) {
    val isDirectMessage: Boolean get() = directRoomId != null
    val key: String get() = if (directRoomId != null) "$organisationId:dm:$directRoomId" else "$organisationId:$channelId"

    companion object {
        fun fromChannel(
            organisationId: String,
            channel: WorkspaceChannel,
            allowLinkPreviews: Boolean = false,
        ): ChannelConversationScope? {
            if (!TrustPolicy.canonicalNonNilUUID(organisationId) ||
                !TrustPolicy.canonicalNonNilUUID(channel.id) ||
                channel.lifecycle != WorkspaceChannelLifecycle.ACTIVE
            ) {
                return null
            }
            return ChannelConversationScope(
                organisationId = organisationId,
                channelId = channel.id,
                channelName = channel.name,
                channelTopic = channel.topic,
                kind = channel.kind,
                roomState = channel.roomState,
                isConfidential = channel.isConfidential,
                directRoomId = null,
                canInvite = channel.effectiveCanInvite,
                allowLinkPreviews = allowLinkPreviews,
            )
        }

        fun fromDirect(
            organisationId: String,
            summary: DirectSummary,
            allowLinkPreviews: Boolean = false,
        ): ChannelConversationScope? {
            if (!TrustPolicy.canonicalNonNilUUID(organisationId) ||
                !DirectConversations.isMatrixRoomId(summary.roomId)
            ) {
                return null
            }
            return ChannelConversationScope(
                organisationId = organisationId,
                channelId = summary.roomId,
                channelName = summary.name,
                channelTopic = "",
                kind = ChannelKind.TEXT,
                roomState = ChannelRoomState.READY,
                isConfidential = false,
                directRoomId = summary.roomId,
                canInvite = false,
                allowLinkPreviews = allowLinkPreviews,
            )
        }
    }
}

enum class ConversationTimelineState { LOADING, FAILED, EMPTY, UNAVAILABLE, MESSAGES }

/**
 * Session-fenced conversation controller managing a channel's live Matrix timeline,
 * optimistic `UUIDv7` sends with retry, `m.in_reply_to` replies, single-grapheme reactions,
 * and Core-scoped attachments.
 */
class ChannelConversationController internal constructor(
    val scope: ChannelConversationScope,
    private val transport: ChannelConversationTransport? = null,
    ownUserId: String = "@me:kodera.local",
    private val mainExecutor: Executor = Executor { it.run() },
    private val workerExecutor: Executor = Executor { it.run() },
    val fence: SessionFence = SessionFence(),
    initialForeground: Boolean = true,
    private val failedSendStore: FailedSendStore = FailedSendStore(fence),
    private val onAuthenticatedSync: (String, MatrixSyncBatch) -> Unit = { _, _ -> },
    private val onTransportFailure: (MatrixClientException) -> Unit = {},
    private val onSecurityBoundaryChanged: () -> Unit = {},
    private val onMessagesUpdated: (List<MatrixTimelineMessage>) -> Unit = {},
) {
    private val lock = Any()
    private val reducer = MatrixTimelineReducer(transport?.ownUserId ?: ownUserId)
    private var roomId: String? = null
    private var sinceToken: String? = null
    private var requiresFullSync = false
    private var localReactionCounter = 0
    private val _isForeground = MutableStateFlow(initialForeground)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()
    private var syncCycleFence: SessionFence = newChildSyncFence()
    @Volatile private var cleared = false
    private var bootstrapInFlight = false
    private var bootstrapAttempted = false
    private var backgroundedDuringBootstrap = false
    private var syncInFlight = false
    private var signInRetryRequired = false

    val isCleared: Boolean
        get() = cleared || fence.isInvalidated

    val isBootstrapped: Boolean
        get() = synchronized(lock) { roomId != null }

    val hasAttemptedBootstrap: Boolean
        get() = synchronized(lock) { bootstrapAttempted }

    val hasLiveTransport: Boolean
        get() = transport != null

    internal val ownUserId: String
        get() = synchronized(lock) { reducer.ownUserId }

    private fun newChildSyncFence(): SessionFence =
        SessionFence().also { child -> fence.registerCancellation { child.invalidate() } }

    /**
     * Updates foreground activity:
     * - On `false`, immediately invalidates `syncCycleFence` to cancel in-flight periodic `/sync`
     *   calls without aborting an in-flight SSO/room `bootstrap()` (which is bound to `fence`).
     * - On return to `true`, triggers an immediate catch-up `refreshSync()` under the fresh
     *   `syncCycleFence`, or retries a failed first load.
     */
    fun onForegroundChanged(foreground: Boolean) {
        if (_isForeground.value == foreground) return
        _isForeground.value = foreground
        if (!foreground) {
            val (cancelledFence, bootstrapRunning) = synchronized(lock) {
                val previous = syncCycleFence
                syncCycleFence = newChildSyncFence()
                // Keep the worker's ownership until its browser result arrives. A resume
                // must not start another sign-in while this refresh is still pending.
                if (bootstrapInFlight) {
                    backgroundedDuringBootstrap = true
                }
                previous to bootstrapInFlight
            }
            cancelledFence.invalidate()
            if (!bootstrapRunning) {
                isSyncing = false
            }
        } else {
            val shouldCatchUp = synchronized(lock) {
                (roomId != null || bootstrapAttempted) && !bootstrapInFlight && !syncInFlight
            }
            if (shouldCatchUp && !isCleared && transport != null) {
                refreshAutomatically()
            }
        }
    }

    /** The whole loaded timeline; [messages] leaves out what [hiddenSenders] wrote. */
    @Volatile private var loadedMessages: List<MatrixTimelineMessage> = emptyList()
    @Volatile private var hiddenSenders: Set<String> = emptySet()
    private var visibleMessages by mutableStateOf<List<MatrixTimelineMessage>>(emptyList())
    var messages: List<MatrixTimelineMessage>
        get() = visibleMessages
        private set(value) {
            loadedMessages = value
            visibleMessages = value.withoutSenders(hiddenSenders, ownUserId)
        }

    /** Hides the messages of these Matrix users at once, and shows again those of anyone no longer listed. */
    internal fun hideSenders(senders: Set<String>) {
        if (isCleared || senders == hiddenSenders) return
        hiddenSenders = senders
        visibleMessages = loadedMessages.withoutSenders(senders, ownUserId)
        if (activeReplyTarget?.let { it.sender in senders && it.sender != ownUserId } == true) activeReplyTarget = null
    }

    var localSendSequence by mutableIntStateOf(0)
        private set
    var composerText by mutableStateOf("")
        private set
    var activeReplyTarget by mutableStateOf<MatrixTimelineMessage?>(null)
        private set
    var stagedAttachments by mutableStateOf<List<AttachmentUploadPayload>>(emptyList())
        private set
    var attachmentPreviewState by mutableStateOf<AttachmentPreviewState?>(null)
        private set
    @get:StringRes
    var syncStatusRes by mutableStateOf<Int?>(if (transport == null) R.string.conversation_load_error else R.string.conversation_status_connecting)
        private set
    var isSyncing by mutableStateOf(false)
        private set
    private var timelineLoadFailed by mutableStateOf(transport == null)
    private var hasLoadedTimeline by mutableStateOf(false)
    private var refreshFailures by mutableIntStateOf(0)

    /**
     * What the Matrix session exchange last answered, when it decides what the member sees: access ended,
     * messages not available yet, try again in a moment, or "Open messages". Null otherwise.
     */
    var messagesNotice by mutableStateOf<MatrixClientError?>(null)
        private set

    val timelineErrorRes: Int
        get() = noticeRes(messagesNotice) ?: if (syncStatusRes == R.string.conversation_signin_return_failed)
            R.string.conversation_signin_return_failed else R.string.conversation_load_error

    /** The failed timeline's action: "Open messages", Try again, or none once access has ended. */
    @get:StringRes
    val messagesActionRes: Int?
        get() = when (messagesNotice) {
            MatrixClientError.OPEN_MESSAGES_REQUIRED -> R.string.messages_open
            MatrixClientError.ACCESS_ENDED -> null
            else -> R.string.conversation_retry_send
        }

    val hasRefreshFailure: Boolean
        get() = refreshFailures > 0 || signInRetryRequired

    /** Wait after a completed poll; failures back off from 8 seconds to at most one minute. */
    internal val nextRefreshDelayMillis: Long
        get() = (SYNC_POLL_INTERVAL_MS * (1L shl refreshFailures)).coerceAtMost(60_000L)

    val timelineState: ConversationTimelineState
        get() = when {
            !hasLoadedTimeline && timelineLoadFailed -> ConversationTimelineState.FAILED
            messages.isNotEmpty() -> ConversationTimelineState.MESSAGES
            // A lost connection cannot confirm emptiness; the channel status speaks for it.
            hasLoadedTimeline && (hasRefreshFailure || messagesNotice != null) -> ConversationTimelineState.UNAVAILABLE
            hasLoadedTimeline -> ConversationTimelineState.EMPTY
            else -> ConversationTimelineState.LOADING
        }

    private var everObservedConfidential = scope.isConfidential == true

    var isConfidential by mutableStateOf(scope.isConfidential)
        private set

    var isQuarantined by mutableStateOf(false)
        private set

    var plaintextAllowed by mutableStateOf(false)
        private set

    val composerEnabled: Boolean
        get() = timelineState != ConversationTimelineState.FAILED && !isQuarantined

    /**
     * The loaded timeline's status line. An exchange notice (access ended above all) comes before the
     * confidential channel's own notice, so an ended access is never hidden behind it.
     */
    @get:StringRes
    val headerStatusRes: Int?
        get() = if (!hasLoadedTimeline || timelineState == ConversationTimelineState.FAILED) null
            else noticeRes(messagesNotice)
                ?: if (isConfidential != false || isQuarantined) R.string.conversation_status_secure_transport_required else syncStatusRes

    val canRetrySend: Boolean
        get() = !isCleared && _isForeground.value && isConfidential == false && !isQuarantined &&
            (transport == null || plaintextAllowed)

    @get:StringRes
    val failedSendHintRes: Int?
        get() = if (canRetrySend || !_isForeground.value || !hasLoadedTimeline) null else when (headerStatusRes) {
            R.string.conversation_status_refresh_failed -> R.string.conversation_failed_offline_hint
            R.string.conversation_status_secure_transport_required -> R.string.conversation_failed_blocked_hint
            else -> null
        }

    init {
        restoreFailedSends()
        messages = timelineSnapshot()
    }

    private fun restoreFailedSends() {
        val knownTransactions = reducer.messages().mapNotNull { it.transactionId }.toSet()
        for (entry in storedOutbounds()) {
            val message = entry.message
            val transactionId = checkNotNull(message.transactionId)
            if (transactionId in knownTransactions) continue
            reducer.enqueueOptimisticSend(transactionId, entry.body,
                message.replyToEventId, message.attachments, message.originServerTs)
            reducer.markOptimisticFailed(transactionId)
        }
    }

    private fun storedOutbounds() = failedSendStore.entries(scope.organisationId, scope.channelId)

    /** Keep unsent rows at the end, in writing order, including beyond the reducer's history cap. */
    private fun timelineSnapshot(): List<MatrixTimelineMessage> {
        val timeline = reducer.messages()
        for (sent in timeline.filter { it.deliveryStatus == MatrixDeliveryStatus.SENT }) {
            sent.transactionId?.let { failedSendStore.remove(scope.organisationId, scope.channelId, it) }
        }
        val byTransaction = timeline.associateBy { it.transactionId }
        val pending = storedOutbounds().map { entry ->
            byTransaction[entry.message.transactionId] ?: entry.message.copy(deliveryStatus = MatrixDeliveryStatus.FAILED)
        }
        val pendingIds = pending.map { it.transactionId }.toSet()
        return timeline.filter { it.transactionId !in pendingIds } + pending
    }

    val canSend: Boolean
        get() = composerEnabled && canRetrySend &&
            (composerText.trim().isNotEmpty() || stagedAttachments.isNotEmpty())

    fun updateChannelSecurity(confidential: Boolean?) {
        if (isCleared || isConfidential == confidential) return
        if (confidential == true) {
            everObservedConfidential = true
        } else if (everObservedConfidential) {
            isQuarantined = true
        }
        isConfidential = confidential
        if (confidential != false || isQuarantined) onSecurityBoundaryChanged()
        plaintextAllowed = false
        syncStatusRes = R.string.conversation_status_secure_transport_required
        transport?.updateChannelSecurity(scope.organisationId, scope.channelId, confidential)
    }

    internal fun latchQuarantine() {
        if (isCleared) return
        everObservedConfidential = true
        isQuarantined = true
        plaintextAllowed = false
        syncStatusRes = R.string.conversation_status_secure_transport_required
        onSecurityBoundaryChanged()
    }

    fun updateComposerText(value: String) {
        if (!isCleared) composerText = value
    }

    fun selectReplyTarget(message: MatrixTimelineMessage) {
        if (!isCleared && canReplyToConversationMessage(message)) {
            activeReplyTarget = message
        }
    }

    fun clearReplyTarget() {
        activeReplyTarget = null
    }

    fun stageAttachment(payload: AttachmentUploadPayload) {
        if (isConfidential != false || isQuarantined || (transport != null && !plaintextAllowed)) return
        if (!isCleared && stagedAttachments.size < AttachmentMetadataRef.MAX_REFS_PER_MESSAGE) {
            stagedAttachments = stagedAttachments + payload
        }
    }

    /** Reads picked document metadata and bytes off the UI thread, fenced by session/controller lifetime. */
    fun stageAttachmentFromUri(context: Context, uri: Uri) {
        val appContext = context.applicationContext ?: context
        stageAttachmentFromReader {
            readPickedDocument(appContext, uri) { isCleared }
        }
    }

    internal fun stageAttachmentFromReader(reader: () -> AttachmentUploadPayload?) {
        if (isCleared) return
        workerExecutor.execute {
            if (isCleared) return@execute
            val payload = runCatching { reader() }.getOrNull() ?: return@execute
            mainExecutor.execute {
                if (!isCleared) {
                    stageAttachment(payload)
                }
            }
        }
    }

    fun removeStagedAttachment(index: Int) {
        if (!isCleared && index in stagedAttachments.indices) {
            stagedAttachments = stagedAttachments.filterIndexed { i, _ -> i != index }
        }
    }

    private var previewDownloadFence: SessionFence? = null
    private var previewDownloadRegistration: Long? = null
    private val inFlightUploadFences = HashMap<String, Pair<SessionFence, Long?>>()
    private val cancelledUploadTransactions = HashSet<String>()

    /** Resolves and downloads an ordinary attachment with bounded bytes, mandatory SHA-256 verification, and dismiss cancellation (`B5`). */
    fun openAttachmentPreview(ref: AttachmentMetadataRef) {
        if (isCleared || isConfidential != false || isQuarantined) return
        val activeTransport = transport
        if (activeTransport == null) {
            attachmentPreviewState = AttachmentPreviewState.Failed(ref)
            return
        }
        val downloadFence = SessionFence()
        val registration = fence.registerCancellation { downloadFence.invalidate() }
        val previousReg: Long?
        synchronized(lock) {
            previousReg = previewDownloadRegistration
            previewDownloadFence?.invalidate()
            previewDownloadFence = downloadFence
            previewDownloadRegistration = registration
        }
        fence.unregisterCancellation(previousReg)
        attachmentPreviewState = AttachmentPreviewState.Loading(ref)
        workerExecutor.execute {
            if (isCleared || downloadFence.isInvalidated) {
                fence.unregisterCancellation(registration)
                return@execute
            }
            val result = try {
                runCatching {
                    val metadata = activeTransport.resolveAttachmentDownload(scope.organisationId, ref.id)
                    downloadFence.checkActive()
                    if (ref.sizeBytes > 0 && metadata.sizeBytes != ref.sizeBytes) {
                        throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
                    }
                    val bytes = activeTransport.downloadAttachmentBytes(
                        downloadUrl = metadata.downloadUrl,
                        expectedSha256 = metadata.sha256,
                        maxBytes = minOf(AttachmentMetadataRef.MAX_SIZE_BYTES, metadata.sizeBytes),
                        expectedSizeBytes = metadata.sizeBytes,
                        downloadFence = downloadFence,
                    )
                    metadata to bytes
                }
            } finally {
                val regToUnregister = synchronized(lock) {
                    if (previewDownloadFence === downloadFence) {
                        previewDownloadFence = null
                        previewDownloadRegistration.also { previewDownloadRegistration = null }
                    } else {
                        registration
                    }
                }
                fence.unregisterCancellation(regToUnregister)
            }
            mainExecutor.execute {
                if (isCleared || downloadFence.isInvalidated) return@execute
                if (attachmentPreviewState?.attachment?.id != ref.id) return@execute
                attachmentPreviewState = result.fold(
                    onSuccess = { (meta, bytes) -> AttachmentPreviewState.Ready(ref, meta, bytes) },
                    onFailure = { AttachmentPreviewState.Failed(ref) },
                )
            }
        }
    }

    fun retryAttachmentPreview() {
        val current = attachmentPreviewState?.attachment ?: return
        openAttachmentPreview(current)
    }

    fun dismissAttachmentPreview() {
        val reg = synchronized(lock) {
            previewDownloadFence?.invalidate()
            previewDownloadFence = null
            previewDownloadRegistration.also { previewDownloadRegistration = null }
        }
        fence.unregisterCancellation(reg)
        attachmentPreviewState = null
    }

    /**
     * Cancels an in-flight attachment send by invalidating its per-send [SessionFence]
     * (aborting the HTTP PUT and triggering Core pending-ticket `DELETE` cleanup) and
     * removing the unsent optimistic row from the timeline.
     */
    fun cancelInFlightUpload(transactionId: String): Boolean {
        if (isCleared) return false
        val entry = synchronized(lock) {
            val active = inFlightUploadFences.remove(transactionId) ?: return false
            cancelledUploadTransactions.add(transactionId)
            active
        }
        entry.first.invalidate()
        fence.unregisterCancellation(entry.second)
        failedSendStore.remove(scope.organisationId, scope.channelId, transactionId)
        messages = synchronized(lock) {
            reducer.removeCancelledOptimisticSend(transactionId)
            timelineSnapshot()
        }
        return true
    }

    /** Client-side search over loaded messages (`B7`), strictly local-only. */
    fun searchLoadedMessages(query: String): MessageSearchResult<MatrixTimelineMessage> =
        MessageSearchMatcher.searchMessages(messages, query) { msg ->
            SearchableMessage(
                key = msg.key,
                eventId = msg.eventId,
                senderDisplayName = msg.senderDisplayName,
                body = msg.body,
                attachmentFilenames = msg.attachments.map { it.filename },
                originServerTs = msg.originServerTs,
                isRedacted = msg.isRedacted,
            )
        }

    fun bootstrap() = bootstrap(asMember = false)

    /**
     * The member's own "Open messages" or Try again: the only path on which the exchange's interactive
     * fallback may open. Automatic polls and the return to the foreground never come through here.
     */
    fun retryByMember() = refreshSync(asMember = true)

    private fun <T> transportCall(transport: ChannelConversationTransport, asMember: Boolean, block: () -> T): T =
        if (asMember) transport.asMemberAction(block) else block()

    private fun noteFailure(failure: Throwable?) {
        messagesNotice = (failure as? MatrixClientException)?.reason?.takeIf { it in EXCHANGE_NOTICES }
    }

    private fun bootstrap(asMember: Boolean) {
        if (isCleared || !_isForeground.value) return
        val activeTransport = transport
        if (activeTransport == null) {
            timelineLoadFailed = true
            syncStatusRes = R.string.conversation_load_error
            return
        }
        synchronized(lock) {
            if (roomId != null || bootstrapInFlight) return
            bootstrapInFlight = true
            bootstrapAttempted = true
            backgroundedDuringBootstrap = false
        }
        timelineLoadFailed = false
        isSyncing = true
        syncStatusRes = R.string.conversation_status_connecting
        workerExecutor.execute {
            if (isCleared) {
                synchronized(lock) { bootstrapInFlight = false }
                return@execute
            }
            val result = runCatching {
                transportCall(activeTransport, asMember) {
                    val directRoom = scope.directRoomId
                    if (directRoom != null) {
                        activeTransport.bootstrapDirectRoom(scope.organisationId, directRoom, null)
                    } else {
                        activeTransport.bootstrapRoom(scope.organisationId, scope.channelId, null)
                    }
                }
            }
            mainExecutor.execute {
                val (wasCleared, shouldCatchUpAfterSso) = synchronized(lock) {
                    bootstrapInFlight = false
                    val bg = backgroundedDuringBootstrap
                    backgroundedDuringBootstrap = false
                    isCleared to (bg && _isForeground.value)
                }
                if (wasCleared) return@execute
                isSyncing = false
                noteFailure(result.exceptionOrNull())
                result.onSuccess { boot ->
                    onAuthenticatedSync(boot.roomId, boot.initialBatch)
                    if (isCleared || fence.isInvalidated) return@execute
                    val snapshot = synchronized(lock) {
                        reducer.clear()
                        reducer.updateOwnUserId(activeTransport.ownUserId)
                        roomId = boot.roomId
                        sinceToken = boot.initialBatch.nextBatch
                        val delta = boot.initialBatch.roomDeltas[boot.roomId]
                        if (delta != null) {
                            reducer.applySyncDelta(delta)
                        } else {
                            boot.initialBatch.roomEvents[boot.roomId]?.let(reducer::applyEvents)
                        }
                        restoreFailedSends()
                        timelineSnapshot()
                    }
                    messages = snapshot
                    hasLoadedTimeline = true
                    timelineLoadFailed = false
                    refreshFailures = 0
                    plaintextAllowed = isConfidential == false && !isQuarantined && boot.initialBatch.plaintextAllowedRooms.contains(boot.roomId)
                    syncStatusRes = if (plaintextAllowed) null else R.string.conversation_status_secure_transport_required
                    onMessagesUpdated(snapshot)
                    if (shouldCatchUpAfterSso) {
                        refreshAutomatically()
                    }
                }.onFailure { failure ->
                    if (failure is MatrixClientException) onTransportFailure(failure)
                    timelineLoadFailed = true
                    signInRetryRequired = (failure as? MatrixClientException)?.reason == MatrixClientError.SSO_CALLBACK_UNAVAILABLE
                    syncStatusRes = if (signInRetryRequired)
                        R.string.conversation_signin_return_failed else R.string.conversation_load_error
                }
            }
        }
    }

    /**
     * Missing browser returns require an explicit Retry, rather than reopening sign-in on each poll. So do
     * "Open messages" and an ended access: a poll never sends the exchange another token for them.
     */
    fun refreshAutomatically() {
        if (!signInRetryRequired && messagesNotice != MatrixClientError.OPEN_MESSAGES_REQUIRED &&
            messagesNotice != MatrixClientError.ACCESS_ENDED) refreshSync()
    }

    fun refreshSync() = refreshSync(asMember = false)

    private fun refreshSync(asMember: Boolean) {
        if (isCleared || !_isForeground.value) return
        val activeTransport = transport
        if (activeTransport == null) {
            timelineLoadFailed = true
            syncStatusRes = R.string.conversation_load_error
            return
        }
        val (currentRoom, currentSince, cycleFence) = synchronized(lock) {
            if (bootstrapInFlight) return
            if (roomId == null) Triple(null, null, syncCycleFence)
            else if (syncInFlight) return
            else {
                syncInFlight = true
                Triple(roomId, if (requiresFullSync) null else sinceToken, syncCycleFence)
            }
        }
        signInRetryRequired = false
        if (currentRoom == null) {
            bootstrap(asMember)
            return
        }
        timelineLoadFailed = false
        isSyncing = true
        workerExecutor.execute {
            if (isCleared || cycleFence.isInvalidated || !_isForeground.value) {
                mainExecutor.execute {
                    synchronized(lock) { syncInFlight = false }
                    if (!isCleared && _isForeground.value) refreshAutomatically()
                }
                return@execute
            }
            val result = runCatching {
                val batch = transportCall(activeTransport, asMember) { activeTransport.syncRoom(currentRoom, currentSince, cycleFence) }
                val encryptedInBatch = currentRoom in batch.encryptedRooms ||
                    currentRoom in batch.roomEncryptionAlgorithms
                // Deliver authority and answer events before optional backfill can block.
                mainExecutor.execute {
                    if (!isCleared && !cycleFence.isInvalidated) onAuthenticatedSync(currentRoom, batch)
                }
                if (encryptedInBatch || isConfidential != false || isQuarantined) {
                    return@runCatching Triple(batch, emptyList<MatrixRawTimelineEvent>(), encryptedInBatch)
                }
                val delta = batch.roomDeltas[currentRoom]
                val prevBatch = delta?.prevBatch
                val backfilled: List<MatrixRawTimelineEvent> =
                    if (delta != null && delta.limited && !prevBatch.isNullOrEmpty() && !isCleared && !cycleFence.isInvalidated) {
                        runCatching {
                            activeTransport.backfillRoomMessages(
                                currentRoom,
                                prevBatch,
                                MatrixRoomClient.SYNC_TIMELINE_LIMIT,
                                cycleFence,
                            )
                        }.onFailure { failure ->
                            mainExecutor.execute {
                                if (!isCleared && !cycleFence.isInvalidated && failure is MatrixClientException) onTransportFailure(failure)
                            }
                        }.getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                Triple(batch, backfilled, false)
            }
            mainExecutor.execute {
                val stillCurrentCycle = synchronized(lock) {
                    syncInFlight = false
                    syncCycleFence === cycleFence
                }
                if (isCleared) return@execute
                val failure = result.exceptionOrNull()
                // A missing browser return belongs to the conversation's session, even
                // when the Custom Tab invalidated the foreground-only sync cycle.
                if ((failure as? MatrixClientException)?.reason == MatrixClientError.SSO_CALLBACK_UNAVAILABLE) {
                    onTransportFailure(failure)
                    signInRetryRequired = true
                    isSyncing = false
                    plaintextAllowed = false
                    requiresFullSync = true
                    timelineLoadFailed = !hasLoadedTimeline
                    refreshFailures = (refreshFailures + 1).coerceAtMost(4)
                    syncStatusRes = R.string.conversation_signin_return_failed
                    return@execute
                }
                if (!stillCurrentCycle || cycleFence.isInvalidated || !_isForeground.value) {
                    if (_isForeground.value) refreshAutomatically()
                    return@execute
                }
                isSyncing = false
                noteFailure(failure)
                result.onSuccess { (batch, backfilled, encryptedInBatch) ->
                    if (isCleared || fence.isInvalidated || cycleFence.isInvalidated) {
                        return@execute
                    }
                    if (encryptedInBatch || isConfidential != false || isQuarantined) {
                        plaintextAllowed = false
                        syncStatusRes = R.string.conversation_status_secure_transport_required
                        return@execute
                    }
                    val snapshot = synchronized(lock) {
                        reducer.updateOwnUserId(activeTransport.ownUserId)
                        requiresFullSync = false
                        sinceToken = batch.nextBatch
                        val delta = batch.roomDeltas[currentRoom]
                        if (delta != null) {
                            reducer.applySyncDelta(delta, backfilled)
                        } else {
                            batch.roomEvents[currentRoom]?.let(reducer::applyEvents)
                        }
                        timelineSnapshot()
                    }
                    messages = snapshot
                    hasLoadedTimeline = true
                    timelineLoadFailed = false
                    refreshFailures = 0
                    plaintextAllowed = isConfidential == false && !isQuarantined && batch.plaintextAllowedRooms.contains(currentRoom)
                    syncStatusRes = if (plaintextAllowed) null else R.string.conversation_status_secure_transport_required
                    onMessagesUpdated(snapshot)
                }.onFailure { failure ->
                    if (failure is MatrixClientException) onTransportFailure(failure)
                    plaintextAllowed = false
                    requiresFullSync = true
                    timelineLoadFailed = !hasLoadedTimeline
                    refreshFailures = (refreshFailures + 1).coerceAtMost(4)
                    // Keep the same status through subsequent attempts so the header and its
                    // polite announcement do not flicker while the last loaded messages remain.
                    syncStatusRes = noticeRes(messagesNotice) ?: R.string.conversation_status_refresh_failed
                }
            }
        }
    }

    fun sendComposerMessage() {
        if (isCleared || !canSend) return
        val txnId = UuidV7Identifier.mint().toString()
        val outgoingBody = composerText
        val replyEventId = activeReplyTarget?.eventId
        val outgoingAttachments = stagedAttachments

        composerText = ""
        activeReplyTarget = null
        stagedAttachments = emptyList()

        val optimisticRefs = outgoingAttachments.mapNotNull { item ->
            runCatching {
                AttachmentMetadataRef.create(
                    id = UuidV7Identifier.mint().toString(),
                    filename = item.filename,
                    contentType = item.contentType,
                    sizeBytes = item.sizeBytes,
                )
            }.getOrNull()
        }

        val optimisticSnapshot = synchronized(lock) {
            val message = reducer.enqueueOptimisticSend(
                transactionId = txnId,
                body = outgoingBody,
                replyToEventId = replyEventId,
                attachments = optimisticRefs,
                nowMs = System.currentTimeMillis(),
            )
            failedSendStore.put(scope.organisationId, scope.channelId,
                FailedSendStore.Entry(message, outgoingBody, outgoingAttachments, emptyList()))
            timelineSnapshot()
        }
        messages = optimisticSnapshot
        localSendSequence++

        dispatchOutbound(
            transactionId = txnId,
            body = outgoingBody,
            replyToEventId = replyEventId,
            stagedPayloads = outgoingAttachments,
            uploadedRefs = emptyList(),
        )
    }

    fun retryFailedMessage(transactionId: String) {
        if (!canRetrySend) return
        val failed = synchronized(lock) {
            if (messages.none { it.transactionId == transactionId && it.deliveryStatus == MatrixDeliveryStatus.FAILED }) return
            val f = storedOutbounds().firstOrNull { it.message.transactionId == transactionId } ?: return
            // Reinsert at the tail after history received while this row was failed.
            // Enqueue also restores a row evicted by the bounded history reducer.
            reducer.removeFailedOptimisticSend(transactionId)
            reducer.enqueueOptimisticSend(transactionId, f.body, f.message.replyToEventId,
                f.message.attachments, f.message.originServerTs)
            reducer.markOptimisticRetrying(transactionId)
            f
        }
        messages = synchronized(lock) { timelineSnapshot() }
        localSendSequence++
        dispatchOutbound(
            transactionId = transactionId,
            body = failed.body,
            replyToEventId = failed.message.replyToEventId,
            stagedPayloads = failed.stagedPayloads,
            uploadedRefs = failed.uploadedRefs,
        )
    }

    fun deleteFailedMessage(transactionId: String): Boolean {
        if (isCleared || messages.none { it.transactionId == transactionId && it.deliveryStatus == MatrixDeliveryStatus.FAILED }) return false
        failedSendStore.remove(scope.organisationId, scope.channelId, transactionId)
        messages = synchronized(lock) {
            reducer.removeFailedOptimisticSend(transactionId)
            timelineSnapshot()
        }
        return true
    }

    fun toggleReaction(message: MatrixTimelineMessage, emojiKey: String) {
        if (isConfidential != false || isQuarantined || (transport != null && !plaintextAllowed)) return
        if (isCleared || !canReact(message) || !ReactionKeyValidator.isValid(emojiKey)) return
        val liveTargetEventId = message.eventId ?: return
        val existing: MatrixReactionSummary? = message.reactions.firstOrNull { it.key == emojiKey }
        val existingOwnReactionId = existing?.myReactionEventId
        val activeTransport = transport
        val currentRoom = synchronized(lock) { roomId }

        if (activeTransport != null && currentRoom != null) {
            val txnId = UuidV7Identifier.mint().toString()
            workerExecutor.execute {
                if (isCleared) return@execute
                val result = runCatching {
                    if (existing != null && existing.isSelectedByMe && existingOwnReactionId != null) {
                        val redactId = activeTransport.redactEvent(currentRoom, txnId, existingOwnReactionId)
                        MatrixRawTimelineEvent(
                            type = "m.room.redaction",
                            eventId = redactId,
                            sender = activeTransport.ownUserId,
                            originServerTs = System.currentTimeMillis(),
                            redactsEventId = existingOwnReactionId,
                        )
                    } else {
                        val reactId = activeTransport.sendReaction(currentRoom, txnId, liveTargetEventId, emojiKey)
                        MatrixRawTimelineEvent(
                            type = "m.reaction",
                            eventId = reactId,
                            sender = activeTransport.ownUserId,
                            originServerTs = System.currentTimeMillis(),
                            relationType = "m.annotation",
                            relatesToEventId = liveTargetEventId,
                            reactionKey = emojiKey,
                        )
                    }
                }
                mainExecutor.execute {
                    if (isCleared) return@execute
                    result.onSuccess { syntheticEvent ->
                        messages = synchronized(lock) {
                            reducer.updateOwnUserId(activeTransport.ownUserId)
                            reducer.applyEvents(listOf(syntheticEvent))
                            timelineSnapshot()
                        }
                    }.onFailure { failure ->
                        if (failure is MatrixClientException) onTransportFailure(failure)
                        if ((failure as? MatrixClientException)?.reason == MatrixClientError.SSO_CALLBACK_UNAVAILABLE) {
                            signInRetryRequired = true
                            syncStatusRes = R.string.conversation_signin_return_failed
                        }
                    }
                }
            }
            return
        }

        // Local reaction state on an already-delivered message when operating without live Matrix transport.
        messages = synchronized(lock) {
            localReactionCounter += 1
            if (existing != null && existing.isSelectedByMe && existingOwnReactionId != null) {
                reducer.applyEvents(
                    listOf(
                        MatrixRawTimelineEvent(
                            type = "m.room.redaction",
                            eventId = "\$localRedact_$localReactionCounter",
                            sender = reducer.ownUserId,
                            originServerTs = System.currentTimeMillis(),
                            redactsEventId = existingOwnReactionId,
                        )
                    )
                )
            } else {
                reducer.applyEvents(
                    listOf(
                        MatrixRawTimelineEvent(
                            type = "m.reaction",
                            eventId = "\$localReact_$localReactionCounter",
                            sender = reducer.ownUserId,
                            originServerTs = System.currentTimeMillis(),
                            relationType = "m.annotation",
                            relatesToEventId = liveTargetEventId,
                            reactionKey = emojiKey,
                        )
                    )
                )
            }
            timelineSnapshot()
        }
    }

    fun clear() {
        cleared = true
        fence.invalidate()
        val regsToUnregister = ArrayList<Long?>()
        synchronized(lock) {
            previewDownloadFence?.invalidate()
            previewDownloadFence = null
            regsToUnregister += previewDownloadRegistration
            previewDownloadRegistration = null
            for ((uploadFence, reg) in inFlightUploadFences.values) {
                uploadFence.invalidate()
                regsToUnregister += reg
            }
            inFlightUploadFences.clear()
            cancelledUploadTransactions.clear()
            bootstrapInFlight = false
            backgroundedDuringBootstrap = false
            syncInFlight = false
            reducer.clear()
            roomId = null
            sinceToken = null
        }
        regsToUnregister.forEach(fence::unregisterCancellation)
        isSyncing = false
        messages = emptyList()
        composerText = ""
        activeReplyTarget = null
        stagedAttachments = emptyList()
        attachmentPreviewState = null
    }

    private fun dispatchOutbound(
        transactionId: String,
        body: String,
        replyToEventId: String?,
        stagedPayloads: List<AttachmentUploadPayload>,
        uploadedRefs: List<AttachmentMetadataRef>,
    ) {
        if (isConfidential != false || isQuarantined || (transport != null && !plaintextAllowed)) return
        val activeTransport = transport
        val currentRoom = synchronized(lock) { roomId }
        if (activeTransport == null || currentRoom == null || isCleared) {
            if (isCleared) return
            val snapshot = synchronized(lock) {
                reducer.markOptimisticFailed(transactionId)
                timelineSnapshot()
            }
            messages = snapshot
            return
        }

        val uploadFence = SessionFence()
        val uploadReg = fence.registerCancellation { uploadFence.invalidate() }
        synchronized(lock) {
            cancelledUploadTransactions.remove(transactionId)
            inFlightUploadFences.put(transactionId, uploadFence to uploadReg)?.let { (oldFence, oldReg) ->
                oldFence.invalidate()
                fence.unregisterCancellation(oldReg)
            }
        }

        workerExecutor.execute {
            if (isCleared || uploadFence.isInvalidated) {
                val reg = synchronized(lock) {
                    if (inFlightUploadFences[transactionId]?.first === uploadFence) {
                        inFlightUploadFences.remove(transactionId)?.second
                    } else {
                        uploadReg
                    }
                }
                fence.unregisterCancellation(reg)
                return@execute
            }
            val completedRefs = ArrayList(uploadedRefs)
            val remaining = ArrayList(stagedPayloads)
            val result = try {
                runCatching {
                    while (remaining.isNotEmpty()) {
                        fence.checkActive()
                        uploadFence.checkActive()
                        val next = remaining[0]
                        val uploaded = if (scope.directRoomId != null) {
                            activeTransport.uploadRoomAttachment(scope.organisationId, currentRoom, next, uploadFence)
                        } else {
                            activeTransport.uploadAttachment(scope.organisationId, scope.channelId, next, uploadFence)
                        }
                        completedRefs.add(uploaded)
                        remaining.removeAt(0)
                    }
                    // Atomically close upload-cancellation eligibility BEFORE calling Matrix sendMessage(),
                    // preventing cancelInFlightUpload() from removing an optimistic row while sendMessage() delivers it.
                    val regBeforeSend = synchronized(lock) {
                        if (transactionId in cancelledUploadTransactions) {
                            uploadFence.invalidate()
                        }
                        uploadFence.checkActive()
                        if (inFlightUploadFences[transactionId]?.first === uploadFence) {
                            inFlightUploadFences.remove(transactionId)?.second
                        } else {
                            null
                        }
                    }
                    fence.unregisterCancellation(regBeforeSend)
                    fence.checkActive()
                    activeTransport.sendMessage(
                        roomId = currentRoom,
                        transactionId = transactionId,
                        body = body,
                        replyToEventId = replyToEventId,
                        attachments = completedRefs,
                    )
                }
            } finally {
                val reg = synchronized(lock) {
                    if (inFlightUploadFences[transactionId]?.first === uploadFence) {
                        inFlightUploadFences.remove(transactionId)?.second
                    } else {
                        uploadReg
                    }
                }
                fence.unregisterCancellation(reg)
            }
            mainExecutor.execute {
                val wasCancelledByUser = synchronized(lock) { cancelledUploadTransactions.remove(transactionId) }
                if (wasCancelledByUser) {
                    failedSendStore.remove(scope.organisationId, scope.channelId, transactionId)
                    if (!isCleared) {
                        messages = synchronized(lock) {
                            reducer.removeCancelledOptimisticSend(transactionId)
                            timelineSnapshot()
                        }
                    }
                    return@execute
                }
                // A confirmed success resolves this transaction even after the view detached.
                result.onSuccess {
                    failedSendStore.remove(scope.organisationId, scope.channelId, transactionId)
                }
                // Detached view updates and failures cannot overwrite a reopened retry.
                if (isCleared) return@execute
                result.onSuccess { eventId ->
                    messages = synchronized(lock) {
                        reducer.updateOwnUserId(activeTransport.ownUserId)
                        reducer.acknowledgeOptimisticSend(transactionId, eventId)
                        timelineSnapshot()
                    }
                }.onFailure { failure ->
                    if (failure is MatrixClientException) onTransportFailure(failure)
                    if ((failure as? MatrixClientException)?.reason == MatrixClientError.SSO_CALLBACK_UNAVAILABLE) {
                        signInRetryRequired = true
                        syncStatusRes = R.string.conversation_signin_return_failed
                    }
                    messages = synchronized(lock) {
                        storedOutbounds().firstOrNull { it.message.transactionId == transactionId }?.let { previous ->
                            failedSendStore.put(scope.organisationId, scope.channelId,
                                FailedSendStore.Entry(previous.message, body, remaining.toList(), completedRefs.toList()))
                        }
                        reducer.markOptimisticFailed(transactionId)
                        timelineSnapshot()
                    }
                }
            }
        }
    }

    companion object {
        const val SYNC_POLL_INTERVAL_MS: Long = 4_000L

        /** Reactions are permitted only on unredacted messages acknowledged by the homeserver. */
        /** The exchange's answers the member is told about in their own words. */
        internal val EXCHANGE_NOTICES = setOf(MatrixClientError.ACCESS_ENDED, MatrixClientError.MESSAGES_UNAVAILABLE,
            MatrixClientError.OPEN_MESSAGES_REQUIRED, MatrixClientError.TRY_LATER, MatrixClientError.SIGN_OUT_FINISHING)

        @StringRes
        internal fun noticeRes(notice: MatrixClientError?): Int? = when (notice) {
            MatrixClientError.SIGN_OUT_FINISHING -> R.string.sign_out_finishing
            MatrixClientError.ACCESS_ENDED -> R.string.messages_access_ended
            MatrixClientError.MESSAGES_UNAVAILABLE -> R.string.messages_not_available
            MatrixClientError.TRY_LATER -> R.string.messages_try_again_later
            else -> null
        }

        fun canReact(message: MatrixTimelineMessage): Boolean =
            !message.isRedacted &&
                message.deliveryStatus == MatrixDeliveryStatus.SENT &&
                message.eventId != null

        fun shareableText(message: MatrixTimelineMessage, channelName: String): String {
            if (message.isRedacted) return "#$channelName"
            val attachmentSummary = AttachmentMetadataRef.fallbackBody(message.attachments)
            return when {
                message.body.isNotEmpty() && attachmentSummary.isNotEmpty() ->
                    "#$channelName — ${message.senderDisplayName}: ${message.body}\n$attachmentSummary"
                message.body.isNotEmpty() ->
                    "#$channelName — ${message.senderDisplayName}: ${message.body}"
                else ->
                    "#$channelName — ${message.senderDisplayName}: $attachmentSummary"
            }
        }
    }
}

internal fun canReplyToConversationMessage(message: MatrixTimelineMessage): Boolean =
    !message.isRedacted && message.deliveryStatus == MatrixDeliveryStatus.SENT && message.eventId != null

@Composable
private fun rememberConversationClock(isForeground: Boolean): ZonedDateTime {
    val context = LocalContext.current
    var clock by remember { mutableStateOf(ZonedDateTime.now()) }
    var clockChange by remember { mutableIntStateOf(0) }
    DisposableEffect(context, isForeground) {
        if (!isForeground) return@DisposableEffect onDispose {}
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { clockChange++ }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        onDispose { context.unregisterReceiver(receiver) }
    }
    LaunchedEffect(isForeground, clockChange) {
        if (!isForeground) return@LaunchedEffect
        while (true) {
            val now = ZonedDateTime.now()
            clock = now
            val midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
            delay(Duration.between(now, midnight).toMillis().coerceAtLeast(1L))
        }
    }
    return clock
}

/**
 * Interactive *Dark Precision* Jetpack Compose channel conversation screen (`LazyColumn` with stable keys,
 * multiline composer, `OpenDocument` attachments, haptic swipe-to-reply, `>= 48dp` emoji reaction pills,
 * and native `ACTION_SEND` chooser via `StartActivityForResult`).
 */
@Composable
fun ChannelConversationScreen(
    controller: ChannelConversationController,
    onBack: () -> Unit,
    confidentialController: ConfidentialConversationController? = null,
    focusEventId: String? = null,
    canInvite: Boolean = controller.scope.canInvite,
    onInvite: (() -> Unit)? = null,
) {
    if (confidentialController != null) {
        ConfidentialConversationScreen(
            controller = confidentialController,
            onBack = onBack,
            accessEnded = controller.messagesNotice == MatrixClientError.ACCESS_ENDED,
        )
        return
    }
    if (controller.isConfidential != false || controller.isQuarantined) {
        ConfidentialFallbackSurface(controller = controller, onBack = onBack)
        return
    }
    val palette = LocalKoderaPalette.current
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val reduceMotion = LocalKoderaReduceMotion.current
    val listState = rememberLazyListState()
    val shareTitle = stringResource(R.string.conversation_share_action)
    val isForeground by controller.isForeground.collectAsState()
    val clock = rememberConversationClock(isForeground)
    val currentEpochDay = clock.toLocalDate().toEpochDay()
    val currentZoneId = clock.zone
    val messages = controller.messages
    val timelineItems = remember(messages, currentEpochDay, currentZoneId) {
        buildConversationTimelineItems(messages, clock.toInstant().toEpochMilli(), currentZoneId)
    }

    val shareLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { }

    val documentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            controller.stageAttachmentFromUri(context, uri)
        }
    }

    val canRetrySend = isForeground && controller.canRetrySend
    val canWriteInChannel = canRetrySend && controller.isBootstrapped &&
        controller.messagesNotice == null && !controller.hasRefreshFailure
    val canStageAttachment = canWriteInChannel && controller.composerEnabled &&
        controller.stagedAttachments.size < AttachmentMetadataRef.MAX_REFS_PER_MESSAGE
    LaunchedEffect(controller, isForeground) {
        if (!isForeground || controller.isCleared || !controller.hasLiveTransport) return@LaunchedEffect
        if (!controller.isBootstrapped) {
            if (!controller.hasAttemptedBootstrap) {
                controller.bootstrap()
            }
        } else {
            controller.refreshAutomatically()
        }
        while (isForeground && !controller.isCleared && controller.hasLiveTransport) {
            snapshotFlow { controller.isSyncing }.first { !it }
            delay(controller.nextRefreshDelayMillis)
            if (isForeground && !controller.isCleared && controller.hasLiveTransport && controller.isBootstrapped) {
                controller.refreshAutomatically()
            }
        }
    }

    val scopeKey = controller.scope.key
    val acknowledged = remember(messages) { acknowledgedKeys(messages) }
    var jumpState by rememberSaveable(scopeKey, stateSaver = ConversationJumpState.Saver) {
        mutableStateOf(ConversationJumpState())
    }
    var lastObservedTailKey by rememberSaveable(scopeKey) { mutableStateOf<String?>(null) }
    var hasPositionedInitially by rememberSaveable(scopeKey) { mutableStateOf(false) }
    var lastHandledLocalSendSequence by rememberSaveable(scopeKey) { mutableIntStateOf(controller.localSendSequence) }
    var jumpRequest by remember(scopeKey) { mutableIntStateOf(0) }
    var lastHandledJumpRequest by remember(scopeKey) { mutableIntStateOf(0) }
    val timelineState = controller.timelineState
    val sentinelIndex = timelineItems.size + if (timelineState == ConversationTimelineState.FAILED) 1 else 0

    LaunchedEffect(controller, messages, timelineState, sentinelIndex, jumpRequest, controller.localSendSequence) {
        if (messages.isEmpty()) {
            if (timelineState == ConversationTimelineState.EMPTY || timelineState == ConversationTimelineState.UNAVAILABLE) {
                lastObservedTailKey = null
                jumpState = ConversationJumpState()
                hasPositionedInitially = false
            }
            return@LaunchedEffect
        }
        val appended = appendedAcknowledgedCount(lastObservedTailKey, acknowledged)
        lastObservedTailKey = acknowledged.lastOrNull()
        val isLocalSend = controller.localSendSequence > lastHandledLocalSendSequence
        lastHandledLocalSendSequence = controller.localSendSequence
        val isJumpRequested = jumpRequest != lastHandledJumpRequest
        lastHandledJumpRequest = jumpRequest
        jumpState = when {
            isLocalSend || !hasPositionedInitially -> ConversationJumpState()
            isJumpRequested -> reduceJumpState(jumpState, false, appended, false)
            else -> reduceJumpState(jumpState, jumpState.isAtBottom, appended, false)
        }
        if (jumpState.isAtBottom || isJumpRequested) {
            // A manual drag can cancel the animation; keep unread count until viewport reaches bottom.
            coroutineScope {
                launch {
                    if (reduceMotion) listState.scrollToItem(sentinelIndex) else listState.animateScrollToItem(sentinelIndex)
                }.join()
            }
        }
        hasPositionedInitially = true
        snapshotFlow {
            // Wait for this timeline's layout before changing the saved reading position.
            if (controller.messages === messages && listState.layoutInfo.totalItemsCount == sentinelIndex + 1) {
                !listState.canScrollForward
            } else null
        }.collect { atBottom ->
            if (atBottom != null) jumpState = reduceJumpState(jumpState, atBottom, 0, false)
        }
    }

    var actionMessageKey by rememberSaveable(scopeKey) { mutableStateOf<String?>(null) }
    var searchOpen by rememberSaveable(scopeKey) { mutableStateOf(false) }
    var searchQuery by rememberSaveable(scopeKey) { mutableStateOf("") }
    var highlightedEventId by remember(scopeKey) { mutableStateOf<String?>(focusEventId) }
    val searchResult = remember(messages, searchQuery, searchOpen) {
        if (searchOpen) controller.searchLoadedMessages(searchQuery) else MessageSearchResult(emptyList(), false)
    }
    LaunchedEffect(highlightedEventId, timelineItems) {
        val targetId = highlightedEventId ?: return@LaunchedEffect
        val idx = timelineItems.indexOfFirst { item ->
            item is ConversationTimelineItem.Message && item.message.eventId == targetId
        }
        if (idx >= 0) {
            if (reduceMotion) listState.scrollToItem(idx) else listState.animateScrollToItem(idx)
            delay(2_500L)
            if (highlightedEventId == targetId) highlightedEventId = null
        }
    }
    controller.attachmentPreviewState?.let { previewState ->
        AttachmentPreviewSheet(
            state = previewState,
            onRetry = controller::retryAttachmentPreview,
            onDismiss = controller::dismissAttachmentPreview,
        )
    }
    var showCopied by remember(controller) { mutableStateOf(false) }
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(showCopied) {
        if (showCopied) {
            delay(accessibility?.calculateRecommendedTimeoutMillis(3_000L, containsText = true) ?: 3_000L)
            showCopied = false
        }
    }
    val actionMessage = actionMessageKey?.let { key ->
        controller.messages.find { it.key == key && !it.isRedacted && it.deliveryStatus != MatrixDeliveryStatus.FAILED }
    }
    LaunchedEffect(actionMessageKey, actionMessage == null, controller.timelineState) {
        if (actionMessageKey != null && actionMessage == null && controller.timelineState != ConversationTimelineState.LOADING) {
            actionMessageKey = null
        }
    }
    if (actionMessage != null) {
        fun copyMessageText() {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(actionMessage.senderDisplayName, actionMessage.body))
            showCopied = true
        }

        fun replyToMessage() {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            controller.selectReplyTarget(actionMessage)
        }

        MessageActionSheet(
            message = actionMessage,
            canReact = canWriteInChannel && ChannelConversationController.canReact(actionMessage),
            onSelectEmoji = { emoji ->
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                controller.toggleReaction(actionMessage, emoji)
            },
            onReply = if (canReplyToConversationMessage(actionMessage)) ::replyToMessage else null,
            onCopyText = if (actionMessage.body.isNotEmpty()) ::copyMessageText else null,
            onShare = {
                val text = ChannelConversationController.shareableText(actionMessage, controller.scope.channelName)
                val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                shareLauncher.launch(Intent.createChooser(intent, shareTitle))
            },
            onDismiss = { actionMessageKey = null },
        )
    }

    Surface(modifier = Modifier.fillMaxSize(), color = palette.page, contentColor = palette.ink) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            ConversationTopBar(
                controller = controller,
                onBack = onBack,
                searchOpen = searchOpen,
                onToggleSearch = {
                    searchOpen = !searchOpen
                    if (!searchOpen) searchQuery = ""
                },
                onInvite = onInvite?.takeIf { !controller.scope.isDirectMessage && canInvite },
            )
            if (searchOpen) {
                ConversationSearchPanel(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    result = searchResult,
                    onSelectResult = { target ->
                        highlightedEventId = target.eventId
                        searchOpen = false
                        searchQuery = ""
                    },
                )
            }
            HorizontalDivider(thickness = KoderaTokens.Mobile.Border.hairline, color = palette.borderSoft)

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = KoderaTokens.Space.s4),
                    contentPadding = PaddingValues(vertical = KoderaTokens.Space.s2),
                    verticalArrangement = Arrangement.spacedBy(
                        0.dp, if (timelineItems.isEmpty()) Alignment.CenterVertically else Alignment.Top,
                    ),
                ) {
                    when (controller.timelineState) {
                        ConversationTimelineState.LOADING -> item(key = "state:loading") { ConversationLoadingState() }
                        ConversationTimelineState.FAILED -> item(key = "state:failed") {
                            KEmptyState(
                                icon = KIconName.Warning,
                                title = stringResource(controller.timelineErrorRes),
                                actionLabel = controller.messagesActionRes?.let { stringResource(it) },
                                actionEnabled = !controller.isSyncing,
                                onAction = controller::retryByMember,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                        ConversationTimelineState.EMPTY -> item(key = "state:empty") {
                            KEmptyState(
                                icon = KIconName.Chat,
                                title = stringResource(
                                    if (controller.scope.isDirectMessage) R.string.direct_messages_empty_timeline
                                    else R.string.conversation_empty_timeline
                                ),
                            )
                        }
                        ConversationTimelineState.UNAVAILABLE, ConversationTimelineState.MESSAGES -> Unit
                    }
                    items(timelineItems, key = { item ->
                        when (item) {
                            is ConversationTimelineItem.DaySeparator -> item.id
                            is ConversationTimelineItem.Message -> "message:${item.message.key}"
                        }
                    }) { item ->
                        if (item is ConversationTimelineItem.DaySeparator) {
                            ConversationDaySeparator(item.bucket)
                        } else if (item is ConversationTimelineItem.Message) {
                            val message = item.message
                            ConversationMessageItem(
                                message = message,
                                isGroupedContinuation = item.isGroupedContinuation,
                                isHighlighted = highlightedEventId != null && message.eventId == highlightedEventId,
                                canRetrySend = canRetrySend,
                                canReact = canWriteInChannel && ChannelConversationController.canReact(message),
                                zoneId = currentZoneId,
                                failedSendHintRes = controller.failedSendHintRes,
                                onDeleteSend = controller::deleteFailedMessage,
                                onCancelUpload = controller::cancelInFlightUpload,
                                onOpenAttachment = controller::openAttachmentPreview,
                                onReply = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    controller.selectReplyTarget(message)
                                },
                                onOpenActions = {
                                    showCopied = false
                                    actionMessageKey = message.key
                                },
                                onSelectEmoji = { emoji ->
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    controller.toggleReaction(message, emoji)
                                },
                                onRetrySend = { txnId ->
                                    controller.retryFailedMessage(txnId)
                                },
                            )
                        }
                    }
                    if (timelineItems.isNotEmpty()) {
                        item(key = "state:bottom-sentinel") { Spacer(Modifier.height(KoderaTokens.Mobile.Border.hairline)) }
                    }
                }
                if (jumpState.shouldShowJumpButton && timelineItems.isNotEmpty()) {
                    val jumpLabel = stringResource(R.string.conversation_jump_to_bottom)
                    val unreadLabel = kFormatBadgeCount(jumpState.unreadBelowCount)
                    val elevationLayer = LocalKoderaElevation.current.raised.firstOrNull()
                    val jumpShadow = if (elevationLayer != null) {
                        Modifier.shadow(
                            elevation = elevationLayer.nativeElevation,
                            shape = CircleShape,
                            clip = false,
                            ambientColor = elevationLayer.color,
                            spotColor = elevationLayer.color,
                        )
                    } else {
                        Modifier
                    }
                    Row(
                        modifier = Modifier.align(Alignment.BottomEnd).padding(KoderaTokens.Space.s4)
                            .then(jumpShadow)
                            .clip(CircleShape).background(palette.elevated)
                            .border(1.dp, palette.ink3, CircleShape)
                            .clickable(role = Role.Button) { jumpRequest++ }
                            .semantics {
                                contentDescription = jumpLabel
                                unreadLabel?.let { stateDescription = it }
                            }
                            .kHitTarget().padding(horizontal = KoderaTokens.Space.s3),
                        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        KIcon(KIconName.ChevronDown, contentDescription = null, tint = palette.ink)
                        KMentionBadge(jumpState.unreadBelowCount, modifier = Modifier.clearAndSetSemantics {})
                    }
                }
                if (showCopied) {
                    KToast(stringResource(R.string.conversation_message_copied),
                        modifier = Modifier.align(Alignment.TopCenter).padding(KoderaTokens.Space.s4))
                }
            }

            ConversationComposerBar(
                controller = controller,
                canStageAttachment = canStageAttachment,
                onPickAttachment = {
                    documentLauncher.launch(arrayOf("image/*", "application/pdf", "text/plain"))
                },
                onSend = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    controller.sendComposerMessage()
                },
            )
        }
    }
}

@Composable
private fun ConversationTopBar(
    controller: ChannelConversationController,
    onBack: () -> Unit,
    searchOpen: Boolean = false,
    onToggleSearch: () -> Unit = {},
    onInvite: (() -> Unit)? = null,
) {
    val palette = LocalKoderaPalette.current
    val scope = controller.scope
    val largeText = LocalDensity.current.fontScale >= 1.5f
    var isTopicExpanded by rememberSaveable(scope.key) { mutableStateOf(false) }
    var topicTruncated by remember(scope.key, scope.channelTopic, largeText) { mutableStateOf(false) }
    val topicStateLabel = stringResource(
        if (isTopicExpanded) R.string.kit_section_expanded else R.string.kit_section_collapsed,
    )
    Column(
        modifier = Modifier.fillMaxWidth().background(palette.surface)
            .padding(horizontal = KoderaTokens.Space.s4, vertical = KoderaTokens.Space.s2),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        val showHeaderAction = controller.timelineState != ConversationTimelineState.FAILED && controller.isBootstrapped &&
            controller.messagesNotice != MatrixClientError.ACCESS_ENDED
        val showOpenMessagesButton = showHeaderAction &&
            controller.messagesNotice == MatrixClientError.OPEN_MESSAGES_REQUIRED
        val showSearchButton = showHeaderAction && !showOpenMessagesButton && (controller.messages.isNotEmpty() || searchOpen)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
        ) {
            KIconButton(KIconName.Back, stringResource(R.string.conversation_back), onBack)
            if (scope.isDirectMessage) {
                KAvatar(name = scope.channelName, identity = scope.directRoomId ?: scope.channelId, size = KAvatarSize.Sm, decorative = true)
            } else {
                KIcon(
                    icon = if (scope.kind == ChannelKind.AUDIO) KIconName.Speaker else KIconName.Hash,
                    contentDescription = null, size = KIconSize.Sm, tint = palette.ink3,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    scope.channelName, style = NativeTypography.mobile.headline, color = palette.ink,
                    modifier = Modifier.semantics { heading() },
                    maxLines = if (largeText) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis,
                )
                if (!largeText && !scope.isDirectMessage && scope.channelTopic.isNotEmpty()) {
                    val expandable = topicTruncated || isTopicExpanded
                    Text(
                        scope.channelTopic,
                        modifier = Modifier.fillMaxWidth()
                            .then(
                                if (expandable) {
                                    Modifier.kHitTarget()
                                        .clickable(role = Role.Button) { isTopicExpanded = !isTopicExpanded }
                                        .semantics {
                                            contentDescription = scope.channelTopic
                                            stateDescription = topicStateLabel
                                        }
                                } else {
                                    Modifier
                                },
                            ),
                        style = NativeTypography.mobile.footnote,
                        color = palette.ink2,
                        maxLines = if (isTopicExpanded) Int.MAX_VALUE else 2,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { if (!isTopicExpanded) topicTruncated = it.hasVisualOverflow },
                    )
                }
            }
            if (showSearchButton) {
                KIconButton(
                    icon = KIconName.Search,
                    contentDescription = stringResource(R.string.search_conversation_action),
                    onClick = onToggleSearch,
                    selected = searchOpen,
                )
            }
            if (onInvite != null) {
                KIconButton(
                    icon = KIconName.PersonPlus,
                    contentDescription = stringResource(R.string.prod_invite_action),
                    onClick = onInvite,
                )
            }
            if (showHeaderAction && !(largeText && showOpenMessagesButton)) {
                if (showOpenMessagesButton) {
                    KButton(
                        label = stringResource(R.string.messages_open),
                        onClick = controller::retryByMember,
                        variant = KButtonVariant.Secondary,
                        size = KButtonSize.Sm,
                        enabled = !controller.isSyncing,
                    )
                } else {
                    KIconButton(
                        icon = KIconName.Refresh,
                        contentDescription = stringResource(R.string.conversation_sync_refresh),
                        onClick = controller::retryByMember, enabled = !controller.isSyncing,
                    )
                }
            }
        }
        if (largeText && scope.channelTopic.isNotEmpty()) {
            val expandable = topicTruncated || isTopicExpanded
            Text(
                scope.channelTopic,
                modifier = Modifier.fillMaxWidth()
                    .then(
                        if (expandable) {
                            Modifier.kHitTarget()
                                .clickable(role = Role.Button) { isTopicExpanded = !isTopicExpanded }
                        } else {
                            Modifier
                        },
                    )
                    .semantics {
                        contentDescription = scope.channelTopic
                        if (expandable) stateDescription = topicStateLabel
                    },
                maxLines = if (isTopicExpanded) Int.MAX_VALUE else 3,
                overflow = TextOverflow.Ellipsis,
                style = NativeTypography.mobile.footnote,
                color = palette.ink2,
                onTextLayout = { if (!isTopicExpanded) topicTruncated = it.hasVisualOverflow },
            )
        }
        if (largeText && showOpenMessagesButton) {
            KButton(
                label = stringResource(R.string.messages_open),
                onClick = controller::retryByMember,
                variant = KButtonVariant.Secondary,
                size = KButtonSize.Sm,
                enabled = !controller.isSyncing,
                fullWidth = true,
            )
        }
        controller.headerStatusRes?.let { status ->
            Text(
                stringResource(status), style = NativeTypography.mobile.footnote, color = palette.ink2,
                modifier = Modifier.fillMaxWidth().background(palette.muted, RoundedCornerShape(KoderaTokens.Radius.sm))
                    .padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s2)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

@Composable
private fun ConversationSearchPanel(
    query: String,
    onQueryChange: (String) -> Unit,
    result: MessageSearchResult<MatrixTimelineMessage>,
    onSelectResult: (MatrixTimelineMessage) -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val terms = remember(query) { MessageSearchMatcher.queryTerms(query) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.surface)
            .padding(horizontal = KoderaTokens.Space.s4, vertical = KoderaTokens.Space.s2),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        KTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = stringResource(R.string.search_conversation_placeholder),
            contentDescription = stringResource(R.string.search_conversation_placeholder),
            clearContentDescription = stringResource(R.string.input_clear),
            onClear = { onQueryChange("") },
        )
        if (terms.isEmpty()) {
            if (query.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.search_min_query_hint),
                    style = NativeTypography.mobile.caption,
                    color = palette.ink3,
                )
            }
        } else if (result.messages.isEmpty()) {
            Text(
                text = stringResource(R.string.search_no_results),
                style = NativeTypography.mobile.footnote,
                color = palette.ink2,
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp),
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
            ) {
                items(result.messages, key = { "search:${it.key}" }) { match ->
                    val excerptSource = match.body.ifBlank {
                        match.attachments.joinToString(", ") { it.filename }
                    }
                    val shape = RoundedCornerShape(KoderaTokens.Radius.sm)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(palette.muted)
                            .clickable(role = Role.Button) { onSelectResult(match) }
                            .padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s2),
                        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1 / 2),
                    ) {
                        Text(
                            text = match.senderDisplayName,
                            style = NativeTypography.mobile.caption,
                            color = palette.accentInk,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = MessageSearchMatcher.excerptOf(excerptSource),
                            style = NativeTypography.mobile.footnote,
                            color = palette.ink,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (result.more) {
                    item(key = "search:more") {
                        Text(
                            text = stringResource(R.string.search_more_results),
                            style = NativeTypography.mobile.caption,
                            color = palette.ink3,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConversationLoadingState() {
    val palette = LocalKoderaPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3)) {
        repeat(3) { index ->
            Row(horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                KSkeleton(width = KAvatarSize.Sm.dp, height = KAvatarSize.Sm.dp, cornerRadius = KAvatarSize.Sm.dp / 2)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1)) {
                    KSkeleton(Modifier.fillMaxWidth(0.35f + index * 0.05f), height = KoderaTokens.Space.s2)
                    KSkeleton(Modifier.fillMaxWidth(0.85f - index * 0.12f), height = KoderaTokens.Space.s3)
                }
            }
        }
        Text(stringResource(R.string.conversation_status_connecting), style = NativeTypography.mobile.footnote,
            color = palette.ink2, modifier = Modifier.align(Alignment.CenterHorizontally)
                .semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
private fun ConversationDaySeparator(bucket: ConversationDayBucket) {
    val palette = LocalKoderaPalette.current
    val locale = LocalConfiguration.current.locales[0] ?: java.util.Locale.ROOT
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = KoderaTokens.Space.s3),
        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HorizontalDivider(Modifier.weight(1f), thickness = KoderaTokens.Mobile.Border.hairline, color = palette.borderSoft)
        Text(
            formatConversationDateHeader(bucket, stringResource(R.string.conversation_date_today),
                stringResource(R.string.conversation_date_yesterday), locale),
            style = NativeTypography.mobile.caption, color = palette.ink3,
            modifier = Modifier.background(palette.muted, CircleShape)
                .padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s1)
                .semantics { heading() },
        )
        HorizontalDivider(Modifier.weight(1f), thickness = KoderaTokens.Mobile.Border.hairline, color = palette.borderSoft)
    }
}

@Composable
internal fun FailedConversationMessageItem(
    message: MatrixTimelineMessage,
    canRetrySend: Boolean,
    @StringRes hintRes: Int?,
    onRetrySend: (String) -> Unit,
    onDeleteSend: (String) -> Boolean,
    onAnnouncement: ((String) -> Unit)? = null,
) {
    val palette = LocalKoderaPalette.current
    val view = LocalView.current
    val status = stringResource(R.string.conversation_failed_status)
    val retry = stringResource(R.string.conversation_failed_retry)
    val delete = stringResource(R.string.conversation_failed_delete)
    val deleted = stringResource(R.string.conversation_failed_deleted)
    val transactionId = message.transactionId
    val deleteMessage = {
        if (transactionId != null && onDeleteSend(transactionId)) {
            if (onAnnouncement != null) onAnnouncement(deleted) else view.announceForAccessibility(deleted)
            true
        } else false
    }
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(KoderaTokens.Radius.lg))
            .background(palette.surface)
            .border(BorderStroke(KoderaTokens.Space.s1 / 4, palette.borderSoft), RoundedCornerShape(KoderaTokens.Radius.lg))
            .semantics(mergeDescendants = true) {
                stateDescription = status
                customActions = buildList {
                    if (canRetrySend && transactionId != null) add(CustomAccessibilityAction(retry) {
                        onRetrySend(transactionId); true
                    })
                    add(CustomAccessibilityAction(delete, deleteMessage))
                }
            }
            .padding(KoderaTokens.Space.s4),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        Text(message.senderDisplayName, style = NativeTypography.emphasis, color = palette.ink)
        message.replyPreview?.let { Text("${it.sender}: ${it.bodyExcerpt}", style = NativeTypography.caption, color = palette.ink2) }
        if (message.body.isNotEmpty()) Text(message.body, style = NativeTypography.body, color = palette.ink)
        for (attachment in message.attachments) {
            Text("📎 ${attachment.filename}", style = NativeTypography.monoCaption, color = palette.accentInk)
        }
        Text(status, style = NativeTypography.caption, color = palette.badInk,
            modifier = Modifier.clearAndSetSemantics { })
        if (hintRes != null) Text(stringResource(hintRes), style = NativeTypography.caption, color = palette.ink2)
        Row(horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
            TextButton(
                onClick = { if (transactionId != null) onRetrySend(transactionId) },
                enabled = canRetrySend && transactionId != null,
                modifier = Modifier.sizeIn(minWidth = KoderaTokens.Space.s12, minHeight = KoderaTokens.Space.s12)
                    .clearAndSetSemantics { },
            ) { Text(retry, style = NativeTypography.caption) }
            TextButton(
                onClick = { deleteMessage() },
                modifier = Modifier.sizeIn(minWidth = KoderaTokens.Space.s12, minHeight = KoderaTokens.Space.s12)
                    .clearAndSetSemantics { },
            ) { Text(delete, style = NativeTypography.caption) }
        }
    }
}

internal fun Modifier.failedMessageRetry(
    canRetrySend: Boolean,
    transactionId: String?,
    onClickLabel: String,
    onRetrySend: (String) -> Unit,
): Modifier = sizeIn(minWidth = KoderaTokens.Space.s12, minHeight = KoderaTokens.Space.s12)
    .clickable(
        enabled = canRetrySend && transactionId != null,
        role = Role.Button,
        onClickLabel = onClickLabel,
        interactionSource = null,
    ) { transactionId?.let(onRetrySend) }

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun ConversationMessageItem(
    message: MatrixTimelineMessage,
    isGroupedContinuation: Boolean,
    isHighlighted: Boolean = false,
    zoneId: ZoneId,
    canReact: Boolean,
    canRetrySend: Boolean,
    failedSendHintRes: Int?,
    onDeleteSend: (String) -> Boolean,
    onCancelUpload: (String) -> Boolean = { false },
    onOpenAttachment: (AttachmentMetadataRef) -> Unit = {},
    onReply: () -> Unit,
    onOpenActions: () -> Unit,
    onSelectEmoji: (String) -> Unit,
    onRetrySend: (String) -> Unit,
) {
    val spacing = if (isGroupedContinuation) KoderaTokens.Space.s1 else KoderaTokens.Space.s3
    if (message.deliveryStatus == MatrixDeliveryStatus.FAILED) {
        Box(Modifier.padding(top = spacing)) {
            FailedConversationMessageItem(message, canRetrySend, failedSendHintRes, onRetrySend, onDeleteSend)
        }
        return
    }
    val palette = LocalKoderaPalette.current
    val reduceMotion = LocalKoderaReduceMotion.current
    val density = LocalDensity.current
    val maxSwipePx = with(density) { KoderaTokens.Space.s12.toPx() }
    val thresholdPx = maxSwipePx * 0.85f
    val canReply = canReplyToConversationMessage(message)
    val replyToCurrentMessage by rememberUpdatedState(onReply)
    val openCurrentActions by rememberUpdatedState(onOpenActions)
    var dragOffsetPx by remember(message.key) { mutableFloatStateOf(0f) }
    var isDragging by remember(message.key) { mutableStateOf(false) }
    var didTriggerSwipe by remember(message.key) { mutableStateOf(false) }
    LaunchedEffect(canReply) {
        if (!canReply) {
            isDragging = false
            dragOffsetPx = 0f
            didTriggerSwipe = false
        }
    }
    val renderedOffsetPx by animateFloatAsState(
        targetValue = dragOffsetPx,
        animationSpec = if (isDragging || reduceMotion) {
            snap()
        } else {
            KoderaMotion.snappySpring()
        },
        label = "swipeReplyOffset",
    )

    val selectedDesc = stringResource(R.string.conversation_reaction_selected)
    val notSelectedDesc = stringResource(R.string.conversation_reaction_not_selected)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (isHighlighted) {
                    Modifier
                        .clip(RoundedCornerShape(KoderaTokens.Radius.md))
                        .background(palette.accentSoft)
                        .padding(horizontal = KoderaTokens.Space.s2, vertical = KoderaTokens.Space.s1)
                } else Modifier
            )
            .offset { IntOffset(renderedOffsetPx.roundToInt(), 0) }
            .pointerInput(message.key, canReply) {
                if (canReply) {
                    detectHorizontalDragGestures(
                        onDragStart = {
                            isDragging = true
                        },
                        onDragEnd = {
                            isDragging = false
                            dragOffsetPx = 0f
                            didTriggerSwipe = false
                        },
                        onDragCancel = {
                            isDragging = false
                            dragOffsetPx = 0f
                            didTriggerSwipe = false
                        },
                        onHorizontalDrag = { _, dragAmount ->
                            val next = (dragOffsetPx + dragAmount).coerceIn(0f, maxSwipePx)
                            dragOffsetPx = next
                            if (next >= thresholdPx && !didTriggerSwipe) {
                                didTriggerSwipe = true
                                replyToCurrentMessage()
                            }
                        },
                    )
                }
            }
            .pointerInput(message.key, message.isRedacted) {
                if (!message.isRedacted) {
                    detectTapGestures(onLongPress = {
                        if (!isDragging && dragOffsetPx == 0f) openCurrentActions()
                    })
                }
            }
            .padding(top = spacing),
        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        val locale = LocalConfiguration.current.locales[0] ?: java.util.Locale.ROOT
        val formattedTime = formatConversationMessageTime(message.originServerTs, locale, zoneId)
        if (isGroupedContinuation) {
            Spacer(Modifier.width(KAvatarSize.Sm.dp))
        } else {
            KAvatar(name = message.senderDisplayName, identity = message.sender, size = KAvatarSize.Sm, decorative = true)
        }
        val attribution = if (isGroupedContinuation) Modifier.semantics(mergeDescendants = true) {
            // Merge attribution with body text only, leaving interactive reaction pills as separate TalkBack nodes.
            text = AnnotatedString(listOfNotNull(message.senderDisplayName, formattedTime).joinToString(", "))
        } else Modifier
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1)) {
            Column(modifier = attribution, verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1)) {
                if (!isGroupedContinuation || message.isEdited || message.deliveryStatus == MatrixDeliveryStatus.SENDING) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                        if (!isGroupedContinuation) {
                            Text(message.senderDisplayName, style = NativeTypography.mobile.author, color = palette.ink)
                            formattedTime?.let {
                                Text(it, style = NativeTypography.mobile.caption, color = palette.ink3)
                            }
                        }
                        if (message.isEdited && !message.isRedacted) {
                            Text(stringResource(R.string.conversation_edited_badge), style = NativeTypography.mobile.caption, color = palette.ink3)
                        }
                        if (message.deliveryStatus == MatrixDeliveryStatus.SENDING) {
                            Text(stringResource(R.string.conversation_delivery_sending), style = NativeTypography.mobile.caption, color = palette.ink3)
                            val sendingTxnId = message.transactionId
                            if (sendingTxnId != null && message.attachments.isNotEmpty()) {
                                Text(
                                    text = stringResource(R.string.conversation_cancel_upload),
                                    style = NativeTypography.mobile.caption,
                                    color = palette.accentInk,
                                    modifier = Modifier
                                        .clickable(role = Role.Button) { onCancelUpload(sendingTxnId) },
                                )
                            }
                        }
                    }
                }
                val preview = message.replyPreview
                if (preview != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                    ) {
                        Box(
                            modifier = Modifier
                                .width(KoderaTokens.Space.s1)
                                .heightIn(min = KoderaTokens.Space.s4)
                                .background(palette.action),
                        )
                        Text(
                            text = "${preview.sender}: ${preview.bodyExcerpt}",
                            style = NativeTypography.caption,
                            color = palette.ink2,
                        )
                    }
                }

                if (message.isRedacted) {
                    Text(
                        text = stringResource(R.string.conversation_redacted_placeholder),
                        style = NativeTypography.body,
                        color = palette.ink3,
                    )
                } else {
                    if (message.body.isNotEmpty()) {
                        Text(text = message.body, style = NativeTypography.body, color = palette.ink)
                    }
                    if (message.attachments.isNotEmpty()) {
                        val openAttachmentLabel = stringResource(R.string.attachment_preview_open)
                        Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1)) {
                            for (ref in message.attachments) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(KoderaTokens.Radius.sm))
                                        .background(palette.muted)
                                        .clickable(
                                            role = Role.Button,
                                            onClickLabel = openAttachmentLabel,
                                        ) { onOpenAttachment(ref) }
                                        .padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s2),
                                ) {
                                    Text(
                                        text = "${if (ref.contentType.isAudio) "🎤" else "📎"} ${ref.filename}",
                                        style = NativeTypography.monoCaption,
                                        color = palette.accentInk,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (message.reactions.isNotEmpty() && !message.isRedacted) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                ) {
                    for (reaction in message.reactions) {
                        val pillShape = RoundedCornerShape(KoderaTokens.Radius.full)
                        Box(
                            modifier = Modifier
                                .widthIn(min = KoderaTokens.Space.s12)
                                .heightIn(min = KoderaTokens.Space.s12)
                                .clip(pillShape)
                                .background(if (reaction.isSelectedByMe) palette.accentSoft else palette.muted)
                                .border(
                                    width = KoderaTokens.Space.s1 / 4,
                                    color = if (reaction.isSelectedByMe) palette.action else palette.borderSoft,
                                    shape = pillShape,
                                )
                                .semantics {
                                    role = Role.Button
                                    contentDescription = "${reaction.key} ${reaction.count}"
                                    stateDescription = if (reaction.isSelectedByMe) selectedDesc else notSelectedDesc
                                    selected = reaction.isSelectedByMe
                                }
                                .clickable(enabled = canReact) { onSelectEmoji(reaction.key) }
                                .padding(horizontal = KoderaTokens.Space.s3),
                            contentAlignment = Alignment.Center,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
                            ) {
                                Text(text = reaction.key, style = NativeTypography.body)
                                Text(
                                    text = reaction.count.toString(),
                                    style = NativeTypography.monoCaption,
                                    color = if (reaction.isSelectedByMe) palette.accentInk else palette.ink2,
                                )
                            }
                        }
                    }
                }
            }

        }
        if (!message.isRedacted) {
            KIconButton(KIconName.More, "${message.senderDisplayName}, ${stringResource(R.string.conversation_message_actions)}", onOpenActions)
        }
    }
}

@Composable
private fun ConversationComposerBar(
    controller: ChannelConversationController,
    canStageAttachment: Boolean,
    onPickAttachment: () -> Unit,
    onSend: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    HorizontalDivider(thickness = KoderaTokens.Mobile.Border.hairline, color = palette.borderSoft)
    Column(
        modifier = Modifier.fillMaxWidth().background(palette.surface)
            .padding(horizontal = KoderaTokens.Space.s4, vertical = KoderaTokens.Space.s2),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        controller.activeReplyTarget?.let { target ->
            Row(
                modifier = Modifier.fillMaxWidth().background(palette.accentSoft, RoundedCornerShape(KoderaTokens.Radius.md))
                    .padding(horizontal = KoderaTokens.Space.s2, vertical = KoderaTokens.Space.s1),
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(KoderaTokens.Space.s1).heightIn(min = KoderaTokens.Space.s8).background(palette.action))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.conversation_replying_to), style = NativeTypography.mobile.caption, color = palette.accentInk)
                    Text("${target.senderDisplayName}: ${target.body}", style = NativeTypography.mobile.caption,
                        color = palette.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                KIconButton(KIconName.Close, stringResource(R.string.conversation_cancel_reply), controller::clearReplyTarget)
            }
        }

        if (controller.stagedAttachments.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            ) {
                controller.stagedAttachments.forEachIndexed { index, payload ->
                    Row(
                        modifier = Modifier.background(palette.muted, CircleShape).padding(start = KoderaTokens.Space.s3),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(payload.filename, style = NativeTypography.mobile.caption, color = palette.ink)
                        KIconButton(KIconName.Close, stringResource(R.string.conversation_remove_attachment),
                            onClick = { controller.removeStagedAttachment(index) })
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
        ) {
            val attachLabel = stringResource(R.string.conversation_attach_action)
            Box(
                modifier = Modifier.kHitTarget().clip(CircleShape)
                    .clickable(enabled = canStageAttachment, role = Role.Button, onClick = onPickAttachment)
                    .semantics { contentDescription = attachLabel },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier.size(KoderaTokens.Mobile.Composer.attachSize)
                        .background(if (canStageAttachment) palette.muted else palette.disabled, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    KIcon(KIconName.Add, contentDescription = null,
                        tint = if (canStageAttachment) palette.ink2 else palette.onDisabled)
                }
            }
            val fieldShape = RoundedCornerShape(KoderaTokens.Radius.xl)
            val placeholder = stringResource(R.string.conversation_composer_placeholder)
            val fieldContainer = if (controller.composerEnabled) palette.sunken else palette.disabled
            val fieldBorder = if (controller.composerEnabled) palette.borderInput else palette.borderSoft
            val fieldPlaceholder = if (controller.composerEnabled) palette.placeholder else palette.onDisabled
            BasicTextField(
                value = controller.composerText,
                enabled = controller.composerEnabled,
                onValueChange = controller::updateComposerText,
                modifier = Modifier.weight(1f).heightIn(min = KoderaTokens.Mobile.HitTarget.minimum)
                    .semantics { contentDescription = placeholder },
                textStyle = NativeTypography.mobile.body.copy(color = if (controller.composerEnabled) palette.ink else palette.onDisabled),
                cursorBrush = SolidColor(palette.action),
                maxLines = KoderaTokens.Mobile.Composer.maxLines,
                decorationBox = { input ->
                    Box(
                        modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Mobile.HitTarget.minimum),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Box(
                            modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Mobile.Composer.minHeight)
                                .background(fieldContainer, fieldShape)
                                .border(KoderaTokens.Mobile.Border.hairline, fieldBorder, fieldShape)
                                .padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s2),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (controller.composerText.isEmpty()) {
                                Text(placeholder, style = NativeTypography.mobile.body, color = fieldPlaceholder,
                                    modifier = Modifier.clearAndSetSemantics {})
                            }
                            input()
                        }
                    }
                },
            )
            val sendLabel = stringResource(R.string.conversation_send_action)
            Box(
                modifier = Modifier.kHitTarget().clip(CircleShape)
                    .clickable(enabled = controller.canSend, role = Role.Button, onClick = onSend)
                    .semantics { contentDescription = sendLabel },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier.size(KoderaTokens.Mobile.Composer.sendSize)
                        .background(if (controller.canSend) palette.action else palette.disabled, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    KIcon(KIconName.Send, contentDescription = null, tint = if (controller.canSend) palette.onInverse else palette.onDisabled)
                }
            }
        }
    }
}

private fun readPickedDocument(
    context: Context,
    uri: Uri,
    isCancelled: () -> Boolean = { false },
): AttachmentUploadPayload? {
    if (isCancelled()) return null
    val resolver = context.contentResolver
    val rawMime = resolver.getType(uri) ?: "application/octet-stream"
    val mime = AttachmentMimeType.fromWire(rawMime) ?: AttachmentMimeType.OCTET_STREAM
    var displayName = "attachment"
    runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && !cursor.isNull(idx)) {
                    displayName = cursor.getString(idx)
                }
            }
        }
    }
    if (isCancelled()) return null
    val bytes = runCatching {
        resolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8_192)
            while (true) {
                if (isCancelled()) return null
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > AttachmentMetadataRef.MAX_SIZE_BYTES) return null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }.getOrNull() ?: return null
    if (bytes.isEmpty() || isCancelled()) return null
    return runCatching { AttachmentUploadPayload(displayName, mime, bytes) }.getOrNull()
}

/**
 * Fail-closed non-plaintext fallback rendered whenever a confidential or quarantined channel is
 * opened without a live [ConfidentialConversationController]. Never renders plaintext timeline
 * items or the ordinary plaintext composer.
 */
@Composable
private fun ConfidentialFallbackSurface(
    controller: ChannelConversationController,
    onBack: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val scope = controller.scope
    val accessEnded = controller.messagesNotice == MatrixClientError.ACCESS_ENDED
    val openMessagesRequired = !accessEnded && !controller.isQuarantined &&
        controller.messagesNotice == MatrixClientError.OPEN_MESSAGES_REQUIRED
    Surface(modifier = Modifier.fillMaxSize(), color = palette.page, contentColor = palette.ink) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.surface)
                    .padding(horizontal = KoderaTokens.Space.s4, vertical = KoderaTokens.Space.s2),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            ) {
                KIconButton(KIconName.Back, stringResource(R.string.conversation_back), onBack)
                KIcon(icon = KIconName.Lock, contentDescription = null, size = KIconSize.Sm, tint = palette.accentInk)
                Text(
                    text = scope.channelName,
                    style = NativeTypography.mobile.headline,
                    color = palette.ink,
                    modifier = Modifier.weight(1f).semantics { heading() },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            HorizontalDivider(thickness = KoderaTokens.Mobile.Border.hairline, color = palette.borderSoft)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(KoderaTokens.Space.s4),
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
            ) {
                when {
                    accessEnded -> {
                        KBanner(
                            message = stringResource(R.string.messages_access_ended),
                            tone = KBannerTone.Error,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    controller.isQuarantined -> {
                        KBanner(
                            message = stringResource(R.string.confidential_quarantined_marker_removed),
                            tone = KBannerTone.Error,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    else -> {
                        KBanner(
                            message = stringResource(R.string.conversation_status_secure_transport_required),
                            tone = KBannerTone.Info,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (openMessagesRequired) {
                            KButton(
                                label = stringResource(R.string.messages_open),
                                onClick = controller::retryByMember,
                                variant = KButtonVariant.Secondary,
                                size = KButtonSize.Sm,
                                enabled = !controller.isSyncing,
                            )
                        }
                    }
                }
            }
        }
    }
}
