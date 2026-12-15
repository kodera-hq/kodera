package io.kodera.android.ui.screens

import android.content.res.Configuration
import android.content.res.Resources
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import io.kodera.android.R
import io.kodera.android.session.MemberState
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.settings.ThemePreference
import io.kodera.android.settings.UiPreferencesStore
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.LocalUiPreferences
import io.kodera.tokens.KoderaTokens
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w393dp-h852dp-notnight-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase2YouAppearanceTests : DebugComposeTest() {
    @Test
    fun profileRendersEveryMemberStateAndKeepsRecoveryActions() {
        var member by mutableStateOf<MemberState>(MemberState.Loading)
        var retries = 0
        var checks = 0
        compose.setContent {
            KoderaTheme {
                YouScreen(member, onRetry = { retries++ }, onCheckAgain = { checks++ }, onSignOut = {})
            }
        }

        compose.onNode(hasText(text(R.string.session_title)) and heading).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.session_loading)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.appearance_title)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.workspace_sign_out)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.session_sign_out)).assertIsDisplayed()

        compose.runOnIdle { member = MemberState.Loaded("Ada Martin", "Design Studio") }
        compose.onNodeWithText("Ada Martin").assertIsDisplayed()
        compose.onNodeWithText("Design Studio").assertIsDisplayed()
        compose.onNodeWithContentDescription("Ada Martin").assertDoesNotExist()
        compose.onNodeWithText(text(R.string.session_loading)).assertDoesNotExist()
        compose.runOnIdle { member = MemberState.Loaded("Ada Martin", null) }
        compose.onNodeWithText("Design Studio").assertDoesNotExist()

        compose.runOnIdle { member = MemberState.CoreUnavailable }
        compose.onNodeWithText(text(R.string.session_core_unavailable)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.session_retry)).performClick()
        compose.runOnIdle { member = MemberState.NoOrganisationYet }
        compose.onNodeWithText(text(R.string.session_no_organisation)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.session_check_again)).performClick()
        compose.runOnIdle {
            assertEquals(1, retries)
            assertEquals(1, checks)
        }
    }

    @Test
    fun workspaceAndAccountActionsAreSeparateAndNoticeRemainsVisible() {
        var workspaceSignOuts = 0
        var accountSignOuts = 0
        var notice by mutableStateOf<Int?>(null)
        compose.setContent {
            KoderaTheme(themeOverride = KoderaTokens.Theme.Light) {
                YouScreen(
                    member = MemberState.Loaded("Ada Martin", "Design Studio"),
                    onRetry = {},
                    onCheckAgain = {},
                    onSignOut = { accountSignOuts++ },
                    onSignOutWorkspace = {
                        workspaceSignOuts++
                        notice = R.string.workspace_sign_out_shared
                    },
                    workspaceSignOutNotice = notice,
                )
            }
        }

        val workspaceSignOutLabel = text(R.string.workspace_sign_out)
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(workspaceSignOutLabel, useUnmergedTree = true).performScrollTo()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(KoderaTokens.light.badInk, layouts.single().layoutInput.style.color)
        compose.onNodeWithText(workspaceSignOutLabel).performClick()
        compose.onNodeWithText(text(R.string.workspace_sign_out_shared)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.session_sign_out)).performScrollTo()
            .assert(hasText(text(R.string.session_sign_out_hint))).performClick()
        compose.runOnIdle {
            assertEquals(1, workspaceSignOuts)
            assertEquals(1, accountSignOuts)
        }
    }

    @Test
    fun selectingEveryAppearanceUpdatesTheStoreCheckmarkAndPalette() {
        val store = TestUiPreferencesStore(ThemePreference.SYSTEM)
        var page = Color.Unspecified
        compose.setContent {
            ThemeFromPreferences(store) {
                val currentPage = LocalKoderaPalette.current.page
                SideEffect { page = currentPage }
                YouScreen(MemberState.Loaded("Ada Martin", "Design Studio"), {}, {}, {})
            }
        }

        assertEquals("You", text(R.string.session_title))
        assertEquals("Appearance", text(R.string.appearance_title))
        assertEquals(listOf("Dark", "Black", "Light", "System"), ThemePreference.entries.map { text(it.labelResId()) })
        val appearance = compose.onNode(hasText("Appearance") and hasText("System"))
        appearance.performClick()
        compose.onNode(hasText("Appearance") and heading).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.appearance_preview_channel)).assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.kit_channel_unread)).assertIsDisplayed()
        appearanceOption(ThemePreference.SYSTEM).assertIsSelected()

        val palettes = listOf(KoderaTokens.dark, KoderaTokens.black, KoderaTokens.light, KoderaTokens.light)
        ThemePreference.entries.zip(palettes).forEach { (option, palette) ->
            val optionRow = appearanceOption(option)
            optionRow.performClick()
            compose.runOnIdle {
                assertEquals(option, store.themePreference.value)
                assertEquals(palette.page, page)
            }
            optionRow.assertIsSelected()
            ThemePreference.entries.filter { it != option }.forEach { other ->
                appearanceOption(other).assert(!selected)
            }
        }

        compose.onNodeWithContentDescription(text(R.string.kit_sheet_close)).performClick()
        compose.onNode(hasText("Appearance") and heading).assertDoesNotExist()
        appearance.assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "fr-w320dp-h568dp-night-xxhdpi", fontScale = 2f)
    fun frenchProfileAndAppearanceStayReadableAtDoubleFontScale() {
        val store = TestUiPreferencesStore(ThemePreference.SYSTEM)
        val displayName = "Alexandria Morgan Fitzgerald"
        val workspace = "International Design and Research Studio"
        compose.setContent {
            assertEquals(2f, LocalDensity.current.fontScale)
            ThemeFromPreferences(store) {
                YouScreen(
                    member = MemberState.Loaded(displayName, workspace),
                    onRetry = {},
                    onCheckAgain = {},
                    onSignOut = {},
                    onSignOutWorkspace = {},
                    workspaceSignOutNotice = R.string.workspace_sign_out_shared,
                    uiPreferences = store,
                )
            }
        }

        listOf(R.string.session_title, R.string.appearance_title, R.string.you_account, R.string.session_sign_out,
            R.string.session_sign_out_hint, R.string.workspace_sign_out, R.string.workspace_sign_out_shared).forEach { label ->
            assertNotEquals(englishResources().getString(label), text(label))
            assertReadable(text(label))
        }
        assertReadable(displayName)
        assertReadable(workspace)

        compose.onNodeWithText(text(R.string.appearance_title)).performScrollTo().performClick()
        listOf(R.string.appearance_preview_channel, R.string.appearance_black_hint, R.string.appearance_system_hint).forEach {
            assertNotEquals(englishResources().getString(it), text(it))
            assertReadable(text(it))
        }
        ThemePreference.entries.forEach { option ->
            val label = option.labelResId()
            assertNotEquals(englishResources().getString(label), text(label))
            if (option == ThemePreference.SYSTEM) appearanceOption(option).assertIsSelected()
            else assertReadable(text(label))
        }
        appearanceOption(ThemePreference.BLACK).performScrollTo().performClick().assertIsSelected()
        assertReadable(text(R.string.appearance_system))
        compose.onNodeWithContentDescription(text(R.string.kit_sheet_close)).performClick()
        compose.onNode(hasText(text(R.string.appearance_title)) and hasText(text(R.string.appearance_black)))
            .performScrollTo().assertIsDisplayed()
    }

    private fun assertReadable(label: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        val textNode = compose.onNodeWithText(label, useUnmergedTree = true, ignoreCase = true)
            .performScrollTo().assertIsDisplayed()
        textNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertFalse("Text lost lines: $label", layout.multiParagraph.didExceedMaxLines)
        // Text layout reports fractional pixels, while the measured node uses whole pixels.
        for (line in 0 until layout.lineCount) {
            assertFalse("Text is shortened: $label", layout.isLineEllipsized(line))
            assertTrue("Text exceeds its layout width: $label",
                layout.getLineLeft(line) >= -1 && layout.getLineRight(line) <= layout.size.width + 1)
            assertTrue("Text exceeds its layout height: $label", layout.getLineBottom(line) <= layout.size.height + 1)
        }
        val node = textNode.fetchSemanticsNode()
        assertTrue("Text is clipped by the viewport: $label",
            node.boundsInRoot.width + 1 >= node.size.width && node.boundsInRoot.height + 1 >= node.size.height)
    }

    private fun text(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    private fun appearanceOption(option: ThemePreference) = compose.onNode(
        hasText(text(option.labelResId())) and !hasText(text(R.string.appearance_title)),
    )

    private fun englishResources(): Resources {
        val app = RuntimeEnvironment.getApplication()
        val english = Configuration(app.resources.configuration).apply { setLocale(Locale.ENGLISH) }
        return app.createConfigurationContext(english).resources
    }

    private val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
    private val selected = SemanticsMatcher.expectValue(SemanticsProperties.Selected, true)
}

@Composable
private fun ThemeFromPreferences(store: UiPreferencesStore, content: @Composable () -> Unit) {
    val theme by store.themePreference.collectAsState()
    KoderaTheme(themeOverride = theme.resolveTheme(isSystemInDarkTheme())) {
        CompositionLocalProvider(LocalUiPreferences provides store, content = content)
    }
}

internal class TestUiPreferencesStore(initial: ThemePreference = ThemePreference.Default) : UiPreferencesStore {
    private val current = MutableStateFlow(initial)
    override val themePreference: StateFlow<ThemePreference> = current.asStateFlow()

    override fun setThemePreference(preference: ThemePreference) {
        current.value = preference
    }
}
