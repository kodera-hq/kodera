package io.kodera.android.session

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.CompositionLocalProvider
import io.kodera.android.ui.screens.LocalSafetyReportActions
import io.kodera.android.ui.screens.LocalAccountDeletionAttempts
import io.kodera.android.ui.screens.LocalAbuseReportAttempts
import io.kodera.android.ui.screens.SafetyReportActions
import io.kodera.android.client.AccountDeletionReceipt
import io.kodera.android.client.SafetyOutcome
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import io.kodera.android.R
import io.kodera.android.app.AppRoute
import io.kodera.android.app.AppRouter
import io.kodera.android.app.AppTab
import io.kodera.android.app.rememberAppRouter
import io.kodera.android.confidential.ConfidentialConversationController
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.diagnostics.DeveloperDiagnostics
import io.kodera.android.client.ChannelPollSession
import io.kodera.android.client.DocsWorkspaceSession
import io.kodera.android.client.SoundPreferencesSession
import io.kodera.android.client.VoiceAudioRoute
import io.kodera.android.client.VoiceCallDockSession
import io.kodera.android.client.VoiceCallSnapshot
import io.kodera.android.client.VoiceSessionPhase
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.client.WorkspacePreferencesSession
import io.kodera.android.client.WorkspaceSetupState
import io.kodera.android.client.WorkspaceState
import io.kodera.android.proximity.ProximityVoluntaryCheckInScreen
import io.kodera.android.proximity.VoluntaryProximitySessionController
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KIcon
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KIconSize
import io.kodera.android.ui.kit.KMarkTile
import io.kodera.android.ui.kit.KMarkTileSize
import io.kodera.android.ui.kit.kHitTarget
import io.kodera.android.ui.screens.ChannelListScreen
import io.kodera.android.ui.screens.AppearanceSheet
import io.kodera.android.ui.screens.VoiceCallBar
import io.kodera.android.ui.screens.VoiceCallEndedBanner
import io.kodera.android.ui.screens.VoiceCallSheet
import io.kodera.android.ui.screens.YouScreen
import io.kodera.android.ui.screens.nextVoiceAudioRoute
import io.kodera.android.ui.theme.CielBadgePill
import io.kodera.android.ui.theme.KoderaMotion
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.LocalKoderaReduceMotion
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens
import kotlinx.coroutines.delay

/** The three destinations of the signed-in workspace shell. */
enum class WorkspaceTab(@param:StringRes val label: Int) {
    CHANNELS(R.string.workspace_tab_channels),
    PROXIMITY(R.string.workspace_tab_proximity),
    PROFILE(R.string.workspace_tab_profile),
}

/**
 * Current member and organisation channels. Once the member and workspace are known, a three-tab shell
 * (Channels, Proximity, Profile); before that, one blocking view with sign-out.
 */
