package io.kodera.android

import android.Manifest
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import io.kodera.android.auth.AuthorizationPresenter
import io.kodera.android.app.DeepLinkParser
import io.kodera.android.app.DeepLinkOutcome
import io.kodera.android.app.SignInBackHandler
import io.kodera.android.app.rememberAppRouter
import io.kodera.android.auth.carriesAuthorizationResult
import io.kodera.android.calls.LiveKitVideoSurface
import io.kodera.android.calls.NativeCallActionReceiver
import io.kodera.android.calls.NativeTelecomRuntime
import io.kodera.android.calls.VoiceRoomTelecomBridge
import io.kodera.android.push.PushTapTarget
import io.kodera.android.client.VoiceCallSnapshot
import io.kodera.android.client.VoiceCameraState
import io.kodera.android.entry.EntryStart
import io.kodera.android.entry.JoinWorkspaceScreen
import io.kodera.android.entry.OrganisationEntryScreen
import io.kodera.android.entry.OrganisationEntryViewModel
import io.kodera.android.entry.SignInPanel
import io.kodera.android.session.RestoringScreen
import io.kodera.android.session.SessionController
import io.kodera.android.session.SessionPhase
import io.kodera.android.session.SignedInScreen
import io.kodera.android.session.WorkspaceViewState
import io.kodera.android.settings.UiPreferencesRepository
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.screens.LeaveCallGuardSheet
import io.kodera.android.ui.screens.VoiceCallBar
import io.kodera.android.ui.screens.VoiceCallPipOverlay
import io.kodera.android.ui.screens.VoiceVideoSurfaceRenderer
import io.kodera.android.ui.screens.nextVoiceAudioRoute
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.LocalUiPreferences

class MainActivity : ComponentActivity() {
    private var incomingDeepLink: DeepLinkOutcome? = null
    private var deepLinkSequence by mutableIntStateOf(0)
    private var incomingPushTarget: PushTapTarget? = null
    private var pushTargetSequence by mutableIntStateOf(0)
    private fun receiveDeepLink(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val target = DeepLinkParser.parse(intent.dataString ?: return, setOf("app.kodera.io")) ?: return
        incomingDeepLink = target
        deepLinkSequence++
    }
    private fun receivePushTarget(intent: Intent?) {
        if (intent?.action != PushTapTarget.ACTION_OPEN_PUSH_TARGET) return
        if (!::session.isInitialized) return
        val target = PushTapTarget.fromIntent(intent, session.pushTapHmacKey()) ?: return
        incomingPushTarget = target
        pushTargetSequence++
    }

