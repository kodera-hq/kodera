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
import io.kodera.android.entry.Deployment
import io.kodera.android.session.*
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.LocalUiPreferences
import io.kodera.android.ui.screens.TestUiPreferencesStore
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
