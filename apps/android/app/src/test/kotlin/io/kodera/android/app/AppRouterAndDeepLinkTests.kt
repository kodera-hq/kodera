package io.kodera.android.app

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.PatternMatcher
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import io.kodera.android.MainActivity
import io.kodera.android.R
import io.kodera.android.auth.AuthorizationPresenter
import io.kodera.android.auth.BrowserAuthorization
import io.kodera.android.auth.ConnectionPolicy
import io.kodera.android.auth.url
import io.kodera.android.client.*
import io.kodera.android.domain.AdmittedIssuer
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.diagnostics.DeveloperDiagnostics
import io.kodera.android.entry.OrganisationEntryViewModel
import io.kodera.android.entry.OrganisationEntryScreen
import io.kodera.android.entry.RecentWorkspace
import io.kodera.android.entry.RecentWorkspacesStore
import io.kodera.android.entry.SignInPanel
import io.kodera.android.entry.Deployment
import io.kodera.android.session.*
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.LocalUiPreferences
import io.kodera.android.ui.screens.TestUiPreferencesStore
import io.kodera.tokens.KoderaTokens
import java.util.Locale
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w393dp-h852dp-notnight-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppRouterAndDeepLinkTests : DebugComposeTest() {
    private val organisation = "01943f15-1111-7222-8333-123456789abc"
    private val channelId = "01943f15-1111-7222-8333-123456789abd"
    private val channel = WorkspaceChannel(channelId, ChannelKind.TEXT, "General", null, "",
        WorkspaceChannelLifecycle.ACTIVE, ChannelRoomState.READY)
    private val loaded = WorkspaceViewState.Loaded(WorkspaceSnapshot(organisation, WorkspaceState.INITIALISED,
        WorkspaceSetup(WorkspaceSetupState.READY, null), false, organisation, emptyList(), listOf(channel)))
    private val target = DeepLinkTarget.Channel("samourai", channelId, "\$event")
    private val conversation = AppRoute.Conversation(organisation, channelId)
    private fun router() = AppRouter().apply { bindFence("account-fence", organisation) {} }
    private fun label(id: Int) = RuntimeEnvironment.getApplication().getString(id)
    private fun link(path: String, scheme: String = "https", authority: String = "app.kodera.io") = "$scheme://$authority$path"
    private fun tab(id: Int) = compose.onNode(hasText(label(id)) and SemanticsMatcher.expectValue(
        androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Tab))

    private fun entryModel(
        recentStore: RecentWorkspacesStore? = null,
        configured: Boolean = true,
        discover: (DiscoveryQuery, (AnonymousDiscoveryOutcome) -> Unit) -> DiscoveryOperation = { _, _ ->
            object : DiscoveryOperation { override fun cancel() {} }
        },
    ) = OrganisationEntryViewModel(configured, discover, { it() }, { true }, recentStore = recentStore).apply { activate(Any()) }

    @Composable
    private fun EntryHost(
        model: OrganisationEntryViewModel,
        panel: SignInPanel = SignInPanel(configured = true, canSignIn = true),
        onSignIn: (String, String?, String?) -> Unit = { _, _, _ -> },
        onCancelSignIn: () -> Unit = {},
        joinPrefillEvent: Int = 0,
    ) {
        OrganisationEntryScreen(model.state, model::updateSlug, { model.lookup() }, model::clear,
            model::cancelLookup, model::select, signIn = panel,
            onSignIn = onSignIn, onCancelSignIn = onCancelSignIn,
            onSelectRecent = { model.selectRecentWorkspace(it) }, onClearRecents = model::clearRecentWorkspaces,
            joinPrefillEvent = joinPrefillEvent)
    }

    @Test fun welcomePushesWorkspaceSearchEvenWhenSignInIsUnavailableAndBackPopsIt() {
        val model = entryModel()
        lateinit var activity: ComponentActivity
        compose.setContent {
            activity = requireNotNull(LocalActivity.current) as ComponentActivity
            KoderaTheme { EntryHost(model, SignInPanel(configured = true, canSignIn = false)) }
        }
        compose.onNodeWithText(label(R.string.welcome_other_workspace)).performScrollTo().assertIsEnabled().performClick()
        compose.onNode(hasSetTextAction()).assertIsDisplayed().assertIsFocused()
        compose.onNodeWithText(label(R.string.welcome_title)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.conversation_back)).performClick()
        compose.onNodeWithText(label(R.string.welcome_title)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.welcome_other_workspace)).performScrollTo().performClick()
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText(label(R.string.welcome_title)).assertIsDisplayed()
        compose.runOnIdle { assertFalse(activity.isFinishing); assertFalse(activity.isDestroyed) }
    }

    @Test fun incomingJoinOpensThePushedScreenPrefilledAfterWelcomeWasAlreadyVisible() {
        val model = entryModel()
        val router = AppRouter()
        compose.setContent { KoderaTheme { EntryHost(model) } }
        compose.onNodeWithText(label(R.string.welcome_title)).assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(router.receive(link("/join/samourai"), setOf("app.kodera.io")))
            router.consumeEntryJoin(model::updateSlug)
        }
        compose.onNodeWithText(label(R.string.welcome_title)).assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertTextContains("samourai")
        compose.onNodeWithText(label(R.string.discovery_action)).assertIsEnabled()
        compose.onNodeWithContentDescription(label(R.string.conversation_back)).assertIsDisplayed()
    }

    @Test fun workspacePushAndPopSurviveRestorationWithRetainedInput() {
        val model = entryModel()
        model.updateSlug("samourai")
        val restoration = StateRestorationTester(compose)
        restoration.setContent { KoderaTheme { EntryHost(model) } }
        compose.onNodeWithContentDescription(label(R.string.conversation_back)).performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(label(R.string.welcome_title)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.welcome_other_workspace)).performScrollTo().performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNode(hasSetTextAction()).assertTextContains("samourai")
        compose.onNodeWithText(label(R.string.welcome_title)).assertDoesNotExist()
    }

    @Test fun repeatedJoinForTheRetainedSlugReopensWorkspaceSearchAfterBack() {
        val model = entryModel()
        val router = AppRouter()
        var joinPrefillCount by mutableIntStateOf(0)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { KoderaTheme { EntryHost(model, joinPrefillEvent = joinPrefillCount) } }
        repeat(2) {
            compose.onNodeWithText(label(R.string.welcome_title)).assertIsDisplayed()
            compose.runOnIdle {
                assertTrue(router.receive(link("/join/samourai"), setOf("app.kodera.io")))
                router.consumeEntryJoin { slug -> model.updateSlug(slug); joinPrefillCount++ }
                assertNull(router.pendingDeepLink)
            }
            compose.onNodeWithText(label(R.string.welcome_title)).assertDoesNotExist()
            compose.onNode(hasSetTextAction()).assertIsDisplayed().assertTextContains("samourai")
            compose.onNodeWithText(label(R.string.discovery_action)).assertIsEnabled()
            compose.onNodeWithContentDescription(label(R.string.conversation_back)).performClick()
            compose.runOnIdle { assertEquals("samourai", model.state.organisationSlug) }
            restoration.emulateSavedInstanceStateRestore()
        }
        compose.onNodeWithText(label(R.string.welcome_title)).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
    }

    @Test fun signedInActivityClearsRetainedSelectionBeforeSigningOutToWelcome() {
        val selected = AnonymousOrganisationMetadata("workspace-id", "samourai", "Workspace", "realm",
            "https:" + "//identity.example/realm", "https:" + "//identity.example/openid")
        val model = entryModel(discover = { _, complete ->
            complete(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(selected)))
            object : DiscoveryOperation { override fun cancel() {} }
        })
        model.updateSlug("samourai")
        model.lookup()
        val session = SessionController(Deployment(null, null, null, null), null, null,
            Executor { it.run() }, { true }, Executor { it.run() })
        val instance = SessionController::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val previousSession = instance.get(null)
        val setPhase = SessionController::class.java.getDeclaredMethod("setPhase", SessionPhase::class.java)
            .apply { isAccessible = true }
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        instance.set(null, session)
        try {
            controller.create()
            MainActivity::class.java.getDeclaredField("model").apply { isAccessible = true }.set(controller.get(), model)
            controller.start().resume().visible()
            compose.onNode(hasSetTextAction()).assertTextContains("samourai")
            // The browser stop must preserve the selection until the signed-in transition clears it.
            compose.runOnIdle { controller.pause().stop() }
            assertEquals(AnonymousDiscoveryState.Selected(selected), model.state.discovery)
            controller.start().resume().visible()
            compose.runOnIdle {
                setPhase.invoke(session, SessionPhase.SignedIn(Session(selected.issuer, selected.realm)))
            }
            compose.runOnIdle {
                assertEquals("", model.state.organisationSlug)
                assertEquals(AnonymousDiscoveryState.Editing, model.state.discovery)
                setPhase.invoke(session, SessionPhase.SignedOut)
            }
            compose.onNodeWithText(label(R.string.welcome_title)).assertIsDisplayed()
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            compose.onNodeWithContentDescription(label(R.string.conversation_back)).assertDoesNotExist()
            compose.runOnIdle {
                assertEquals("", model.state.organisationSlug)
                assertEquals(AnonymousDiscoveryState.Editing, model.state.discovery)
                assertFalse(controller.get().isFinishing)
            }
        } finally {
            controller.pause().stop().destroy()
            instance.set(null, previousSession)
            session.close()
        }
    }

    @Test fun unconfiguredWorkspaceSearchAndRecentRowsAreDisabled() =
        assertDiscoveryActionsDisabled(configured = false, active = true)

    @Test fun inactiveWorkspaceSearchAndRecentRowsAreDisabled() =
        assertDiscoveryActionsDisabled(configured = true, active = false)

    private fun assertDiscoveryActionsDisabled(configured: Boolean, active: Boolean) {
        val store = RecentWorkspacesStore(RuntimeEnvironment.getApplication())
        store.clear()
        store.record("atelier", "Atelier")
        val owner = Any()
        val model = entryModel(store, configured = configured).apply {
            activate(owner)
            updateSlug("samourai")
            if (!active) deactivate(owner)
        }
        compose.setContent { KoderaTheme { EntryHost(model) } }
        compose.onNodeWithText(label(R.string.discovery_action)).performScrollTo().assertIsNotEnabled()
        compose.onNode(hasText("Atelier") and hasClickAction()).performScrollTo().assertIsNotEnabled()
    }

    @Test fun invalidInputShowsNeutralExampleUntilSearchOrImeSubmissionAndClearHasItsOwnLabel() {
        var requests = 0
        val model = entryModel(discover = { _, _ ->
            requests++
            object : DiscoveryOperation { override fun cancel() {} }
        })
        model.updateSlug("ab")
        compose.setContent { KoderaTheme { EntryHost(model) } }
        compose.onNodeWithText(label(R.string.organisation_hint)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.discovery_input_rules)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.discovery_action)).assertIsEnabled().performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.discovery_input_rules)).assertExists()
        compose.onNode(hasSetTextAction()).performTextReplacement("a b")
        compose.onNodeWithText(label(R.string.discovery_input_rules)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.organisation_hint)).assertExists()
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.onNodeWithText(label(R.string.discovery_input_rules)).assertExists()
        val clear = compose.onNodeWithContentDescription(label(R.string.input_clear))
        clear.assertWidthIsAtLeast(KoderaTokens.Space.s12).assertHeightIsAtLeast(KoderaTokens.Space.s12)
        assertFalse(clear.fetchSemanticsNode().config.contains(SemanticsProperties.StateDescription))
        clear.performClick()
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        compose.onNodeWithText(label(R.string.organisation_hint)).assertExists()
        compose.onNodeWithText(label(R.string.discovery_action)).assertIsNotEnabled()
        compose.runOnIdle { assertEquals(0, requests) }
    }

    @Test fun workspaceSignInLocksToolbarBackAndSystemBackCancelsWithoutPopping() {
        val selected = AnonymousOrganisationMetadata("workspace-id", "samourai", "Workspace", "realm",
            "https:" + "//identity.example/realm", "https:" + "//identity.example/openid")
        val model = entryModel(discover = { _, complete ->
            complete(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(selected)))
            object : DiscoveryOperation { override fun cancel() {} }
        })
        model.updateSlug("samourai")
        model.lookup()
        var panel by mutableStateOf(SignInPanel(configured = true, canSignIn = true))
        var cancels = 0
        lateinit var activity: ComponentActivity
        compose.setContent {
            activity = requireNotNull(LocalActivity.current) as ComponentActivity
            KoderaTheme { EntryHost(model, panel,
                onSignIn = { _, _, _ -> panel = panel.copy(signingIn = true, canSignIn = false) },
                onCancelSignIn = { cancels++ }) }
        }
        compose.onNodeWithText(label(R.string.signin_action)).performScrollTo().performClick()
        compose.onNodeWithContentDescription(label(R.string.conversation_back)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.signin_in_progress)).assertIsDisplayed()
        compose.onAllNodesWithText(label(R.string.signin_in_progress)).assertCountEquals(1)
        val start = compose.onNodeWithText(label(R.string.signin_in_progress)).fetchSemanticsNode().boundsInRoot
        val cancel = compose.onNodeWithText(label(R.string.signin_cancel)).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(cancel.top >= start.bottom)
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed(); assertEquals(1, cancels) }
        compose.onNodeWithText(label(R.string.welcome_title)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.signin_cancel)).performClick()
        compose.runOnIdle { assertEquals(2, cancels); panel = panel.copy(signingIn = false, canSignIn = true) }
        compose.onNodeWithContentDescription(label(R.string.conversation_back)).performClick()
        compose.onNodeWithText(label(R.string.welcome_title)).assertIsDisplayed()
    }

    @Test fun developmentSignInKeepsCancelVisibleAndSystemBackCancels() {
        val model = entryModel()
        model.updateSlug("samourai")
        var panel by mutableStateOf(SignInPanel(configured = true, canSignIn = true, developmentIssuer = "development-issuer"))
        var cancels = 0
        lateinit var activity: ComponentActivity
        compose.setContent {
            activity = requireNotNull(LocalActivity.current) as ComponentActivity
            KoderaTheme { EntryHost(model, panel,
                onSignIn = { _, id, slug ->
                    assertNull(id); assertNull(slug)
                    panel = panel.copy(signingIn = true, canSignIn = false)
                }, onCancelSignIn = { cancels++ }) }
        }
        compose.onNodeWithText(label(R.string.signin_development)).performScrollTo().performClick()
        compose.onNodeWithContentDescription(label(R.string.conversation_back)).assertDoesNotExist()
        compose.onAllNodesWithText(label(R.string.signin_in_progress)).assertCountEquals(1)
        compose.onNodeWithText(label(R.string.signin_cancel)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed(); assertEquals(1, cancels) }
        compose.onNodeWithText(label(R.string.welcome_title)).assertDoesNotExist()
    }

    @Test fun incomingPrefillCannotHideCommunityProgressAndCancel() {
        val model = entryModel()
        compose.setContent { KoderaTheme { EntryHost(model, onCancelSignIn = model::cancelCommunityAccess) } }
        compose.runOnIdle {
            model.startCommunityAccess { _, _ -> fail("The pending lookup cannot sign in") }
            model.updateSlug("samourai")
        }
        compose.onNodeWithText(label(R.string.welcome_title)).assertIsDisplayed()
        compose.onAllNodesWithText(label(R.string.signin_in_progress)).assertCountEquals(1)
        compose.onNodeWithText(label(R.string.signin_cancel)).performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).assertTextContains("samourai")
        compose.onNodeWithText(label(R.string.welcome_title)).assertDoesNotExist()
    }

    @Test fun leavingWorkspaceSearchCancelsLoadingAndLateAnswersCannotRecordRecents() {
        val store = RecentWorkspacesStore(RuntimeEnvironment.getApplication())
        store.clear()
        var completion: ((AnonymousDiscoveryOutcome) -> Unit)? = null
        var cancels = 0
        val model = entryModel(store, discover = { _, callback ->
            completion = callback
            object : DiscoveryOperation { override fun cancel() { cancels++ } }
        })
        model.updateSlug("samourai")
        compose.setContent { KoderaTheme {
            EntryHost(model, SignInPanel(configured = true, canSignIn = true, developmentIssuer = "development-issuer"))
        } }
        compose.onNodeWithText(label(R.string.discovery_action)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.signin_development)).assertIsNotEnabled()
        compose.onNodeWithContentDescription(label(R.string.conversation_back)).performClick()
        compose.runOnIdle {
            assertEquals(1, cancels)
            checkNotNull(completion)(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.Single(
                AnonymousOrganisationMetadata("workspace-id", "samourai", "Workspace", "realm",
                    "https:" + "//identity.example/realm", "https:" + "//identity.example/openid"))))
            assertEquals(AnonymousDiscoveryState.Cancelled, model.state.discovery)
            assertTrue(store.load().isEmpty())
        }
        compose.onNodeWithText(label(R.string.welcome_title)).assertIsDisplayed()
    }

    @Test fun communityFailureStaysOnWelcomeAndWorkspaceShowsOnlyItsOwnNotice() {
        val model = entryModel(discover = { _, complete ->
            complete(AnonymousDiscoveryOutcome.Failure(DiscoveryFailure.Transport(TransportFailure.OFFLINE)))
            object : DiscoveryOperation { override fun cancel() {} }
        })
        model.startCommunityAccess { _, _ -> fail("Failed discovery cannot sign in") }
        compose.setContent { KoderaTheme {
            EntryHost(model, SignInPanel(configured = true, canSignIn = true, notice = R.string.signin_cancelled))
        } }
        compose.onNodeWithText(label(R.string.discovery_offline)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.welcome_other_workspace)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.discovery_offline)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.signin_cancelled)).assertExists()
        compose.onNodeWithContentDescription(label(R.string.conversation_back)).performClick()
        compose.onNodeWithText(label(R.string.discovery_offline)).assertExists()
    }

    @Test @Config(fontScale = 2f)
    fun recentRowsRediscoverAndClearAtDoubleFontScaleWithAccessibleTargets() {
        val store = RecentWorkspacesStore(RuntimeEnvironment.getApplication())
        store.clear()
        store.record("atelier", "Atelier")
        val queries = mutableListOf<DiscoveryQuery>()
        val model = entryModel(store, discover = { query, complete ->
            queries += query
            complete(AnonymousDiscoveryOutcome.Result(AnonymousDiscoveryResult.NoMatch))
            object : DiscoveryOperation { override fun cancel() {} }
        })
        model.updateSlug("samourai")
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                KoderaTheme { EntryHost(model) }
            }
        }
        val heading = compose.onNodeWithText(label(R.string.welcome_other_workspace))
        heading.assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithContentDescription(label(R.string.conversation_back))
            .assertWidthIsAtLeast(KoderaTokens.Space.s12).assertHeightIsAtLeast(KoderaTokens.Space.s12)
        val recent = compose.onNode(hasText("Atelier") and hasClickAction())
        recent.performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(KoderaTokens.Space.s12).performClick()
        compose.runOnIdle { assertEquals(listOf(DiscoveryQuery.Slug("atelier")), queries) }
        val clear = compose.onNodeWithText(label(R.string.welcome_recent_clear))
        clear.performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(KoderaTokens.Space.s12)
        val layouts = mutableListOf<TextLayoutResult>()
        clear.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertFalse(layouts.single().hasVisualOverflow)
        val titleLayouts = mutableListOf<TextLayoutResult>()
        heading.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(titleLayouts) }
        assertFalse(titleLayouts.single().hasVisualOverflow)
        clear.performClick()
        compose.onNodeWithText(label(R.string.welcome_recent_workspaces)).assertDoesNotExist()
        compose.runOnIdle { assertTrue(store.load().isEmpty()); assertTrue(model.state.recentWorkspaces.isEmpty()) }
    }

    @Test @Config(qualifiers = "fr-w320dp-h852dp-notnight-xxhdpi", fontScale = 2f)
    fun recentActionsAndTitleRemainReadableInFrenchAtDoubleScale() =
        recentRowsRediscoverAndClearAtDoubleFontScaleWithAccessibleTargets()

    @Test fun recentPreferencesPersistOnlyDisplayHintsAndBindingIsIdempotent() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("kodera_recent_workspaces_v1", android.content.Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        RecentWorkspacesStore(context).record("atelier", "Atelier")
        val model = entryModel()
        model.bindRecentStore(context)
        assertEquals(listOf(RecentWorkspace("atelier", "Atelier")), model.state.recentWorkspaces)
        model.bindRecentStore(context)
        assertEquals(mapOf("workspaces" to "v1\natelier\tAtelier"), preferences.all)
        model.clearRecentWorkspaces()
        assertTrue(preferences.all.isEmpty())
        preferences.edit().putInt("workspaces", 7).commit()
        assertTrue(RecentWorkspacesStore(context).load().isEmpty())
        assertFalse(preferences.contains("workspaces"))
    }

    @Test fun entryTextColorPairsMeetContrastAcrossEveryPalette() {
        for (theme in KoderaTokens.Theme.entries) {
            val p = theme.palette
            val pairs = listOf(p.ink to p.page, p.ink2 to p.page, p.ink3 to p.page,
                p.ink3 to p.surface, p.ink3 to p.muted, p.accentInk to p.page,
                p.accentInk to p.surface, p.badInk to p.page, p.badInk to p.badSoft, p.page to p.ink,
                p.onDisabled to p.disabled)
            for ((foreground, background) in pairs) {
                val a = foreground.luminance(); val b = background.luminance()
                assertTrue("${theme.name}: entry text contrast", (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f) >= 4.5f)
            }
        }
    }

    @Test fun backPriorityIsSheetComposerSystemImeConversationTabThenExit() {
        val router = router()
        val actions = mutableListOf<String>()
        router.openConversation(conversation)
        assertTrue(router.back({ actions += "conversation" }, { actions += "sheet" }, { actions += "reply" }, true))
        assertEquals(listOf("sheet"), actions)
        assertEquals(conversation, router.route)
        assertTrue(router.back({ actions += "conversation" }, closeComposer = { actions += "reply" }, imeVisible = true))
        assertEquals(listOf("sheet", "reply"), actions)
        assertFalse(router.back({ actions += "conversation" }, imeVisible = true))
        assertEquals(conversation, router.route)
        assertTrue(router.back({ actions += "conversation" }))
        assertEquals(listOf("sheet", "reply", "conversation"), actions)
        assertEquals(AppRoute.ChannelList, router.route)
        router.select(AppTab.YOU)
        assertTrue(router.back({ actions += "unexpected" }))
        assertFalse(router.canGoBack)
        assertFalse(router.back({ actions += "unexpected" }))
        router.select(AppTab.AROUND_ME)
        assertTrue(router.back({ actions += "unexpected" }))
        assertEquals(AppRoute.ChannelList, router.route)
        assertEquals(3, actions.size)
    }

    @Test fun tabStacksAndPendingRequestSurviveSavedStateRestoration() {
        val restoration = StateRestorationTester(compose)
        lateinit var router: AppRouter
        restoration.setContent { router = rememberAppRouter(); Text(router.route.toString()) }
        compose.runOnIdle {
            router.bindFence("account-fence", organisation) {}
            router.openConversation(conversation.copy(focusEventId = "\$event"))
            router.openAppearance()
            router.select(AppTab.AROUND_ME)
            router.offer(target)
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            var closes = 0
            router.bindFence("account-fence", organisation) { closes++ }
            assertEquals(0, closes)
            assertEquals(AppRoute.AroundMe, router.route)
            assertEquals(PendingDeepLink(target), router.pendingDeepLink)
            router.select(AppTab.YOU)
            assertEquals(AppRoute.Appearance, router.route)
            assertTrue(router.back({ fail("Appearance must not close a channel") }))
            assertEquals(AppRoute.You, router.route)
            router.select(AppTab.CHANNELS)
            assertEquals(conversation.copy(focusEventId = "\$event"), router.route)
        }
    }

    @Test fun signOutAccountOrganisationAndFenceChangesResetAllSignedInState() {
        val router = router()
        var closes = 0
        fun populate() {
            router.openConversation(conversation)
            router.openAppearance()
            router.offer(target)
        }
        fun assertReset() {
            assertEquals(AppRoute.ChannelList, router.route)
            assertNull(router.conversation)
            assertNull(router.pendingDeepLink)
            assertFalse(router.otherWorkspaceNotice)
            assertFalse(router.unsupportedNotice)
            router.select(AppTab.YOU)
            assertEquals(AppRoute.You, router.route)
        }
        populate()
        router.bindFence(null, null) { closes++ }
        assertReset()
        router.bindFence("new-account", organisation) { closes++ }
        populate()
        router.bindFence("new-account", "another-organisation") { closes++ }
        assertReset()
        populate()
        router.bindFence("replacement-fence", "another-organisation") { closes++ }
        assertReset()
        assertEquals(3, closes)
        populate()
        router.reset({ closes++ })
        assertReset()
        assertEquals(4, closes)
    }

    @Test fun foregroundRereadsPreserveTabStateAndPendingRequest() {
        val router = router()
        router.select(AppTab.YOU)
        router.offer(target)
        router.bindFence("account-fence", null) { fail("A reread must not close the channel") }
        router.bindFence("account-fence", organisation) { fail("An unchanged organisation must not reset") }
        assertEquals(AppRoute.You, router.route)
        assertEquals(PendingDeepLink(target), router.pendingDeepLink)
    }

    @Test fun pendingWaitsThroughSignInLoadingAndSetupThenOpensExactlyOnce() {
        val router = AppRouter()
        router.offer(target)
        router.bindFence(null, null) { fail("Signed-out links must remain pending") }
        router.bindFence("account-fence", null) { fail("First sign-in must preserve its link") }
        var opens = 0
        val open: (WorkspaceChannel, String) -> Boolean = { selected, org ->
            opens++; assertEquals(channel, selected); assertEquals(organisation, org); true
        }
        for (workspace in listOf(WorkspaceViewState.Hidden, WorkspaceViewState.Loading,
            WorkspaceViewState.Rereading(ShellPresentation(MemberState.Loaded("Member", "Workspace"), loaded)),
            WorkspaceViewState.Unavailable(R.string.workspace_unavailable))) {
            router.consume(workspace, "samourai", open)
            assertNotNull(router.pendingDeepLink)
        }
        for (setup in listOf(WorkspaceSetupState.PENDING, WorkspaceSetupState.RUNNING, WorkspaceSetupState.FAILED)) {
            router.consume(loaded.copy(snapshot = loaded.snapshot.copy(setup = WorkspaceSetup(setup, null))), "samourai", open)
            assertNotNull(router.pendingDeepLink)
        }
        router.consume(loaded, null, open)
        assertNotNull(router.pendingDeepLink)
        router.consume(loaded, "samourai", open)
        router.consume(loaded, "samourai", open)
        assertEquals(1, opens)
        assertNull(router.pendingDeepLink)
        assertEquals(conversation.copy(focusEventId = "\$event"), router.route)
    }

    @Test fun wrongWorkspaceNoticeIsLocalizedDismissibleAndClearsOnTabNavigation() {
        val router = router()
        router.offer(target.copy(organisationSlug = "another"))
        router.consume(loaded, "samourai") { _, _ -> fail("A link must not switch workspace"); false }
        assertNull(router.pendingDeepLink)
        assertEquals(AppRoute.ChannelList, router.route)
        assertTrue(router.otherWorkspaceNotice)
        compose.setContent { KoderaTheme {
            SignedInScreen(MemberState.Loaded("Member", "Workspace"), loaded, {}, {}, {}, {}, appRouter = router)
        } }
        compose.onNodeWithText(label(R.string.deeplink_other_workspace)).assertIsDisplayed()
        val context = RuntimeEnvironment.getApplication()
        fun localized(locale: Locale) = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocale(locale)
        }).getString(R.string.deeplink_other_workspace)
        assertEquals("This link belongs to another workspace.", localized(Locale.ENGLISH))
        assertEquals("Ce lien appartient à un autre espace.", localized(Locale.FRENCH))
        compose.onNodeWithText(label(R.string.kit_toast_dismiss)).performClick()
        compose.onNodeWithText(label(R.string.deeplink_other_workspace)).assertDoesNotExist()
        compose.runOnIdle {
            router.offer(target.copy(organisationSlug = "another"))
            router.consume(loaded, "samourai") { _, _ -> false }
        }
        compose.onNodeWithText(label(R.string.deeplink_other_workspace)).assertIsDisplayed()
        tab(R.string.workspace_tab_profile).performClick()
        compose.onNodeWithText(label(R.string.deeplink_other_workspace)).assertDoesNotExist()
        compose.runOnIdle { assertFalse(router.otherWorkspaceNotice) }
    }

    @Test fun unsupportedAdmittedHostLinkShowsLocalizedDismissibleNotice() {
        val router = router()
        router.offer(target)
        assertTrue(router.receive(link("/invitations/accept/abc"), setOf("app.kodera.io")))
        assertNull(router.pendingDeepLink)
        router.consume(loaded, "samourai") { _, _ -> fail("An unsupported link supersedes the older request"); false }
        compose.setContent { KoderaTheme {
            SignedInScreen(MemberState.Loaded("Member", "Workspace"), loaded, {}, {}, {}, {}, appRouter = router)
        } }
        compose.onNodeWithText(label(R.string.deeplink_unsupported)).assertIsDisplayed()
        val context = RuntimeEnvironment.getApplication()
        fun localized(locale: Locale) = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocale(locale)
        }).getString(R.string.deeplink_unsupported)
        assertEquals("This link is not supported on mobile yet.", localized(Locale.ENGLISH))
        assertEquals("Ce lien n’est pas encore pris en charge sur mobile.", localized(Locale.FRENCH))
        compose.onNodeWithText(label(R.string.kit_toast_dismiss)).performClick()
        compose.onNodeWithText(label(R.string.deeplink_unsupported)).assertDoesNotExist()
        compose.runOnIdle { router.receive(link("/spaces/foo"), setOf("app.kodera.io")) }
        tab(R.string.workspace_tab_profile).performClick()
        compose.onNodeWithText(label(R.string.deeplink_unsupported)).assertDoesNotExist()
    }

    @Test fun webWorkspaceSectionsShowUnsupportedNoticeWithoutOpeningAChannel() {
        val router = router()
        for (section in listOf("settings", "members")) {
            router.offer(target)
            assertTrue(router.receive(link("/samourai/workspace/$section"), setOf("app.kodera.io")))
            assertNull(router.pendingDeepLink)
            assertTrue(router.unsupportedNotice)
            router.consume(loaded, "samourai") { _, _ -> fail("A Web section must not open a channel"); false }
            assertEquals(AppRoute.ChannelList, router.route)
        }
    }

    @Test fun unsupportedNoticeAndItsDismissalSurviveSavedStateRestoration() {
        val restoration = StateRestorationTester(compose)
        lateinit var router: AppRouter
        restoration.setContent { router = rememberAppRouter(); Text(router.unsupportedNotice.toString()) }
        compose.runOnIdle { router.offer(DeepLinkOutcome.Unsupported) }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertTrue(router.unsupportedNotice); router.dismissDeepLinkNotice() }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertFalse(router.unsupportedNotice) }
    }

    @Test fun openingAChannelClearsEitherNotice() {
        val router = router()
        router.offer(target.copy(organisationSlug = "another"))
        router.consume(loaded, "samourai") { _, _ -> false }
        assertTrue(router.otherWorkspaceNotice)
        compose.setContent { KoderaTheme {
            SignedInScreen(MemberState.Loaded("Member", "Workspace"), loaded, {}, {}, {}, {}, appRouter = router)
        } }
        compose.runOnIdle { router.openConversation(conversation) }
        compose.onNodeWithText(label(R.string.deeplink_other_workspace)).assertDoesNotExist()
        compose.runOnIdle { router.offer(DeepLinkOutcome.Unsupported) }
        compose.onNodeWithText(label(R.string.deeplink_unsupported)).assertIsDisplayed()
        compose.runOnIdle { router.openConversation(conversation) }
        compose.onNodeWithText(label(R.string.deeplink_unsupported)).assertDoesNotExist()
    }

    @Test fun signedOutJoinPrefillsOnceAndCannotLeakAMismatchAfterSigningInElsewhere() {
        val router = AppRouter()
        val entry = OrganisationEntryViewModel(configured = true, discover = null, postMain = { it() }, isMain = { true })
        router.offer(DeepLinkTarget.JoinWorkspace("samourai"))
        router.bindFence(null, null) {}
        var prefills = 0
        val prefill: (String) -> Unit = { prefills++; entry.updateSlug(it) }
        router.consumeEntryJoin(prefill)
        assertEquals("samourai", entry.state.organisationSlug)
        assertNull(router.pendingDeepLink)
        entry.updateSlug("another")
        router.consumeEntryJoin(prefill)
        assertEquals("another", entry.state.organisationSlug)
        assertEquals(1, prefills)
        router.bindFence("account-fence", organisation) {}
        router.consume(loaded, "another") { _, _ -> fail("The entry link was consumed"); false }
        assertFalse(router.otherWorkspaceNotice)
        assertFalse(router.unsupportedNotice)
        // Channel links still wait for membership rather than being consumed by entry.
        router.offer(target)
        router.consumeEntryJoin(prefill)
        assertEquals(PendingDeepLink(target), router.pendingDeepLink)
        assertEquals(1, prefills)
    }

    @Test fun repeatedWebAndSpecChannelLinksReplaceTheSingleConversation() {
        val router = router()
        val second = channel.copy(id = "01943f15-1111-7222-8333-123456789abe")
        val workspace = loaded.copy(snapshot = loaded.snapshot.copy(uncategorisedChannels = listOf(channel, second)))
        val opened = mutableListOf<String>()
        for (selected in listOf(channel, second, channel, second)) {
            val middle = if (selected == channel) "" else "channels/"
            assertTrue(router.receive(link("/samourai/workspace/$middle${selected.id}"), setOf("app.kodera.io")))
            router.consume(workspace, "samourai") { chosen, _ -> opened += chosen.id; true }
            assertEquals(AppRoute.Conversation(organisation, selected.id), router.route)
        }
        assertEquals(listOf(channel.id, second.id, channel.id, second.id), opened)
        var closes = 0
        assertTrue(router.back({ closes++ }))
        assertEquals(AppRoute.ChannelList, router.route)
        assertNull(router.conversation)
        assertFalse(router.back({ closes++ }))
        assertEquals(1, closes)
    }

    @Test fun unknownArchivedAndNonTextChannelsNeverOpen() {
        val router = router()
        for (channels in listOf(emptyList(), listOf(channel.copy(lifecycle = WorkspaceChannelLifecycle.ARCHIVED)),
            listOf(channel.copy(kind = ChannelKind.AUDIO)))) {
            router.offer(target)
            router.consume(loaded.copy(snapshot = loaded.snapshot.copy(uncategorisedChannels = channels)), "samourai") { _, _ ->
                fail("Unavailable channels must not open"); false
            }
            assertNull(router.pendingDeepLink)
            assertEquals(AppRoute.ChannelList, router.route)
        }
        router.offer(target)
        router.consume(loaded, "samourai") { _, _ -> false }
        assertEquals(AppRoute.ChannelList, router.route)
    }

    @Test fun matchingJoinShowsOnlyTheAlreadySelectedWorkspace() {
        val router = router()
        router.select(AppTab.YOU)
        router.offer(DeepLinkTarget.JoinWorkspace("samourai"))
        router.consume(loaded, "samourai") { _, _ -> fail("Joining must not create membership"); false }
        assertEquals(AppRoute.ChannelList, router.route)
        assertNull(router.pendingDeepLink)
    }

    @Test fun invalidInputNeverOverwritesAnExistingPendingLink() {
        val router = router()
        router.offer(target)
        val hostile = listOf(
            link("/join/samourai", scheme = "kodera"), link("/join/samourai", scheme = "http"),
            link("/join/samourai", scheme = "javascript"), link("/spaces/foo", authority = "unknown.example"),
            link("/samourai/workspace/$channelId", authority = "app.kodera.io:"),
            link("/samourai/workspace/$channelId?%65vent=%24one"),
            link("/espace/callback/android"), link("/samourai/workspace/$channelId#fragment"),
            link("//espace/callback/android"), link("/spaces/foo?value=%E2%80%AE"),
            link("/samourai/workspace/00000000-0000-0000-0000-000000000000"),
            link("/samourai/workspace/channels/not-a-uuid"),
        )
        for (value in hostile) {
            assertFalse(router.receive(value, setOf("app.kodera.io")))
            assertEquals(PendingDeepLink(target), router.pendingDeepLink)
            assertFalse(router.otherWorkspaceNotice)
            assertFalse(router.unsupportedNotice)
        }
        router.offer(DeepLinkOutcome.Unsupported)
        for (value in hostile) {
            assertFalse(router.receive(value, setOf("app.kodera.io")))
            assertNull(router.pendingDeepLink)
            assertTrue(router.unsupportedNotice)
        }
        assertTrue(router.receive("${"https"}://app.kodera.io/join/samourai", setOf("app.kodera.io")))
        assertEquals(PendingDeepLink(DeepLinkTarget.JoinWorkspace("samourai")), router.pendingDeepLink)
    }

    @Test fun hostileNewIntentsAreIgnoredByTheActivityWithoutClearingItsSlot() {
        // No service bootstrap is needed to exercise the Activity's inbound intent boundary.
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val onIntent = MainActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java).apply { isAccessible = true }
        val slot = MainActivity::class.java.getDeclaredField("incomingDeepLink").apply { isAccessible = true }
        fun send(action: String, scheme: String, authority: String = "app.kodera.io", path: String = "/join/samourai") {
            onIntent.invoke(activity, Intent(action, Uri.parse("$scheme://$authority$path")))
        }
        send(Intent.ACTION_VIEW, "https")
        val pending = slot.get(activity)
        assertEquals(DeepLinkTarget.JoinWorkspace("samourai"), pending)
        send(Intent.ACTION_VIEW, "kodera")
        assertEquals(pending, slot.get(activity))
        send(Intent.ACTION_VIEW, "http")
        assertEquals(pending, slot.get(activity))
        send(Intent.ACTION_VIEW, "https", "unknown.example")
        assertEquals(pending, slot.get(activity))
        send(Intent.ACTION_SEND, "https")
        assertEquals(pending, slot.get(activity))
        send(Intent.ACTION_VIEW, "https", "app.kodera.io:")
        assertEquals(pending, slot.get(activity))
        send(Intent.ACTION_VIEW, "https", path = "/samourai/workspace/$channelId?%65vent=%24one")
        assertEquals(pending, slot.get(activity))
        send(Intent.ACTION_VIEW, "https", path = "/espace/callback/android")
        assertEquals(pending, slot.get(activity))
        send(Intent.ACTION_VIEW, "https", path = "/invitations/accept/abc")
        assertEquals(DeepLinkOutcome.Unsupported, slot.get(activity))
    }

    @Test fun historyIntentsCannotReplayOrReplaceTheActivityPendingLink() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val receive = MainActivity::class.java.getDeclaredMethod("receiveDeepLink", Intent::class.java).apply { isAccessible = true }
        val onIntent = MainActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java).apply { isAccessible = true }
        val slot = MainActivity::class.java.getDeclaredField("incomingDeepLink").apply { isAccessible = true }
        val history = Intent(Intent.ACTION_VIEW, Uri.parse(link("/join/another")))
            .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY or Intent.FLAG_ACTIVITY_NEW_TASK)
        // Cold launch and onNewIntent share the same history refusal boundary.
        receive.invoke(activity, history)
        assertNull(slot.get(activity))
        onIntent.invoke(activity, history)
        assertNull(slot.get(activity))
        onIntent.invoke(activity, Intent(Intent.ACTION_VIEW, Uri.parse(link("/samourai/workspace/$channelId"))))
        val pending = DeepLinkTarget.Channel("samourai", channelId, null)
        assertEquals(pending, slot.get(activity))
        receive.invoke(activity, history)
        onIntent.invoke(activity, history)
        assertEquals(pending, slot.get(activity))
        onIntent.invoke(activity, Intent(Intent.ACTION_VIEW, Uri.parse(link("/join/another"))))
        assertEquals(DeepLinkTarget.JoinWorkspace("another"), slot.get(activity))
    }

    @Test fun newViewIntentDuringSignInPreservesTheAttemptAndPendingChannel() {
        var cancellations = 0
        var results = 0
        val browser = object : BrowserAuthorization, AuthorizationBackend {
            override fun attach(presenter: AuthorizationPresenter) {}
            override fun detach(presenter: AuthorizationPresenter) {}
            override fun onAuthorizationResult(data: Intent?): Boolean { results++; return true }
            override fun cancelAuthorization(): Boolean { cancellations++; return true }
            override fun cancelAuthorization(attempt: SignInAttempt): Boolean { cancellations++; return true }
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration): StoredGrant =
                error("The test holds the sign-in worker")
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean): FreshToken =
                error("An incoming link must not refresh tokens")
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) {
                error("An incoming link must not revoke sign-in")
            }
        }
        val client = "test-client"
        val issuerOrigin = url(ConnectionPolicy.HTTPS, "auth.example")
        val issuer = url(ConnectionPolicy.HTTPS, "auth.example/realms/samourai")
        val configuration = SignInConfiguration(client, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(configuration, InMemoryTokenStore(), browser)
        val jobs = ArrayDeque<Runnable>()
        val session = SessionController(Deployment(null, configuration, null, null), browser, service,
            Executor { it.run() }, { true }, Executor { jobs.addLast(it) })
        try {
            session.start()
            while (jobs.isNotEmpty()) jobs.removeFirst().run()
            assertEquals(SessionPhase.SignedOut, session.phase)
            session.signIn(issuer, organisation, "samourai")
            assertEquals(SessionPhase.SigningIn, session.phase)
            assertEquals(1, jobs.size)
            val activity = Robolectric.buildActivity(MainActivity::class.java).get()
            MainActivity::class.java.getDeclaredField("session").apply { isAccessible = true }.set(activity, session)
            val onIntent = MainActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java).apply { isAccessible = true }
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link("/samourai/workspace/$channelId?event=%24event")))
            onIntent.invoke(activity, intent)
            assertSame(intent, activity.intent)
            assertEquals(SessionPhase.SigningIn, session.phase)
            assertFalse(session.cancellingSignIn)
            assertEquals(0, cancellations)
            assertEquals(0, results)
            assertEquals(1, jobs.size)
            val slot = MainActivity::class.java.getDeclaredField("incomingDeepLink").apply { isAccessible = true }
            assertEquals(target, slot.get(activity))
            val router = AppRouter()
            router.offer(slot.get(activity) as DeepLinkOutcome)
            router.bindFence(null, null) { fail("Sign-in must keep the link pending") }
            router.consumeEntryJoin { fail("A channel link must wait for sign-in") }
            assertEquals(PendingDeepLink(target), router.pendingDeepLink)
            router.bindFence("account-fence", organisation) {}
            router.consume(loaded, "samourai") { _, _ -> true }
            assertEquals(conversation.copy(focusEventId = "\$event"), router.route)
            assertNull(router.pendingDeepLink)
        } finally {
            session.close()
        }
    }

    @Test fun manifestKeepsOneMainActivityForExternalAppLinks() {
        val context = RuntimeEnvironment.getApplication()
        val info = context.packageManager.getActivityInfo(ComponentName(context, MainActivity::class.java), 0)
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TASK, info.launchMode)
    }

    @Test fun verifiedWorkspacePatternCoversBothChannelShapesWithoutCapturingCallbacks() {
        val pattern = PatternMatcher("/.*/workspace/.*", PatternMatcher.PATTERN_SIMPLE_GLOB)
        assertTrue(pattern.match("/samourai/workspace/$channelId"))
        assertTrue(pattern.match("/samourai/workspace/channels/$channelId"))
        assertFalse(pattern.match("/espace/callback/android"))
        assertFalse(pattern.match("/espace/callback/android/extra"))
    }

    @Test fun productionShellBackClearsReplyThenClosesConversationThenReturnsFromYouThenExits() {
        val router = router()
        lateinit var activity: ComponentActivity
        var active by mutableStateOf<ChannelConversationController?>(null)
        var closes = 0
        compose.setContent {
            activity = requireNotNull(LocalActivity.current) as ComponentActivity
            KoderaTheme {
                SignedInScreen(MemberState.Loaded("Member", "Workspace"), loaded, {}, {}, {}, {}, appRouter = router,
                    activeConversation = active, onOpenChannel = { selected, org ->
                        active = ChannelConversationController(requireNotNull(ChannelConversationScope.fromChannel(org, selected)))
                    }, onCloseChannel = { closes++; active?.clear(); active = null })
            }
        }
        compose.onNodeWithText("General").performClick()
        compose.runOnIdle {
            assertEquals(conversation, router.route)
            active!!.selectReplyTarget(MatrixTimelineMessage("event", "\$event", null, "@member:example", "Member", "Hello",
                1L, MatrixDeliveryStatus.SENT))
        }
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertNull(active!!.activeReplyTarget); assertEquals(0, closes) }
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertNull(active); assertEquals(1, closes) }
        tab(R.string.workspace_tab_profile).performClick()
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        tab(R.string.workspace_tab_channels).assertIsSelected()
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertTrue(activity.isFinishing || activity.isDestroyed) }
    }

    @Test fun signingInBackCancelsInsteadOfExitingTheActivity() {
        lateinit var activity: ComponentActivity
        var phase by mutableStateOf<SessionPhase>(SessionPhase.SigningIn)
        var cancels = 0
        compose.setContent {
            activity = requireNotNull(LocalActivity.current) as ComponentActivity
            SignInBackHandler(phase) { cancels++; phase = SessionPhase.SignedOut }
        }
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertEquals(1, cancels); assertFalse(activity.isFinishing) }
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { assertTrue(activity.isFinishing || activity.isDestroyed) }
    }

    @Test fun nativeSheetBackDismissesAppearanceBeforeReturningFromYou() {
        val router = router()
        val preferences = TestUiPreferencesStore()
        lateinit var activity: ComponentActivity
        var closes = 0
        router.openAppearance()
        compose.setContent {
            activity = requireNotNull(LocalActivity.current) as ComponentActivity
            KoderaTheme { CompositionLocalProvider(LocalUiPreferences provides preferences) {
                SignedInScreen(MemberState.Loaded("Member", "Workspace"), loaded, {}, {}, {}, {}, appRouter = router,
                    onCloseChannel = { closes++ })
            } }
        }
        compose.onNodeWithText(label(R.string.appearance_preview_channel)).assertIsDisplayed()
        compose.runOnIdle { requireNotNull(ShadowDialog.getLatestDialog()).onBackPressed() }
        compose.onNodeWithText(label(R.string.appearance_preview_channel)).assertDoesNotExist()
        compose.runOnIdle { assertEquals(AppRoute.You, router.route); assertEquals(0, closes) }
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        tab(R.string.workspace_tab_channels).assertIsSelected()
    }

    @Test fun aNewFenceDiscardsSavedTabSheetsAlongWithTypedRoutes() {
        val router = router()
        val preferences = TestUiPreferencesStore()
        var fence by mutableStateOf("account-fence")
        compose.setContent { KoderaTheme { CompositionLocalProvider(LocalUiPreferences provides preferences) {
            LaunchedEffect(fence) { router.bindFence(fence, organisation) {} }
            key(fence) {
                SignedInScreen(MemberState.Loaded("Member", "Workspace"), loaded, {}, {}, {}, {}, appRouter = router)
            }
        } } }
        tab(R.string.workspace_tab_profile).performClick()
        compose.onNodeWithText(label(R.string.appearance_title)).performClick()
        compose.onNodeWithText(label(R.string.appearance_preview_hint)).assertIsDisplayed()
        compose.runOnIdle { fence = "replacement-fence" }
        compose.onNodeWithText(label(R.string.appearance_preview_hint)).assertDoesNotExist()
        tab(R.string.workspace_tab_channels).assertIsSelected()
        tab(R.string.workspace_tab_profile).performClick()
        compose.onNodeWithText(label(R.string.appearance_preview_hint)).assertDoesNotExist()
    }
}

/** Ordinary variant tests also run when the debug Compose host is excluded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppRouterBuildBoundaryTests {
    @Test fun restoringOrOpeningDiagnosticsAlwaysRequiresBuildAvailability() {
        val restored = requireNotNull(AppRouter.Saver.restore(listOf("YOU", "", "", "", "diagnostics",
            "fence", "", "false", "", "", "")))
        val expected = if (DeveloperDiagnostics.available) AppRoute.Diagnostics else AppRoute.You
        assertEquals(expected, restored.route)
        val fresh = AppRouter().apply { select(AppTab.YOU); openDiagnostics() }
        assertEquals(expected, fresh.route)
    }
}
