package io.kodera.android

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import io.kodera.android.auth.AuthorizationPresenter
import io.kodera.android.app.DeepLinkParser
import io.kodera.android.app.DeepLinkOutcome
import io.kodera.android.app.SignInBackHandler
import io.kodera.android.app.rememberAppRouter
import io.kodera.android.auth.carriesAuthorizationResult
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
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.LocalUiPreferences

class MainActivity : ComponentActivity() {
    private var incomingDeepLink: DeepLinkOutcome? = null
    private var deepLinkSequence by mutableIntStateOf(0)
    private fun receiveDeepLink(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val target = DeepLinkParser.parse(intent.dataString ?: return, setOf("app.kodera.io")) ?: return
        incomingDeepLink = target
        deepLinkSequence++
    }

    private lateinit var model: OrganisationEntryViewModel
    private lateinit var session: SessionController
    private lateinit var uiPreferences: UiPreferencesRepository
    private val lifecycleToken = Any()
    private val proximityPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        session.onProximityPermissionResult()
        completeProximityPermissionWhenResumed()
    }
    private var pendingVoiceEntry: Pair<io.kodera.android.client.WorkspaceChannel, String>? = null
    private val voiceMicPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pending = pendingVoiceEntry
        pendingVoiceEntry = null
        if (pending != null) {
            session.enterVoiceChannel(pending.first, pending.second, microphoneDenied = !granted)
        }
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
        session.attachPresenter(presenter)
        // A fresh instance cannot receive the result of a browser step an earlier one opened (its task
        // was removed, say): that sign-in is cancelled rather than left waiting.
        session.onActivityCreated(fresh = savedInstanceState == null, carriesResult = carriesAuthorizationResult(intent))
        session.start()
        // Saved navigation includes its pending request. Never replay a consumed launch intent on rotation.
        if (savedInstanceState == null) receiveDeepLink(intent)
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
                    var joinPrefillCount by rememberSaveable { mutableIntStateOf(0) }
                    val loaded = session.workspace as? WorkspaceViewState.Loaded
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
                    SignInBackHandler(session.phase, session::cancelSignIn)
                    when (session.phase) {
                        SessionPhase.Restoring -> RestoringScreen()
                        is SessionPhase.SignedIn -> {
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
                                    voiceCall = session.voiceCallSnapshot,
                                    onEnterVoiceChannel = ::enterVoiceChannelWithPermissionCheck,
                                    onToggleVoiceMute = session::toggleVoiceMute,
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
                                )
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
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveDeepLink(intent)
    }
    override fun onStart() { super.onStart(); model.activate(lifecycleToken) }
    // Exactly one current /me→channels chain for each resumed entry; obsolete answers cannot publish.
    override fun onResume() {
        super.onResume()
        session.resumeMainActivity()
    }
    // Lifecycle RESUMED is delivered after onResume; never bootstrap from a STARTED result callback.
    override fun onPostResume() { super.onPostResume(); completeProximityPermissionWhenResumed() }
    override fun onPause() {
        session.pauseMainActivity(isChangingConfigurations)
        super.onPause()
    }
    override fun onStop() {
        session.stopMainActivity(isChangingConfigurations)
        model.deactivate(lifecycleToken)
        super.onStop()
    }
    override fun onDestroy() {
        session.destroyMainActivity(isChangingConfigurations, presenter)
        super.onDestroy()
    }
}
