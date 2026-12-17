package io.kodera.android.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.kodera.android.R
import io.kodera.android.client.VoiceAudioRoute
import io.kodera.android.client.VoiceCallProblem
import io.kodera.android.client.VoiceCallSnapshot
import io.kodera.android.client.VoiceParticipant
import io.kodera.android.client.VoiceSessionPhase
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
                    KIcon(
                        icon = KIconName.Speaker,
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
 * Expanded voice call modal sheet showing participants, active speaker indicators, audio output
 * route picker, mute toggle, and leave action.
 */
@Composable
internal fun VoiceCallSheet(
    snapshot: VoiceCallSnapshot,
    onToggleMute: () -> Unit,
    onSelectAudioRoute: (VoiceAudioRoute) -> Unit,
    onLeave: () -> Unit,
    onDismiss: () -> Unit,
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
            modifier = Modifier.fillMaxWidth().testTag("voice-call-sheet"),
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

internal fun nextVoiceAudioRoute(snapshot: VoiceCallSnapshot): VoiceAudioRoute {
    val routes = snapshot.availableRoutes.toList().ifEmpty {
        listOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.EARPIECE)
    }
    val idx = routes.indexOf(snapshot.audioRoute)
    return routes[(idx + 1) % routes.size]
}