@Composable
fun SignedInScreen(
    member: MemberState,
    workspace: WorkspaceViewState,
    onRetry: () -> Unit,
    onCheckAgain: () -> Unit,
    onWorkspaceRetry: () -> Unit,
    onSignOut: () -> Unit,
    voiceCallSession: VoiceCallDockSession? = null,
    docsSession: DocsWorkspaceSession? = null,
    soundPreferencesSession: SoundPreferencesSession? = null,
    pollSession: ChannelPollSession? = null,
    workspacePreferencesSession: WorkspacePreferencesSession? = null,
    telecomCoordinator: TelecomPushCoordinator? = null,
    voluntaryProximityController: VoluntaryProximitySessionController? = null,
    proximityPreparing: Boolean = false,
    proximityMessage: Int? = null,
    onProximityConsent: (() -> Unit)? = null,
    inviteCoordinator: ChannelInviteCoordinator? = null,
    passkeyCoordinator: PasskeySessionCoordinator? = null,
    onCopyInviteText: ((String) -> Unit)? = null,
    activeConversation: ChannelConversationController? = null,
    activeConfidentialConversation: ConfidentialConversationController? = null,
    isChannelConfidentialOrQuarantined: (WorkspaceChannel, String) -> Boolean = { channel, _ ->
        channel.isConfidential == true
    },
    onOpenChannel: ((WorkspaceChannel, String) -> Unit)? = null,
    onCloseChannel: (() -> Unit)? = null,
    voiceCall: VoiceCallSnapshot = VoiceCallSnapshot(),
    onEnterVoiceChannel: ((WorkspaceChannel, String) -> Unit)? = null,
    onToggleVoiceMute: () -> Unit = {},
    onSelectVoiceAudioRoute: (VoiceAudioRoute) -> Unit = {},
    onLeaveVoiceChannel: () -> Unit = {},
    onDismissVoiceEndedNotice: () -> Unit = {},
    onActivateProximity: (() -> Unit)? = null,
    onLeaveProximity: (() -> Unit)? = null,
    canActivateProximity: Boolean = true,
    readAttemptId: Long = 0L,
    onOpenProximityChannel: (() -> Unit)? = null,
    signOutFinishing: Boolean = false,
    onSignOutRetry: () -> Unit = {},
    onSignOutWorkspace: ((String) -> Unit)? = null,
    workspaceSignOutNotice: Int? = null,
    appRouter: AppRouter? = null,
    onRequestAccountDeletion: ((String?, String,
        (SafetyOutcome<AccountDeletionReceipt>) -> Unit) -> Unit)? = null,
) {
    val context = LocalContext.current
    val safetyController = SessionController.safetyController(member, workspace)
    val deletionSubmit = onRequestAccountDeletion ?: safetyController?.let { it::requestAccountDeletion }
    val reportActions = remember(safetyController) {
        safetyController?.let { SafetyReportActions(it::reportSubmission, it::prepareReportActions) }
    }
    val reduceMotion = LocalKoderaReduceMotion.current
    // One owner for the #proximity presence: switching tabs or opening a conversation keeps it alive, and
    // only leaving the signed-in shell itself ends it. An Activity recreated for a configuration change
    // (rotation, say) is not leaving: the controller outlives it and the new composition picks it up.
    val currentOnLeaveProximity by rememberUpdatedState(onLeaveProximity)
    val hostActivity = remember(context) { context.findActivity() }
    DisposableEffect(Unit) {
        onDispose { if (hostActivity?.isChangingConfigurations != true) currentOnLeaveProximity?.invoke() }
    }
    val router = appRouter ?: rememberAppRouter()
    val workspaceId = shellPresentation(member, workspace)?.workspace?.snapshot?.organisationId
    // Standalone hosts get the same organisation boundary; the Activity also supplies the session fence.
    LaunchedEffect(workspaceId) {
        if (appRouter == null) router.bindFence("shell", workspaceId, onCloseChannel ?: {})
    }
    LaunchedEffect(activeConversation) {
        router.synchronizeConversation(activeConversation?.scope?.let {
            AppRoute.Conversation(it.organisationId, it.channelId)
        })
    }
    val selectedTab = when (router.selectedTab) {
        AppTab.CHANNELS -> WorkspaceTab.CHANNELS
        AppTab.AROUND_ME -> WorkspaceTab.PROXIMITY
        AppTab.YOU -> WorkspaceTab.PROFILE
    }
    fun selectTab(tab: WorkspaceTab) = router.select(when (tab) {
        WorkspaceTab.CHANNELS -> AppTab.CHANNELS
        WorkspaceTab.PROXIMITY -> AppTab.AROUND_ME
        WorkspaceTab.PROFILE -> AppTab.YOU
    })
    if (router.route == AppRoute.Appearance) {
        AppearanceSheet(onDismissRequest = { router.back(onCloseChannel ?: {}) })
    }
    var voiceSheetOpen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(voiceCall.isActive) {
        if (!voiceCall.isActive) voiceSheetOpen = false
    }
    if (voiceSheetOpen && voiceCall.isActive) {
        VoiceCallSheet(
            snapshot = voiceCall,
            onToggleMute = onToggleVoiceMute,
            onSelectAudioRoute = onSelectVoiceAudioRoute,
            onLeave = onLeaveVoiceChannel,
            onDismiss = { voiceSheetOpen = false },
        )
    }
    Column(Modifier.fillMaxSize()) {
        if (signOutFinishing) SignOutFinishingBanner(onSignOutRetry)
        if (router.otherWorkspaceNotice || router.unsupportedNotice) KBanner(
            message = stringResource(if (router.otherWorkspaceNotice) R.string.deeplink_other_workspace else R.string.deeplink_unsupported),
            tone = KBannerTone.Info,
            actionLabel = stringResource(R.string.kit_toast_dismiss), onAction = router::dismissDeepLinkNotice,
            modifier = Modifier.fillMaxWidth()
                .then(if (!signOutFinishing) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val presentation = shellPresentation(member, workspace)
            if (presentation == null) {
                BlockingStateScreen(member, workspace, onRetry,
                    if (member == MemberState.NoOrganisationYet) onCheckAgain else onWorkspaceRetry, onSignOut, readAttemptId)
                return@Box
            }
            val tabState = key(presentation.workspace.snapshot.organisationId) {
                rememberSaveableStateHolder()
            }
            val actionsEnabled = member is MemberState.Loaded && (workspace as? WorkspaceViewState.Loaded)?.snapshot?.let {
                it.state == WorkspaceState.INITIALISED && it.setup.state == WorkspaceSetupState.READY
            } == true
            val conversationTarget = activeConversation.takeIf { router.route is AppRoute.Conversation && onCloseChannel != null }
            val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
            val closeComposer = conversationTarget?.takeIf { it.activeReplyTarget != null }?.let { it::clearReplyTarget }
            val navigateBack: () -> Unit = {
                router.back(onCloseChannel ?: {}, closeComposer = closeComposer)
            }
            // Sheets own a modal window above this handler. Let the system consume IME Back next.
            BackHandler(enabled = closeComposer != null || (router.canGoBack && !imeVisible)) {
                navigateBack()
            }
            AnimatedContent(
                targetState = conversationTarget,
                transitionSpec = {
                    if (!reduceMotion) {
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
                    Column(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            CompositionLocalProvider(
                                LocalSafetyReportActions provides reportActions,
                                LocalAbuseReportAttempts provides safetyController?.let { it::abuseReportAttempt },
                            ) {
                                ChannelConversationScreen(
                                    controller = targetConversation,
                                    onBack = navigateBack,
                                    confidentialController = activeConfidentialConversation?.takeIf {
                                        it.scope.key == targetConversation.scope.key
                                    },
                                )
                            }
                        }
                        if (voiceCall.isActive) {
                            VoiceCallBar(
                                snapshot = voiceCall,
                                onExpand = { voiceSheetOpen = true },
                                onToggleMute = onToggleVoiceMute,
                                onCycleAudioRoute = { onSelectVoiceAudioRoute(nextVoiceAudioRoute(voiceCall)) },
                                onLeave = onLeaveVoiceChannel,
                            )
                        } else if (voiceCall.phase == VoiceSessionPhase.ENDED && voiceCall.problem != null) {
                            VoiceCallEndedBanner(
                                snapshot = voiceCall,
                                onDismiss = onDismissVoiceEndedNotice,
                                modifier = Modifier.padding(horizontal = KoderaTokens.Space.s2, vertical = KoderaTokens.Space.s1),
                            )
                        }
                    }
                    return@AnimatedContent
                }
                val palette = LocalKoderaPalette.current
                Surface(modifier = Modifier.fillMaxSize(), color = palette.page, contentColor = palette.ink) {
                    if (router.route == AppRoute.Diagnostics && DeveloperDiagnostics.available) {
                        DeveloperDiagnostics.Screen(
                            workspace = workspace,
                            voiceCallSession = voiceCallSession,
                            docsSession = docsSession,
                            soundPreferencesSession = soundPreferencesSession,
                            pollSession = pollSession,
                            workspacePreferencesSession = workspacePreferencesSession,
                            telecomCoordinator = telecomCoordinator,
                            passkeyCoordinator = passkeyCoordinator,
                            onBack = navigateBack,
                        )
                        return@Surface
                    }
                    Column(modifier = Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier.weight(1f).fillMaxWidth()
                                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                                .imePadding(),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            when (selectedTab) {
                                WorkspaceTab.CHANNELS -> tabState.SaveableStateProvider(WorkspaceTab.CHANNELS.name) {
                                    val openProximity = { selectTab(WorkspaceTab.PROXIMITY) }
                                    ChannelListScreen(
                                        organisationName = presentation.member.organisation,
                                        workspace = workspace,
                                        presentation = presentation.workspace,
                                        actionsEnabled = actionsEnabled,
                                        onRefresh = onWorkspaceRetry,
                                        onOpenProximity = openProximity.takeIf { voluntaryProximityController != null },
                                        onOpenChannel = onOpenChannel,
                                        voiceCall = voiceCall,
                                        onEnterVoiceChannel = onEnterVoiceChannel,
                                        onOpenActiveVoiceCall = { voiceSheetOpen = true },
                                        onSignOutWorkspace = onSignOutWorkspace?.let { signOutWorkspace ->
                                            { signOutWorkspace(presentation.workspace.snapshot.organisationId) }
                                        },
                                        modifier = Modifier.widthIn(max = KoderaTokens.Space.shellDocumentMinWidth),
                                        proximityCard = voluntaryProximityController?.let { controller ->
                                            { ProximityQuickCard(controller, onOpen = openProximity) }
                                        },
                                        workspaceSignOutNotice = workspaceSignOutNotice,
                                        isChannelConfidentialOrQuarantined = isChannelConfidentialOrQuarantined,
                                    )
                                }
                                WorkspaceTab.PROXIMITY -> tabState.SaveableStateProvider(WorkspaceTab.PROXIMITY.name) {
                                    ShellColumn {
                                        if (presentation.workspace.snapshot.id != null &&
                                            voluntaryProximityController != null && (voluntaryProximityController.organisationId == null ||
                                                voluntaryProximityController.organisationId == presentation.workspace.snapshot.id)) {
                                            ProximityVoluntaryCheckInScreen(
                                                controller = voluntaryProximityController,
                                                onOpenProximityChannel = onOpenProximityChannel.takeIf { actionsEnabled },
                                                onPrepareConsent = onProximityConsent,
                                                preparing = proximityPreparing,
                                                statusMessage = proximityMessage,
                                                statusNoteIsShared = true,
                                                onActivate = onActivateProximity,
                                                onLeave = onLeaveProximity,
                                                canPrepare = if (actionsEnabled) canActivateProximity else
                                                    presentation.workspace.snapshot.setup.state == WorkspaceSetupState.READY,
                                                actionsEnabled = actionsEnabled,
                                                clearsProvisioningOnDisappear = false,
                                            )
                                        } else {
                                            Text(stringResource(R.string.proximity_voluntary_workspace_pending), style = NativeTypography.body,
                                                color = palette.ink2)
                                        }
                                    }
                                }
                                WorkspaceTab.PROFILE -> tabState.SaveableStateProvider(WorkspaceTab.PROFILE.name) {
                                    CompositionLocalProvider(LocalAccountDeletionAttempts provides
                                        safetyController?.takeIf { onRequestAccountDeletion == null }?.let { it::accountDeletionAttempt }) {
                                        YouScreen(
                                            member = presentation.member,
                                            onRetry = onRetry,
                                            onCheckAgain = onCheckAgain,
                                            onSignOut = onSignOut,
                                            onRequestAccountDeletion = deletionSubmit,
                                            onSignOutWorkspace = onSignOutWorkspace
                                                ?.takeIf { workspace is WorkspaceViewState.Loaded }
                                                ?.let { signOutWorkspace ->
                                                    { signOutWorkspace(presentation.workspace.snapshot.organisationId) }
                                                },
                                            workspaceSignOutNotice = workspaceSignOutNotice,
                                            onDiagnostics = { router.openDiagnostics() },
                                        )
                                    }
                                }
                            }
                        }
                        if (voiceCall.isActive) {
                            VoiceCallBar(
                                snapshot = voiceCall,
                                onExpand = { voiceSheetOpen = true },
                                onToggleMute = onToggleVoiceMute,
                                onCycleAudioRoute = { onSelectVoiceAudioRoute(nextVoiceAudioRoute(voiceCall)) },
                                onLeave = onLeaveVoiceChannel,
                            )
                        } else if (voiceCall.phase == VoiceSessionPhase.ENDED && voiceCall.problem != null) {
                            VoiceCallEndedBanner(
                                snapshot = voiceCall,
                                onDismiss = onDismissVoiceEndedNotice,
                                modifier = Modifier.padding(horizontal = KoderaTokens.Space.s2, vertical = KoderaTokens.Space.s1),
                            )
                        }
                        WorkspaceNavigationBar(selected = selectedTab, onSelect = ::selectTab)
                    }
                }
            }
        }
    }
}

