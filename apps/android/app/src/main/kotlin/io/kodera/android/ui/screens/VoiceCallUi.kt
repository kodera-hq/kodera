package io.kodera.android.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.kodera.android.R
import io.kodera.android.client.VoiceAudioRoute
import io.kodera.android.client.VoiceCallProblem
import io.kodera.android.client.VoiceCallSnapshot
import io.kodera.android.client.VoiceCameraState
import io.kodera.android.client.VoiceParticipant
import io.kodera.android.client.VoiceSessionPhase
import io.kodera.android.client.VoiceVideoFeed
import io.kodera.android.client.VoiceVideoProblem
import io.kodera.android.client.VoiceVideoSource
import io.kodera.android.client.sortVoiceVideoFeeds
import io.kodera.android.client.spotlightOf
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KIcon
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KIconSize
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.kit.kHitTarget
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens
import kotlinx.coroutines.delay

/**
 * Renders the video surface for a single [VoiceVideoFeed].
 * `mirrored` is `true` ONLY for confirmed local front-facing camera tiles in the grid (never in
 * pinned spotlight and never in Picture-in-Picture).
 */
internal typealias VoiceVideoSurfaceRenderer = @Composable (
    feed: VoiceVideoFeed,
    mirrored: Boolean,
    modifier: Modifier,
) -> Unit

/**
 * Persistent bottom voice bar anchored above `WorkspaceNavigationBar` whenever a voice call is
 * active (`JOINING` / `CONNECTED` / `RECONNECTING` / `HELD`).
 */
@Composable
internal fun VoiceCallBar(
    snapshot: VoiceCallSnapshot,
    onExpand: () -> Unit,
    onToggleMute: () -> Unit,
    onCycleAudioRoute: () -> Unit,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!snapshot.isActive) return
    val target = snapshot.target ?: return
    val palette = LocalKoderaPalette.current
    val elapsedText = rememberElapsedCallDuration(snapshot.connectedAtEpochMs, snapshot.phase == VoiceSessionPhase.CONNECTED)
    val activeSpeaker = snapshot.participants.firstOrNull { it.isSpeaking }
    val statusLine = when (snapshot.phase) {
        VoiceSessionPhase.JOINING -> stringResource(R.string.voice_call_status_joining)
        VoiceSessionPhase.RECONNECTING -> stringResource(R.string.voice_call_status_reconnecting)
        VoiceSessionPhase.HELD -> stringResource(R.string.voice_call_status_held)
        VoiceSessionPhase.CONNECTED -> when {
            activeSpeaker != null -> "${activeSpeaker.displayName} · ${stringResource(R.string.voice_call_speaking)}"
            snapshot.isListenOnly -> "${stringResource(R.string.voice_call_status_connected)} · ${stringResource(R.string.voice_call_listen_only)}"
            elapsedText != null -> "${stringResource(R.string.voice_call_status_connected)} · $elapsedText"
            else -> stringResource(R.string.voice_call_status_connected)
        }
        else -> ""
    }
    val expandHint = stringResource(R.string.voice_call_expand_hint)
    val muteLabel = stringResource(if (snapshot.isMuted) R.string.voice_call_unmute else R.string.voice_call_mute)
    val routeLabel = stringResource(R.string.voice_call_audio_output)
    val leaveLabel = stringResource(R.string.voice_call_leave)

    Column(modifier = modifier.fillMaxWidth().testTag("voice-call-bar")) {
        HorizontalDivider(color = palette.borderSoft)
        Surface(
            color = palette.inverse,
            contentColor = palette.onInverse,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s2),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .kHitTarget()
                        .clickable(onClickLabel = expandHint, role = Role.Button, onClick = onExpand)
                        .semantics(mergeDescendants = true) {},
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                ) {
                    val statusTint = when (snapshot.phase) {
                        VoiceSessionPhase.CONNECTED -> palette.okInk
                        VoiceSessionPhase.HELD, VoiceSessionPhase.RECONNECTING -> palette.warnInk
                        else -> palette.accentInk
                    }
                    val leadingIcon = if (snapshot.videos.isNotEmpty() || snapshot.cameraState == VoiceCameraState.ON) {
                        KIconName.Video
                    } else {
                        KIconName.Speaker
                    }
                    KIcon(
                        icon = leadingIcon,
                        contentDescription = null,
                        size = KIconSize.Md,
                        tint = statusTint,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = target.channelName,
                            style = NativeTypography.mobile.author,
                            color = palette.onInverse,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = statusLine,
                            style = NativeTypography.mobile.footnote,
                            color = statusTint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                VoiceBarCircleButton(
                    icon = if (snapshot.isMuted) KIconName.MicOff else KIconName.Mic,
                    contentDescription = muteLabel,
                    containerColor = if (snapshot.isMuted) palette.onInverse else palette.surface,
                    iconTint = if (snapshot.isMuted) palette.inverse else palette.ink,
                    enabled = !snapshot.isListenOnly && snapshot.phase != VoiceSessionPhase.HELD,
                    onClick = onToggleMute,
                    testTag = "voice-bar-mute",
                )
                VoiceBarCircleButton(
                    icon = when (snapshot.audioRoute) {
                        VoiceAudioRoute.BLUETOOTH, VoiceAudioRoute.WIRED_HEADSET -> KIconName.Headphones
                        else -> KIconName.Speaker
                    },
                    contentDescription = routeLabel,
                    containerColor = palette.surface,
                    iconTint = palette.ink,
                    enabled = true,
                    onClick = onCycleAudioRoute,
                    testTag = "voice-bar-route",
                )
                VoiceBarCircleButton(
                    icon = KIconName.PhoneEnd,
                    contentDescription = leaveLabel,
                    containerColor = palette.bad,
                    iconTint = palette.onInverse,
                    enabled = true,
                    onClick = onLeave,
                    testTag = "voice-bar-leave",
                )
            }
        }
    }
}

