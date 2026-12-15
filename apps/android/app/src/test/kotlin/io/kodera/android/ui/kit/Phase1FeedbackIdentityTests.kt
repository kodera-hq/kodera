package io.kodera.android.ui.kit

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.theme.KoderaMotion
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.LocalKoderaReduceMotion
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens
import io.kodera.tokens.KoderaTokens.Theme
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase1FeedbackIdentityTests : DebugComposeTest() {
    private val palette = Theme.Light.palette

    @Test
    fun memberToneMatchesWebForAllCanonicalVectors() {
        val vectors = mapOf(
            "" to KMemberTone.T1,
            "alice" to KMemberTone.T1,
            "@alice:community.kodera.io" to KMemberTone.T4,
            "camille@kodera.io" to KMemberTone.T2,
            "Élodie Moreau" to KMemberTone.T6,
            "François-Xavier" to KMemberTone.T6,
            "zôÖma" to KMemberTone.T1,
            "🚀user" to KMemberTone.T4,
        )
        vectors.forEach { (identity, expected) ->
            assertEquals(identity, expected, kMemberTone(identity))
        }

        assertEquals(
            listOf(palette.t1Bg, palette.t2Bg, palette.t3Bg, palette.t4Bg, palette.t5Bg, palette.t6Bg),
            KMemberTone.entries.map { it.containerColor(palette) },
        )
        assertEquals(
            listOf(palette.t1Fg, palette.t2Fg, palette.t3Fg, palette.t4Fg, palette.t5Fg, palette.t6Fg),
            KMemberTone.entries.map { it.contentColor(palette) },
        )
    }

    @Test
    fun initialsUseFirstAndLastGraphemesAcrossUnicodeWhitespace() {
        val names = mapOf(
            "" to "",
            " \t\n " to "",
            "alice" to "A",
            "  Élodie\tAnne\nMoreau  " to "ÉM",
            "\u00A0Élodie\u202FMoreau\u00A0" to "ÉM",
            "\u00A0\u202F" to "",
            "\u0085" to "",
            "François-Xavier" to "F",
            "e\u0301lodie Moreau" to "E\u0301M",
            "👩‍🚀 Pilot" to "👩‍🚀P",
            "🚀user" to "🚀",
        )
        names.forEach { (name, expected) -> assertEquals(name, expected, kInitialsOf(name)) }
    }

    @Test
    fun initialsUseLocaleIndependentUppercaseUnderTurkishDefault() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"))
            assertEquals("I", kInitialsOf("i"))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun avatarUsesTokenSizesVariantColorsAndCallerDescription() {
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                Column(Modifier.background(palette.page)) {
                    Row {
                        KAvatarSize.entries.forEach { size ->
                            KAvatar("Élodie Moreau", Modifier.testTag(size.name), size = size)
                        }
                    }
                    Row {
                        KAvatar("Alice", Modifier.testTag("member"), identity = "@alice:community.kodera.io",
                            size = KAvatarSize.Xl, contentDescription = "Alice")
                        KAvatar("Admin", Modifier.testTag("admin"), identity = "alice",
                            size = KAvatarSize.Xl, variant = KAvatarVariant.Admin)
                        KAvatar("Pending", Modifier.testTag("pending"), identity = "alice",
                            size = KAvatarSize.Xl, variant = KAvatarVariant.Pending)
                        KAvatar("Anonymous", Modifier.testTag("anonymous"), identity = "alice",
                            size = KAvatarSize.Xl, variant = KAvatarVariant.Pending, anonymous = true)
                    }
                }
            }
        }

        KAvatarSize.entries.zip(listOf(20.dp, 24.dp, 32.dp, 36.dp, 64.dp)).forEach { (size, dp) ->
            val avatar = compose.onNodeWithTag(size.name)
            avatar.assertIsDisplayed().assertWidthIsEqualTo(dp).assertHeightIsEqualTo(dp)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Élodie Moreau")))
        }
        compose.onNodeWithText("ÉM").assertDoesNotExist()
        compose.onNodeWithContentDescription("Alice").assertIsDisplayed()
        compose.onNodeWithText("A").assertDoesNotExist()

        val colors = mapOf(
            "Xl" to (palette.accentSoft to palette.accentInk),
            "member" to (palette.t4Bg to palette.t4Fg),
            "admin" to (palette.inverse to palette.onInverse),
            "pending" to (palette.surface to palette.ink3),
            "anonymous" to (palette.muted to palette.ink3),
        )
        colors.forEach { (tag, colors) ->
            val pixels = pixels(tag)
            assertPixel(palette.page, pixels, 0, 0)
            assertPixel(colors.first, pixels, pixels.width / 2, pixels.height / 4)
            assertContainsColor(colors.second, pixels)
        }
        val pending = pixels("pending")
        val edgeColors = (pending.width * 2 / 5 until pending.width * 3 / 5).map { x ->
            pending[x, 1].toArgb()
        }
        assertTrue(edgeColors.contains(palette.surface.toArgb()))
        assertTrue(edgeColors.any { it != palette.surface.toArgb() && it != palette.page.toArgb() })
    }

    @Test
    fun avatarFallsBackToPersonAndCanBeDecorativeEvenWithAnExplicitLabel() {
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                Row(Modifier.background(palette.page)) {
                    KAvatar(" ", Modifier.testTag("blank"), contentDescription = "Unknown member")
                    Box(
                        modifier = Modifier.size(KAvatarSize.Md.dp).testTag("person")
                            .background(palette.accentSoft, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        KIcon(KIconName.Person, null, tint = palette.accentInk)
                    }
                    KAvatar("  Élodie Moreau  ", Modifier.testTag("fallback"), contentDescription = " ")
                    KAvatar("Alice", Modifier.testTag("decorative"), contentDescription = "Alice", decorative = true)
                    KAvatar("Secret Member", Modifier.testTag("anon-silent"), anonymous = true)
                    KAvatar("Secret Member", Modifier.testTag("anon-named"), anonymous = true, contentDescription = "Anonymous")
                    KAvatar("", Modifier.testTag("empty"))
                }
            }
        }
        val actual = pixels("blank")
        val person = pixels("person")
        for (y in actual.height / 4 until actual.height * 3 / 4) {
            for (x in actual.width / 4 until actual.width * 3 / 4) {
                assertPixel(person[x, y], actual, x, y)
            }
        }
        compose.onNodeWithContentDescription("Unknown member").assertIsDisplayed()
        compose.onNodeWithContentDescription("Élodie Moreau").assertIsDisplayed()
        compose.onNodeWithContentDescription("Anonymous").assertIsDisplayed()
        listOf("decorative", "empty", "anon-silent").forEach { tag ->
            val node = compose.onNodeWithTag(tag)
            node.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
            assertTrue(node.fetchSemanticsNode().config.isClearingSemantics)
        }
        compose.onNodeWithContentDescription("Alice").assertDoesNotExist()
        compose.onNodeWithContentDescription("Secret Member").assertDoesNotExist()
        compose.onNodeWithText("A").assertDoesNotExist()
    }

    @Test
    @Config(fontScale = 2.0f)
    fun smallAndMediumAvatarsRenderUnclippedInitialsAtDoubleFontScale() {
        val sizes = listOf(KAvatarSize.Sm to 24.dp, KAvatarSize.Md to 32.dp)
        val typography = NativeTypography.mobile
        val styles = mapOf(KAvatarSize.Sm to typography.caption, KAvatarSize.Md to typography.footnote)
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                val density = LocalDensity.current
                assertEquals(2.0f, density.fontScale)
                Column(Modifier.background(palette.page)) {
                    sizes.forEach { (size, dp) ->
                        Row {
                            KAvatar("Élodie Moreau", Modifier.testTag(size.name), size = size)
                            Box(
                                Modifier.size(dp).background(palette.accentSoft).testTag("${size.name}-reference"),
                                contentAlignment = Alignment.Center,
                            ) {
                                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1f)) {
                                    Text("ÉM", color = palette.accentInk, style = styles.getValue(size),
                                        fontWeight = KoderaTokens.FontWeight.semibold, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
            }
        }

        sizes.forEach { (size, dp) ->
            compose.onNodeWithTag(size.name).assertIsDisplayed().assertWidthIsEqualTo(dp).assertHeightIsEqualTo(dp)
            val avatar = pixels(size.name)
            val reference = pixels("${size.name}-reference")
            assertPixel(palette.page, avatar, 0, 0)
            assertContainsColor(palette.accentInk, reference)
            for (y in 0 until reference.height) {
                for (x in 0 until reference.width) {
                    val expected = reference[x, y]
                    if (expected.toArgb() != palette.accentSoft.toArgb()) {
                        assertPixel(expected, avatar, x, y)
                    }
                }
            }
        }
    }

    @Test
    fun presenceUsesStatusColorsRingAndDoNotDisturbBar() {
        val fills = mapOf(
            KPresenceStatus.Online to palette.ok,
            KPresenceStatus.Idle to palette.warn,
            KPresenceStatus.DoNotDisturb to palette.bad,
            KPresenceStatus.Offline to palette.ink4,
        )
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                Row(Modifier.background(palette.page)) {
                    KPresenceStatus.entries.forEach { status ->
                        KPresenceDot(status, palette.inverse, Modifier.testTag(status.name), KPresenceDotSize.Lg,
                            contentDescription = status.name)
                    }
                    KPresenceDot(KPresenceStatus.Online, palette.inverse, Modifier.testTag("small"))
                }
            }
        }

        fills.forEach { (status, fill) ->
            val node = compose.onNodeWithContentDescription(status.name)
            node.assertWidthIsEqualTo(18.dp).assertHeightIsEqualTo(18.dp)
            val pixels = pixels(status.name)
            val x = pixels.width / 2
            assertPixel(palette.inverse, pixels, x, 3)
            assertPixel(fill, pixels, x, with(compose.density) { 3.dp.roundToPx() })
            val center = when (status) {
                KPresenceStatus.DoNotDisturb -> palette.onInverse
                KPresenceStatus.Offline -> palette.inverse
                else -> fill
            }
            assertPixel(center, pixels, x, pixels.height / 2)
        }
        compose.onNodeWithTag("small").assertWidthIsEqualTo(14.dp).assertHeightIsEqualTo(14.dp)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
        listOf("Online", "small").forEach { tag ->
            val pixels = pixels(tag)
            val ring = with(compose.density) { KoderaTokens.Mobile.Presence.ringWidth.roundToPx() }
            assertPixel(palette.inverse, pixels, pixels.width / 2, ring - 2)
            assertPixel(palette.ok, pixels, pixels.width / 2, ring + 1)
            assertPixel(palette.ok, pixels, pixels.width / 2, pixels.height - ring - 2)
        }
    }

    @Test
    fun badgeCountSuppressesNonpositiveCountsAndCapsOverflow() {
        assertNull(kFormatBadgeCount(Int.MIN_VALUE))
        assertNull(kFormatBadgeCount(-1))
        assertNull(kFormatBadgeCount(0))
        assertEquals("1", kFormatBadgeCount(1))
        assertEquals("99", kFormatBadgeCount(99))
        assertEquals("99+", kFormatBadgeCount(100))
        assertEquals("99+", kFormatBadgeCount(Int.MAX_VALUE))
    }

    @Test
    fun unreadAndMentionBadgesUsePaletteAndExposeOnlyTheirIntendedLabels() {
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                Row(Modifier.background(palette.page)) {
                    KUnreadDot(Modifier.testTag("unread"))
                    KUnreadDot(contentDescription = "Unread")
                    KMentionBadge(0, Modifier.testTag("zero"))
                    KMentionBadge(-1, Modifier.testTag("negative"))
                    KMentionBadge(100, Modifier.testTag("overflow"))
                    KMentionBadge(1, Modifier.testTag("single"), contentDescription = "One mention")
                }
            }
        }

        compose.onNodeWithTag("zero").assertDoesNotExist()
        compose.onNodeWithTag("negative").assertDoesNotExist()
        compose.onNodeWithTag("unread").assertWidthIsEqualTo(8.dp).assertHeightIsEqualTo(8.dp)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
        val dot = pixels("unread")
        assertPixel(palette.ink, dot, dot.width / 2, dot.height / 2)
        compose.onNodeWithContentDescription("Unread").assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("99+").assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals("tnum", layouts.single().layoutInput.style.fontFeatureSettings)
        compose.onNodeWithContentDescription("One mention").assertIsDisplayed()
            .assertWidthIsAtLeast(18.dp).assertHeightIsAtLeast(18.dp)
        compose.onNodeWithText("1").assertDoesNotExist()
        val badge = pixels("overflow")
        assertPixel(palette.page, badge, 0, 0)
        assertPixel(palette.action, badge, badge.width / 2, 1)
        assertContainsColor(palette.onInverse, badge)
    }

    @Test
    fun bannersRenderAllTonesAndAnnounceWarningsAndErrors() {
        val colors = mapOf(
            KBannerTone.Info to (palette.accentSoft to palette.accentInk),
            KBannerTone.Warn to (palette.warnSoft to palette.warnInk),
            KBannerTone.Error to (palette.badSoft to palette.badInk),
            KBannerTone.Ok to (palette.okSoft to palette.okInk),
        )
        var clicks = 0
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                Column {
                    KBannerTone.entries.forEach { tone ->
                        KBanner(
                            message = "${tone.name} message",
                            tone = tone,
                            modifier = Modifier.testTag(tone.name),
                            icon = if (tone == KBannerTone.Info) KIconName.Chat else null,
                            actionLabel = when (tone) {
                                KBannerTone.Error -> "Retry"
                                KBannerTone.Warn -> " \t "
                                else -> "Unavailable action"
                            },
                            onAction = if (tone == KBannerTone.Error || tone == KBannerTone.Warn) ({ clicks++ }) else null,
                        )
                    }
                }
            }
        }

        colors.forEach { (tone, colors) ->
            val node = compose.onNodeWithTag(tone.name)
            val liveRegion = if (tone == KBannerTone.Warn || tone == KBannerTone.Error) {
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
            } else {
                SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion)
            }
            node.assertHeightIsAtLeast(KoderaTokens.Mobile.Row.member).assert(liveRegion)
            compose.onNodeWithText("${tone.name} message").assertIsDisplayed()
            val pixels = pixels(tone.name)
            assertPixel(colors.first, pixels, pixels.width / 2, 1)
            assertContainsColor(colors.second, pixels)
        }
        compose.onNodeWithText("Unavailable action").assertDoesNotExist()
        compose.onAllNodes(hasClickAction()).assertCountEquals(1)
        compose.onNodeWithText("Retry").assert(hasClickAction()).performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    @Config(fontScale = 2.0f)
    fun bannerStacksLocalizedActionBelowReadableMessageAtDoubleFontScale() {
        val message = "La connexion au serveur a été interrompue."
        val label = "Se reconnecter"
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                assertEquals(2.0f, LocalDensity.current.fontScale)
                Box(Modifier.width(360.dp)) {
                    KBanner(message, KBannerTone.Error, actionLabel = label, onAction = {})
                }
            }
        }

        val messageNode = compose.onNodeWithText(message).assertIsDisplayed().assertWidthIsAtLeast(240.dp)
        val action = compose.onNodeWithText(label).assertIsDisplayed().assert(hasClickAction())
            .assertHeightIsAtLeast(48.dp)
        val messageBounds = messageNode.getUnclippedBoundsInRoot()
        val actionBounds = action.getUnclippedBoundsInRoot()
        assertTrue(actionBounds.top >= messageBounds.bottom)
    }

    @Test
    fun emptyStateExposesHeadingBodyAndPrimaryAction() {
        var clicks = 0
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                Column {
                    KEmptyState(KIconName.Chat, "No messages", "Start the conversation.",
                        actionLabel = "Write a message", onAction = { clicks++ })
                    KEmptyState(KIconName.Person, "No members", "Members will appear here.",
                        actionLabel = "Unavailable action")
                    KEmptyState(KIconName.Chat, "No conversations", "Your conversations will appear here.",
                        actionLabel = " \t ", onAction = { clicks++ })
                }
            }
        }

        compose.onNodeWithText("No messages").assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithText("Start the conversation.").assertIsDisplayed()
        compose.onNodeWithText("Members will appear here.").assertIsDisplayed()
        compose.onNodeWithText("Unavailable action").assertDoesNotExist()
        compose.onAllNodes(hasClickAction()).assertCountEquals(1)
        compose.onAllNodesWithTag("empty-state-icon")[0].assertIsDisplayed()
            .assertWidthIsEqualTo(72.dp).assertHeightIsEqualTo(72.dp)
        val action = compose.onNodeWithText("Write a message")
        action.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertHeightIsAtLeast(KoderaTokens.Mobile.HitTarget.minimum)
        assertContainsColor(palette.ink, action.captureToImage().toPixelMap())
        action.performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun skeletonWithMotionOverridePulsesAndReversesWhileStaticFallbackStaysMuted() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                Column(Modifier.width(120.dp)) {
                    KSkeleton(Modifier.testTag("static"), animate = false)
                    KSkeleton(Modifier.testTag("animated"), width = 64.dp, height = 20.dp, animate = true)
                }
            }
        }

        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("static").assertWidthIsEqualTo(120.dp)
            .assertHeightIsEqualTo(KoderaTokens.Space.s4)
        compose.onNodeWithTag("animated").assertWidthIsEqualTo(64.dp).assertHeightIsEqualTo(20.dp)
        assertEquals(palette.muted.toArgb(), centerColor("animated").toArgb())

        val pulseDuration = KoderaMotion.slow * 3L
        val halfPulse = pulseDuration / 2
        compose.mainClock.advanceTimeBy(halfPulse)
        val midpoint = centerColor("animated").toArgb()
        assertNotEquals(palette.muted.toArgb(), midpoint)
        assertNotEquals(palette.muted2.toArgb(), midpoint)
        compose.mainClock.advanceTimeBy(halfPulse)
        assertEquals(palette.muted2.toArgb(), centerColor("animated").toArgb())
        assertEquals(palette.muted.toArgb(), centerColor("static").toArgb())
        compose.mainClock.advanceTimeBy(pulseDuration)
        assertEquals(palette.muted.toArgb(), centerColor("animated").toArgb())
        assertEquals(palette.muted.toArgb(), centerColor("static").toArgb())
    }

    @Test
    fun skeletonFollowsSystemReduceMotionAndClearsAccessibilitySemantics() {
        val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
        val key = Settings.Global.ANIMATOR_DURATION_SCALE
        val previous = Settings.Global.getString(resolver, key)
        Settings.Global.putFloat(resolver, key, 0f)
        try {
            compose.setContent {
                KoderaTheme(themeOverride = Theme.Light) {
                    KSkeleton(Modifier.testTag("system"), width = 64.dp)
                }
            }
            val node = compose.onNodeWithTag("system").assertIsDisplayed()
            assertTrue(node.fetchSemanticsNode().config.isClearingSemantics)
            node.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
            val initial = centerColor("system")
            compose.mainClock.advanceTimeBy(KoderaMotion.slow.toLong())
            assertEquals(palette.muted.toArgb(), initial.toArgb())
            assertEquals(initial.toArgb(), centerColor("system").toArgb())
        } finally {
            Settings.Global.putString(resolver, key, previous)
        }
    }

    @Test
    fun skeletonStopsAndRestartsWhenTheLocalMotionSettingChanges() {
        var reduced by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                CompositionLocalProvider(LocalKoderaReduceMotion provides reduced) {
                    KSkeleton(Modifier.testTag("skeleton"))
                }
            }
        }

        fun samplePulse(): List<Int> = List(8) {
            compose.mainClock.advanceTimeBy(KoderaMotion.slow / 2L)
            centerColor("skeleton").toArgb()
        }
        val muted = palette.muted.toArgb()
        assertTrue(samplePulse().any { it != muted })
        compose.runOnIdle { reduced = true }
        compose.mainClock.advanceTimeByFrame()
        assertTrue(samplePulse().all { it == muted })
        compose.runOnIdle { reduced = false }
        assertTrue(samplePulse().any { it != muted })
    }

    private fun pixels(tag: String): PixelMap = compose.onNodeWithTag(tag).captureToImage().toPixelMap()

    private fun centerColor(tag: String): Color {
        val pixels = pixels(tag)
        return pixels[pixels.width / 2, pixels.height / 2]
    }

    private fun assertPixel(expected: Color, pixels: PixelMap, x: Int, y: Int) {
        assertEquals("Pixel at ($x, $y)", expected.toArgb(), pixels[x, y].toArgb())
    }

    private fun assertContainsColor(expected: Color, pixels: PixelMap) {
        val target = expected.toArgb()
        assertTrue("Expected color $expected in rendered component", (0 until pixels.height).any { y ->
            (0 until pixels.width).any { x -> pixels[x, y].toArgb() == target }
        })
    }
}