@Composable
internal fun SignOutFinishingBanner(onRetry: () -> Unit) {
    Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
        .padding(KoderaTokens.Space.s4)) {
        Text(stringResource(R.string.sign_out_finishing), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        OutlinedButton(onClick = onRetry) { Text(stringResource(R.string.conversation_retry_send)) }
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

internal enum class ProfileSection { TITLE, MEMBER, PREFERENCES, SIGN_OUT, DIAGNOSTICS }

internal fun profileSections(): List<ProfileSection> = buildList {
    add(ProfileSection.TITLE)
    add(ProfileSection.MEMBER)
    add(ProfileSection.PREFERENCES)
    add(ProfileSection.SIGN_OUT)
    if (DeveloperDiagnostics.available) add(ProfileSection.DIAGNOSTICS)
}

@Composable
internal fun SignOutBlock(onSignOut: () -> Unit) {
    val palette = LocalKoderaPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
        KButton(
            label = stringResource(R.string.session_sign_out),
            onClick = onSignOut,
            variant = KButtonVariant.Destructive,
            fullWidth = true,
        )
        Text(stringResource(R.string.session_sign_out_hint), style = NativeTypography.caption, color = palette.ink3)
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
    val shape = RoundedCornerShape(KoderaTokens.Radius.md)
    Surface(
        color = palette.surface,
        shape = shape,
        border = if (active) BorderStroke(Dp.Hairline, palette.okBorder) else null,
        modifier = Modifier.fillMaxWidth().kHitTarget().clip(shape)
            .clickable(onClickLabel = hint, role = Role.Button, onClick = onOpen)
            .semantics(mergeDescendants = true) {},
    ) {
        Row(
            modifier = Modifier.padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s1),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
        ) {
            KIcon(
                KIconName.AroundMe, contentDescription = null, size = KIconSize.Lg,
                tint = if (active) palette.okInk else palette.accentInk,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1 / 2)) {
                Text(stringResource(R.string.workspace_proximity_card_title), style = NativeTypography.mobile.bodyCompact, color = palette.ink)
                Text(stringResource(ProximityQuickCardPresentation.subtitleRes(active, peerCount, hasLocalObservation)),
                    style = NativeTypography.mobile.footnote, color = palette.ink2)
            }
            if (active && peerCount > 0) {
                CielBadgePill(label = peerCount.toString(), containerColor = palette.action, contentColor = palette.onInverse,
                    modifier = Modifier.clearAndSetSemantics {})
            }
            KIcon(KIconName.ChevronRight, contentDescription = null, size = KIconSize.Sm, tint = palette.ink3)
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
fun RestoringScreen(slowThresholdMillis: Long = 5_000L, isSlowInitially: Boolean = false) {
    RestoringScreen(slowThresholdMillis, isSlowInitially, nowRealtimeMillis = SystemClock::elapsedRealtime)
}

@Composable
fun RestoringScreen(
    slowThresholdMillis: Long = 5_000L,
    isSlowInitially: Boolean = false,
    nowRealtimeMillis: () -> Long = { SystemClock.elapsedRealtime() },
) {
    val palette = LocalKoderaPalette.current
    val restoreStartedAtMillis = rememberSaveable(slowThresholdMillis, isSlowInitially) { nowRealtimeMillis() }
    var isSlow by rememberSaveable(slowThresholdMillis, isSlowInitially) { mutableStateOf(isSlowInitially) }
    // Announce the transition to slow once, while keeping an already-visible notice readable.
    val announceSlow = remember(slowThresholdMillis, isSlowInitially) { !isSlow }
    LaunchedEffect(slowThresholdMillis, isSlowInitially) {
        if (!isSlow) {
            val remaining = (slowThresholdMillis - (nowRealtimeMillis() - restoreStartedAtMillis)).coerceAtLeast(0L)
            delay(remaining)
            isSlow = true
        }
    }
    Surface(modifier = Modifier.fillMaxSize(), color = palette.page, contentColor = palette.ink) {
        Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.padding(KoderaTokens.Space.s6),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
            ) {
                KMarkTile(modifier = Modifier.testTag("restoring-mark"), size = KMarkTileSize.Lg)
                CircularProgressIndicator(modifier = Modifier.size(KoderaTokens.Space.s6).clearAndSetSemantics {},
                    color = palette.accentInk)
                Text(
                    text = stringResource(R.string.session_restoring),
                    style = NativeTypography.mobile.body,
                    color = palette.ink2,
                    textAlign = TextAlign.Center,
                )
                Box(contentAlignment = Alignment.TopCenter) {
                    Text(
                        text = stringResource(R.string.session_restoring_slow),
                        style = NativeTypography.mobile.footnote,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.alpha(0f).clearAndSetSemantics {},
                    )
                    if (isSlow) {
                        Text(
                            text = stringResource(R.string.session_restoring_slow),
                            style = NativeTypography.mobile.footnote,
                            color = palette.ink2,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.semantics { if (announceSlow) liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }
        }
    }
}

/** The row has no audience badges or invitation action until the server supplies those rights. */
internal data class ChannelRowPresentation(
    val name: String,
    val isActive: Boolean,
)

internal fun channelRowPresentation(channel: WorkspaceChannel) = ChannelRowPresentation(
    name = channel.name,
    isActive = channel.lifecycle == WorkspaceChannelLifecycle.ACTIVE,
)
