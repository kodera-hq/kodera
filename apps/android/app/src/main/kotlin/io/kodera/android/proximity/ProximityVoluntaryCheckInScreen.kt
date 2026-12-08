package io.kodera.android.proximity

import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import io.kodera.android.R
import io.kodera.android.ui.theme.CielBadgePill
import io.kodera.android.ui.theme.CielGlassCard
import io.kodera.android.ui.theme.KoderaMotion
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

internal object ProximityVoluntaryPresentation {
    /** Rings on the radar: each a third of a period behind the previous one while it ripples. */
    const val RADAR_RING_COUNT = 3

    fun durationLabelRes(duration: ProximitySessionDuration): Int = when (duration) {
        ProximitySessionDuration.MINUTES_15 -> R.string.proximity_voluntary_duration_15m
        ProximitySessionDuration.MINUTES_30 -> R.string.proximity_voluntary_duration_30m
        ProximitySessionDuration.HOUR_1 -> R.string.proximity_voluntary_duration_1h
        ProximitySessionDuration.HOURS_2 -> R.string.proximity_voluntary_duration_2h
    }

    fun distanceBandLabelRes(band: ProximityDistanceBand): Int = when (band) {
        ProximityDistanceBand.IMMEDIATE -> R.string.proximity_voluntary_band_immediate
        ProximityDistanceBand.NEAR -> R.string.proximity_voluntary_band_near
        ProximityDistanceBand.AMBIENT -> R.string.proximity_voluntary_band_ambient
    }

    /**
     * A distance is claimed only from a measured BLE signal. A peer known without one (checked in through the
     * workspace, or seen on the local network only) shows as checked in, never as near.
     */
    @StringRes
    fun distanceBadgeLabelRes(peer: DiscoveredProximityPeer): Int =
        if (peer.rssiDbm != null) distanceBandLabelRes(peer.distanceBand) else R.string.proximity_voluntary_checked_in_badge

    @StringRes
    fun liveBadgeLabelRes(isSessionActive: Boolean): Int =
        if (isSessionActive) R.string.proximity_voluntary_live_active else R.string.proximity_voluntary_live_ready

    @StringRes
    fun statusBadgeLabelRes(isSessionActive: Boolean, hasRadioWarning: Boolean): Int = when {
        !isSessionActive -> R.string.proximity_voluntary_inactive_badge
        hasRadioWarning -> R.string.proximity_voluntary_network_only_badge
        else -> R.string.proximity_voluntary_active_badge
    }

    /** The radar ripple period, from the motion tokens; `null` means still rings (session off or reduced motion). */
    fun pulsePeriodMillis(isSessionActive: Boolean, animatorDurationScale: Float): Int? =
        if (isSessionActive && KoderaMotion.shouldAnimate(animatorDurationScale)) KoderaTokens.Motion.gentle.settlingMillis * 4 else null

    /** The live badge says Live or Ready; it is hidden while presence cannot be turned on at all. */
    fun showsLiveBadge(isSessionActive: Boolean, canPrepare: Boolean): Boolean = isSessionActive || canPrepare

    /** Shown while the workspace still has to finish setting up before presence can be turned on. */
    fun showsWorkspacePending(isSessionActive: Boolean, preparing: Boolean, canPrepare: Boolean): Boolean =
        !isSessionActive && !preparing && !canPrepare
}

