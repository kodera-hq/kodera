package io.kodera.android.session

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import io.kodera.android.entry.KoderaMonogramTile
import io.kodera.android.proximity.DiscoveredProximityPeer
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import io.kodera.android.R
import io.kodera.android.client.ChannelPollSession
import io.kodera.android.client.DocsWorkspaceSession
import io.kodera.android.client.ProximityCheckInSession
import io.kodera.android.client.SoundPreferencesSession
import io.kodera.android.client.VoiceCallDockSession
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.client.WorkspacePreferencesScope
import io.kodera.android.client.WorkspacePreferencesSession
import io.kodera.android.client.WorkspaceSetupState
import io.kodera.android.client.WorkspaceState
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.CommunityChannelVisibility
import io.kodera.android.domain.CommunityWorkspaceBlueprint
import io.kodera.android.proximity.ProximityVoluntaryCheckInScreen
import io.kodera.android.proximity.VoluntaryProximitySessionController
import io.kodera.android.ui.theme.CielBadgePill
import io.kodera.android.ui.theme.CielGlassCard
import io.kodera.android.ui.theme.KoderaMotion
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

/** The three destinations of the signed-in workspace shell. */
enum class WorkspaceTab(@param:StringRes val label: Int) {
    CHANNELS(R.string.workspace_tab_channels),
    PROXIMITY(R.string.workspace_tab_proximity),
    PROFILE(R.string.workspace_tab_profile),
}

/**
 * Current member and organisation channels. Once the member and workspace are known, a three-tab shell
 * (Channels, Proximity, Profile); before that, one column with the member state and sign-out.
 */