/**
 * Dismissible error notice shown when a voice call ends with an explicit error (e.g. forbidden,
 * removed, connection lost, or confidential refusal).
 */
@Composable
internal fun VoiceCallEndedBanner(
    snapshot: VoiceCallSnapshot,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val problem = snapshot.problem ?: return
    if (snapshot.phase != VoiceSessionPhase.ENDED) return
    val messageRes = voiceProblemMessageRes(problem)
    KBanner(
        message = stringResource(messageRes),
        tone = KBannerTone.Warn,
        actionLabel = stringResource(R.string.kit_toast_dismiss),
        onAction = onDismiss,
        modifier = modifier
            .fillMaxWidth()
            .testTag("voice-call-ended-banner")
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/**
 * Expanded voice + video call modal sheet showing VideoStage (grid / spotlight / pinch-to-zoom
 * received screen share), camera toggle + front/back flip controls, participants, audio output
 * route picker, mute toggle, and leave action.
 */
@Composable
internal fun VoiceCallSheet(
    snapshot: VoiceCallSnapshot,
    onToggleMute: () -> Unit,
    onSelectAudioRoute: (VoiceAudioRoute) -> Unit,
    onLeave: () -> Unit,
    onDismiss: () -> Unit,
    onToggleCamera: () -> Unit = {},
    onFlipCamera: () -> Unit = {},
    onPinVideo: (String?) -> Unit = {},
    videoSurface: VoiceVideoSurfaceRenderer? = null,
) {
    val target = snapshot.target ?: return
    val palette = LocalKoderaPalette.current
    val elapsedText = rememberElapsedCallDuration(snapshot.connectedAtEpochMs, snapshot.phase == VoiceSessionPhase.CONNECTED)
    val statusText = when (snapshot.phase) {
        VoiceSessionPhase.JOINING -> stringResource(R.string.voice_call_status_joining)
        VoiceSessionPhase.RECONNECTING -> stringResource(R.string.voice_call_status_reconnecting)
        VoiceSessionPhase.HELD -> stringResource(R.string.voice_call_status_held)
        VoiceSessionPhase.CONNECTED -> if (elapsedText != null) {
            "${stringResource(R.string.voice_call_status_connected)} · $elapsedText"
        } else {
            stringResource(R.string.voice_call_status_connected)
        }
        else -> ""
    }

    KSheet(
        onDismissRequest = onDismiss,
        title = target.channelName,
        skipPartiallyExpanded = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("voice-call-sheet"),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
        ) {
            if (statusText.isNotEmpty()) {
                Text(
                    text = statusText,
                    style = NativeTypography.mobile.footnote,
                    color = if (snapshot.phase == VoiceSessionPhase.CONNECTED) palette.okInk else palette.ink2,
                )
            }
            if (snapshot.isListenOnly) {
                KBanner(
                    message = stringResource(R.string.voice_call_listen_only_notice),
                    tone = KBannerTone.Info,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (snapshot.phase == VoiceSessionPhase.HELD) {
                KBanner(
                    message = stringResource(R.string.voice_call_held_notice),
                    tone = KBannerTone.Warn,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            snapshot.problem?.let { activeProblem ->
                KBanner(
                    message = stringResource(voiceProblemMessageRes(activeProblem)),
                    tone = KBannerTone.Warn,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            snapshot.videoProblem?.let { activeVideoProblem ->
                KBanner(
                    message = stringResource(voiceVideoProblemMessageRes(activeVideoProblem)),
                    tone = KBannerTone.Warn,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("voice-video-problem-banner")
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            // Video stage (only shown when at least one video or screen share feed is active)
            if (snapshot.videos.isNotEmpty()) {
                VideoStage(
                    snapshot = snapshot,
                    onPinVideo = onPinVideo,
                    videoSurface = videoSurface,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Camera controls (strictly hidden for listen-only members)
            if (!snapshot.isListenOnly) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val cameraLabelRes = when (snapshot.cameraState) {
                        VoiceCameraState.OFF -> R.string.voice_call_camera_on
                        VoiceCameraState.STARTING -> R.string.voice_call_camera_starting
                        VoiceCameraState.ON -> R.string.voice_call_camera_off
                    }
                    KButton(
                        label = stringResource(cameraLabelRes),
                        onClick = onToggleCamera,
                        enabled = snapshot.phase != VoiceSessionPhase.HELD &&
                            snapshot.cameraState != VoiceCameraState.STARTING,
                        variant = if (snapshot.cameraState == VoiceCameraState.ON) {
                            KButtonVariant.Primary
                        } else {
                            KButtonVariant.Secondary
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("voice-sheet-camera-toggle"),
                    )
                    if (snapshot.cameraState == VoiceCameraState.ON) {
                        val flipLabel = stringResource(R.string.voice_call_flip_camera)
                        VoiceBarCircleButton(
                            icon = KIconName.CameraFlip,
                            contentDescription = flipLabel,
                            containerColor = palette.surface,
                            iconTint = palette.ink,
                            enabled = snapshot.phase != VoiceSessionPhase.HELD,
                            onClick = onFlipCamera,
                            testTag = "voice-sheet-camera-flip",
                        )
                    }
                }
            }

            // Participants section
            Text(
                text = stringResource(R.string.voice_call_participants_heading, snapshot.participants.size),
                style = NativeTypography.mobile.caption,
                color = palette.ink3,
            )
            if (snapshot.participants.isEmpty()) {
                Text(
                    text = stringResource(R.string.voice_call_empty_participants),
                    style = NativeTypography.mobile.body,
                    color = palette.ink2,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                    for (participant in snapshot.participants) {
                        VoiceParticipantRow(participant = participant)
                    }
                }
            }

            // Audio output route picker (R7)
            Text(
                text = stringResource(R.string.voice_call_audio_output),
                style = NativeTypography.mobile.caption,
                color = palette.ink3,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            ) {
                val routes = snapshot.availableRoutes.ifEmpty {
                    setOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.EARPIECE)
                }
                for (route in routes) {
                    val isSelected = snapshot.audioRoute == route
                    val routeName = stringResource(routeLabelRes(route))
                    val shape = RoundedCornerShape(KoderaTokens.Radius.md)
                    Surface(
                        color = if (isSelected) palette.accentSoft else palette.surface,
                        shape = shape,
                        border = BorderStroke(1.dp, if (isSelected) palette.accentInk else palette.borderSoft),
                        modifier = Modifier
                            .weight(1f)
                            .kHitTarget()
                            .clip(shape)
                            .clickable(role = Role.RadioButton) { onSelectAudioRoute(route) }
                            .semantics { selected = isSelected },
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = KoderaTokens.Space.s2, vertical = KoderaTokens.Space.s2),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = routeName,
                                style = NativeTypography.mobile.footnote,
                                color = if (isSelected) palette.accentInk else palette.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // Primary controls: Mute + Leave
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
            ) {
                KButton(
                    label = stringResource(if (snapshot.isMuted) R.string.voice_call_unmute else R.string.voice_call_mute),
                    onClick = onToggleMute,
                    enabled = !snapshot.isListenOnly && snapshot.phase != VoiceSessionPhase.HELD,
                    variant = KButtonVariant.Secondary,
                    modifier = Modifier.weight(1f),
                )
                KButton(
                    label = stringResource(R.string.voice_call_leave),
                    onClick = {
                        onLeave()
                        onDismiss()
                    },
                    variant = KButtonVariant.Destructive,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/**
 * Adaptive video stage (matching Web `VideoStage.tsx`):
 * - Feed ordering: shared screens first -> remote cameras -> local camera last.
 * - Spotlight rule: pinned feed if still active, else first shared screen, else grid mode.
 * - Adaptive grid for 1 / 2 / 4 / 6 tiles.
 * - Receive-only screen share supports pinch-to-zoom (`1f..4f`) with bounded pan and reset.
 */
@Composable
internal fun VideoStage(
    snapshot: VoiceCallSnapshot,
    onPinVideo: (String?) -> Unit,
    videoSurface: VoiceVideoSurfaceRenderer?,
    modifier: Modifier = Modifier,
) {
    val feeds = remember(snapshot.videos) { sortVoiceVideoFeeds(snapshot.videos) }
    if (feeds.isEmpty()) return
    val spotlight = spotlightOf(feeds, snapshot.pinnedVideoKey)
    val participantNames = remember(snapshot.participants) {
        snapshot.participants.associate { it.userId to it.displayName }
    }

    Column(
        modifier = modifier.testTag("video-stage"),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        if (spotlight != null) {
            VideoFeedTile(
                feed = spotlight,
                label = videoFeedLabel(spotlight, participantNames),
                isSpeaking = spotlight.userId in snapshot.activeSpeakers,
                isPinned = snapshot.pinnedVideoKey == spotlight.key,
                allowMirror = false,
                onTogglePin = {
                    onPinVideo(if (snapshot.pinnedVideoKey == spotlight.key) null else spotlight.key)
                },
                videoSurface = videoSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .testTag("video-spotlight-${spotlight.key}"),
            )
            val others = feeds.filterNot { it.key == spotlight.key }
            if (others.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                ) {
                    for (feed in others) {
                        VideoFeedTile(
                            feed = feed,
                            label = videoFeedLabel(feed, participantNames),
                            isSpeaking = feed.userId in snapshot.activeSpeakers,
                            isPinned = snapshot.pinnedVideoKey == feed.key,
                            allowMirror = true,
                            onTogglePin = { onPinVideo(feed.key) },
                            videoSurface = videoSurface,
                            compact = true,
                            modifier = Modifier
                                .width(144.dp)
                                .aspectRatio(16f / 9f),
                        )
                    }
                }
            }
        } else {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val columns = when {
                    feeds.size <= 1 -> 1
                    feeds.size > 4 && maxWidth >= 560.dp -> 3
                    else -> 2
                }
                val rows = feeds.chunked(columns)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                ) {
                    for (rowFeeds in rows) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                        ) {
                            for (feed in rowFeeds) {
                                VideoFeedTile(
                                    feed = feed,
                                    label = videoFeedLabel(feed, participantNames),
                                    isSpeaking = feed.userId in snapshot.activeSpeakers,
                                    isPinned = snapshot.pinnedVideoKey == feed.key,
                                    allowMirror = true,
                                    onTogglePin = { onPinVideo(feed.key) },
                                    videoSurface = videoSurface,
                                    modifier = Modifier
                                        .weight(1f)
                                        .aspectRatio(16f / 9f),
                                )
                            }
                            repeat(columns - rowFeeds.size) {
                                Box(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VideoFeedTile(
    feed: VoiceVideoFeed,
    label: String,
    isSpeaking: Boolean,
    isPinned: Boolean,
    allowMirror: Boolean,
    onTogglePin: () -> Unit,
    videoSurface: VoiceVideoSurfaceRenderer?,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val palette = LocalKoderaPalette.current
    val shape = RoundedCornerShape(KoderaTokens.Radius.md)
    val borderColor = if (isSpeaking && feed.source == VoiceVideoSource.CAMERA) {
        palette.okInk
    } else {
        palette.borderSoft
    }
    val pinActionLabel = stringResource(if (isPinned) R.string.voice_call_unpin_video else R.string.voice_call_pin_video)

    // Pinch-to-zoom state for receive-only screen share feeds (bounded 1f..4f).
    var zoomScale by remember(feed.key) { mutableFloatStateOf(1f) }
    var panOffset by remember(feed.key) { mutableStateOf(Offset.Zero) }
    var tileSize by remember { mutableStateOf(IntSize.Zero) }

    val zoomModifier = if (feed.source == VoiceVideoSource.SCREEN_SHARE && !compact) {
        val zoomHint = stringResource(R.string.voice_call_screen_zoom_hint)
        Modifier
            .onSizeChanged { tileSize = it }
            .pointerInput(feed.key) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val nextScale = (zoomScale * zoom).coerceIn(1f, 4f)
                    val maxX = (tileSize.width * (nextScale - 1f)) / 2f
                    val maxY = (tileSize.height * (nextScale - 1f)) / 2f
                    zoomScale = nextScale
                    panOffset = if (nextScale <= 1.01f) {
                        Offset.Zero
                    } else {
                        Offset(
                            x = (panOffset.x + pan.x).coerceIn(-maxX, maxX),
                            y = (panOffset.y + pan.y).coerceIn(-maxY, maxY),
                        )
                    }
                }
            }
            .semantics { this.contentDescription = "$label · $zoomHint" }
    } else {
        Modifier
    }

    Surface(
        color = palette.inverse,
        shape = shape,
        border = BorderStroke(if (isSpeaking && feed.source == VoiceVideoSource.CAMERA) 2.dp else 1.dp, borderColor),
        modifier = modifier
            .clip(shape)
            .testTag("video-tile-${feed.key}")
            .clickable(onClickLabel = pinActionLabel, role = Role.Button, onClick = onTogglePin),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
                .then(zoomModifier),
        ) {
            // Avatar fallback beneath the video renderer
            val initial = label.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(palette.inverse),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    color = palette.surface,
                    shape = CircleShape,
                    modifier = Modifier.size(if (compact) 32.dp else 44.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = initial,
                            style = NativeTypography.mobile.author,
                            color = palette.ink,
                        )
                    }
                }
            }

            if (videoSurface != null) {
                val transformModifier = if (feed.source == VoiceVideoSource.SCREEN_SHARE && !compact) {
                    Modifier.graphicsLayer {
                        scaleX = zoomScale
                        scaleY = zoomScale
                        translationX = panOffset.x
                        translationY = panOffset.y
                    }
                } else {
                    Modifier
                }
                val effectiveMirrored = allowMirror && feed.isMirrored && feed.source == VoiceVideoSource.CAMERA
                videoSurface(
                    feed,
                    effectiveMirrored,
                    Modifier
                        .fillMaxSize()
                        .then(transformModifier),
                )
            }

            // Label pill at bottom-start
            Surface(
                color = palette.inverse.copy(alpha = 0.8f),
                shape = RoundedCornerShape(KoderaTokens.Radius.sm),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(KoderaTokens.Space.s1),
            ) {
                Text(
                    text = label,
                    style = NativeTypography.mobile.caption,
                    color = palette.onInverse,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = KoderaTokens.Space.s2, vertical = KoderaTokens.Space.s1),
                )
            }

            // Pin indicator / button at top-end
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(KoderaTokens.Space.s1)
                    .testTag("video-pin-${feed.key}")
                    .semantics {
                        this.contentDescription = pinActionLabel
                        this.selected = isPinned
                    },
            ) {
                Surface(
                    color = if (isPinned) palette.accentInk else palette.inverse.copy(alpha = 0.72f),
                    shape = CircleShape,
                    modifier = Modifier.size(28.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        KIcon(
                            icon = KIconName.Pin,
                            contentDescription = null,
                            size = KIconSize.Sm,
                            tint = palette.onInverse,
                        )
                    }
                }
            }

            // Reset zoom button when screen share is zoomed in
            if (feed.source == VoiceVideoSource.SCREEN_SHARE && !compact && zoomScale > 1.05f) {
                val resetLabel = stringResource(R.string.voice_call_reset_zoom)
                Surface(
                    color = palette.inverse.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(KoderaTokens.Radius.sm),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(KoderaTokens.Space.s1)
                        .testTag("video-zoom-reset")
                        .clickable(role = Role.Button) {
                            zoomScale = 1f
                            panOffset = Offset.Zero
                        },
                ) {
                    Text(
                        text = resetLabel,
                        style = NativeTypography.mobile.caption,
                        color = palette.onInverse,
                        modifier = Modifier.padding(horizontal = KoderaTokens.Space.s2, vertical = KoderaTokens.Space.s1),
                    )
                }
            }
        }
    }
}

/**
 * Exclusive, clutter-free full-bleed Picture-in-Picture surface.
 *
 * Security & privacy invariants:
 * - Renders ONLY qualifying remote video feeds (never falls back to local self-preview).
 * - Always renders un-mirrored (`mirrored = false`); system PiP owns Mute & Leave RemoteActions.
 * - When remote feeds disappear or the call ends while in PiP, renders a neutral placeholder so
 *   signed-in workspace UI is NEVER exposed inside the PiP window.
 */
@Composable
internal fun VoiceCallPipOverlay(
    snapshot: VoiceCallSnapshot,
    videoSurface: VoiceVideoSurfaceRenderer?,
    modifier: Modifier = Modifier,
) {
    val palette = LocalKoderaPalette.current
    val pipDescription = stringResource(R.string.voice_call_pip_label)
    val feeds = remember(snapshot.videos) { sortVoiceVideoFeeds(snapshot.videos) }
    val remoteFeed = remember(feeds, snapshot.pinnedVideoKey, snapshot.isActive) {
        if (!snapshot.isActive) {
            null
        } else {
            val spotlight = spotlightOf(feeds, snapshot.pinnedVideoKey)
            spotlight?.takeIf { !it.isLocal } ?: feeds.firstOrNull { !it.isLocal }
        }
    }
    val channelName = snapshot.target?.channelName.orEmpty()

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(palette.inverse)
            .testTag("voice-call-pip-overlay")
            .semantics { contentDescription = pipDescription },
        contentAlignment = Alignment.Center,
    ) {
        if (remoteFeed != null && videoSurface != null) {
            videoSurface(remoteFeed, false, Modifier.fillMaxSize())
        } else {
            val placeholderLabel = if (!snapshot.isActive) {
                stringResource(R.string.voice_call_error_closed)
            } else {
                channelName.ifEmpty { pipDescription }
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
                modifier = Modifier
                    .padding(KoderaTokens.Space.s2)
                    .testTag(if (!snapshot.isActive) "voice-pip-ended-placeholder" else "voice-pip-audio-placeholder"),
            ) {
                KIcon(
                    icon = if (snapshot.isActive) KIconName.Speaker else KIconName.PhoneEnd,
                    contentDescription = null,
                    size = KIconSize.Lg,
                    tint = palette.onInverse,
                )
                Text(
                    text = placeholderLabel,
                    style = NativeTypography.mobile.caption,
                    color = palette.onInverse,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun videoFeedLabel(
    feed: VoiceVideoFeed,
    participantNames: Map<String, String>,
): String {
    if (feed.isLocal) {
        return stringResource(R.string.voice_call_your_camera)
    }
    val displayName = participantNames[feed.userId]
        ?: feed.userId.removePrefix("@").substringBefore(':')
    return if (feed.source == VoiceVideoSource.SCREEN_SHARE) {
        stringResource(R.string.voice_call_screen_of, displayName)
    } else {
        displayName
    }
}

@Composable
private fun VoiceParticipantRow(participant: VoiceParticipant) {
    val palette = LocalKoderaPalette.current
    val initial = participant.displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = KoderaTokens.Space.s1),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
    ) {
        Surface(
            color = if (participant.isSpeaking) palette.okSoft else palette.muted,
            shape = CircleShape,
            border = if (participant.isSpeaking) BorderStroke(2.dp, palette.okInk) else null,
            modifier = Modifier.size(32.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = initial,
                    style = NativeTypography.mobile.caption,
                    color = if (participant.isSpeaking) palette.okInk else palette.ink,
                )
            }
        }
        Text(
            text = participant.displayName,
            style = NativeTypography.mobile.bodyCompact,
            color = palette.ink,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (participant.isSpeaking) {
            Text(
                text = stringResource(R.string.voice_call_speaking),
                style = NativeTypography.mobile.caption,
                color = palette.okInk,
            )
        } else if (participant.isMuted) {
            KIcon(
                icon = KIconName.MicOff,
                contentDescription = stringResource(R.string.voice_call_participant_muted),
                size = KIconSize.Sm,
                tint = palette.ink3,
            )
        }
    }
}

@Composable
private fun VoiceBarCircleButton(
    icon: KIconName,
    contentDescription: String,
    containerColor: androidx.compose.ui.graphics.Color,
    iconTint: androidx.compose.ui.graphics.Color,
    enabled: Boolean,
    onClick: () -> Unit,
    testTag: String,
) {
    Box(
        modifier = Modifier
            .kHitTarget()
            .testTag(testTag)
            .semantics { this.contentDescription = contentDescription }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            color = containerColor,
            shape = CircleShape,
            modifier = Modifier.size(40.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                KIcon(
                    icon = icon,
                    contentDescription = null,
                    size = KIconSize.Md,
                    tint = iconTint,
                )
            }
        }
    }
}

@Composable
private fun rememberElapsedCallDuration(connectedAtEpochMs: Long?, running: Boolean): String? {
    if (connectedAtEpochMs == null) return null
    var nowMs by remember(connectedAtEpochMs) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(connectedAtEpochMs, running) {
        while (running) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }
    val seconds = ((nowMs - connectedAtEpochMs) / 1_000L).coerceAtLeast(0L)
    val mins = seconds / 60L
    val secs = seconds % 60L
    return "%d:%02d".format(mins, secs)
}

@StringRes
internal fun routeLabelRes(route: VoiceAudioRoute): Int = when (route) {
    VoiceAudioRoute.SPEAKER -> R.string.voice_call_route_speaker
    VoiceAudioRoute.EARPIECE -> R.string.voice_call_route_earpiece
    VoiceAudioRoute.BLUETOOTH -> R.string.voice_call_route_bluetooth
    VoiceAudioRoute.WIRED_HEADSET -> R.string.voice_call_route_headset
}

@StringRes
internal fun voiceProblemMessageRes(problem: VoiceCallProblem): Int = when (problem) {
    VoiceCallProblem.CONFIDENTIAL_UNAVAILABLE -> R.string.confidential_unsupported_calls
    VoiceCallProblem.UNAUTHENTICATED -> R.string.voice_call_error_unauthenticated
    VoiceCallProblem.FORBIDDEN -> R.string.voice_call_error_forbidden
    VoiceCallProblem.RATE_LIMITED -> R.string.voice_call_error_rate_limited
    VoiceCallProblem.UNAVAILABLE, VoiceCallProblem.NETWORK, VoiceCallProblem.MALFORMED -> R.string.voice_call_error_unavailable
    VoiceCallProblem.REMOVED -> R.string.voice_call_error_removed
    VoiceCallProblem.ROOM_CLOSED -> R.string.voice_call_error_closed
    VoiceCallProblem.ELSEWHERE -> R.string.voice_call_error_elsewhere
    VoiceCallProblem.CONNECTION_LOST -> R.string.voice_call_error_connection_lost
    VoiceCallProblem.MICROPHONE_DENIED, VoiceCallProblem.MICROPHONE_UNAVAILABLE -> R.string.voice_call_error_microphone
}

@StringRes
internal fun voiceVideoProblemMessageRes(problem: VoiceVideoProblem): Int = when (problem) {
    VoiceVideoProblem.CAMERA_DENIED -> R.string.voice_call_error_camera_denied
    VoiceVideoProblem.CAMERA_UNAVAILABLE -> R.string.voice_call_error_camera_unavailable
    VoiceVideoProblem.CAMERA_IN_USE -> R.string.voice_call_error_camera_in_use
}

internal fun nextVoiceAudioRoute(snapshot: VoiceCallSnapshot): VoiceAudioRoute {
    val routes = snapshot.availableRoutes.toList().ifEmpty {
        listOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.EARPIECE)
    }
    val idx = routes.indexOf(snapshot.audioRoute)
    return routes[(idx + 1) % routes.size]
}
