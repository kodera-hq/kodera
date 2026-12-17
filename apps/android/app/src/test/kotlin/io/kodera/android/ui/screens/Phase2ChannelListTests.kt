package io.kodera.android.ui.screens

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.text.TextLayoutResult
import io.kodera.android.R
import io.kodera.android.client.VoiceCallSnapshot
import io.kodera.android.client.VoiceCallTarget
import io.kodera.android.client.VoiceSessionPhase
import io.kodera.android.client.WorkspaceCategory
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.client.WorkspaceSetup
import io.kodera.android.client.WorkspaceSetupState
import io.kodera.android.client.WorkspaceSnapshot
import io.kodera.android.client.WorkspaceState
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.session.MemberState
import io.kodera.android.session.SignedInScreen
import io.kodera.android.session.WorkspaceViewState
import io.kodera.android.settings.ChannelSectionCollapseStore
import io.kodera.android.settings.KeyValueBacking
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.tokens.KoderaTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w393dp-h844dp-night-xxhdpi", fontScale = 1f)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase2ChannelListTests : DebugComposeTest() {
    private val backing = MemoryBacking()
    private val store = ChannelSectionCollapseStore(backing)

    @Test
    fun showsAtLeastTwelveRowsInAn844DpViewportAndSupportsPullToRefresh() {
        var refreshes = 0
        val channels = List(25) { channel("Room ${it + 1}") }
        render { screen(loaded(channels), onRefresh = { refreshes++ }) }

        assertEquals(844, RuntimeEnvironment.getApplication().resources.configuration.screenHeightDp)
        val rows = compose.onAllNodes(hasText("Room ", substring = true) and hasClickAction())
        val visibleRows = rows.fetchSemanticsNodes().indices.count { rows[it].isDisplayed() }
        assertTrue("Expected at least 12 visible channel rows, found $visibleRows", visibleRows >= 12)

        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        compose.runOnIdle { assertEquals(1, refreshes) }
    }

    @Test
    fun searchMatchesChannelAndCategoryNamesAndTemporarilyExpandsMatchingSections() {
        val workspace = loaded(
            channels = listOf(channel("General")),
            categories = listOf(
                WorkspaceCategory("projects", "Projets d’été", null, listOf(channel("Équipe"), channel("Planning"))),
                WorkspaceCategory("social", "Social", null, listOf(channel("Coffee"))),
            ),
        )
        render { screen(workspace) }

        val projects = compose.onNodeWithText("PROJETS D’ÉTÉ")
        projects.performClick()
        compose.onNodeWithText("Équipe").assertDoesNotExist()

        val search = compose.onNodeWithContentDescription(text(R.string.channels_search_placeholder))
        search.performClick()
        val field = compose.onNode(hasSetTextAction())
        field.performTextReplacement("  EQUIPE  ")
        projects.assertIsDisplayed().assert(!hasClickAction())
        compose.onNodeWithText("Équipe").assertIsDisplayed()
        compose.onNodeWithText("Planning").assertDoesNotExist()
        compose.onNodeWithText("SOCIAL").assertDoesNotExist()
        compose.onNodeWithText("General").assertDoesNotExist()

        field.performTextReplacement("  PROJETS D’ETE  ")
        projects.assertIsDisplayed().assert(!hasClickAction())
        compose.onNodeWithText("Équipe").assertIsDisplayed()
        compose.onNodeWithText("Planning").assertIsDisplayed()
        compose.onNodeWithText("SOCIAL").assertDoesNotExist()
        compose.onNodeWithText("General").assertDoesNotExist()

        field.performTextReplacement("absent room")
        compose.onNodeWithText(text(R.string.channels_no_matches)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.channels_try_another_search)).assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.input_clear)).performClick()
        compose.onNodeWithText("General").assertIsDisplayed()

        field.performTextReplacement("coffee")
        field.assertIsFocused().performImeAction()
        field.assertIsNotFocused()
        compose.onNodeWithText("Coffee").assertIsDisplayed()
        val searchButton = compose.onNode(
            hasContentDescription(text(R.string.channels_search_placeholder)) and !hasSetTextAction(),
        )
        searchButton.assertIsSelected().performClick()
        searchButton.assertIsNotSelected()
        field.assertDoesNotExist()
        compose.onNodeWithText("General").assertIsDisplayed()
        compose.onNodeWithText("Équipe").assertDoesNotExist()
        projects.assert(hasClickAction())
        searchButton.performClick()
        field.assertIsFocused()
        compose.onNodeWithText("General").assertIsDisplayed()
        compose.onNodeWithText("Équipe").assertDoesNotExist()
    }

    @Test
    fun searchKeepsItsQueryAndStaysUnfocusedAcrossTabReturnAndRecreation() {
        val workspace = loaded(listOf(channel("General"), channel("Planning")))
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            KoderaTheme {
                SignedInScreen(
                    member = MemberState.Loaded("Member", WORKSPACE_NAME),
                    workspace = workspace,
                    onRetry = {},
                    onCheckAgain = {},
                    onWorkspaceRetry = {},
                    onSignOut = {},
                )
            }
        }

        compose.onNodeWithContentDescription(text(R.string.channels_search_placeholder)).performClick()
        val field = compose.onNode(hasSetTextAction()).assertIsFocused()
        field.performTextReplacement("Planning")
        val tab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        compose.onNode(hasText(text(R.string.workspace_tab_profile)) and tab).performClick()
        field.assertDoesNotExist()
        compose.onNode(hasText(text(R.string.workspace_tab_channels)) and tab).performClick()
        field.assertIsNotFocused()
        compose.onNodeWithText("General").assertDoesNotExist()

        field.performClick().assertIsFocused()
        restoration.emulateSavedInstanceStateRestore()
        field.assertIsNotFocused()
        compose.onNodeWithText("General").assertDoesNotExist()
    }

    @Test
    fun collapsePersistsAcrossStoreInstancesAndIsScopedToTheOrganisation() {
        val category = WorkspaceCategory("section-id", "Projects", null, listOf(channel("Planning")))
        val firstWorkspace = loaded(categories = listOf(category))
        val secondWorkspace = WorkspaceViewState.Loaded(firstWorkspace.snapshot.copy(organisationId = "second-organisation"))
        var workspace by mutableStateOf(firstWorkspace)
        render { screen(workspace) }

        val header = compose.onNodeWithText("PROJECTS")
        header.performClick()
        compose.onNodeWithText("Planning").assertDoesNotExist()
        assertEquals(setOf("section-id"), ChannelSectionCollapseStore(backing).collapsedSections("organisation"))
        assertEquals(emptySet<String>(), ChannelSectionCollapseStore(backing).collapsedSections("second-organisation"))
        assertEquals(listOf("[\"section-id\"]"), backing.values.values.toList())

        compose.runOnIdle { workspace = secondWorkspace }
        compose.onNodeWithText("Planning").assertIsDisplayed()
        compose.runOnIdle { workspace = firstWorkspace }
        compose.onNodeWithText("Planning").assertDoesNotExist()
        header.performClick()
        compose.onNodeWithText("Planning").assertIsDisplayed()
        assertEquals(emptySet<String>(), ChannelSectionCollapseStore(backing).collapsedSections("organisation"))
    }

    @Test
    fun opensTextChannelsAndKeepsArchivedRowsDisabledAndDimmedWithoutAnnouncingMute() {
        val general = channel("General")
        val archived = channel("Old room").copy(lifecycle = WorkspaceChannelLifecycle.ARCHIVED)
        val pending = channel("Pending room").copy(roomState = ChannelRoomState.PENDING)
        val failed = channel("Failed room").copy(roomState = ChannelRoomState.FAILED)
        var opened: Pair<WorkspaceChannel, String>? = null
        render {
            screen(loaded(listOf(general, archived, pending, failed)), onOpenChannel = { channel, id -> opened = channel to id })
        }

        compose.onNodeWithText("General").performClick()
        compose.runOnIdle { assertEquals(general to "organisation", opened) }
        val muted = text(R.string.kit_channel_muted)
        val archivedRow = compose.onNodeWithText("Old room")
            .assertIsNotEnabled()
            .assert(!hasClickAction())
            .assert(SemanticsMatcher("StateDescription excludes the muted label") { node ->
                !node.config.getOrNull(SemanticsProperties.StateDescription).orEmpty().contains(muted)
            })
        val palette = KoderaTokens.Theme.Dark.palette
        compose.onNodeWithText("Old room", useUnmergedTree = true).assertContainsColor(palette.ink3)
        archivedRow.assertContainsColor(palette.ink4)
        compose.onNodeWithText(text(R.string.workspace_channel_archived)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.workspace_room_pending)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.workspace_room_failed)).assertIsDisplayed()
    }

    @Test
    fun workspaceSignOutNoticeIsVisibleAndPoliteOnChannels() {
        var notice by mutableStateOf<Int?>(null)
        val workspace = loaded(listOf(channel("General")))
        render {
            SignedInScreen(
                member = MemberState.Loaded("Member", WORKSPACE_NAME),
                workspace = workspace,
                onRetry = {},
                onCheckAgain = {},
                onWorkspaceRetry = {},
                onSignOut = {},
                workspaceSignOutNotice = notice,
            )
        }

        compose.onNode(hasText(text(R.string.workspace_tab_channels)) and
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)).assertIsSelected()
        val message = compose.onNodeWithText(text(R.string.workspace_sign_out_shared))
        message.assertDoesNotExist()
        compose.runOnIdle { notice = R.string.workspace_sign_out_shared }
        message.assertIsDisplayed()
        politeBanner(R.string.workspace_sign_out_shared).assertIsDisplayed()
    }

    @Test
    fun activeVoiceChannelJoinsWhenTappedAndShowsConnectedBadgeWhenActive() {
        val voice = channel("Studio").copy(kind = ChannelKind.AUDIO)
        var joined: Pair<WorkspaceChannel, String>? = null
        var openedSheet = 0
        var voiceCall by mutableStateOf(VoiceCallSnapshot())
        render {
            ChannelListScreen(
                organisationName = WORKSPACE_NAME,
                workspace = loaded(listOf(channel("General"), voice)),
                actionsEnabled = true,
                onRefresh = {},
                onOpenProximity = null,
                onOpenChannel = { _, _ -> },
                voiceCall = voiceCall,
                onEnterVoiceChannel = { ch, org -> joined = ch to org },
                onOpenActiveVoiceCall = { openedSheet++ },
                collapseStore = store,
            )
        }

        compose.onNodeWithText("Studio").performClick()
        compose.runOnIdle { assertEquals(voice to "organisation", joined) }

        // When already joined, tapping the row opens the active VoiceCallSheet and displays Connected badge.
        compose.runOnIdle {
            voiceCall = VoiceCallSnapshot(
                phase = VoiceSessionPhase.CONNECTED,
                target = VoiceCallTarget("organisation", voice.id, voice.name, "!studio:example.org"),
            )
        }
        compose.onNodeWithText(text(R.string.voice_call_connected_badge)).assertIsDisplayed()
        compose.onNodeWithText("Studio").performClick()
        compose.runOnIdle { assertEquals(1, openedSheet) }
    }

    @Test
    fun workspaceMenuShowsCountsAndDismissesAfterEachAction() {
        var refreshes = 0
        var proximityOpens = 0
        var signOuts = 0
        var canOpenProximity by mutableStateOf(true)
        var canSignOut by mutableStateOf(true)
        var workspace by mutableStateOf<WorkspaceViewState>(loaded(
            listOf(channel("General")),
            listOf(WorkspaceCategory("social", "Social", null, listOf(channel("Coffee")))),
        ))
        render {
            screen(
                workspace,
                onRefresh = { refreshes++ },
                onOpenProximity = if (canOpenProximity) ({ proximityOpens++ }) else null,
                onSignOutWorkspace = if (canSignOut) ({ signOuts++ }) else null,
            )
        }
        val menu = compose.onNodeWithText(text(R.string.workspace_menu_title))
        val trigger = compose.onNode(
            hasText(WORKSPACE_NAME) and hasClickAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button),
        )
        val signOut = compose.onNodeWithText(text(R.string.workspace_sign_out))
        trigger.performClick()
        menu.assertIsDisplayed()
        compose.onNodeWithText(text(R.string.workspace_channel_count_many, 2)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.workspace_refresh)).performClick()
        menu.assertDoesNotExist()
        trigger.performClick()
        compose.onNodeWithText(text(R.string.workspace_proximity_card_title)).performClick()
        menu.assertDoesNotExist()
        trigger.performClick()
        signOut.performClick()
        menu.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, refreshes)
            assertEquals(1, proximityOpens)
            assertEquals(1, signOuts)
            canOpenProximity = false
            canSignOut = false
            workspace = loaded(listOf(channel("General")))
        }
        trigger.performClick()
        compose.onNodeWithText(text(R.string.workspace_channel_count_one)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.workspace_proximity_card_title)).assertDoesNotExist()
        signOut.assertDoesNotExist()
        compose.onNodeWithContentDescription(text(R.string.kit_sheet_close)).performClick()

        compose.runOnIdle {
            canSignOut = true
            workspace = WorkspaceViewState.Loading
        }
        trigger.performClick()
        compose.onNodeWithText(text(R.string.workspace_refresh)).assertIsNotEnabled()
        signOut.assertDoesNotExist()
    }

    @Test
    fun showsFailureLoadingEmptyAndSetupStates() {
        var workspace by mutableStateOf<WorkspaceViewState>(WorkspaceViewState.Loading)
        var cached by mutableStateOf<WorkspaceViewState.Loaded?>(null)
        var refreshes = 0
        render {
            screen(workspace, presentation = cached, onRefresh = { refreshes++ }, onOpenChannel = { _, _ -> error("Channel opened") })
        }
        val loading = compose.onNodeWithContentDescription(text(R.string.workspace_loading))
        loading.assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.workspace_refresh)).assertIsNotEnabled()

        compose.runOnIdle { cached = loaded(listOf(channel("Cached room"))) }
        compose.onNodeWithText("Cached room").assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { workspace = WorkspaceViewState.Unavailable(R.string.workspace_service_unavailable) }
        compose.onNodeWithText(text(R.string.workspace_service_unavailable)).assertIsDisplayed()
        politeBanner(R.string.workspace_service_unavailable).assertIsDisplayed()
        compose.onNodeWithText("Cached room").assertIsDisplayed().assertIsNotEnabled()
        val retry = compose.onNodeWithText(text(R.string.session_retry))
        retry.performClick()
        compose.runOnIdle { assertEquals(1, refreshes) }

        compose.runOnIdle { workspace = WorkspaceViewState.TargetUnavailable }
        compose.onNodeWithText(text(R.string.workspace_service_unavailable)).assertIsDisplayed()
        politeBanner(R.string.workspace_service_unavailable).assertIsDisplayed()
        retry.assertDoesNotExist()
        compose.onNodeWithText("Cached room").assertDoesNotExist()

        compose.runOnIdle { workspace = loaded() }
        compose.onNodeWithText(text(R.string.workspace_empty)).assertIsDisplayed()
        for ((setup, label) in listOf(
            WorkspaceSetupState.PENDING to R.string.workspace_setup_pending,
            WorkspaceSetupState.RUNNING to R.string.workspace_setup_running,
            WorkspaceSetupState.FAILED to R.string.workspace_setup_failed,
            WorkspaceSetupState.READY to R.string.workspace_not_initialised,
        )) {
            val empty = loaded().snapshot
            compose.runOnIdle {
                workspace = WorkspaceViewState.Loaded(empty.copy(
                    state = WorkspaceState.NOT_INITIALISED, id = null, setup = WorkspaceSetup(setup, null),
                ))
            }
            compose.onNodeWithText(text(label)).assertIsDisplayed()
            if (setup == WorkspaceSetupState.FAILED) politeBanner(label).assertIsDisplayed()
            compose.onNodeWithText(text(R.string.workspace_empty)).assertDoesNotExist()
        }
    }

    @Test
    fun blankOrganisationNameFallsBackToWorkspaceTitle() {
        render { screen(loaded(), organisationName = " \t ") }

        compose.onNodeWithText(text(R.string.workspace_title))
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
    }

    @Test
    @Config(qualifiers = "en-w320dp-h844dp-night-xxhdpi", fontScale = 2f)
    fun largeWorkspaceBarKeepsBothActionsVisibleAtNarrowWidths() {
        val name = "Atelier de design et de recherche"
        render { screen(loaded(listOf(channel("General"))), organisationName = name) }

        compose.onNodeWithText(name).assertIsDisplayed()
        val layout = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(name, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        assertFalse(layout.single().didOverflowWidth)
        assertTrue(layout.single().lineCount in 1..2)
        compose.onNodeWithContentDescription(text(R.string.channels_search_placeholder)).assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.workspace_refresh)).assertIsDisplayed()
    }

    private fun render(content: @Composable () -> Unit) {
        compose.setContent { KoderaTheme(content = content) }
    }

    @Composable
    private fun screen(
        workspace: WorkspaceViewState,
        organisationName: String = WORKSPACE_NAME,
        actionsEnabled: Boolean = true,
        presentation: WorkspaceViewState.Loaded? = null,
        onRefresh: () -> Unit = {},
        onOpenProximity: (() -> Unit)? = {},
        onOpenChannel: ((WorkspaceChannel, String) -> Unit)? = { _, _ -> },
        onSignOutWorkspace: (() -> Unit)? = null,
    ) = ChannelListScreen(
        organisationName = organisationName,
        workspace = workspace,
        actionsEnabled = actionsEnabled,
        onRefresh = onRefresh,
        onOpenProximity = onOpenProximity,
        presentation = presentation,
        onOpenChannel = onOpenChannel,
        onSignOutWorkspace = onSignOutWorkspace,
        collapseStore = store,
    )

    private fun loaded(
        channels: List<WorkspaceChannel> = emptyList(),
        categories: List<WorkspaceCategory> = emptyList(),
    ) = WorkspaceViewState.Loaded(WorkspaceSnapshot(
        organisationId = "organisation",
        state = WorkspaceState.INITIALISED,
        setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
        canInitialise = false,
        id = "workspace",
        categories = categories,
        uncategorisedChannels = channels,
    ))

    private fun channel(name: String) = WorkspaceChannel(
        id = name.lowercase(),
        kind = ChannelKind.TEXT,
        name = name,
        templateKey = null,
        topic = "",
        lifecycle = WorkspaceChannelLifecycle.ACTIVE,
        roomState = ChannelRoomState.READY,
    )

    private fun text(id: Int, vararg args: Any) = RuntimeEnvironment.getApplication().getString(id, *args)

    private fun politeBanner(@StringRes message: Int) = compose.onNode(
        SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and
            hasAnyDescendant(hasText(text(message))),
        useUnmergedTree = true,
    )

    private fun SemanticsNodeInteraction.assertContainsColor(color: Color) {
        val pixels = captureToImage().toPixelMap()
        assertTrue("Expected rendered color $color", (0 until pixels.height).any { y ->
            (0 until pixels.width).any { x -> pixels[x, y].toArgb() == color.toArgb() }
        })
    }

    private class MemoryBacking : KeyValueBacking {
        val values = mutableMapOf<String, String>()

        override fun getString(key: String) = values[key]
        override fun putString(key: String, value: String) {
            values[key] = value
        }
    }

    private companion object {
        const val WORKSPACE_NAME = "Design Studio"
    }
}