@Composable
fun SignedInScreen(
    member: MemberState,
    workspace: WorkspaceViewState,
    onRetry: () -> Unit,
    onCheckAgain: () -> Unit,
    onWorkspaceRetry: () -> Unit,
    onSignOut: () -> Unit,
    proximitySession: ProximityCheckInSession? = null,
    voiceCallSession: VoiceCallDockSession? = null,
    docsSession: DocsWorkspaceSession? = null,
    soundPreferencesSession: SoundPreferencesSession? = null,
    pollSession: ChannelPollSession? = null,
    workspacePreferencesSession: WorkspacePreferencesSession? = null,
    telecomCoordinator: TelecomPushCoordinator? = null,
    proximityV2Controller: ProximityV2CheckInController? = null,
    voluntaryProximityController: VoluntaryProximitySessionController? = null,
    proximityPreparing: Boolean = false,
    proximityMessage: Int? = null,
    onProximityConsent: (() -> Unit)? = null,
    inviteCoordinator: ChannelInviteCoordinator? = null,
    passkeyCoordinator: PasskeySessionCoordinator? = null,
    onCopyInviteText: ((String) -> Unit)? = null,
    activeConversation: ChannelConversationController? = null,
    onOpenChannel: ((WorkspaceChannel, String) -> Unit)? = null,
    onCloseChannel: (() -> Unit)? = null,
    onActivateProximity: (() -> Unit)? = null,
    onLeaveProximity: (() -> Unit)? = null,
    canActivateProximity: Boolean = true,
    proximityTextChannelLabel: String? = null,
    proximityAudioChannelLabel: String? = null,
    onOpenProximityThread: ((DiscoveredProximityPeer) -> Unit)? = null,
    onStartProximityCall: ((DiscoveredProximityPeer) -> Unit)? = null,
) {
    val context = LocalContext.current
    val animatorScale = remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f)
        }.getOrDefault(1.0f)
    }
    // One owner for the #proximity presence: switching tabs or opening a conversation keeps it alive, and
    // only leaving the signed-in shell itself ends it. An Activity recreated for a configuration change
    // (rotation, say) is not leaving: the controller outlives it and the new composition picks it up.
    val currentOnLeaveProximity by rememberUpdatedState(onLeaveProximity)
    val hostActivity = remember(context) { context.findActivity() }
    DisposableEffect(Unit) {
        onDispose { if (hostActivity?.isChangingConfigurations != true) currentOnLeaveProximity?.invoke() }
    }
    var navigation by rememberSaveable(stateSaver = listSaver<WorkspaceNavigationState, String>(
        save = { listOf(it.selectedTab.name, it.proximityOrigin.name) },
        restore = { WorkspaceNavigationState(WorkspaceTab.valueOf(it[0]), WorkspaceTab.valueOf(it[1])) },
    )) { mutableStateOf(WorkspaceNavigationState()) }
    val conversationTarget = if (activeConversation != null && onCloseChannel != null) activeConversation else null
    val navigateBack: () -> Unit = {
        navigation = navigation.back(conversationTarget != null)
        if (conversationTarget != null) onCloseChannel?.invoke()
    }
    BackHandler(enabled = navigation.canGoBack(conversationTarget != null) &&
        (conversationTarget != null || (member is MemberState.Loaded && workspace != WorkspaceViewState.Hidden))) {
        navigateBack()
    }
    AnimatedContent(
        targetState = conversationTarget,
        transitionSpec = {
            if (KoderaMotion.shouldAnimate(animatorScale)) {
                fadeIn(animationSpec = KoderaMotion.gentleSpring()) togetherWith
                    fadeOut(animationSpec = KoderaMotion.snappySpring())
            } else {
                EnterTransition.None togetherWith ExitTransition.None
            }
        },
        contentKey = { it?.scope?.key },
        label = "signedInSurfaceTransition",
    ) { targetConversation ->
        if (targetConversation != null && onCloseChannel != null) {
            ChannelConversationScreen(
                controller = targetConversation,
                onBack = navigateBack,
            )
            return@AnimatedContent
        }
        val palette = LocalKoderaPalette.current
        val loadedOrganisationId = (workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId
        Surface(modifier = Modifier.fillMaxSize(), color = palette.page, contentColor = palette.ink) {
            if (member !is MemberState.Loaded || workspace == WorkspaceViewState.Hidden) {
                ShellColumn(applyInsets = true) {
                    SessionHeader()
                    MemberGlassCard(member, onRetry, onCheckAgain)
                    SignOutBlock(onSignOut)
                }
                return@Surface
            }
            Column(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                        .imePadding(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    when (navigation.selectedTab) {
                        WorkspaceTab.CHANNELS -> ShellColumn {
                            WorkspaceHeader(member = member, workspace = workspace, onRefresh = onWorkspaceRetry)
                            if (voluntaryProximityController != null) {
                                ProximityQuickCard(
                                    controller = voluntaryProximityController,
                                    onOpen = { navigation = navigation.select(WorkspaceTab.PROXIMITY) },
                                )
                            }
                            WorkspaceSection(
                                state = workspace,
                                onRetry = onWorkspaceRetry,
                                inviteCoordinator = inviteCoordinator,
                                onCopyInviteText = onCopyInviteText,
                                onOpenChannel = onOpenChannel,
                            )
                        }
                        WorkspaceTab.PROXIMITY -> ShellColumn {
                            if (workspace is WorkspaceViewState.Loaded && workspace.snapshot.id != null &&
                                voluntaryProximityController != null && (voluntaryProximityController.organisationId == null ||
                                    voluntaryProximityController.organisationId == workspace.snapshot.id)) {
                                ProximityVoluntaryCheckInScreen(
                                    controller = voluntaryProximityController,
                                    onOpenEphemeralThread = onOpenProximityThread,
                                    onStartDirectCall = onStartProximityCall,
                                    onPrepareConsent = onProximityConsent,
                                    preparing = proximityPreparing,
                                    statusMessage = proximityMessage,
                                    statusNoteIsShared = true,
                                    onActivate = onActivateProximity,
                                    onLeave = onLeaveProximity,
                                    canPrepare = canActivateProximity,
                                    textChannelLabel = proximityTextChannelLabel,
                                    audioChannelLabel = proximityAudioChannelLabel,
                                    clearsProvisioningOnDisappear = false,
                                )
                            } else {
                                Text(stringResource(R.string.proximity_voluntary_workspace_pending), style = NativeTypography.body,
                                    color = palette.ink2)
                            }
                            ProximityCheckInCard(
                                session = proximitySession?.takeIf {
                                    workspace is WorkspaceViewState.Loaded && it.organisationId == workspace.snapshot.organisationId
                                },
                                organisationId = loadedOrganisationId,
                                v2Controller = proximityV2Controller,
                            )
                        }
                        WorkspaceTab.PROFILE -> ShellColumn {
                            SessionHeader()
                            MemberGlassCard(member, onRetry, onCheckAgain)
                            CommunityWorkspaceCard(
                                organisationId = loadedOrganisationId,
                                inviteCoordinator = inviteCoordinator,
                                onCopyText = onCopyInviteText,
                            )
                            VoiceCallDockCard(
                                session = voiceCallSession?.takeIf { session ->
                                    workspace is WorkspaceViewState.Loaded && session.scope.organisationId == workspace.snapshot.organisationId &&
                                        (workspace.snapshot.categories.flatMap { it.channels } + workspace.snapshot.uncategorisedChannels).any {
                                            it.id == session.scope.channelId && it.kind == ChannelKind.AUDIO &&
                                                it.lifecycle == WorkspaceChannelLifecycle.ACTIVE
                                        }
                                },
                                telecomCoordinator = telecomCoordinator,
                            )
                            PasskeyDeviceBindingCard(coordinator = passkeyCoordinator)
                            DocsWorkspaceCard(docsSession?.takeIf { session ->
                                workspace is WorkspaceViewState.Loaded && session.scope.organisationId == workspace.snapshot.organisationId &&
                                    (workspace.snapshot.categories.flatMap { it.channels } + workspace.snapshot.uncategorisedChannels).any {
                                        it.id == session.scope.channelId && it.kind == ChannelKind.TEXT &&
                                            it.lifecycle == WorkspaceChannelLifecycle.ACTIVE
                                    }
                            })
                            SoundPreferencesCard(soundPreferencesSession?.takeIf {
                                workspace is WorkspaceViewState.Loaded && it.scope.organisationId == workspace.snapshot.organisationId
                            })
                            ChannelPollCard(pollSession?.takeIf { session ->
                                workspace is WorkspaceViewState.Loaded && session.scope.organisationId == workspace.snapshot.organisationId &&
                                    (workspace.snapshot.categories.flatMap { it.channels } + workspace.snapshot.uncategorisedChannels).any {
                                        it.id == session.scope.channelId && it.kind == ChannelKind.TEXT &&
                                            it.lifecycle == WorkspaceChannelLifecycle.ACTIVE
                                    }
                            })
                            WorkspacePreferencesCard(workspacePreferencesSession?.takeIf { session ->
                                workspace is WorkspaceViewState.Loaded && session.scope.organisationId == workspace.snapshot.organisationId &&
                                    (workspace.snapshot.categories.flatMap { it.channels } + workspace.snapshot.uncategorisedChannels).any {
                                        it.id == session.scope.channelId && it.kind == ChannelKind.TEXT &&
                                            it.lifecycle == WorkspaceChannelLifecycle.ACTIVE
                                    }
                            }, previewScope = (workspace as? WorkspaceViewState.Loaded)?.snapshot?.let { snapshot ->
                                (snapshot.categories.flatMap { it.channels } + snapshot.uncategorisedChannels).firstOrNull {
                                    it.kind == ChannelKind.TEXT && it.lifecycle == WorkspaceChannelLifecycle.ACTIVE
                                }?.let { channel -> runCatching { WorkspacePreferencesScope(snapshot.organisationId, channel.id) }.getOrNull() }
                            })
                            SignOutBlock(onSignOut)
                        }
                    }
                }
                WorkspaceNavigationBar(selected = navigation.selectedTab, onSelect = { navigation = navigation.select(it) })
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * One scrollable, width-bounded column of the shell. Inside the tabs the shell has already applied the system
 * insets above the navigation bar, so a tab column applies none of its own.
 */
@Composable
private fun ShellColumn(applyInsets: Boolean = false, content: @Composable () -> Unit) {
    Box(modifier = Modifier.fillMaxSize().let { if (applyInsets) it.windowInsetsPadding(WindowInsets.safeDrawing) else it },
        contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.widthIn(max = KoderaTokens.Space.shellDocumentMinWidth).fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = KoderaTokens.Space.s6, vertical = KoderaTokens.Space.s8),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s8),
        ) { content() }
    }
}

@Composable
private fun SessionHeader() {
    val palette = LocalKoderaPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4)) {
        Text(stringResource(R.string.brand_name), style = NativeTypography.wordmark, color = palette.action,
            modifier = Modifier.semantics { heading() })
        Text(stringResource(R.string.session_title), style = NativeTypography.title, modifier = Modifier.semantics { heading() })
    }
}

