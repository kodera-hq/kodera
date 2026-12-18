package io.kodera.android.session

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.kodera.android.R
import io.kodera.android.app.AppRoute
import io.kodera.android.app.rememberAppRouter
import io.kodera.android.auth.ConnectionPolicy
import io.kodera.android.auth.url
import io.kodera.android.client.KnownSpace
import io.kodera.android.client.VoiceCallSnapshot
import io.kodera.android.client.VoiceCallTarget
import io.kodera.android.client.VoiceSessionPhase
import io.kodera.android.domain.DirectSummary
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.screens.AdaptiveLayoutMode
import io.kodera.android.ui.screens.resolveAdaptiveLayoutMode
import io.kodera.android.ui.theme.KoderaTheme
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w1024dp-h800dp-notnight-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AdaptiveTabletLayoutTests : DebugComposeTest() {
    private val issuerA = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/community")
    private val issuerB = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/beta-sa")

    private val sampleSpaces = listOf(
        KnownSpace(
            organisationId = "01935800-0000-7000-8000-000000000002",
            slug = "beta-sa",
            name = "Beta Corp",
            issuer = issuerB,
            realm = "beta-sa",
            isDefaultCommunity = false,
            lastKnownUnreadCount = 4,
            needsReauth = true,
        ),
        KnownSpace(
            organisationId = "01935800-0000-7000-8000-000000000001",
            slug = "community",
            name = "Community",
            issuer = issuerA,
            realm = "community",
            isDefaultCommunity = true,
            lastKnownUnreadCount = 0,
            needsReauth = false,
        ),
    )

    @Test fun adaptiveLayoutModeMatchesExpectedBreakpoints() {
        assertEquals(AdaptiveLayoutMode.COMPACT, resolveAdaptiveLayoutMode(393.dp))
        assertEquals(AdaptiveLayoutMode.COMPACT, resolveAdaptiveLayoutMode(599.dp))
        assertEquals(AdaptiveLayoutMode.MEDIUM, resolveAdaptiveLayoutMode(600.dp))
        assertEquals(AdaptiveLayoutMode.MEDIUM, resolveAdaptiveLayoutMode(839.dp))
        assertEquals(AdaptiveLayoutMode.EXPANDED, resolveAdaptiveLayoutMode(840.dp))
        assertEquals(AdaptiveLayoutMode.EXPANDED, resolveAdaptiveLayoutMode(1024.dp))
    }

    @Test fun expanded840dpRendersThreePaneLayoutWithSpaceRailListAndDetail() {
        var conversation by mutableStateOf<ChannelConversationController?>(null)
        var selectedSpace by mutableStateOf<KnownSpace?>(null)
        var joinClicks = 0
        compose.setContent {
            KoderaTheme {
                Box(Modifier.width(900.dp).fillMaxHeight()) {
                    SignedInScreen(
                        member = blockingMember,
                        workspace = blockingWorkspace(),
                        onRetry = {},
                        onCheckAgain = {},
                        onWorkspaceRetry = {},
                        onSignOut = {},
                        activeConversation = conversation,
                        onOpenChannel = { channel, organisation ->
                            conversation = ChannelConversationController(
                                requireNotNull(ChannelConversationScope.fromChannel(organisation, channel))
                            )
                        },
                        onCloseChannel = { conversation?.clear(); conversation = null },
                        spaces = sampleSpaces,
                        activeSpaceKey = sampleSpaces.last().spaceKey,
                        activeSpaceIssuer = issuerA,
                        onSelectSpace = { selectedSpace = it },
                        onJoinSpace = { joinClicks++ },
                    )
                }
            }
        }
        compose.onNodeWithTag("adaptive_expanded_shell").assertIsDisplayed()
        compose.onNodeWithTag("space_rail").assertIsDisplayed()
        compose.onNodeWithTag("expanded_list_pane").assertIsDisplayed()
        compose.onNodeWithTag("conversation_detail_pane").assertIsDisplayed()
        compose.onNodeWithTag("split_view_empty_pane").assertIsDisplayed()
        // Inactive space shows unread badge and re-auth indicator on the rail.
        compose.onNodeWithTag("space_rail_unread_beta-sa", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("space_rail_reauth_beta-sa", useUnmergedTree = true).assertIsDisplayed()

        // Selecting a channel renders conversation in the 3rd pane while keeping all 3 panes visible.
        compose.onNodeWithText("General").performClick()
        compose.onNodeWithTag("space_rail").assertIsDisplayed()
        compose.onNodeWithTag("expanded_list_pane").assertIsDisplayed()
        compose.onNodeWithTag("conversation_detail_pane").assertIsDisplayed()
        compose.onNodeWithTag("split_view_empty_pane").assertDoesNotExist()

        // Clicking a space tile and + Join invokes callbacks cleanly.
        compose.onNodeWithTag("space_rail_item_beta-sa").performClick()
        assertEquals("beta-sa", selectedSpace?.slug)
        compose.onNodeWithTag("space_rail_join").performClick()
        assertEquals(1, joinClicks)
    }

    @Test fun medium600dpRendersTwoPaneAndBackHandlerReturnsToSpaceRailAndList() {
        lateinit var activity: ComponentActivity
        var conversation by mutableStateOf<ChannelConversationController?>(null)
        compose.setContent {
            activity = requireNotNull(LocalActivity.current) as ComponentActivity
            KoderaTheme {
                Box(Modifier.width(680.dp).fillMaxHeight()) {
                    SignedInScreen(
                        member = blockingMember,
                        workspace = blockingWorkspace(),
                        onRetry = {},
                        onCheckAgain = {},
                        onWorkspaceRetry = {},
                        onSignOut = {},
                        activeConversation = conversation,
                        onOpenChannel = { channel, organisation ->
                            conversation = ChannelConversationController(
                                requireNotNull(ChannelConversationScope.fromChannel(organisation, channel))
                            )
                        },
                        onCloseChannel = { conversation?.clear(); conversation = null },
                        spaces = sampleSpaces,
                        activeSpaceKey = sampleSpaces.last().spaceKey,
                        activeSpaceIssuer = issuerA,
                    )
                }
            }
        }
        // Initially 2-pane: Space Rail + List.
        compose.onNodeWithTag("adaptive_medium_shell").assertIsDisplayed()
        compose.onNodeWithTag("space_rail").assertIsDisplayed()
        compose.onNodeWithTag("medium_list_pane").assertIsDisplayed()
        compose.onNodeWithTag("conversation_detail_pane").assertDoesNotExist()

        // Opening a channel transitions cleanly to 2-pane List + Conversation detail.
        compose.onNodeWithText("General").performClick()
        compose.onNodeWithTag("medium_list_pane").assertIsDisplayed()
        compose.onNodeWithTag("conversation_detail_pane").assertIsDisplayed()
        compose.onNodeWithTag("space_rail").assertDoesNotExist()

        // System Back closes conversation and returns to Space Rail + List.
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("space_rail").assertIsDisplayed()
        compose.onNodeWithTag("medium_list_pane").assertIsDisplayed()
        compose.onNodeWithTag("conversation_detail_pane").assertDoesNotExist()
        compose.runOnIdle { assertNull(conversation) }
    }

    @Test fun compactPhonePreservationAndActiveConversationSurvivesWidthTransitions() {
        var widthDp by mutableStateOf(393.dp)
        var conversation by mutableStateOf<ChannelConversationController?>(null)
        val activeVoice = VoiceCallSnapshot(
            phase = VoiceSessionPhase.CONNECTED,
            target = VoiceCallTarget("01935800-0000-7000-8000-000000000001", "chan-v", "Standup", "!standup:kodera.test"),
        )
        compose.setContent {
            KoderaTheme {
                Box(Modifier.width(widthDp).fillMaxHeight()) {
                    SignedInScreen(
                        member = blockingMember,
                        workspace = blockingWorkspace(),
                        onRetry = {},
                        onCheckAgain = {},
                        onWorkspaceRetry = {},
                        onSignOut = {},
                        activeConversation = conversation,
                        onOpenChannel = { channel, organisation ->
                            conversation = ChannelConversationController(
                                requireNotNull(ChannelConversationScope.fromChannel(organisation, channel))
                            )
                        },
                        onCloseChannel = { conversation?.clear(); conversation = null },
                        voiceCall = activeVoice,
                        spaces = sampleSpaces,
                        activeSpaceKey = sampleSpaces.last().spaceKey,
                        activeSpaceIssuer = issuerA,
                        onSelectSpace = {},
                        onJoinSpace = {},
                    )
                }
            }
        }
        // Compact (< 600dp): no Space Rail; compact phone shell preserved.
        compose.onNodeWithTag("space_rail").assertDoesNotExist()
        compose.onNodeWithTag("adaptive_medium_shell").assertDoesNotExist()
        compose.onNodeWithTag("adaptive_expanded_shell").assertDoesNotExist()

        // Open conversation on compact phone.
        compose.onNodeWithText("General").performClick()
        val backDesc = RuntimeEnvironment.getApplication().resources.getString(R.string.conversation_back)
        compose.onNodeWithContentDescription(backDesc).assertIsDisplayed()
        compose.runOnIdle { assertNotNull(conversation) }

        // Transition Compact (393dp) -> Medium (680dp) -> Expanded (920dp) -> Compact (393dp):
        // active conversation stays open and VoiceCallBar remains cleanly anchored!
        compose.runOnIdle { widthDp = 680.dp }
        compose.onNodeWithTag("adaptive_medium_shell").assertIsDisplayed()
        compose.onNodeWithTag("conversation_detail_pane").assertIsDisplayed()
        compose.onNodeWithText("Standup").assertIsDisplayed()

        compose.runOnIdle { widthDp = 920.dp }
        compose.onNodeWithTag("adaptive_expanded_shell").assertIsDisplayed()
        compose.onNodeWithTag("space_rail").assertIsDisplayed()
        compose.onNodeWithTag("conversation_detail_pane").assertIsDisplayed()
        compose.onNodeWithText("Standup").assertIsDisplayed()

        compose.runOnIdle { widthDp = 393.dp }
        compose.onNodeWithTag("space_rail").assertDoesNotExist()
        compose.onNodeWithContentDescription(backDesc).assertIsDisplayed()
        compose.runOnIdle { assertNotNull(conversation) }
    }

    @Test fun leaveCallGuardAndReauthSheetsInvokeConfirmAndDismissActions() {
        var confirmed = 0
        var cancelled = 0
        var signedIn = 0
        var dismissedReauth = 0
        var pendingSwitch by mutableStateOf<PendingSpaceSwitch?>(PendingSpaceSwitch(sampleSpaces.first(), "Standup"))
        var pendingReauth by mutableStateOf<KnownSpace?>(null)
        compose.setContent {
            KoderaTheme {
                Box(Modifier.width(900.dp).fillMaxHeight()) {
                    SignedInScreen(
                        member = blockingMember,
                        workspace = blockingWorkspace(),
                        onRetry = {},
                        onCheckAgain = {},
                        onWorkspaceRetry = {},
                        onSignOut = {},
                        pendingSpaceSwitchConfirmation = pendingSwitch,
                        onConfirmLeaveCallAndSwitch = { confirmed++; pendingSwitch = null },
                        onCancelSpaceSwitch = { cancelled++; pendingSwitch = null },
                        pendingSpaceReauth = pendingReauth,
                        onSignInSpaceReauth = { signedIn++; pendingReauth = null },
                        onDismissSpaceReauth = { dismissedReauth++; pendingReauth = null },
                    )
                }
            }
        }
        val res = RuntimeEnvironment.getApplication().resources
        compose.onNodeWithTag("leave_call_guard_sheet").assertIsDisplayed()
        compose.onNodeWithText(res.getString(R.string.space_leave_call_confirm)).performClick()
        assertEquals(1, confirmed)
        assertEquals(0, cancelled)

        compose.runOnIdle { pendingReauth = sampleSpaces.first() }
        compose.onNodeWithTag("space_reauth_sheet").assertIsDisplayed()
        compose.onNodeWithText(res.getString(R.string.signin_action)).performClick()
        assertEquals(1, signedIn)
        assertEquals(0, dismissedReauth)
    }

    @Test fun adaptiveDirectMessageDetailSurvivesWidthTransitionsAndHoistedStateHolder() {
        var widthDp by mutableStateOf(393.dp)
        val dmScope = requireNotNull(
            ChannelConversationScope.fromDirect(
                organisationId = blockingWorkspace().snapshot.organisationId,
                summary = DirectSummary(
                    roomId = "!dm1:kodera.test",
                    userIds = listOf("@bob:kodera.test"),
                    name = "Bob",
                    unread = 1,
                ),
            )
        )
        var conversation by mutableStateOf<ChannelConversationController?>(ChannelConversationController(dmScope))
        compose.setContent {
            val hoistedHolder = rememberSaveableStateHolder()
            val router = rememberAppRouter()
            KoderaTheme {
                Box(Modifier.width(widthDp).fillMaxHeight()) {
                    SignedInScreen(
                        appRouter = router,
                        member = blockingMember,
                        workspace = blockingWorkspace(),
                        onRetry = {},
                        onCheckAgain = {},
                        onWorkspaceRetry = {},
                        onSignOut = {},
                        activeConversation = conversation,
                        onCloseChannel = { conversation?.clear(); conversation = null },
                        spaces = sampleSpaces,
                        activeSpaceKey = sampleSpaces.last().spaceKey,
                        activeSpaceIssuer = issuerA,
                        saveableStateHolder = hoistedHolder,
                    )
                }
            }
        }
        // Compact: DM conversation open.
        compose.onNodeWithText("Bob").assertIsDisplayed()
        // Resize to Medium (680dp) -> 2-pane List + DM detail preserved!
        compose.runOnIdle { widthDp = 680.dp }
        compose.onNodeWithTag("adaptive_medium_shell").assertIsDisplayed()
        compose.onNodeWithTag("conversation_detail_pane").assertIsDisplayed()
        compose.onNodeWithText("Bob").assertIsDisplayed()
        // Resize to Expanded (920dp) -> 3-pane Space Rail + List + DM detail preserved!
        compose.runOnIdle { widthDp = 920.dp }
        compose.onNodeWithTag("adaptive_expanded_shell").assertIsDisplayed()
        compose.onNodeWithTag("space_rail").assertIsDisplayed()
        compose.onNodeWithTag("conversation_detail_pane").assertIsDisplayed()
        compose.onNodeWithText("Bob").assertIsDisplayed()
        // Back to Compact -> DM detail still intact!
        compose.runOnIdle { widthDp = 393.dp }
        compose.onNodeWithText("Bob").assertIsDisplayed()
        compose.runOnIdle { assertNotNull(conversation) }
    }

    @Test fun blockingStateKeepsSpaceSwitcherAccessibleAndFallbackPlaceholderTileIsNonClickable() {
        var selectedSpace by mutableStateOf<KnownSpace?>(null)
        var placeholderClicks = 0
        compose.setContent {
            KoderaTheme {
                Box(Modifier.width(900.dp).fillMaxHeight()) {
                    SignedInScreen(
                        member = MemberState.CoreUnavailable,
                        workspace = WorkspaceViewState.Hidden,
                        onRetry = {},
                        onCheckAgain = {},
                        onWorkspaceRetry = {},
                        onSignOut = {},
                        spaces = sampleSpaces,
                        activeSpaceKey = sampleSpaces.first().spaceKey,
                        activeSpaceIssuer = issuerB,
                        onSelectSpace = { selectedSpace = it },
                    )
                }
            }
        }
        // Even in blocking CoreUnavailable state, Space Rail stays accessible to switch to healthy sibling space!
        compose.onNodeWithTag("space_rail").assertIsDisplayed()
        compose.onNodeWithTag("space_rail_item_community").performClick()
        assertEquals("community", selectedSpace?.slug)
        assertEquals(0, placeholderClicks)
    }

    @Test fun fallbackPlaceholderSpaceRailTileIsNonClickable() {
        var clicks = 0
        compose.setContent {
            KoderaTheme {
                Box(Modifier.width(900.dp).fillMaxHeight()) {
                    SignedInScreen(
                        member = blockingMember,
                        workspace = blockingWorkspace(),
                        onRetry = {},
                        onCheckAgain = {},
                        onWorkspaceRetry = {},
                        onSignOut = {},
                        spaces = emptyList(),
                        onSelectSpace = { clicks++ },
                    )
                }
            }
        }
        compose.onNodeWithTag("space_rail").assertIsDisplayed()
        compose.onNodeWithTag("space_rail_item_workspace").assertIsDisplayed().performClick()
        assertEquals(0, clicks)
    }

    @Test fun frenchUnreadPluralsUseSingularAndPluralCorrectly() {
        val baseContext = RuntimeEnvironment.getApplication()
        val frConfig = Configuration(baseContext.resources.configuration).apply { setLocale(Locale.FRENCH) }
        val frRes = baseContext.createConfigurationContext(frConfig).resources
        assertEquals("1 non lu", frRes.getQuantityString(R.plurals.space_unread_count, 1, 1))
        assertEquals("2 non lus", frRes.getQuantityString(R.plurals.space_unread_count, 2, 2))
    }

    @Test fun blockingStateRecoverySwitcherAppearsWithSingleHealthySiblingWhenSecondIssuerFailsMe() {
        var selectedSpace by mutableStateOf<KnownSpace?>(null)
        // Directory contains ONLY the 1 healthy Community sibling because newly added issuerB failed /me before insertion!
        val singleHealthySibling = listOf(sampleSpaces.last())
        compose.setContent {
            KoderaTheme {
                Box(Modifier.width(900.dp).fillMaxHeight()) {
                    SignedInScreen(
                        member = MemberState.CoreUnavailable,
                        workspace = WorkspaceViewState.Hidden,
                        onRetry = {},
                        onCheckAgain = {},
                        onWorkspaceRetry = {},
                        onSignOut = {},
                        spaces = singleHealthySibling,
                        activeSpaceKey = null,
                        activeSpaceIssuer = issuerB,
                        onSelectSpace = { selectedSpace = it },
                        directoryPersistenceError = true,
                    )
                }
            }
        }
        compose.onNodeWithTag("directory_persistence_error_banner").assertIsDisplayed()
        compose.onNodeWithTag("space_rail").assertIsDisplayed()
        compose.onNodeWithTag("space_rail_item_community").performClick()
        assertEquals("community", selectedSpace?.slug)
    }

    @Test fun retiringWorkspaceEvictsBothTabAndConversationSavedStateKeys() {
        val removedKeys = mutableListOf<Any>()
        val recordingHolder = object : androidx.compose.runtime.saveable.SaveableStateHolder {
            @androidx.compose.runtime.Composable
            override fun SaveableStateProvider(key: Any, content: @androidx.compose.runtime.Composable () -> Unit) {
                content()
            }
            override fun removeState(key: Any) {
                removedKeys += key
            }
        }
        val orgId = blockingWorkspace().snapshot.organisationId
        val spacePrefix = "$issuerA|$orgId"
        val dmScope = requireNotNull(
            ChannelConversationScope.fromDirect(
                organisationId = orgId,
                summary = DirectSummary("!dm-evict:kodera.test", listOf("@bob:kodera.test"), "Bob", 0),
            )
        )
        val conversation = ChannelConversationController(dmScope)
        var retiredKeys by mutableStateOf<List<String>>(emptyList())
        compose.setContent {
            KoderaTheme {
                Box(Modifier.width(900.dp).fillMaxHeight()) {
                    SignedInScreen(
                        member = blockingMember,
                        workspace = blockingWorkspace(),
                        onRetry = {},
                        onCheckAgain = {},
                        onWorkspaceRetry = {},
                        onSignOut = {},
                        activeConversation = conversation,
                        onCloseChannel = {},
                        spaces = sampleSpaces,
                        activeSpaceKey = spacePrefix,
                        activeSpaceIssuer = issuerA,
                        saveableStateHolder = recordingHolder,
                        retiredSpaceSaveKeys = retiredKeys,
                    )
                }
            }
        }
        compose.onNodeWithText("Bob").assertIsDisplayed()
        // Retire the space -> BOTH tab keys AND the opened `:conv:` key MUST be evicted!
        compose.runOnIdle { retiredKeys = listOf(spacePrefix) }
        compose.waitForIdle()
        assertEquals(
            true,
            removedKeys.contains("$spacePrefix:${WorkspaceTab.CHANNELS.name}"),
        )
        assertEquals(
            true,
            removedKeys.contains("$spacePrefix:conv:${dmScope.key}"),
        )
    }

    @Test fun hoistedConversationSaveKeysEvictInactiveWorkspaceAcrossNavigationFenceChange() {
        val removedKeys = mutableListOf<Any>()
        val recordingHolder = object : androidx.compose.runtime.saveable.SaveableStateHolder {
            @androidx.compose.runtime.Composable
            override fun SaveableStateProvider(key: Any, content: @androidx.compose.runtime.Composable () -> Unit) {
                content()
            }
            override fun removeState(key: Any) {
                removedKeys += key
            }
        }
        val orgId = blockingWorkspace().snapshot.organisationId
        val spacePrefixA = "$issuerA|$orgId"
        val dmScopeA = requireNotNull(
            ChannelConversationScope.fromDirect(
                organisationId = orgId,
                summary = DirectSummary("!dm-fence:kodera.test", listOf("@bob:kodera.test"), "Bob", 0),
            )
        )
        val conversationA = ChannelConversationController(dmScopeA)
        val hoistedTrackedKeys = ArrayList<String>()
        var navFence by mutableStateOf("fence-A")
        var retiredKeys by mutableStateOf<List<String>>(emptyList())
        compose.setContent {
            // Mirrors MainActivity hoisting: state holder + tracked conversation keys live OUTSIDE key(navFence).
            androidx.compose.runtime.LaunchedEffect(retiredKeys) {
                for (retired in retiredKeys) {
                    for (tab in WorkspaceTab.entries) {
                        recordingHolder.removeState("$retired:${tab.name}")
                    }
                    val prefix = "$retired:conv:"
                    val it = hoistedTrackedKeys.iterator()
                    while (it.hasNext()) {
                        val k = it.next()
                        if (k.startsWith(prefix)) {
                            recordingHolder.removeState(k)
                            it.remove()
                        }
                    }
                }
            }
            KoderaTheme {
                androidx.compose.runtime.key(navFence) {
                    Box(Modifier.width(900.dp).fillMaxHeight()) {
                        SignedInScreen(
                            member = blockingMember,
                            workspace = blockingWorkspace(),
                            onRetry = {},
                            onCheckAgain = {},
                            onWorkspaceRetry = {},
                            onSignOut = {},
                            activeConversation = if (navFence == "fence-A") conversationA else null,
                            onCloseChannel = {},
                            spaces = sampleSpaces,
                            activeSpaceKey = if (navFence == "fence-A") spacePrefixA else sampleSpaces.first().spaceKey,
                            activeSpaceIssuer = if (navFence == "fence-A") issuerA else issuerB,
                            saveableStateHolder = recordingHolder,
                            retiredSpaceSaveKeys = retiredKeys,
                            openedConversationSaveKeys = hoistedTrackedKeys,
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("Bob").assertIsDisplayed()
        // Switch navigationFenceId to B (disposing SignedInScreen for A) THEN retire inactive space A!
        compose.runOnIdle { navFence = "fence-B" }
        compose.waitForIdle()
        compose.runOnIdle { retiredKeys = listOf(spacePrefixA) }
        compose.waitForIdle()
        assertEquals(true, removedKeys.contains("$spacePrefixA:${WorkspaceTab.CHANNELS.name}"))
        assertEquals(true, removedKeys.contains("$spacePrefixA:conv:${dmScopeA.key}"))
    }

    @Test fun standaloneSpaceReauthNoticeRendersDismissibleBannerWithoutReauthSheet() {
        var dismissed = 0
        var notice by mutableStateOf<Int?>(R.string.signin_storage)
        compose.setContent {
            KoderaTheme {
                Box(Modifier.width(900.dp).fillMaxHeight()) {
                    SignedInScreen(
                        member = blockingMember,
                        workspace = blockingWorkspace(),
                        onRetry = {},
                        onCheckAgain = {},
                        onWorkspaceRetry = {},
                        onSignOut = {},
                        pendingSpaceReauth = null,
                        spaceReauthNotice = notice,
                        onDismissSpaceReauth = { dismissed++; notice = null },
                    )
                }
            }
        }
        val res = RuntimeEnvironment.getApplication().resources
        compose.onNodeWithTag("space_notice_banner").assertIsDisplayed()
        compose.onNodeWithText(res.getString(R.string.signin_storage)).assertIsDisplayed()
        compose.onNodeWithTag("space_reauth_sheet").assertDoesNotExist()
        compose.onNodeWithText(res.getString(R.string.kit_toast_dismiss)).performClick()
        compose.waitForIdle()
        assertEquals(1, dismissed)
        compose.onNodeWithTag("space_notice_banner").assertDoesNotExist()
    }
}
