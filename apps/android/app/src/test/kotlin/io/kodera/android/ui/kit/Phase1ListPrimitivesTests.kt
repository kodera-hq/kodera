package io.kodera.android.ui.kit

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.theme.KoderaMotion
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.LocalKoderaReduceMotion
import io.kodera.tokens.KoderaTokens
import io.kodera.tokens.KoderaTokens.Theme
import kotlin.math.roundToInt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class Phase1ListPrimitiveColorsTests {
    private val palette = Theme.Light.palette

    @Test
    fun channelKindsMapToKitIcons() {
        assertEquals(
            listOf(KIconName.Hash, KIconName.Lock, KIconName.Lock, KIconName.Speaker, KIconName.AroundMe),
            KChannelKind.entries.map { it.icon },
        )
    }

    @Test
    fun channelIndicatorsAndWeightsFollowStatePriority() {
        fun resolve(unread: Boolean = false, mentions: Int = 0, muted: Boolean = false, soon: Boolean = false) =
            resolveKChannelRowColors(unread, mentions, isSelected = false, isMuted = muted, isVoiceSoon = soon, palette)

        assertEquals(Color.Transparent, resolve().background)
        assertEquals(palette.ink2, resolve().title)
        assertEquals(palette.ink3, resolve().icon)
        assertEquals(palette.muted, resolve().badgeBackground)
        assertNull(resolve().selectionIndicator)
        assertFalse(resolve().usesEmphasizedWeight)
        assertTrue(resolve(unread = true).showsUnreadDot)
        assertTrue(resolve(unread = true).usesEmphasizedWeight)
        assertFalse(resolve(unread = true, mentions = 1).showsUnreadDot)
        assertTrue(resolve(mentions = 1).showsMentionBadge)
        assertTrue(resolve(mentions = 1).usesEmphasizedWeight)

        val muted = resolve(unread = true, muted = true)
        assertFalse(muted.showsUnreadDot)
        assertFalse(muted.usesEmphasizedWeight)
        assertEquals(palette.ink3, muted.title)
        assertEquals(palette.ink4, muted.icon)
        assertTrue(resolve(mentions = 2, muted = true).showsMentionBadge)
        assertTrue(resolve(mentions = 2, muted = true).usesEmphasizedWeight)

        val soon = resolve(unread = true, mentions = 2, muted = true, soon = true)
        assertFalse(soon.showsMentionBadge)
        assertFalse(soon.showsUnreadDot)
        assertFalse(soon.usesEmphasizedWeight)
        assertEquals(palette.ink3, soon.title)
        assertEquals(palette.ink3, soon.icon)
    }

    @Test
    fun selectionUsesInkOverMutedInEveryTheme() {
        KoderaTokens.Theme.entries.forEach { theme ->
            val minimum = when (theme) {
                Theme.Dark, Theme.Black -> 15f
                Theme.Light, Theme.Ciel, Theme.CielNuit -> 13f
            }
            val palette = theme.palette
            val selected = resolveKChannelRowColors(false, 0, true, true, false, palette)
            assertEquals(palette.muted, selected.background)
            assertEquals(palette.ink, selected.selectionIndicator)
            assertEquals(palette.ink, selected.title)
            assertEquals(palette.ink, selected.icon)
            assertEquals(palette.surface, selected.badgeBackground)
            assertNotEquals(selected.background, selected.badgeBackground)
            assertTrue(selected.usesEmphasizedWeight)
            val (darker, lighter) = listOf(palette.ink.luminance(), palette.muted.luminance()).sorted()
            val contrast = (lighter + 0.05f) / (darker + 0.05f)
            assertTrue("${theme.name} selection indicator contrast is $contrast", contrast >= minimum)
        }
    }

    @Test
    fun settingsColorsUseRoleAndDisabledTokens() {
        val standard = resolveKSettingsRowColors(KSettingsRowRole.Standard, KSettingsRowAccessory.Chevron, true, palette)
        assertEquals(palette.ink, standard.title)
        assertEquals(palette.ink3, standard.accessory)
        assertEquals(palette.muted, standard.iconTileBackground)
        assertEquals(palette.ink2, standard.iconForeground)
        assertEquals(palette.action, standard.badgeBackground)
        assertEquals(palette.onInverse, standard.badgeForeground)

        val destructive = resolveKSettingsRowColors(
            KSettingsRowRole.Destructive, KSettingsRowAccessory.Checkmark, true, palette,
        )
        assertEquals(palette.badInk, destructive.title)
        assertEquals(palette.badInk, destructive.iconForeground)
        assertEquals(palette.badSoft, destructive.iconTileBackground)
        assertEquals(palette.action, destructive.accessory)

        val disabled = resolveKSettingsRowColors(
            KSettingsRowRole.Destructive, KSettingsRowAccessory.Badge(2), false, palette,
        )
        assertEquals(palette.disabled, disabled.iconTileBackground)
        assertEquals(palette.disabled, disabled.badgeBackground)
        assertEquals(palette.onDisabled, disabled.badgeForeground)
        assertEquals(palette.onDisabled, disabled.title)
        assertEquals(palette.onDisabled, disabled.accessory)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase1ListPrimitivesTests : DebugComposeTest() {
    @Test
    fun sectionToggleFillsAvailableWidthAndKeepsTrailingActionSeparate() {
        var actions = 0
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                Column(Modifier.width(360.dp)) {
                    var collapsed by remember { mutableStateOf(false) }
                    KSectionHeader(
                        "Channels",
                        isCollapsed = collapsed,
                        onToggle = { collapsed = !collapsed },
                        trailingContentDescription = " \t ",
                        onTrailingAction = { actions++ },
                    )
                    KSectionHeader("Preferences", trailingContentDescription = "Unavailable action")
                    KSectionHeader("People", trailingContentDescription = "Add people", onTrailingAction = { actions++ })
                }
            }
        }

        val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        val toggle = compose.onNodeWithText("CHANNELS").assert(heading)
            .assertWidthIsEqualTo(360.dp).assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(state("Expanded"))
        toggle.performTouchInput { click(Offset(right - 1f, centerY)) }
        toggle.assert(state("Collapsed")).performClick()
        toggle.assert(state("Expanded"))
        compose.onNodeWithText("PREFERENCES").assert(heading).assertHeightIsEqualTo(32.dp)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        compose.onNodeWithContentDescription("Unavailable action").assertDoesNotExist()
        compose.onAllNodes(hasClickAction()).assertCountEquals(2)
        compose.onNodeWithContentDescription("Add people").assertHeightIsAtLeast(48.dp).performClick()
        compose.runOnIdle { assertEquals(1, actions) }
    }

    @Test
    fun sectionChevronSnapsWhenReduceMotionIsEnabledMidTransition() {
        var reduced by mutableStateOf(false)
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                CompositionLocalProvider(LocalKoderaReduceMotion provides reduced) {
                    var collapsed by remember { mutableStateOf(true) }
                    KSectionHeader("Channels", isCollapsed = collapsed, onToggle = { collapsed = !collapsed })
                }
            }
        }

        val header = compose.onNodeWithText("CHANNELS").assert(state("Collapsed"))
        val collapsed = header.captureToImage().toPixelMap().buffer
        header.performClick()
        val expanded = header.assert(state("Expanded")).captureToImage().toPixelMap().buffer
        assertFalse(collapsed.contentEquals(expanded))

        compose.mainClock.autoAdvance = false
        header.performClick()
        compose.mainClock.advanceTimeBy(KoderaMotion.fast / 2L)
        val animating = header.assert(state("Collapsed")).captureToImage().toPixelMap().buffer
        assertFalse(collapsed.contentEquals(animating))
        compose.runOnIdle { reduced = true }
        compose.mainClock.advanceTimeByFrame()
        assertArrayEquals(collapsed, header.captureToImage().toPixelMap().buffer)
    }

    @Test
    fun channelRowsExposeOnlyTheirApplicableStatesAndOneMentionAnnouncement() {
        val palette = Theme.Light.palette
        var clicks = 0
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                Column(Modifier.width(360.dp)) {
                    KChannelRow("General", { clicks++ }, trailingBadgeText = " \t ")
                    KChannelRow("News", {}, isUnread = true, trailingBadgeText = "Hidden by unread")
                    KChannelRow("Planning", {}, kind = KChannelKind.PrivateText, isUnread = true, mentionCount = 1,
                        trailingBadgeText = "Hidden by mentions")
                    KChannelRow("Announcements", {}, kind = KChannelKind.ReadOnly, mentionCount = 4)
                    KChannelRow("Team", {}, mentionCount = 100)
                    KChannelRow("Design", {}, isUnread = true, isMuted = true)
                    KChannelRow("Support", {}, isUnread = true, mentionCount = 2, isMuted = true)
                    KChannelRow("Studio", {}, kind = KChannelKind.Voice, isUnread = true, mentionCount = 3,
                        isVoiceSoon = true, trailingBadgeText = "Coming soon")
                    KChannelRow("Nearby", {}, kind = KChannelKind.AroundMe)
                }
            }
        }

        compose.onAllNodes(hasClickAction()).assertCountEquals(9)
        compose.onNodeWithText("General").assertHeightIsAtLeast(48.dp).assertWidthIsEqualTo(360.dp)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
            .performTouchInput { click(Offset(centerX, 1f)) }
        compose.runOnIdle { assertEquals(1, clicks) }
        compose.onNodeWithText("News").assert(state("Unread"))
        compose.onNodeWithText("Planning").assert(state("Private channel, 1 mention, Unread"))
            .assertTextEquals("Planning")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
        compose.onNodeWithText("Announcements").assert(state("Read-only, 4 mentions")).assertTextEquals("Announcements")
        compose.onNodeWithText("Team").assert(state("99+ mentions")).assertTextEquals("Team")
        compose.onNodeWithText("Design").assert(state("Unread, Muted"))
        compose.onNodeWithText("Support").assert(state("2 mentions, Unread, Muted")).assertTextEquals("Support")
        compose.onNodeWithText("Studio").assert(state("Voice channel")).assertTextEquals("Studio", "Coming soon")
        compose.onNodeWithText("Nearby").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        listOf("1", "4", "99+", "2", "3", "Hidden by mentions", "Hidden by unread", " \t ").forEach {
            compose.onNodeWithText(it).assertDoesNotExist()
        }

        val unreadDotCenterInset = with(compose.density) {
            (KoderaTokens.Space.s3 + KoderaTokens.Mobile.Badge.dot / 2).roundToPx()
        }
        val unread = compose.onNodeWithText("News").captureToImage().toPixelMap()
        val muted = compose.onNodeWithText("Design").captureToImage().toPixelMap()
        assertEquals(palette.ink.toArgb(), unread[unread.width - unreadDotCenterInset, unread.height / 2].toArgb())
        assertTrue(muted[muted.width - unreadDotCenterInset, muted.height / 2].toArgb() != palette.ink.toArgb())
        listOf("Planning", "Announcements", "Team", "Support").forEach {
            assertTrue(compose.onNodeWithText(it).containsPixel(palette.action))
        }
        assertFalse(compose.onNodeWithText("Studio").containsPixel(palette.action))
    }

    @Test
    fun selectedChannelDrawsFourDpInkIndicatorAgainstMutedFill() {
        val themes = listOf(Theme.Light, Theme.Dark, Theme.Black)
        compose.setContent {
            Column(Modifier.width(360.dp)) {
                themes.forEach { theme ->
                    KoderaTheme(themeOverride = theme) {
                        KChannelRow(theme.name, {}, Modifier.testTag(theme.name), isSelected = true)
                    }
                }
            }
        }

        val indicatorWidth = with(compose.density) { KoderaTokens.Space.s1.roundToPx() }
        themes.forEach { theme ->
            val row = compose.onNodeWithTag(theme.name).assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
            val pixels = row.captureToImage().toPixelMap()
            val center = pixels.height / 2
            for (x in 0 until indicatorWidth) {
                assertEquals(theme.palette.ink.toArgb(), pixels[x, center].toArgb())
            }
            assertEquals(theme.palette.muted.toArgb(), pixels[indicatorWidth, center].toArgb())
        }
    }

    @Test
    fun listGroupContainsAccessibleRowsAndPhysicalDividers() {
        val palette = Theme.Dark.palette
        var clicks = 0
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Dark) {
                Column(Modifier.width(360.dp)) {
                    KListGroup(header = "Settings", footer = "Choose how you receive messages.") {
                        KSettingsRow("Appearance", value = "Dark", icon = KIconName.Settings,
                            accessory = KSettingsRowAccessory.Checkmark, onClick = { clicks++ })
                        KListDivider(Modifier.testTag("divider"))
                        KSettingsRow("Notifications", accessory = KSettingsRowAccessory.Badge(4), onClick = {})
                        KSettingsRow("Invitations", accessory = KSettingsRowAccessory.Badge(2),
                            enabled = false, onClick = { clicks++ })
                        KSettingsRow("Privacy", subtitle = "Visibility", accessory = KSettingsRowAccessory.Chevron)
                        KSettingsRow("Location", enabled = false)
                    }
                    KListGroup(header = "  ", footer = " \t ") {}
                }
            }
        }

        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertCountEquals(1)
        compose.onNodeWithText("SETTINGS").assertIsDisplayed()
        compose.onNodeWithText("Choose how you receive messages.").assertIsDisplayed()
        compose.onNodeWithText(" \t ").assertDoesNotExist()
        compose.onNodeWithText("Appearance").assertHeightIsAtLeast(52.dp).assertTextEquals("Appearance", "Dark")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true)).performClick()
        compose.onNodeWithText("Privacy").assertTextEquals("Privacy", "Visibility")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
        compose.onNodeWithText("Location").assertIsNotEnabled()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        val divider = compose.onNodeWithTag("divider", useUnmergedTree = true)
        assertTrue(divider.fetchSemanticsNode().config.isClearingSemantics)
        val dividerPixels = divider.captureToImage().toPixelMap()
        assertEquals(1, dividerPixels.height)
        val inset = with(compose.density) { KoderaTokens.Space.s4.roundToPx() }
        assertEquals(palette.surface.toArgb(), dividerPixels[inset - 1, 0].toArgb())
        assertEquals(palette.borderSoft.toArgb(), dividerPixels[inset, 0].toArgb())

        val enabled = compose.onNodeWithText("Notifications").assertTextEquals("Notifications", "4")
        val disabled = compose.onNodeWithText("Invitations").assertTextEquals("Invitations", "2").assertIsNotEnabled()
        assertTrue(enabled.containsPixel(palette.action))
        assertTrue(disabled.containsPixel(palette.disabled))
        assertFalse(disabled.containsPixel(palette.action))
        disabled.performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    @Config(fontScale = 1.0f)
    fun longInlineTrailingLabelsLeaveRoomForTitlesAtDefaultFontScale() {
        assertLongInlineTrailingLabelsLeaveRoomForTitles(1.0f)
    }

    @Test
    @Config(fontScale = 1.3f)
    fun longInlineTrailingLabelsLeaveRoomForTitlesAtIncreasedFontScale() {
        assertLongInlineTrailingLabelsLeaveRoomForTitles(1.3f)
    }

    @Test
    fun rowsSupportIntrinsicWidthMeasurementWithoutSubcomposition() {
        compose.setContent {
            KoderaTheme {
                Column(Modifier.width(IntrinsicSize.Max)) {
                    KChannelRow("Channels", {}, trailingBadgeText = "Available")
                    KSettingsRow("Appearance", value = "System")
                }
            }
        }
        compose.onNodeWithText("Channels").assertIsDisplayed()
        compose.onNodeWithText("Appearance").assertIsDisplayed()
    }

    private fun assertLongInlineTrailingLabelsLeaveRoomForTitles(fontScale: Float) {
        val settingsTitle = "Notifications de votre équipe"
        val settingsValue = "Uniquement pour les mentions importantes"
        val channelTitle = "Préparation des prochaines rencontres"
        val channelPill = "Ce salon vocal sera bientôt accessible à toute votre équipe"
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                assertEquals(fontScale, LocalDensity.current.fontScale)
                Column(Modifier.width(360.dp)) {
                    KSettingsRow(
                        settingsTitle,
                        value = settingsValue,
                        icon = KIconName.Settings,
                        accessory = KSettingsRowAccessory.Chevron,
                    )
                    KChannelRow(channelTitle, {}, trailingBadgeText = channelPill)
                }
            }
        }

        val settingsScope = 360.dp - KoderaTokens.Space.s4 * 2 - KoderaTokens.Space.s3 * 2 -
            KoderaTokens.Mobile.Icon.xl - KIconSize.Sm.dp
        val caps = mapOf(settingsValue to settingsScope, channelPill to 360.dp)
        listOf(settingsTitle to settingsValue, channelTitle to channelPill).forEach { (title, trailingLabel) ->
            val titleBounds = compose.onNodeWithText(title, useUnmergedTree = true)
                .assertIsDisplayed().getUnclippedBoundsInRoot()
            val titleWidth = titleBounds.right - titleBounds.left
            assertTrue("Expected at least 120 dp for '$title', got $titleWidth", titleWidth >= 120.dp)

            val trailing = compose.onNodeWithText(trailingLabel, useUnmergedTree = true).assertIsDisplayed()
            val bounds = trailing.getUnclippedBoundsInRoot()
            val isPill = title == channelTitle
            val pillPadding = if (isPill) KoderaTokens.Space.s2 else 0.dp
            val spacing = if (isPill) KoderaTokens.Space.s2 else KoderaTokens.Space.s3
            assertEquals((spacing + pillPadding).value, (bounds.left - titleBounds.right).value, 0.34f)
            with(compose.density) {
                val cap = (caps.getValue(trailingLabel).roundToPx() * 0.42f).roundToInt()
                assertEquals(cap, (bounds.right - bounds.left).roundToPx() + 2 * pillPadding.roundToPx())
            }
            val layouts = mutableListOf<TextLayoutResult>()
            trailing.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertEquals(1, layout.lineCount)
            assertTrue("Expected '$trailingLabel' to end in an ellipsis", layout.isLineEllipsized(0))
        }
    }

    @Test
    @Config(fontScale = 2.0f, qualifiers = "fr-w393dp-h852dp-xxhdpi")
    fun channelPillAndSectionHeaderWrapInFrenchAtDoubleFontScale() {
        val heading = "Les salons pour préparer la prochaine rencontre de toute l’équipe"
        val title = "Préparation des rencontres avec les nouvelles personnes de l’équipe"
        val subtitle = "Retrouvez ici les prochaines dates et les détails de chaque rencontre."
        val pill = "Ce salon vocal sera bientôt accessible à toute votre équipe"
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                assertEquals(2.0f, LocalDensity.current.fontScale)
                Column(Modifier.width(360.dp)) {
                    KSectionHeader(heading, isCollapsed = true, onToggle = {})
                    KChannelRow(title, {}, Modifier.testTag("channel"), subtitle, KChannelKind.Voice,
                        isVoiceSoon = true, trailingBadgeText = pill)
                }
            }
        }

        val headingNode = compose.onNodeWithText(heading.uppercase(), useUnmergedTree = true)
        headingNode.assertWrapsWithoutOverflow()
        compose.onNodeWithText(heading.uppercase()).assert(state("Repliée"))
        val row = compose.onNodeWithTag("channel").assertWidthIsEqualTo(360.dp).assertHeightIsAtLeast(96.dp)
            .assert(state("Salon vocal")).assertTextEquals(title, subtitle, pill)
        assertTextStack(row, title, subtitle, pill)
    }

    @Test
    @Config(fontScale = 2.0f)
    fun settingsValueReflowsBelowTitleAndSubtitleAtDoubleFontScale() {
        val title = "Notifications pour les nouveaux messages de votre équipe"
        val subtitle = "Choisissez à quel moment cette application peut vous prévenir."
        val value = "Uniquement quand une personne vous mentionne dans un salon"
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                assertEquals(2.0f, LocalDensity.current.fontScale)
                Box(Modifier.width(360.dp)) {
                    KSettingsRow(title, Modifier.testTag("setting"), subtitle, value, KIconName.Settings,
                        accessory = KSettingsRowAccessory.Chevron, onClick = {})
                }
            }
        }

        val row = compose.onNodeWithTag("setting").assertWidthIsEqualTo(360.dp).assertHeightIsAtLeast(96.dp)
            .assertTextEquals(title, subtitle, value)
        assertTextStack(row, title, subtitle, value)
    }

    @Test
    fun intrinsicHeightQueriesPreserveMainWidthForUncappedBadgesAndShortValues() {
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                Column(Modifier.width(360.dp)) {
                    KChannelRow(
                        title = "general-announcements",
                        onClick = {},
                        modifier = Modifier.height(IntrinsicSize.Min).testTag("intrinsic-channel"),
                        mentionCount = 3,
                    )
                    KSettingsRow(
                        title = "Notifications",
                        modifier = Modifier.height(IntrinsicSize.Min).testTag("intrinsic-settings"),
                        value = "On",
                        onClick = {},
                    )
                }
            }
        }
        compose.onNodeWithTag("intrinsic-channel").assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("intrinsic-settings").assertHeightIsAtLeast(52.dp)
        val channelBounds = compose.onNodeWithText("general-announcements", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("Expected title width > 100dp, got ${channelBounds.right - channelBounds.left}",
            (channelBounds.right - channelBounds.left) > 100.dp)
    }

    private fun state(description: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, description)

    private fun SemanticsNodeInteraction.containsPixel(color: Color): Boolean {
        val pixels = captureToImage().toPixelMap()
        return (0 until pixels.height).any { y ->
            (0 until pixels.width).any { x -> pixels[x, y].toArgb() == color.toArgb() }
        }
    }

    private fun SemanticsNodeInteraction.assertWrapsWithoutOverflow() {
        val layouts = mutableListOf<TextLayoutResult>()
        assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertTrue("Expected multiline text", layout.lineCount > 1)
        assertFalse("Text exceeds its layout bounds", layout.hasVisualOverflow)
    }

    private fun assertTextStack(row: SemanticsNodeInteraction, vararg labels: String) {
        val rowBounds = row.getUnclippedBoundsInRoot()
        var previousBottom = rowBounds.top
        labels.forEach { label ->
            val node = compose.onNodeWithText(label, useUnmergedTree = true)
            node.assertWrapsWithoutOverflow()
            val bounds = node.getUnclippedBoundsInRoot()
            assertTrue(bounds.top >= previousBottom)
            assertTrue(bounds.bottom <= rowBounds.bottom)
            assertTrue(bounds.left >= rowBounds.left && bounds.right <= rowBounds.right)
            previousBottom = bounds.bottom
        }
    }
}