@Composable
private fun MemberGlassCard(member: MemberState, onRetry: () -> Unit, onCheckAgain: () -> Unit) {
    CielGlassCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(KoderaTokens.Space.s5)
                .semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
        ) { MemberCard(member, onRetry, onCheckAgain) }
    }
}

@Composable
private fun SignOutBlock(onSignOut: () -> Unit) {
    val palette = LocalKoderaPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
        OutlinedButton(onClick = onSignOut, modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)) {
            // Ink, not the danger role: bad on page is under 4.5:1 in the dark palettes.
            Text(stringResource(R.string.session_sign_out), style = NativeTypography.emphasis, color = palette.ink)
        }
        Text(stringResource(R.string.session_sign_out_hint), style = NativeTypography.caption, color = palette.ink3)
    }
}

/** Monogram, organisation name and a compact refresh of the member and channel chain. */
@Composable
private fun WorkspaceHeader(member: MemberState.Loaded, workspace: WorkspaceViewState, onRefresh: () -> Unit) {
    val palette = LocalKoderaPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
    ) {
        KoderaMonogramTile(tileSize = KoderaTokens.Space.s10)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1)) {
            Text(member.organisation ?: stringResource(R.string.brand_name), style = NativeTypography.heading, maxLines = 1,
                modifier = Modifier.semantics { heading() })
            Text(stringResource(R.string.workspace_title), style = NativeTypography.caption, color = palette.ink2, maxLines = 1)
        }
        val refreshing = workspace == WorkspaceViewState.Loading
        OutlinedButton(
            onClick = onRefresh,
            enabled = !refreshing,
            contentPadding = PaddingValues(horizontal = KoderaTokens.Space.s3),
            modifier = Modifier.heightIn(min = KoderaTokens.Space.s10),
        ) {
            if (refreshing) {
                CircularProgressIndicator(modifier = Modifier.size(KoderaTokens.Space.s4).clearAndSetSemantics {},
                    color = palette.accentInk, strokeWidth = KoderaTokens.Space.s1 / 2)
            } else {
                Text(stringResource(R.string.workspace_refresh), style = NativeTypography.caption, color = palette.accentInk)
            }
        }
    }
}

