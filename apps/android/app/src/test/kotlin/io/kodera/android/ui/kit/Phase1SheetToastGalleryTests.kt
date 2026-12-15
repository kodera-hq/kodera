package io.kodera.android.ui.kit

import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.kodera.android.diagnostics.DeveloperDiagnostics
import io.kodera.android.session.WorkspaceViewState
import io.kodera.android.ui.theme.KoderaMotion
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.LocalKoderaElevation
import io.kodera.android.ui.theme.LocalKoderaReduceMotion
import io.kodera.tokens.KoderaTokens.Theme
import kotlin.math.pow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.android.controller.ActivityController

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase1SheetToastGalleryTests {
    // Robolectric launches the activity directly so both variants can exercise the shared UI.
    @get:Rule val compose = createEmptyComposeRule()
    private var activityController: ActivityController<ComponentActivity>? = null

    @After
    fun closeActivity() {
        activityController?.close()
    }

    @Test
    fun toastTextMeetsWcagAaForEveryThemeAndTone() {
        assertEquals(5, Theme.entries.size)
        assertEquals(4, KToastTone.entries.size)
        for (theme in Theme.entries) {
            for (tone in KToastTone.entries) {
                val colors = resolveKToastColors(tone, theme.palette)
                val foreground = luminance(colors.foreground)
                val background = luminance(colors.background)
                val contrast = (maxOf(foreground, background) + 0.05) / (minOf(foreground, background) + 0.05)
                assertTrue("${theme.name}/${tone.name} contrast: $contrast", contrast >= 4.5)
                if (tone == KToastTone.Neutral && (theme == Theme.Light || theme == Theme.Dark)) {
                    assertTrue("${theme.name} neutral controls contrast: $contrast", contrast >= 17.0)
                }
            }
        }
    }

    @Test
    fun toastGuardsMissingActionsAndCanOptOutOfAnnouncements() {
        assertFalse(kToastShowsAction(null, hasHandler = true))
        assertFalse(kToastShowsAction(" \t ", hasHandler = true))
        assertFalse(kToastShowsAction("Retry", hasHandler = false))
        assertTrue(kToastShowsAction("Retry", hasHandler = true))

        setContent {
            Column {
                KToast("Blank action", Modifier.testTag("announced"), actionLabel = " \t ", onAction = {})
                KToast("Missing callback", Modifier.testTag("quiet"), actionLabel = "Retry", liveRegion = false)
            }
        }

        compose.onNodeWithTag("announced")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        compose.onNodeWithTag("quiet")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
    }

    @Test
    @Config(qualifiers = "fr-w393dp-h852dp-xxhdpi", fontScale = 2.0f)
    fun toastStacksFrenchActionBelowReadableMessageAndKeepsBothTargets() {
        val message = "La connexion au serveur a été interrompue."
        val label = "Se reconnecter"
        var actionClicks = 0
        var dismissClicks = 0
        setContent {
            assertEquals(2.0f, LocalDensity.current.fontScale)
            Box(Modifier.width(360.dp)) {
                KToast(
                    message = message,
                    actionLabel = label,
                    onAction = { actionClicks++ },
                    onDismiss = { dismissClicks++ },
                )
            }
        }

        val text = compose.onNodeWithText(message).assertIsDisplayed().assertWidthIsAtLeast(200.dp)
        val action = compose.onNodeWithText(label).assertHitTarget()
        val dismiss = compose.onNodeWithContentDescription("Ignorer").assertHitTarget()
        val textBounds = text.getUnclippedBoundsInRoot()
        assertTrue(action.getUnclippedBoundsInRoot().top >= textBounds.bottom)
        assertTrue(dismiss.getUnclippedBoundsInRoot().top < textBounds.bottom)
        val layouts = mutableListOf<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertFalse(layouts.single().hasVisualOverflow)

        action.performClick()
        dismiss.performClick()
        compose.runOnIdle {
            assertEquals(1, actionClicks)
            assertEquals(1, dismissClicks)
        }
    }

    @Test
    fun toastHostSwitchesFromSlidingToSnappingWhenReduceMotionChanges() {
        val visible = mutableStateOf(false)
        val reduced = mutableStateOf(false)
        val message = "Changes saved"
        setContent {
            CompositionLocalProvider(LocalKoderaReduceMotion provides reduced.value) {
                Box(Modifier.fillMaxSize()) {
                    KToastHost(visible.value, message, Modifier.align(Alignment.BottomCenter))
                }
            }
        }

        val toast = compose.onNodeWithText(message)
        toast.assertDoesNotExist()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { visible.value = true }
            advanceSnapFrames()
            val sliding = toast.getUnclippedBoundsInRoot()
            compose.mainClock.advanceTimeBy(KoderaMotion.base.toLong())
            val settled = toast.assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(sliding.top > settled.top)

            compose.runOnIdle { reduced.value = true }
            advanceSnapFrames()
            compose.runOnIdle { visible.value = false }
            advanceSnapFrames()
            toast.assertDoesNotExist()
            compose.runOnIdle { visible.value = true }
            advanceSnapFrames()
            assertEquals(settled, toast.assertIsDisplayed().getUnclippedBoundsInRoot())
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun toastWithoutAnOverlayLayerKeepsActionAndDismissAvailable() {
        setContent {
            val elevation = LocalKoderaElevation.current.copy(overlay = emptyList())
            CompositionLocalProvider(LocalKoderaElevation provides elevation) {
                KToast("Changes saved", actionLabel = "Undo", onAction = {}, onDismiss = {})
            }
        }
        compose.onNodeWithText("Undo").assertHitTarget()
        compose.onNodeWithContentDescription("Dismiss").assertHitTarget()
    }

    @Test
    fun sheetScrollsHeaderAtFontScaleAndHeightBoundaries() {
        assertFalse(kSheetScrollsHeader(1.0f, 280.dp))
        assertFalse(kSheetScrollsHeader(1.49f, 380.dp))
        assertTrue(kSheetScrollsHeader(1.5f, 380.dp))
        assertTrue(kSheetScrollsHeader(1.0f, 279.dp))
    }

    @Test
    @Config(fontScale = 2.0f)
    fun largeTextSheetKeepsAtLeast220DpOfScrollableContent() {
        assertSheetLayout(height = 380.dp, fontScale = 2.0f, minViewport = 220.dp)
    }

    @Test
    fun shortSheetKeepsAtLeast100DpOfScrollableContent() {
        assertSheetLayout(height = 180.dp, fontScale = 1.0f, minViewport = 100.dp)
    }

    @Test
    fun regularSheetKeepsItsHeadingPinnedWhileTheBodyScrolls() {
        assertSheetLayout(height = 380.dp, fontScale = 1.0f, minViewport = 220.dp, headerScrolls = false)
    }

    @Test
    fun galleryLoadsAndRendersAllPreviewThemesOnlyInDebug() {
        val className = "io.kodera.android.diagnostics.KitGalleryScreenKt"
        if (!DeveloperDiagnostics.available) {
            assertThrows(ClassNotFoundException::class.java) { Class.forName(className) }
            return
        }

        assertEquals(className, Class.forName(className).name)
        setContent {
            DeveloperDiagnostics.Screen(
                workspace = WorkspaceViewState.Hidden,
                voiceCallSession = null,
                docsSession = null,
                soundPreferencesSession = null,
                pollSession = null,
                workspacePreferencesSession = null,
                telecomCoordinator = null,
                passkeyCoordinator = null,
                onBack = {},
            )
        }

        val preview = compose.onNodeWithText("Interface preview")
        preview.performScrollTo().performClick()
        preview.assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithText("Dark").assertIsSelected()
        for (theme in listOf("Black", "Light", "Dark")) {
            compose.onNodeWithText(theme).performClick().assertIsSelected()
            compose.onNodeWithText("Open sheet preview").assertIsDisplayed()
        }
        compose.onNodeWithText("Open sheet preview").performClick()
        compose.onNodeWithText("Notification options").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close").performClick()

        withSystemAnimationsDisabled {
            val showToast = compose.onNodeWithText("Show live toast")
            val nextSection = compose.onNodeWithText("Buttons and fields", ignoreCase = true)
            val originalBounds = nextSection.getUnclippedBoundsInRoot()
            showToast.performClick().assertIsSelected()
            compose.onNodeWithText("Your changes were saved.").assertIsDisplayed()
            assertEquals(originalBounds, nextSection.getUnclippedBoundsInRoot())
            showToast.performClick().assertIsNotSelected()
            compose.onNodeWithText("Your changes were saved.").assertDoesNotExist()
            showToast.performClick()
            compose.onNodeWithContentDescription("Dismiss").performClick()
            showToast.assertIsNotSelected()
            compose.onNodeWithText("Your changes were saved.").assertDoesNotExist()
            assertEquals(originalBounds, nextSection.getUnclippedBoundsInRoot())
        }
        compose.onNodeWithContentDescription("Back").performClick()
        preview.assertHasClickAction()
    }

    private fun assertSheetLayout(height: Dp, fontScale: Float, minViewport: Dp, headerScrolls: Boolean = true) {
        val title = "Notification options"
        val footer = "Done"
        var usedBodyAction = false
        var dismissed = false
        setContent {
            assertEquals(fontScale, LocalDensity.current.fontScale)
            Box(Modifier.size(320.dp, height)) {
                KSheetContent(
                    title = title,
                    subtitle = "Choose which messages you want to hear about.",
                    onDismiss = { dismissed = true },
                ) {
                    repeat(10) { index -> KButton("Option ${index + 1}", {}) }
                    KButton(footer, { usedBodyAction = true })
                }
            }
        }

        val close = compose.onNodeWithContentDescription("Close").assertHitTarget()
        val initialClose = close.getUnclippedBoundsInRoot()
        val heading = compose.onNodeWithText(title)
            .assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        val initialHeading = heading.getUnclippedBoundsInRoot()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .assertHeightIsAtLeast(minViewport)
        compose.onNodeWithText(footer).performScrollTo().assertIsDisplayed().performClick()
        val scrolledHeading = heading.getUnclippedBoundsInRoot()
        if (headerScrolls) {
            assertTrue(scrolledHeading.bottom < initialHeading.bottom)
        } else {
            assertEquals(initialHeading, scrolledHeading)
        }
        assertEquals(initialClose, close.getUnclippedBoundsInRoot())
        close.performClick()
        compose.runOnIdle {
            assertTrue(usedBodyAction)
            assertTrue(dismissed)
        }
    }

    private fun advanceSnapFrames() {
        repeat(4) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
    }

    private fun withSystemAnimationsDisabled(block: () -> Unit) {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val key = Settings.Global.ANIMATOR_DURATION_SCALE
        val previous = Settings.Global.getString(resolver, key)
        Settings.Global.putFloat(resolver, key, 0f)
        try {
            block()
        } finally {
            Settings.Global.putString(resolver, key, previous)
        }
    }

    private fun setContent(content: @Composable () -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        activityController = controller
        controller.get().setContent {
            KoderaTheme(themeOverride = Theme.Light, content = content)
        }
    }

    private fun SemanticsNodeInteraction.assertHitTarget() =
        assertIsDisplayed().assertHasClickAction().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)

    private fun luminance(color: Color): Double {
        fun linear(channel: Float): Double =
            if (channel <= 0.04045) channel / 12.92 else ((channel + 0.055) / 1.055).pow(2.4)

        return 0.2126 * linear(color.red) + 0.7152 * linear(color.green) + 0.0722 * linear(color.blue)
    }
}