    private lateinit var model: OrganisationEntryViewModel
    private lateinit var session: SessionController
    private lateinit var uiPreferences: UiPreferencesRepository
    private val lifecycleToken = Any()
    private val proximityPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        session.onProximityPermissionResult()
        completeProximityPermissionWhenResumed()
    }
    private data class CameraPermissionToken(
        val callId: String,
        val callGeneration: Long,
        val connectionEpoch: Long,
    )

    private var pendingVoiceEntry: Pair<io.kodera.android.client.WorkspaceChannel, String>? = null
    private var pendingCameraPermissionToken: CameraPermissionToken? = null
    private var lastPipCallId: String? = null
    private var activePipPendingIntents: List<PendingIntent> = emptyList()
    private var inPipMode by mutableStateOf(false)
    private var expandVoiceSheetRequest by mutableIntStateOf(0)
    private val voiceMicPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pending = pendingVoiceEntry
        pendingVoiceEntry = null
        if (pending != null) {
            session.enterVoiceChannel(pending.first, pending.second, microphoneDenied = !granted)
        }
    }
    private val voiceCameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val token = pendingCameraPermissionToken
        pendingCameraPermissionToken = null
        if (token == null) return@registerForActivityResult
        if (granted) {
            session.setVoiceCameraEnabledForCall(token.callId, token.callGeneration, token.connectionEpoch, true)
        } else {
            session.reportVoiceCameraDeniedForCall(token.callId, token.callGeneration, token.connectionEpoch)
        }
    }
    private val postNotificationsPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        session.onNotificationPermissionResult(granted)
    }

    private fun areNotificationsPermitted(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun maybePromptNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val granted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!session.shouldPromptNotificationPermission(Build.VERSION.SDK_INT, granted)) return
        session.markNotificationPermissionPromptLaunched()
        try {
            postNotificationsPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } catch (_: Exception) {
            session.onNotificationPermissionResult(false)
        }
    }

    private fun toggleVoiceCameraWithPermissionCheck() {
        val current = session.voiceCallSnapshot
        if (!current.isActive) return
        val callId = current.callId ?: return
        val callGen = current.callGeneration
        val connEpoch = current.connectionEpoch
        if (current.cameraState != VoiceCameraState.OFF) {
            pendingCameraPermissionToken = null
            session.setVoiceCameraEnabledForCall(callId, callGen, connEpoch, false)
            return
        }
        if (current.isListenOnly) return
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            session.setVoiceCameraEnabledForCall(callId, callGen, connEpoch, true)
            return
        }
        pendingCameraPermissionToken = CameraPermissionToken(callId, callGen, connEpoch)
        try {
            voiceCameraPermission.launch(Manifest.permission.CAMERA)
        } catch (_: Exception) {
            pendingCameraPermissionToken = null
            session.reportVoiceCameraDeniedForCall(callId, callGen, connEpoch)
        }
    }

    private fun cancelObsoletePipPendingIntents() {
        for (pending in activePipPendingIntents) {
            runCatching { pending.cancel() }
        }
        activePipPendingIntents = emptyList()
    }

    private fun buildPipParams(snapshot: VoiceCallSnapshot): PictureInPictureParams {
        val callId = snapshot.callId?.takeIf { snapshot.isActive }
        if (callId != lastPipCallId) {
            cancelObsoletePipPendingIntents()
            lastPipCallId = callId
        }
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))

        if (callId == null) {
            builder.setActions(emptyList())
            if (Build.VERSION.SDK_INT >= 31) {
                builder.setAutoEnterEnabled(false)
            }
            return builder.build()
        }

        val muteLabel = getString(if (snapshot.isMuted) R.string.voice_call_unmute else R.string.voice_call_mute)
        val muteIntent = Intent(this, NativeCallActionReceiver::class.java)
            .setPackage(packageName)
            .setAction(VoiceRoomTelecomBridge.ACTION_PIP_TOGGLE_MUTE)
            .setData(Uri.parse("kodera-pip://action/${VoiceRoomTelecomBridge.ACTION_PIP_TOGGLE_MUTE}/$callId"))
            .putExtra(NativeTelecomRuntime.CALL_ID, callId)
        val mutePending = PendingIntent.getBroadcast(
            this,
            ("${VoiceRoomTelecomBridge.ACTION_PIP_TOGGLE_MUTE}|$callId").hashCode(),
            muteIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val muteAction = RemoteAction(
            Icon.createWithResource(this, if (snapshot.isMuted) R.drawable.ic_pip_mic_off else R.drawable.ic_pip_mic),
            muteLabel,
            muteLabel,
            mutePending,
        ).apply {
            isEnabled = !snapshot.isListenOnly
        }

        val leaveLabel = getString(R.string.voice_call_leave)
        val leaveIntent = Intent(this, NativeCallActionReceiver::class.java)
            .setPackage(packageName)
            .setAction(VoiceRoomTelecomBridge.ACTION_PIP_LEAVE)
            .setData(Uri.parse("kodera-pip://action/${VoiceRoomTelecomBridge.ACTION_PIP_LEAVE}/$callId"))
            .putExtra(NativeTelecomRuntime.CALL_ID, callId)
        val leavePending = PendingIntent.getBroadcast(
            this,
            ("${VoiceRoomTelecomBridge.ACTION_PIP_LEAVE}|$callId").hashCode(),
            leaveIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val leaveAction = RemoteAction(
            Icon.createWithResource(this, R.drawable.ic_pip_call_end),
            leaveLabel,
            leaveLabel,
            leavePending,
        )
        activePipPendingIntents = listOf(mutePending, leavePending)

        builder.setActions(listOf(muteAction, leaveAction))
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setAutoEnterEnabled(snapshot.hasActiveRemoteVideo)
        }
        return builder.build()
    }

    private fun updatePipParams(snapshot: VoiceCallSnapshot) {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        runCatching { setPictureInPictureParams(buildPipParams(snapshot)) }
    }

    private fun enterVoiceChannelWithPermissionCheck(
        channel: io.kodera.android.client.WorkspaceChannel,
        organisationId: String,
    ) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            session.enterVoiceChannel(channel, organisationId, microphoneDenied = false)
            return
        }
        pendingVoiceEntry = channel to organisationId
        try {
            voiceMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        } catch (_: Exception) {
            pendingVoiceEntry = null
            session.enterVoiceChannel(channel, organisationId, microphoneDenied = true)
        }
    }

    private fun launchProximityPermissions(permissions: Array<String>): Boolean {
        return try {
            proximityPermissions.launch(permissions)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun completeProximityPermissionWhenResumed() {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            session.completeProximityPermissionWhenResumed()
        }
    }

    private fun activateProximityWithPermissionCheck() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        session.activateProximityWithPermissionCheck(::launchProximityPermissions)
    }

    private fun requestProximityConsent() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        session.requestProximityPermissionFlow(activateAfter = false, launch = ::launchProximityPermissions)
    }

    // Registered before STARTED, so a result survives this Activity being recreated while the browser is
    // open. The controller outlives the Activity; after a process death it says the sign-in was interrupted.
    private val authorization = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        session.onAuthorizationResult(result.data)
    }
    private val presenter = AuthorizationPresenter { intent ->
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) false
        else { authorization.launch(intent); true }
    }

    private fun applyEdgeToEdge(isDark: Boolean) {
        val barStyle = if (isDark) {
            SystemBarStyle.dark(Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        }
        enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uiPreferences = UiPreferencesRepository.get(this)
        model = ViewModelProvider(this)[OrganisationEntryViewModel::class.java]
        model.bindRecentStore(applicationContext)
        session = SessionController.get(this)
        session.resetNotificationPermissionPromptInFlight()
        session.attachPresenter(presenter)
        // A fresh instance cannot receive the result of a browser step an earlier one opened (its task
        // was removed, say): that sign-in is cancelled rather than left waiting.
        session.onActivityCreated(fresh = savedInstanceState == null, carriesResult = carriesAuthorizationResult(intent))
        session.start()
        // Saved navigation includes its pending request. Never replay a consumed launch intent on rotation.
        if (savedInstanceState == null) {
            receiveDeepLink(intent)
            receivePushTarget(intent)
        }
        val systemDarkTheme = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        applyEdgeToEdge(uiPreferences.themePreference.value.resolveTheme(systemDarkTheme).isDark)
        setContent {
            val themePreference by uiPreferences.themePreference.collectAsState()
            val activeTheme = themePreference.resolveTheme(isSystemInDarkTheme())
            DisposableEffect(activeTheme.isDark) {
                applyEdgeToEdge(activeTheme.isDark)
                onDispose {}
            }
            DisposableEffect(model) { onDispose { model.deactivate(lifecycleToken) } }
            KoderaTheme(themeOverride = activeTheme) {
                CompositionLocalProvider(LocalUiPreferences provides uiPreferences) {
                    val router = rememberAppRouter()
                    val authenticatedStateHolder = key(session.authenticatedSessionEpoch) {
                        rememberSaveableStateHolder()
                    }
                    // Hoisted alongside authenticatedStateHolder (outside navigationFenceId disposal)
                    // and saved across Activity recreation so retiring an inactive workspace always
                    // evicts every opened `:conv:` saved-state entry.
                    val hoistedConversationSaveKeys = key(session.authenticatedSessionEpoch) {
                        rememberSaveable { ArrayList<String>() }
                    }
                    LaunchedEffect(session.retiredSpaceSaveKeys, authenticatedStateHolder) {
                        for (retired in session.retiredSpaceSaveKeys) {
                            for (tab in io.kodera.android.session.WorkspaceTab.entries) {
                                authenticatedStateHolder.removeState("$retired:${tab.name}")
                            }
                            val prefix = "$retired:conv:"
                            val iterator = hoistedConversationSaveKeys.iterator()
                            while (iterator.hasNext()) {
                                val convKey = iterator.next()
                                if (convKey.startsWith(prefix)) {
                                    authenticatedStateHolder.removeState(convKey)
                                    iterator.remove()
                                }
                            }
                        }
                    }
                    var joinPrefillCount by rememberSaveable { mutableIntStateOf(0) }
                    var joinSpaceOpen by rememberSaveable { mutableStateOf(false) }
                    val loaded = session.workspace as? WorkspaceViewState.Loaded
                    LaunchedEffect(session.phase) {
                        if (session.phase !is SessionPhase.SignedIn) {
                            joinSpaceOpen = false
                        }
                    }
                    LaunchedEffect(session.phase, session.navigationFenceId, session.workspace) {
                        if (session.phase is SessionPhase.SignedIn) {
                            session.reconcilePushIfPermitted(areNotificationsPermitted())
                        }
                    }
                    LaunchedEffect(session.channelOpenedPromptSequence) {
                        if (session.channelOpenedPromptSequence > 0 && session.phase is SessionPhase.SignedIn) {
                            maybePromptNotificationPermission()
                        }
                    }
                    LaunchedEffect(
                        session.phase,
                        session.workspace,
                        session.pendingPushTapTarget,
                        session.directMessagesController?.directs,
                        session.directMessagesController?.hasLoadedOnce,
                        session.directMessagesController?.isLoading,
                        pushTargetSequence,
                    ) {
                        incomingPushTarget?.let { target ->
                            incomingPushTarget = null
                            session.offerPushTapTarget(target)
                        }
                        if (session.phase is SessionPhase.SignedIn) {
                            session.consumePendingPushTapTarget(router)
                        }
                    }
                    LaunchedEffect(session.phase, session.navigationFenceId, session.workspace, session.member,
                        session.navigationOrganisationSlug, deepLinkSequence, router.pendingDeepLink) {
                        if (session.phase != SessionPhase.Restoring) {
                            router.bindFence(session.navigationFenceId.takeIf { session.phase is SessionPhase.SignedIn },
                                loaded?.snapshot?.organisationId, session::closeChannel)
                        }
                        incomingDeepLink?.let { incoming ->
                            if (incoming is io.kodera.android.app.DeepLinkTarget.WorkspaceInvite ||
                                incoming is io.kodera.android.app.DeepLinkTarget.OrgInvitation
                            ) {
                                session.offerPendingInvite(incoming)
                            } else {
                                router.offer(incoming)
                            }
                        }
                        incomingDeepLink = null
                        if (session.phase is SessionPhase.SignedIn) {
                            model.clear()
                            router.consume(session.workspace, session.navigationOrganisationSlug) { channel, organisation ->
                                session.openChannel(channel, organisation)
                                session.activeConversation?.scope?.let {
                                    it.organisationId == organisation && it.channelId == channel.id
                                } == true
                            }
                        } else if (session.phase == SessionPhase.SignedOut) {
                            router.consumeEntryJoin { slug -> model.updateSlug(slug); joinPrefillCount++ }
                        }
                    }
                    val voiceSnapshot = session.voiceCallSnapshot
                    val videoSurface: VoiceVideoSurfaceRenderer? = remember(session) {
                        session.liveKitMediaEngine?.let { engine ->
                            { feed, mirrored, modifier ->
                                LiveKitVideoSurface(
                                    engine = engine,
                                    feed = feed,
                                    mirrored = mirrored,
                                    modifier = modifier,
                                )
                            }
                        }
                    }
                    LaunchedEffect(
                        voiceSnapshot.isActive,
                        voiceSnapshot.callId,
                        voiceSnapshot.hasActiveRemoteVideo,
                        voiceSnapshot.isMuted,
                        voiceSnapshot.isListenOnly,
                    ) {
                        updatePipParams(voiceSnapshot)
                    }
                    // Exclusive PiP-safe composition: while in Picture-in-Picture, NEVER fall
                    // through to ordinary workspace UI even if the call ends or remote video stops.
                    if (inPipMode) {
                        VoiceCallPipOverlay(
                            snapshot = voiceSnapshot,
                            videoSurface = videoSurface,
                        )
                    } else {
                    SignInBackHandler(session.phase, session::cancelSignIn)
                    BackHandler(enabled = session.phase is SessionPhase.SignedIn && session.spaceReauthInProgress) {
                        session.cancelAdditionalSignIn()
                    }
                    when (session.phase) {
                        SessionPhase.Restoring -> RestoringScreen()
                        is SessionPhase.SignedIn -> {
                            if (joinSpaceOpen) {
                                session.pendingSpaceSwitchConfirmation?.let { pending ->
                                    LeaveCallGuardSheet(
                                        pending = pending,
                                        onConfirmLeaveAndSwitch = session::confirmLeaveCallAndSwitchSpace,
                                        onCancel = session::cancelPendingSpaceSwitch,
                                    )
                                }
                                Column(Modifier.fillMaxSize()) {
                                    Box(Modifier.weight(1f).fillMaxWidth()) {
                                        JoinWorkspaceScreen(
                                            state = model.state,
                                            signIn = SignInPanel(
                                                configured = session.signInConfigured,
                                                canSignIn = session.signInConfigured && !session.spaceReauthInProgress,
                                                signingIn = session.spaceReauthInProgress,
                                                cancelling = session.cancellingSignIn,
                                                developmentIssuer = session.developmentIssuer,
                                                notice = session.spaceReauthNotice,
                                            ),
                                            busyStart = EntryStart.MANUAL,
                                            onBack = {
                                                joinSpaceOpen = false
                                                session.dismissSpaceReauth()
                                                model.clear()
                                            },
                                            onSlugChanged = model::updateSlug,
                                            onLookup = { model.lookup(session::dismissSpaceReauth) },
                                            onClear = model::clear,
                                            onCancel = model::cancelLookup,
                                            onSelect = model::select,
                                            onSignIn = { issuer, organisationId, organisationSlug ->
                                                session.signInAdditionalSpace(
                                                    issuer = issuer,
                                                    organisationId = organisationId,
                                                    organisationSlug = organisationSlug,
                                                    onSuccess = {
                                                        joinSpaceOpen = false
                                                        model.clear()
                                                    },
                                                )
                                            },
                                            onCancelSignIn = session::cancelAdditionalSignIn,
                                            onSelectRecent = { model.selectRecentWorkspace(it, session::dismissSpaceReauth) },
                                            onClearRecents = model::clearRecentWorkspaces,
                                            signOutFinishing = session.signOutFinishing,
                                            onSignOutRetry = session::retrySignOuts,
                                        )
                                    }
                                    if (voiceSnapshot.isActive) {
                                        VoiceCallBar(
                                            snapshot = voiceSnapshot,
                                            onExpand = {
                                                joinSpaceOpen = false
                                                expandVoiceSheetRequest++
                                            },
                                            onToggleMute = session::toggleVoiceMute,
                                            onCycleAudioRoute = { session.setVoiceAudioRoute(nextVoiceAudioRoute(voiceSnapshot)) },
                                            onLeave = session::leaveVoiceChannel,
                                        )
                                    }
                                }
                            } else {
                            key(session.navigationFenceId) {
                                val proximityTextChannel = session.proximityTextChannel
                                SignedInScreen(
                                    appRouter = router,
                                    member = session.member,
                                    workspace = session.workspace,
                                    onRetry = session::retryMember,
                                    readAttemptId = session.readAttemptId,
                                    onCheckAgain = session::checkMemberAgain,
                                    onWorkspaceRetry = session::retryWorkspace,
                                    onSignOut = session::signOut,
                                    onSignOutWorkspace = session::signOutWorkspace,
                                    workspaceSignOutNotice = session.workspaceSignOutNotice,
                                    signOutFinishing = session.signOutFinishing,
                                    onSignOutRetry = session::retrySignOuts,
                                    telecomCoordinator = session.telecomCoordinator,
                                    voluntaryProximityController = session.voluntaryProximityController,
                                    proximityPreparing = session.proximityPreparing,
                                    proximityMessage = session.proximityMessage,
                                    onProximityConsent = { requestProximityConsent() },
                                    inviteCoordinator = session.inviteCoordinator,
                                    passkeyCoordinator = session.passkeyCoordinator,
                                    activeConversation = session.activeConversation,
                                    activeConfidentialConversation = session.activeConfidentialConversation,
                                    isChannelConfidentialOrQuarantined = { channel, orgId ->
                                        session.isChannelConfidentialOrQuarantined(orgId, channel.id, channel.isConfidential)
                                    },
                                    onOpenChannel = session::openChannel,
                                    onCloseChannel = session::closeChannel,
                                    voiceCall = voiceSnapshot,
                                    onEnterVoiceChannel = ::enterVoiceChannelWithPermissionCheck,
                                    onToggleVoiceMute = session::toggleVoiceMute,
                                    onToggleVoiceCamera = ::toggleVoiceCameraWithPermissionCheck,
                                    onFlipVoiceCamera = session::flipVoiceCamera,
                                    onPinCallVideo = session::pinCallVideo,
                                    voiceVideoSurface = videoSurface,
                                    expandVoiceSheetRequest = expandVoiceSheetRequest,
                                    onSelectVoiceAudioRoute = session::setVoiceAudioRoute,
                                    onLeaveVoiceChannel = session::leaveVoiceChannel,
                                    onDismissVoiceEndedNotice = session::dismissVoiceEndedNotice,
                                    onActivateProximity = ::activateProximityWithPermissionCheck,
                                    onLeaveProximity = session::leaveProximitySession,
                                    canActivateProximity = session.canActivateProximity,
                                    onOpenProximityChannel = proximityTextChannel?.let { session::openProximityChannel },
                                    directMessagesController = session.directMessagesController,
                                    onOpenDirectRoom = session::openDirectRoom,
                                    productionInviteController = session.productionInviteController,
                                    pendingInviteTarget = session.pendingInviteTarget,
                                    onDismissPendingInvite = session::dismissPendingInvite,
                                    cachedSearchMessages = session.cachedSearchMessages,
                                    isScopePlaintextSearchAllowed = session::isScopePlaintextSearchAllowed,
                                    spaces = session.knownSpaces,
                                    activeSpaceKey = session.activeSpaceKey,
                                    activeSpaceIssuer = session.activeSpaceIssuer,
                                    onSelectSpace = session::requestSwitchSpace,
                                    onJoinSpace = {
                                        model.clear()
                                        session.dismissSpaceReauth()
                                        joinSpaceOpen = true
                                    },
                                    pendingSpaceSwitchConfirmation = session.pendingSpaceSwitchConfirmation,
                                    onConfirmLeaveCallAndSwitch = session::confirmLeaveCallAndSwitchSpace,
                                    onCancelSpaceSwitch = session::cancelPendingSpaceSwitch,
                                    pendingSpaceReauth = session.pendingSpaceReauth,
                                    spaceReauthInProgress = session.spaceReauthInProgress,
                                    spaceReauthNotice = session.spaceReauthNotice,
                                    onSignInSpaceReauth = { space ->
                                        session.signInAdditionalSpace(
                                            issuer = space.issuer,
                                            organisationId = space.organisationId,
                                            organisationSlug = space.slug,
                                        )
                                    },
                                    onDismissSpaceReauth = session::dismissSpaceReauth,
                                    saveableStateHolder = authenticatedStateHolder,
                                    retiredSpaceSaveKeys = session.retiredSpaceSaveKeys,
                                    openedConversationSaveKeys = hoistedConversationSaveKeys,
                                    directoryPersistenceError = session.directoryPersistenceError,
                                    onDismissDirectoryPersistenceError = session::dismissDirectoryPersistenceError,
                                )
                            }
                            }
                        }
                        else -> Column(Modifier.fillMaxSize().background(LocalKoderaPalette.current.page)) {
                            if (router.unsupportedNotice) {
                                KBanner(
                                    message = stringResource(R.string.deeplink_unsupported),
                                    tone = KBannerTone.Info,
                                    actionLabel = stringResource(R.string.kit_toast_dismiss),
                                    onAction = router::dismissDeepLinkNotice,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .windowInsetsPadding(WindowInsets.statusBars)
                                        .semantics { liveRegion = LiveRegionMode.Polite },
                                )
                            }
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                OrganisationEntryScreen(state = model.state, onSlugChanged = model::updateSlug,
                                    joinPrefillEvent = joinPrefillCount,
                                    signOutFinishing = session.signOutFinishing, onSignOutRetry = session::retrySignOuts,
                                    onLookup = { model.lookup(session::clearEntryNotice) }, onClear = model::clear, onCancel = model::cancelLookup,
                                    onSelect = model::select,
                                    onSelectRecent = { model.selectRecentWorkspace(it, session::clearEntryNotice) },
                                    onClearRecents = model::clearRecentWorkspaces,
                                    signIn = SignInPanel(configured = session.signInConfigured, canSignIn = session.canSignIn,
                                        signingIn = session.phase == SessionPhase.SigningIn, cancelling = session.cancellingSignIn,
                                        developmentIssuer = session.developmentIssuer, notice = session.notice),
                                    onSignIn = { issuer, organisationId, organisationSlug ->
                                        router.dismissDeepLinkNotice()
                                        model.clearQuickEntryError()
                                        session.signIn(issuer, organisationId, organisationSlug, null)
                                    },
                                    onCancelSignIn = {
                                        if (model.state.quickEntryBusy) {
                                            model.cancelCommunityAccess()
                                            session.communityAccessCancelled()
                                        } else session.cancelSignIn()
                                    },
                                    // One tap into Community: discovery verifies the `community` organisation, then sign-in
                                    // starts with the requested prompt (account creation for CREATE).
                                    onCommunityAccess = { prompt ->
                                        router.dismissDeepLinkNotice()
                                        model.startCommunityAccess(prompt, session::clearEntryNotice) { organisation, verifiedPrompt ->
                                            session.signIn(organisation.issuer, organisation.organisationId,
                                                organisation.organisationSlug, verifiedPrompt)
                                        }
                                    })
                            }
                        }
                    }
                    }
                }
            }
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveDeepLink(intent)
        receivePushTarget(intent)
    }
    override fun onStart() {
        super.onStart()
        model.activate(lifecycleToken)
        session.setVoiceVideoSubscriptionsPaused(false)
    }
    // Exactly one current /me→channels chain for each resumed entry; obsolete answers cannot publish.
    override fun onResume() {
        super.onResume()
        session.setVoiceVideoSubscriptionsPaused(false)
        session.resumeMainActivity()
        if (session.phase is SessionPhase.SignedIn) {
            session.reconcilePushIfPermitted(areNotificationsPermitted())
        }
    }
    // Lifecycle RESUMED is delivered after onResume; never bootstrap from a STARTED result callback.
    override fun onPostResume() { super.onPostResume(); completeProximityPermissionWhenResumed() }
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 &&
            session.voiceCallSnapshot.isActive &&
            session.voiceCallSnapshot.hasActiveRemoteVideo &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            runCatching { enterPictureInPictureMode(buildPipParams(session.voiceCallSnapshot)) }
        }
    }
    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        val wasInPip = inPipMode
        inPipMode = isInPictureInPictureMode
        if (isInPictureInPictureMode) {
            session.setVoiceVideoSubscriptionsPaused(false)
        } else if (wasInPip) {
            val isAtLeastStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            if (!isAtLeastStarted) {
                pendingCameraPermissionToken = null
            }
            if (session.handlePipModeExited(isAtLeastStarted)) {
                expandVoiceSheetRequest++
            }
        }
    }
    override fun onPause() {
        session.pauseMainActivity(isChangingConfigurations)
        super.onPause()
    }
    override fun onStop() {
        if (!isChangingConfigurations && !isInPictureInPictureMode) {
            pendingCameraPermissionToken = null
        }
        session.handleActivityStopped(isChangingConfigurations, isInPictureInPictureMode)
        session.stopMainActivity(isChangingConfigurations)
        model.deactivate(lifecycleToken)
        super.onStop()
    }
    override fun onDestroy() {
        cancelObsoletePipPendingIntents()
        pendingCameraPermissionToken = null
        session.destroyMainActivity(isChangingConfigurations, presenter)
        super.onDestroy()
    }
}