/** The `#proximity` entry of the channel list: it opens the Proximity tab, and says whether presence is on. */
@Composable
private fun ProximityQuickCard(controller: VoluntaryProximitySessionController, onOpen: () -> Unit) {
    val palette = LocalKoderaPalette.current
    val active = controller.isSessionActive
    val peerCount = controller.peers.size
    val hasLocalObservation = controller.peers.any { it.rssiDbm != null || it.viaMdnsLan }
    val hint = stringResource(R.string.workspace_proximity_card_hint)
    Surface(
        color = palette.surface,
        shape = RoundedCornerShape(KoderaTokens.Radius.lg),
        border = BorderStroke(Dp.Hairline, if (active) palette.okBorder else palette.borderSoft),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(KoderaTokens.Radius.lg))
            .clickable(onClickLabel = hint, role = Role.Button, onClick = onOpen)
            .semantics(mergeDescendants = true) {},
    ) {
        Row(
            modifier = Modifier.padding(KoderaTokens.Space.s4),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
        ) {
            Box(
                modifier = Modifier.size(KoderaTokens.Space.s12)
                    .background(if (active) palette.okSoft else palette.accentSoft, RoundedCornerShape(KoderaTokens.Radius.md)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.around_me_antenna), contentDescription = null,
                    modifier = Modifier.size(KoderaTokens.Space.s6), tint = if (active) palette.okInk else palette.accentInk)
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1)) {
                Text(stringResource(R.string.workspace_proximity_card_title), style = NativeTypography.emphasis, color = palette.ink)
                Text(stringResource(ProximityQuickCardPresentation.subtitleRes(active, peerCount, hasLocalObservation)),
                    style = NativeTypography.caption, color = palette.ink2)
            }
            if (active && peerCount > 0) {
                CielBadgePill(label = peerCount.toString(), containerColor = palette.action, contentColor = palette.onInverse,
                    modifier = Modifier.clearAndSetSemantics {})
            }
            Text("›", style = NativeTypography.heading, color = palette.ink3, modifier = Modifier.clearAndSetSemantics {})
        }
    }
}

