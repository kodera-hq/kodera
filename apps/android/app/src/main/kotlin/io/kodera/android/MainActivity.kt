package io.kodera.android

import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import io.kodera.android.settings.UiPreferencesRepository
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.LocalUiPreferences

class MainActivity : ComponentActivity() {
    private lateinit var model: OrganisationEntryViewModel
    private lateinit var session: SessionController
    private lateinit var uiPreferences: UiPreferencesRepository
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
        session = SessionController.get(this)
        session.attachPresenter(presenter)
        // A fresh instance cannot receive the result of a browser step an earlier one opened (its task
        // was removed, say): that sign-in is cancelled rather than left waiting.
        session.onActivityCreated(fresh = savedInstanceState == null, carriesResult = carriesAuthorizationResult(intent))
        session.start()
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
                    when (session.phase) {
                        SessionPhase.Restoring -> RestoringScreen()
                        is SessionPhase.SignedIn -> {
                            val proximityTextChannel = session.proximityTextChannel
                            SignedInScreen(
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
                                onOpenChannel = session::openChannel,
                                onCloseChannel = session::closeChannel,
                                onActivateProximity = ::activateProximityWithPermissionCheck,
                                onLeaveProximity = session::leaveProximitySession,
                                canActivateProximity = session.canActivateProximity,
                                onOpenProximityChannel = proximityTextChannel?.let { session::openProximityChannel },
                            )
                        }
                        else -> OrganisationEntryScreen(state = model.state, onSlugChanged = model::updateSlug,
                            signOutFinishing = session.signOutFinishing, onSignOutRetry = session::retrySignOuts,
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
