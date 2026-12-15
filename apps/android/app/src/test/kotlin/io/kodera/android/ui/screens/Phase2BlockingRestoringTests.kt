package io.kodera.android.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import io.kodera.android.R
import io.kodera.android.proximity.ProximityBleRadioDriver
import io.kodera.android.proximity.ProximityNsdMdnsDriver
import io.kodera.android.proximity.ProximityVoluntaryCheckInScreen
import io.kodera.android.proximity.RuntimeProximityPermissionChecker
import io.kodera.android.proximity.VoluntaryProximitySessionController
import io.kodera.android.session.BlockingStateContent
import io.kodera.android.session.BlockingViewState
import io.kodera.android.session.MemberState
import io.kodera.android.session.RestoringScreen
import io.kodera.android.session.WorkspaceViewState
import io.kodera.android.session.blockingViewState
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.tokens.KoderaTokens
import io.kodera.tokens.KoderaTokens.Theme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase2BlockingRestoringTests : DebugComposeTest() {
    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    private val noLiveRegion = SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion)

    @Test
    fun slowNoticeAppearsAfterFiveSecondsWithoutMovingTheMarkOrStatus() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            KoderaTheme { RestoringScreen(nowRealtimeMillis = { compose.mainClock.currentTime }) }
        }

        val mark = compose.onNodeWithTag("restoring-mark").assertIsDisplayed()
        val restoring = compose.onNodeWithText("Opening Kodera…")
        val notice = compose.onNodeWithText("Still working. This is taking longer than usual.")
        restoring.assertIsDisplayed()
        notice.assertDoesNotExist()
        compose.onAllNodes(polite).assertCountEquals(0)
        val markBefore = mark.fetchSemanticsNode().boundsInRoot
        val restoringBefore = restoring.fetchSemanticsNode().boundsInRoot

        compose.mainClock.advanceTimeBy(4_999L, ignoreFrameDuration = true)
        notice.assertDoesNotExist()
        compose.onAllNodes(polite).assertCountEquals(0)

        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        notice.assert(polite).assertIsDisplayed()
        restoring.assertIsDisplayed()
        compose.onAllNodes(polite).assertCountEquals(1)
        val markAfter = mark.fetchSemanticsNode().boundsInRoot
        val restoringAfter = restoring.fetchSemanticsNode().boundsInRoot
        assertEquals(markBefore.top, markAfter.top)
        assertEquals(markBefore.bottom, markAfter.bottom)
        assertEquals(restoringBefore.top, restoringAfter.top)
        assertEquals(restoringBefore.bottom, restoringAfter.bottom)
    }

    @Test
    fun recreationKeepsElapsedRestoreTimeAndAnAlreadyVisibleNotice() {
        compose.mainClock.autoAdvance = false
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            KoderaTheme { RestoringScreen(nowRealtimeMillis = { compose.mainClock.currentTime }) }
        }
        val notice = compose.onNodeWithText(text(R.string.session_restoring_slow))
        compose.mainClock.advanceTimeBy(3_000L)
        notice.assertDoesNotExist()

        // Let the tester dispose the old composition before it restores the saved state.
        compose.mainClock.autoAdvance = true
        restoration.emulateSavedInstanceStateRestore()
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(1_800L)
        notice.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(300L)
        notice.assert(polite).assertIsDisplayed()

        compose.mainClock.autoAdvance = true
        restoration.emulateSavedInstanceStateRestore()
        notice.assert(noLiveRegion).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "fr-w393dp-h852dp-xxhdpi")
    fun initiallySlowUsesThePageAndSecondaryInkAcrossBaseThemes() {
        var theme by mutableStateOf(Theme.Dark)
        compose.setContent {
            Box(Modifier.fillMaxSize().testTag("restore-viewport")) {
                KoderaTheme(themeOverride = theme) {
                    RestoringScreen(isSlowInitially = true)
                }
            }
        }

        for (variant in listOf(Theme.Dark, Theme.Light, Theme.Black)) {
            compose.runOnIdle { theme = variant }
            val palette = variant.palette
            val viewport = compose.onNodeWithTag("restore-viewport").captureToImage().toPixelMap()
            assertEquals(palette.page.toArgb(), viewport[0, 0].toArgb())
            compose.onNodeWithText("Ouverture de Kodera…").assertContainsColor(palette.ink2)
            compose.onNodeWithText("Toujours en cours. C’est plus long que d’habitude.")
                .assert(noLiveRegion).assertContainsColor(palette.ink2)
        }
    }

    @Test
    fun slowBlockingBodyIsPoliteAndTerminalTitleUsesFocus() {
        var state by mutableStateOf(blockingViewState(MemberState.Loading, WorkspaceViewState.Loading, 400L))
        compose.setContent { KoderaTheme { BlockingStateContent(state) } }

        val slow = compose.onNodeWithText(text(R.string.shell_blocked_slow))
        slow.assertDoesNotExist()
        compose.runOnIdle {
            state = blockingViewState(MemberState.Loading, WorkspaceViewState.Loading, 5_000L)
        }
        slow.assert(polite).assertIsDisplayed()

        compose.runOnIdle {
            state = blockingViewState(MemberState.CoreUnavailable, WorkspaceViewState.Hidden, 5_000L)
        }
        slow.assertDoesNotExist()
        compose.onNodeWithText(text(R.string.shell_blocked_unavailable_body)).assert(noLiveRegion).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.shell_blocked_unavailable_title)).assert(noLiveRegion).assertIsDisplayed()
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertCountEquals(0)
    }

    @Test
    fun preparingAroundMeKeepsPrimaryColorsAndBlocksActivation() {
        val controller = VoluntaryProximitySessionController(
            object : ProximityBleRadioDriver {
                override var onPeerTokenObserved: ((ByteArray, Int) -> Unit)? = null
                override fun startAdvertisingAndScanning(ephemeralToken: ByteArray) {}
                override fun stopAll() {}
            },
            object : ProximityNsdMdnsDriver {
                override var onPeerTxtObserved: ((Map<String, String>) -> Unit)? = null
                override fun startAdvertisingAndDiscovery(attributes: Map<String, String>, quicPort: Int) {}
                override fun stopAll() {}
            },
            RuntimeProximityPermissionChecker({ 33 }, { true }),
        )
        var activations = 0
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                ProximityVoluntaryCheckInScreen(
                    controller = controller,
                    preparing = true,
                    canPrepare = false,
                    onActivate = { activations++ },
                )
            }
        }

        val button = compose.onNodeWithContentDescription(text(R.string.proximity_voluntary_activate_hint))
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(R.string.kit_loading)))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate))
        val palette = Theme.Light.palette
        val pixels = button.captureToImage().toPixelMap()
        assertEquals(palette.ink.toArgb(), pixels[pixels.width / 4, pixels.height / 2].toArgb())
        assertTrue("Expected the spinner to use the page color", (pixels.height / 4 until pixels.height * 3 / 4).any { y ->
            (pixels.width / 4 until pixels.width * 3 / 4).any { x -> pixels[x, y].toArgb() == palette.page.toArgb() }
        })

        button.performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(0, activations)
            controller.close()
        }
    }

    @Test
    @Config(qualifiers = "fr-w393dp-h852dp-xxhdpi", fontScale = 2f)
    fun blockingUsesKitControlsAndKeepsSignOutInTheViewport() {
        var checks = 0
        var signOuts = 0
        compose.setContent {
            assertEquals(2f, LocalDensity.current.fontScale)
            Box(Modifier.fillMaxSize().testTag("blocking-viewport")) {
                KoderaTheme(themeOverride = Theme.Light) {
                    BlockingStateContent(
                        state = BlockingViewState(
                            title = R.string.shell_blocked_failed_title,
                            body = R.string.shell_blocked_failed_body,
                            action = R.string.session_check_again,
                            terminal = true,
                        ),
                        onCheckAgain = { checks++ },
                        onSignOut = { signOuts++ },
                    )
                }
            }
        }

        val mark = compose.onNodeWithTag("blocking-mark")
        val markSide = KoderaTokens.Mobile.Avatar.xl
        mark.assertWidthIsEqualTo(markSide).assertHeightIsEqualTo(markSide)
        mark.assertContainsColor(KoderaTokens.dark.onInverse)
        mark.assertContainsColor(KoderaTokens.dark.page)
        compose.onNodeWithText(text(R.string.shell_blocked_failed_body)).assert(noLiveRegion)

        val action = compose.onNodeWithText(text(R.string.session_check_again)).assertHasClickAction()
        val signOut = compose.onNodeWithText("Se déconnecter").assertHasClickAction()
        action.assertIsDisplayed().assertHeightIsAtLeast(KoderaTokens.Mobile.HitTarget.minimum)
        signOut.assertIsDisplayed().assertHeightIsAtLeast(KoderaTokens.Mobile.HitTarget.minimum)
        action.assertContainsColor(Theme.Light.palette.ink)
        signOut.assertContainsColor(Theme.Light.palette.badSoft)

        val viewport = compose.onNodeWithTag("blocking-viewport").getUnclippedBoundsInRoot()
        val actionBounds = action.getUnclippedBoundsInRoot()
        val footerBounds = signOut.getUnclippedBoundsInRoot()
        val hint = compose.onNodeWithText(text(R.string.session_sign_out_hint)).assertIsDisplayed()
        assertEquals(actionBounds.left, footerBounds.left)
        assertEquals(actionBounds.right, footerBounds.right)
        assertTrue(hint.getUnclippedBoundsInRoot().top >= footerBounds.bottom)
        assertTrue(footerBounds.bottom <= viewport.bottom)
        assertTrue(hint.getUnclippedBoundsInRoot().bottom <= viewport.bottom)

        action.performClick()
        signOut.performClick()
        compose.runOnIdle {
            assertEquals(1, checks)
            assertEquals(1, signOuts)
        }
    }

    private fun text(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    private fun SemanticsNodeInteraction.assertContainsColor(color: Color) {
        val pixels = captureToImage().toPixelMap()
        assertTrue("Expected rendered color $color", (0 until pixels.height).any { y ->
            (0 until pixels.width).any { x -> pixels[x, y].toArgb() == color.toArgb() }
        })
    }
}