internal object ProximityQuickCardPresentation {
    @StringRes
    fun subtitleRes(isSessionActive: Boolean, peerCount: Int, hasLocalObservation: Boolean = false): Int = when {
        !isSessionActive -> R.string.workspace_proximity_card_idle
        peerCount > 0 && hasLocalObservation -> R.string.workspace_proximity_card_peers
        peerCount > 0 -> R.string.workspace_proximity_card_checked_in
        else -> R.string.workspace_proximity_card_active
    }
}

/** Channels, Proximity and Profile on the Linear Dark Precision surface. */
@Composable
private fun WorkspaceNavigationBar(selected: WorkspaceTab, onSelect: (WorkspaceTab) -> Unit) {
    val palette = LocalKoderaPalette.current
    val colors = NavigationBarItemDefaults.colors(
        selectedIconColor = palette.accentInk,
        selectedTextColor = palette.ink,
        indicatorColor = palette.accentSoft,
        unselectedIconColor = palette.ink3,
        unselectedTextColor = palette.ink3,
    )
    Column {
        HorizontalDivider(color = palette.borderSoft)
        NavigationBar(containerColor = palette.surface, contentColor = palette.ink) {
            for (tab in WorkspaceTab.entries) {
                NavigationBarItem(
                    selected = selected == tab,
                    onClick = { onSelect(tab) },
                    icon = { WorkspaceTabIcon(tab) },
                    label = { Text(stringResource(tab.label), style = NativeTypography.caption) },
                    colors = colors,
                )
            }
        }
    }
}

@Composable
private fun WorkspaceTabIcon(tab: WorkspaceTab) {
    val tint = LocalContentColor.current
    when (tab) {
        WorkspaceTab.CHANNELS -> Text("#", style = NativeTypography.heading, color = tint, modifier = Modifier.clearAndSetSemantics {})
        WorkspaceTab.PROXIMITY -> Icon(painterResource(R.drawable.around_me_antenna), contentDescription = null,
            modifier = Modifier.size(KoderaTokens.Space.s6), tint = tint)
        WorkspaceTab.PROFILE -> Canvas(modifier = Modifier.size(KoderaTokens.Space.s6)) {
            // A head and shoulders in two strokes: the tab needs no icon library.
            val stroke = Stroke(width = size.minDimension / 12f)
            drawCircle(color = tint, radius = size.minDimension / 5f, center = Offset(size.width / 2f, size.height * 0.34f), style = stroke)
            drawArc(color = tint, startAngle = 180f, sweepAngle = 180f, useCenter = false,
                topLeft = Offset(size.width * 0.18f, size.height * 0.62f), size = Size(size.width * 0.64f, size.height * 0.56f), style = stroke)
        }
    }
}

/** Launch, while the sealed session is read back: progress, never a blank screen. */
@Composable
fun RestoringScreen() {
    val palette = LocalKoderaPalette.current
    Surface(modifier = Modifier.fillMaxSize(), color = palette.page, contentColor = palette.ink) {
        Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.padding(KoderaTokens.Space.s6).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(KoderaTokens.Space.s6).clearAndSetSemantics {},
                    color = palette.accentInk)
                Text(stringResource(R.string.session_restoring), style = NativeTypography.body, color = palette.ink2)
            }
        }
    }
}

