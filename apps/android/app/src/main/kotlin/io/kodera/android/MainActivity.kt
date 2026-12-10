package io.kodera.android

import android.graphics.Color
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import io.kodera.android.auth.AuthorizationPresenter
import io.kodera.android.auth.carriesAuthorizationResult
import io.kodera.android.entry.OrganisationEntryScreen
import io.kodera.android.entry.OrganisationEntryViewModel
import io.kodera.android.entry.SignInPanel
import io.kodera.android.session.RestoringScreen
import io.kodera.android.session.SessionController
import io.kodera.android.session.SessionPhase
import io.kodera.android.session.SignedInScreen
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.RootTheme

class MainActivity : ComponentActivity() {
    private lateinit var model: OrganisationEntryViewModel
    private lateinit var session: SessionController
    private val lifecycleToken = Any()
    private val proximityPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        session.onProximityPermissionResult()
        completeProximityPermissionWhenResumed()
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model = ViewModelProvider(this)[OrganisationEntryViewModel::class.java]
        session = SessionController.get(this)
        session.attachPresenter(presenter)
        // A fresh instance cannot receive the result of a browser step an earlier one opened (its task
        // was removed, say): that sign-in is cancelled rather than left waiting.
        session.onActivityCreated(fresh = savedInstanceState == null, carriesResult = carriesAuthorizationResult(intent))
        session.start()
        // RootTheme is dark whatever the system setting, so the bar icons stay light.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent {
            DisposableEffect(model) { onDispose { model.deactivate(lifecycleToken) } }
            KoderaTheme(themeOverride = RootTheme) {
                when (session.phase) {
                    SessionPhase.Restoring -> RestoringScreen()
                    is SessionPhase.SignedIn -> {
                        val proximityTextChannel = session.proximityTextChannel
                        val proximityAudioChannel = session.proximityAudioChannel
                        SignedInScreen(
                            member = session.member,
                            workspace = session.workspace,
                            onRetry = session::reloadMember,
                            onCheckAgain = session::checkMemberAgain,
                            onWorkspaceRetry = session::retryWorkspace,
                            onSignOut = session::signOut,
                            telecomCoordinator = session.telecomCoordinator,
                            proximityV2Controller = session.proximityV2Controller,
                            voluntaryProximityController = session.voluntaryProximityController,
                            proximityPreparing = session.proximityPreparing,
                            proximityMessage = session.proximityMessage,
                            onProximityConsent = { requestProximityConsent() },
                            inviteCoordinator = session.inviteCoordinator,
                            passkeyCoordinator = session.passkeyCoordinator,
                            activeConversation = session.activeConversation,
                            onOpenChannel = session::openChannel,
                            onCloseChannel = session::closeChannel,
                            onActivateProximity = ::activateProximityWithPermissionCheck,
                            onLeaveProximity = session::leaveProximitySession,
                            canActivateProximity = session.canActivateProximity,
                            proximityTextChannelLabel = proximityTextChannel?.let { "#" + it.name.removePrefix("#").lowercase() },
                            proximityAudioChannelLabel = proximityAudioChannel?.name,
                            onOpenProximityThread = proximityTextChannel?.let { { peer -> session.openProximityThread(peer) } },
                            onStartProximityCall = proximityAudioChannel?.let { { peer -> session.startProximityCall(peer) } },
                        )
                    }
                    else -> OrganisationEntryScreen(state = model.state, onSlugChanged = model::updateSlug,
                        onLookup = { model.lookup(session::clearEntryNotice) }, onClear = model::clear, onCancel = model::cancelLookup,
                        onSelect = model::select,
                        signIn = SignInPanel(configured = session.signInConfigured, canSignIn = session.canSignIn,
                            signingIn = session.phase == SessionPhase.SigningIn, cancelling = session.cancellingSignIn,
                            developmentIssuer = session.developmentIssuer, notice = session.notice),
                        onSignIn = { issuer, organisationId, organisationSlug ->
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
                            model.startCommunityAccess(prompt, session::clearEntryNotice) { organisation, verifiedPrompt ->
                                session.signIn(organisation.issuer, organisation.organisationId,
                                    organisation.organisationSlug, verifiedPrompt)
                            }
                        })
                }
            }
        }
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