/**
 * Wave 9 voluntary `#proximity` check-in and live nearby radar, consuming `CielGlassCard`, `CielBadgePill`,
 * `LocalKoderaPalette`, `NativeTypography`, and `KoderaTokens`. One tap turns presence on ([onActivate]), one
 * tap turns it off ([onLeave]); without a host action the screen falls back to the controller's own steps.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProximityVoluntaryCheckInScreen(
    controller: VoluntaryProximitySessionController,
    onOpenEphemeralThread: ((DiscoveredProximityPeer) -> Unit)? = null,
    onStartDirectCall: ((DiscoveredProximityPeer) -> Unit)? = null,
    onPrepareConsent: (() -> Unit)? = null,
    preparing: Boolean = false,
    statusMessage: Int? = null,
    statusNoteIsShared: Boolean = false,
    modifier: Modifier = Modifier,
    onActivate: (() -> Unit)? = null,
    onLeave: (() -> Unit)? = null,
    canPrepare: Boolean = true,
    /** The resolved room label for the peer thread action, `#proximity` or `#general` say. */
    textChannelLabel: String? = null,
    /** The resolved room label for the peer call action. */
    audioChannelLabel: String? = null,
    /** A host that keeps this screen in a tab clears provisioning itself: switching tabs is not leaving. */
    clearsProvisioningOnDisappear: Boolean = true,
) {
    val palette = LocalKoderaPalette.current
    val context = LocalContext.current
    val animatorScale = remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f)
        }.getOrDefault(1.0f)
    }
    val clearsOnDispose by rememberUpdatedState(clearsProvisioningOnDisappear)
    DisposableEffect(controller) {
        onDispose { if (clearsOnDispose) controller.clearProvisioning() }
    }
    val active = controller.isSessionActive
    val activate: () -> Unit = {
        when {
            onActivate != null -> onActivate()
            onPrepareConsent != null && (controller.organisationId == null || controller.missingRuntimePermissions.isNotEmpty() ||
                !controller.hasForegroundConsent) -> onPrepareConsent()
            else -> runCatching {
                if (!controller.hasForegroundConsent) controller.grantForegroundConsent()
                controller.startVoluntarySession()
            }
        }
    }
    val leave: () -> Unit = { if (onLeave != null) onLeave() else controller.leaveProximity() }

    CielGlassCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(KoderaTokens.Space.s5),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.proximity_voluntary_title),
                    style = NativeTypography.heading,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                if (ProximityVoluntaryPresentation.showsLiveBadge(active, canPrepare)) LiveBadge(active)
            }

            ProximityRadarBeacon(
                active = active,
                peerCount = controller.peers.size,
                pulsePeriodMillis = ProximityVoluntaryPresentation.pulsePeriodMillis(active, animatorScale),
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            Text(
                text = stringResource(ProximityVoluntaryPresentation.statusBadgeLabelRes(active, controller.lastRadioWarning != null)),
                style = NativeTypography.caption,
                color = palette.ink2,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )

            Surface(color = palette.sunken, shape = RoundedCornerShape(KoderaTokens.Radius.md),
                border = BorderStroke(Dp.Hairline, palette.borderSoft)) {
                Text(
                    text = stringResource(R.string.proximity_voluntary_pledge),
                    style = NativeTypography.caption,
                    color = palette.ink2,
                    modifier = Modifier.fillMaxWidth().padding(KoderaTokens.Space.s3),
                )
            }

            if (controller.missingRuntimePermissions.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                    Text(
                        text = stringResource(R.string.proximity_voluntary_permissions_missing),
                        style = NativeTypography.caption,
                        color = palette.warnInk,
                    )
                    if (onPrepareConsent != null) {
                        OutlinedButton(
                            onClick = onPrepareConsent,
                            enabled = !preparing && canPrepare,
                            modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12),
                        ) {
                            Text(
                                text = stringResource(R.string.proximity_voluntary_grant_radio_action),
                                style = NativeTypography.emphasis,
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                Text(
                    text = stringResource(R.string.proximity_voluntary_duration_label),
                    style = NativeTypography.caption,
                    color = palette.ink3,
                )
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                    verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                ) {
                    for (preset in ProximitySessionDuration.entries) {
                        val selected = controller.selectedDuration == preset
                        OutlinedButton(
                            onClick = { controller.selectedDuration = preset },
                            enabled = !active,
                            modifier = Modifier.semantics {
                                this.selected = selected
                                this.role = Role.RadioButton
                            },
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (selected) palette.action else palette.muted,
                                contentColor = if (selected) palette.onInverse else palette.accentInk,
                            ),
                        ) {
                            Text(
                                text = stringResource(ProximityVoluntaryPresentation.durationLabelRes(preset)),
                                style = NativeTypography.monoCaption,
                            )
                        }
                    }
                }
            }

            if (statusNoteIsShared) {
                Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                    OutlinedTextField(
                        value = controller.statusNote,
                        onValueChange = { next ->
                            if (next.length <= ProximityRadioConstants.MAX_STATUS_NOTE_LENGTH) {
                                controller.statusNote = next
                            }
                        },
                        enabled = !active,
                        singleLine = true,
                        label = { Text(stringResource(R.string.proximity_voluntary_note_label)) },
                        placeholder = { Text(stringResource(R.string.proximity_voluntary_note_placeholder)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = stringResource(R.string.proximity_voluntary_note_audience),
                        style = NativeTypography.caption,
                        color = palette.ink3,
                    )
                }
            }

            if (active) {
                val leaveHint = stringResource(R.string.proximity_voluntary_leave_hint)
                OutlinedButton(
                    onClick = leave,
                    modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)
                        .semantics { contentDescription = leaveHint },
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = palette.badSoft,
                        contentColor = palette.badInk,
                    ),
                ) {
                    Text(text = stringResource(R.string.proximity_voluntary_leave), style = NativeTypography.emphasis)
                }
            } else {
                val activateHint = stringResource(R.string.proximity_voluntary_activate_hint)
                Button(
                    onClick = activate,
                    enabled = !preparing && canPrepare,
                    modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)
                        .semantics { contentDescription = activateHint },
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                        if (preparing) {
                            CircularProgressIndicator(modifier = Modifier.size(KoderaTokens.Space.s4).clearAndSetSemantics {},
                                color = palette.onInverse, strokeWidth = KoderaTokens.Space.s1 / 2)
                        } else {
                            Icon(painterResource(R.drawable.around_me_antenna), contentDescription = null,
                                modifier = Modifier.size(KoderaTokens.Space.s5))
                        }
                        Text(text = stringResource(R.string.proximity_voluntary_activate), style = NativeTypography.emphasis)
                    }
                }
            }

            if (preparing) {
                Text(stringResource(R.string.proximity_voluntary_preparing), style = NativeTypography.caption, color = palette.ink2,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (ProximityVoluntaryPresentation.showsWorkspacePending(active, preparing, canPrepare)) {
                Text(stringResource(R.string.proximity_voluntary_workspace_pending), style = NativeTypography.caption, color = palette.ink3)
            }
            if (statusMessage != null || controller.lastError != null) {
                Text(stringResource(statusMessage ?: R.string.proximity_voluntary_radio_unavailable),
                    style = NativeTypography.caption, color = palette.warnInk,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }

            HorizontalDivider(color = palette.borderSoft)

            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = stringResource(R.string.proximity_voluntary_peers_heading),
                    style = NativeTypography.emphasis,
                    modifier = Modifier.semantics { heading() },
                )
                if (controller.peers.isNotEmpty()) {
                    CielBadgePill(label = controller.peers.size.toString(), containerColor = palette.accentSoft,
                        contentColor = palette.accentInk, modifier = Modifier.clearAndSetSemantics {})
                }
            }

            if (controller.peers.isEmpty()) {
                Text(
                    text = stringResource(R.string.proximity_voluntary_peers_empty),
                    style = NativeTypography.caption,
                    color = palette.ink3,
                )
            } else {
                for (peer in controller.peers) {
                    PeerRadarCard(
                        peer = peer,
                        onOpenEphemeralThread = onOpenEphemeralThread,
                        onStartDirectCall = onStartDirectCall,
                        textChannelLabel = textChannelLabel,
                        audioChannelLabel = audioChannelLabel,
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveBadge(active: Boolean) {
    val palette = LocalKoderaPalette.current
    Surface(
        color = if (active) palette.okSoft else palette.muted,
        contentColor = if (active) palette.okInk else palette.ink2,
        shape = RoundedCornerShape(KoderaTokens.Radius.full),
        border = BorderStroke(Dp.Hairline, if (active) palette.okBorder else palette.borderSoft),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s1)
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
        ) {
            Box(Modifier.size(KoderaTokens.Space.s2).background(if (active) palette.ok else palette.ink3, CircleShape))
            Text(stringResource(ProximityVoluntaryPresentation.liveBadgeLabelRes(active)), style = NativeTypography.caption,
                color = if (active) palette.okInk else palette.ink2)
        }
    }
}

/**
 * Concentric hairline rings around the antenna beacon. While a session runs the rings ripple outward;
 * with [pulsePeriodMillis] `null` (session off, or the system's animations removed) they stand still.
 */
@Composable
private fun ProximityRadarBeacon(active: Boolean, peerCount: Int, pulsePeriodMillis: Int?, modifier: Modifier = Modifier) {
    val palette = LocalKoderaPalette.current
    val outerDiameter = KoderaTokens.Space.s12 * 3
    val coreDiameter = KoderaTokens.Space.s12 + KoderaTokens.Space.s2
    val phase: Float? = if (pulsePeriodMillis != null) {
        val transition = rememberInfiniteTransition(label = "proximityRadar")
        val value by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(pulsePeriodMillis, easing = LinearEasing), RepeatMode.Restart),
            label = "proximityRadarPhase",
        )
        value
    } else {
        null
    }
    val ringCount = ProximityVoluntaryPresentation.RADAR_RING_COUNT
    val pulseColor = palette.accentInk
    val restingInner = palette.accentSoft.copy(alpha = if (active) 1f else 0.4f)
    val restingRing = palette.borderSoft
    val restingOuter = palette.border
    Box(modifier = modifier.size(outerDiameter).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val hairline = Stroke(width = 1f)
            val maxRadius = size.minDimension / 2f
            for (ring in 0 until ringCount) {
                if (phase != null) {
                    val progress = (phase + ring.toFloat() / ringCount) % 1f
                    drawCircle(color = pulseColor.copy(alpha = 1f - progress), radius = maxRadius * (0.3f + 0.7f * progress),
                        style = hairline)
                } else {
                    val radius = maxRadius * (ring + 1).toFloat() / ringCount
                    if (ring == 0) drawCircle(color = restingInner, radius = radius)
                    drawCircle(color = if (ring == ringCount - 1) restingOuter else restingRing, radius = radius, style = hairline)
                }
            }
        }
        Surface(
            modifier = Modifier.size(coreDiameter),
            shape = CircleShape,
            color = if (active) palette.accentSoft else palette.muted,
            border = BorderStroke(Dp.Hairline, if (active) palette.accentInk else palette.border),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.around_me_antenna), contentDescription = null,
                    modifier = Modifier.size(KoderaTokens.Space.s6), tint = if (active) palette.accentInk else palette.ink3)
            }
        }
        if (active && peerCount > 0) {
            Box(modifier = Modifier.size(coreDiameter), contentAlignment = Alignment.TopEnd) {
                Surface(color = palette.action, contentColor = palette.onInverse, shape = RoundedCornerShape(KoderaTokens.Radius.full)) {
                    Text(peerCount.toString(), style = NativeTypography.monoCaption, color = palette.onInverse,
                        modifier = Modifier.padding(horizontal = KoderaTokens.Space.s1 + KoderaTokens.Space.s1 / 2))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PeerRadarCard(
    peer: DiscoveredProximityPeer,
    onOpenEphemeralThread: ((DiscoveredProximityPeer) -> Unit)?,
    onStartDirectCall: ((DiscoveredProximityPeer) -> Unit)?,
    textChannelLabel: String?,
    audioChannelLabel: String?,
) {
    val palette = LocalKoderaPalette.current

    Surface(color = palette.sunken, shape = RoundedCornerShape(KoderaTokens.Radius.md),
        border = BorderStroke(Dp.Hairline, palette.borderSoft)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(KoderaTokens.Space.s3),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
        ) {
            Row(
                modifier = Modifier.semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
            ) {
                Box(
                    modifier = Modifier.size(KoderaTokens.Space.s10).background(palette.accentSoft, CircleShape)
                        .clearAndSetSemantics {},
                    contentAlignment = Alignment.Center,
                ) {
                    Text(peer.handle.take(1).uppercase(), style = NativeTypography.emphasis, color = palette.accentInk)
                }
                Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1)) {
                    Text(text = peer.handle, style = NativeTypography.monoBody, color = palette.ink, maxLines = 1)
                    if (peer.statusNote.isNotEmpty()) {
                        Text(text = peer.statusNote, style = NativeTypography.caption, color = palette.ink2)
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
                        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
                    ) {
                        CielBadgePill(
                            label = stringResource(ProximityVoluntaryPresentation.distanceBadgeLabelRes(peer)),
                            containerColor = palette.accentSoft,
                            contentColor = palette.accentInk,
                        )
                        if (peer.viaMdnsLan) {
                            CielBadgePill(
                                label = stringResource(R.string.proximity_voluntary_lan_badge),
                                containerColor = palette.t1Bg,
                                contentColor = palette.t1Fg,
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            ) {
                OutlinedButton(
                    onClick = { onOpenEphemeralThread?.invoke(peer) },
                    enabled = onOpenEphemeralThread != null,
                    modifier = Modifier.weight(1f).heightIn(min = KoderaTokens.Space.s10),
                ) {
                    Text(
                        text = textChannelLabel ?: stringResource(R.string.proximity_voluntary_open_thread),
                        style = NativeTypography.caption,
                        color = palette.accentInk,
                        maxLines = 1,
                    )
                }
                OutlinedButton(
                    onClick = { onStartDirectCall?.invoke(peer) },
                    enabled = onStartDirectCall != null,
                    modifier = Modifier.weight(1f).heightIn(min = KoderaTokens.Space.s10),
                ) {
                    Text(
                        text = audioChannelLabel ?: stringResource(R.string.proximity_voluntary_start_call),
                        style = NativeTypography.caption,
                        color = palette.accentInk,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