@Composable
private fun MemberCard(member: MemberState, onRetry: () -> Unit, onCheckAgain: () -> Unit) {
    val palette = LocalKoderaPalette.current
    when (member) {
        MemberState.Loading -> {
            // The text says it once; the spinner itself is silent to TalkBack. accentInk, not action:
            // action on the dark surface is under 3:1.
            CircularProgressIndicator(modifier = Modifier.size(KoderaTokens.Space.s6).clearAndSetSemantics {},
                color = palette.accentInk)
            Text(stringResource(R.string.session_loading), style = NativeTypography.body, color = palette.ink2)
        }
        is MemberState.Loaded -> {
            Column(modifier = Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                Text(stringResource(R.string.session_member), style = NativeTypography.caption, color = palette.ink3)
                Text(member.name, style = NativeTypography.heading)
            }
            member.organisation?.let { organisation ->
                Column(modifier = Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                    Text(stringResource(R.string.session_organisation), style = NativeTypography.caption, color = palette.ink3)
                    Text(organisation, style = NativeTypography.emphasis)
                }
            }
        }
        MemberState.CoreUnavailable -> {
            Text(stringResource(R.string.session_core_unavailable), style = NativeTypography.body, color = palette.ink2)
            OutlinedButton(onClick = onRetry, modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)) {
                // accentInk, not action: action on surface is under 4.5:1 in the dark palettes.
                Text(stringResource(R.string.session_retry), style = NativeTypography.emphasis, color = palette.accentInk)
            }
        }
        // A 403 is an answer, not an outage, and never a dead end: Check again, and sign-out below. An owner's
        // claim is finished on the web, never in the app; that changes Core's answer, so coming back to the app
        // checks again too (the Activity's resume). The app is a companion: it opens no page outside sign-in, so
        // it offers no link to the Console, where the organisation's commercial pages live.
        MemberState.NoOrganisationYet -> {
            Text(stringResource(R.string.session_no_organisation), style = NativeTypography.body, color = palette.ink2)
            OutlinedButton(onClick = onCheckAgain, modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)) {
                // accentInk, not action: action on surface is under 4.5:1 in the dark palettes.
                Text(stringResource(R.string.session_check_again), style = NativeTypography.emphasis, color = palette.accentInk)
            }
            Text(stringResource(R.string.session_check_again_hint), style = NativeTypography.caption, color = palette.ink3)
        }
    }
}

/** One status-only live region, never the channel list or its surrounding controls. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkspaceSection(
    state: WorkspaceViewState,
    onRetry: () -> Unit,
    inviteCoordinator: ChannelInviteCoordinator? = null,
    onCopyInviteText: ((String) -> Unit)? = null,
    onOpenChannel: ((WorkspaceChannel, String) -> Unit)? = null,
) {
    val palette = LocalKoderaPalette.current
    val loadedOrganisationId = (state as? WorkspaceViewState.Loaded)?.snapshot?.organisationId
    var workspaceSheetContext by remember(loadedOrganisationId) { mutableStateOf<ChannelInviteContext?>(null) }
    val currentSheetContext by rememberUpdatedState(workspaceSheetContext)

    DisposableEffect(loadedOrganisationId, inviteCoordinator) {
        onDispose {
            val active = currentSheetContext
            if (active != null && inviteCoordinator != null) {
                inviteCoordinator.dismissSheet(active)
            }
        }
    }

    CielGlassCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(KoderaTokens.Space.s5),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
        ) {
            Text(stringResource(R.string.workspace_title), style = NativeTypography.heading,
                modifier = Modifier.semantics { heading() })
            Text(stringResource(R.string.workspace_open_channel_hint), style = NativeTypography.caption, color = palette.ink2)
            val status = when (state) {
                WorkspaceViewState.Hidden -> null
                WorkspaceViewState.Loading -> R.string.workspace_loading
                is WorkspaceViewState.Unavailable -> state.message
                is WorkspaceViewState.Loaded -> R.string.workspace_updated
            }
            if (state == WorkspaceViewState.Loading) {
                CircularProgressIndicator(modifier = Modifier.size(KoderaTokens.Space.s6).clearAndSetSemantics {},
                    color = palette.accentInk)
            }
            if (status != null) Text(stringResource(status), style = NativeTypography.body, color = palette.ink2,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (state is WorkspaceViewState.Unavailable) {
                OutlinedButton(onClick = onRetry, modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)) {
                    Text(stringResource(R.string.session_retry), style = NativeTypography.emphasis, color = palette.accentInk)
                }
                Text(stringResource(R.string.workspace_retry_hint), style = NativeTypography.caption, color = palette.ink3)
            }
            if (state is WorkspaceViewState.Loaded) {
                val snapshot = state.snapshot
                val setupLabel = when (snapshot.setup.state) {
                    WorkspaceSetupState.PENDING -> R.string.workspace_setup_pending
                    WorkspaceSetupState.RUNNING -> R.string.workspace_setup_running
                    WorkspaceSetupState.FAILED -> R.string.workspace_setup_failed
                    WorkspaceSetupState.READY -> null
                }
                if (setupLabel != null) Text(stringResource(setupLabel), style = NativeTypography.body, color = palette.ink2)
                if (snapshot.state == WorkspaceState.NOT_INITIALISED) {
                    Text(stringResource(R.string.workspace_not_initialised), style = NativeTypography.body)
                } else {
                    if (snapshot.categories.all { it.channels.isEmpty() } && snapshot.uncategorisedChannels.isEmpty()) {
                        Text(stringResource(R.string.workspace_empty), style = NativeTypography.body)
                    }
                    if (snapshot.uncategorisedChannels.isNotEmpty()) {
                        Text(stringResource(R.string.workspace_uncategorised), style = NativeTypography.emphasis,
                            modifier = Modifier.semantics { heading() })
                        for (channel in snapshot.uncategorisedChannels) {
                            val isPrivateInternal =
                                CommunityWorkspaceBlueprint.matchChannel(channel.name)?.visibility == CommunityChannelVisibility.PRIVATE_INTERNAL
                            ChannelMetadata(
                                channel = channel,
                                organisationId = snapshot.organisationId,
                                canInvite = inviteCoordinator != null && !isPrivateInternal,
                                onOpenChannel = onOpenChannel,
                                onOpenInvite = { scope ->
                                    workspaceSheetContext = inviteCoordinator?.let {
                                        try { it.openSheet(scope) } catch (_: ChannelInviteFailure) { null }
                                    }
                                },
                            )
                        }
                    }
                    for (category in snapshot.categories) {
                        val matchedCategory = CommunityWorkspaceBlueprint.matchCategory(
                            id = category.id,
                            name = category.name,
                            templateKey = category.templateKey,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                        ) {
                            Text(category.name, style = NativeTypography.emphasis, modifier = Modifier.semantics { heading() })
                            if (matchedCategory != null) {
                                if (matchedCategory.defaultVisibility == CommunityChannelVisibility.PRIVATE_INTERNAL) {
                                    CielBadgePill(
                                        label = stringResource(R.string.community_private_internal_badge),
                                        containerColor = palette.t5Bg,
                                        contentColor = palette.t5Fg,
                                    )
                                }
                                if (matchedCategory.showsFederatedPartnerBadge) {
                                    CielBadgePill(
                                        label = stringResource(R.string.community_federated_badge),
                                        containerColor = palette.tag1Bg,
                                        contentColor = palette.tag1Fg,
                                    )
                                    for (partner in matchedCategory.partnerBadges) {
                                        CielBadgePill(
                                            label = partner.displayName,
                                            containerColor = palette.t2Bg,
                                            contentColor = palette.t2Fg,
                                        )
                                    }
                                }
                            }
                        }
                        if (matchedCategory != null) {
                            Text(
                                stringResource(CommunityCategoryPresentation.audienceLabelRes(matchedCategory.audience)),
                                style = NativeTypography.caption,
                                color = palette.ink3,
                            )
                        }
                        val categoryPrivateInternal = matchedCategory?.defaultVisibility == CommunityChannelVisibility.PRIVATE_INTERNAL
                        for (channel in category.channels) {
                            val isPrivateInternal = categoryPrivateInternal ||
                                CommunityWorkspaceBlueprint.matchChannel(channel.name)?.visibility == CommunityChannelVisibility.PRIVATE_INTERNAL
                            ChannelMetadata(
                                channel = channel,
                                organisationId = snapshot.organisationId,
                                canInvite = inviteCoordinator != null && !isPrivateInternal,
                                onOpenChannel = onOpenChannel,
                                onOpenInvite = { scope ->
                                    workspaceSheetContext = inviteCoordinator?.let {
                                        try { it.openSheet(scope) } catch (_: ChannelInviteFailure) { null }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    val activeContext = workspaceSheetContext
    val activeScope = inviteCoordinator?.activeScope
    if (inviteCoordinator != null && activeContext != null && activeScope != null &&
        inviteCoordinator.isCurrentContext(activeContext)
    ) {
        ChannelInviteSheet(
            scope = activeScope,
            coordinator = inviteCoordinator,
            context = activeContext,
            onDismiss = {
                inviteCoordinator.dismissSheet(activeContext)
                workspaceSheetContext = null
            },
            onCopyText = onCopyInviteText,
        )
    }
}

/** Plain text metadata with optional universal Matrix invitation sheet for active non-internal channels. */
@Composable
private fun ChannelMetadata(
    channel: WorkspaceChannel,
    organisationId: String,
    canInvite: Boolean = false,
    onOpenChannel: ((WorkspaceChannel, String) -> Unit)? = null,
    onOpenInvite: ((ChannelInviteScope) -> Unit)? = null,
) {
    val palette = LocalKoderaPalette.current
    val isActive = channel.lifecycle == WorkspaceChannelLifecycle.ACTIVE
    val inviteScope = remember(organisationId, channel.id, channel.name, canInvite, channel.lifecycle) {
        if (canInvite && isActive) {
            CommunityCategoryPresentation.makeInviteScope(
                organisationId = organisationId,
                channelId = channel.id,
                channelName = channel.name,
            )
        } else {
            null
        }
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = KoderaTokens.Space.s12)
                    .let { base ->
                        if (isActive && onOpenChannel != null) {
                            base.clickable { onOpenChannel(channel, organisationId) }
                        } else {
                            base
                        }
                    }
                    .semantics(mergeDescendants = true) {},
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                ) {
                    Text(channel.name, style = if (isActive) NativeTypography.emphasis else NativeTypography.body)
                    if (isActive && onOpenChannel != null) {
                        Text(
                            text = stringResource(R.string.workspace_open_channel_action),
                            style = NativeTypography.caption,
                            color = palette.accentInk,
                        )
                    }
                }
                Text(stringResource(when (channel.kind) {
                    ChannelKind.TEXT -> R.string.workspace_channel_text
                    ChannelKind.AUDIO -> R.string.workspace_channel_audio
                }), style = NativeTypography.caption, color = palette.ink2)
                Text(stringResource(workspaceRoomLabel(channel.roomState)), style = NativeTypography.caption, color = palette.ink2)
                if (channel.lifecycle == WorkspaceChannelLifecycle.ARCHIVED) {
                    Text(stringResource(R.string.workspace_channel_archived), style = NativeTypography.caption, color = palette.ink3)
                }
            }
            if (inviteScope != null && onOpenInvite != null) {
                OutlinedButton(
                    onClick = { onOpenInvite(inviteScope) },
                    modifier = Modifier.heightIn(min = KoderaTokens.Space.s10),
                ) {
                    Text(
                        stringResource(R.string.invite_open_button),
                        style = NativeTypography.caption,
                        color = palette.accentInk,
                    )
                }
            }
        }
    }
}
