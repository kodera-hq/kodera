package io.kodera.android.ui.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens
import io.kodera.tokens.KoderaTokens.Theme
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase1KitControlsTests : DebugComposeTest() {
    @Test
    fun allButtonVariantsAndSizesKeepTheirColorsAndHitTargetsAcrossStates() {
        val palette = Theme.Dark.palette
        val colors = mapOf(
            KButtonVariant.Primary to (palette.ink to palette.page),
            KButtonVariant.Secondary to (palette.muted to palette.ink),
            KButtonVariant.Tertiary to (palette.page to palette.ink),
            KButtonVariant.Destructive to (palette.badSoft to palette.badInk),
        )
        val tags = colors.keys.flatMap { variant -> KButtonSize.entries.map { "${variant.name}-${it.name}" } }
        var state by mutableStateOf(ButtonState.Enabled)
        val clicks = mutableListOf<String>()
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Dark) {
                Column(Modifier.background(palette.page)) {
                    colors.keys.forEach { variant ->
                        Row {
                            KButtonSize.entries.forEach { size ->
                                val tag = "${variant.name}-${size.name}"
                                KButton(
                                    label = "Continue",
                                    onClick = { clicks.add(tag) },
                                    modifier = Modifier.testTag(tag),
                                    variant = variant,
                                    size = size,
                                    leadingIcon = KIconName.Check,
                                    enabled = state != ButtonState.Disabled,
                                    loading = state == ButtonState.Loading,
                                )
                            }
                        }
                    }
                }
            }
        }

        assertEquals(listOf(44.dp, 36.dp, 28.dp), KButtonSize.entries.map { it.minHeight })
        val initialBounds = tags.associateWith { compose.onNodeWithTag(it).getUnclippedBoundsInRoot() }
        ButtonState.entries.forEach { currentState ->
            compose.runOnIdle { state = currentState }
            colors.forEach { (variant, enabledColors) ->
                KButtonSize.entries.forEach { size ->
                    val tag = "${variant.name}-${size.name}"
                    val button = compose.onNodeWithTag(tag)
                    button.assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
                        .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                    assertEquals(tag, initialBounds.getValue(tag), button.getUnclippedBoundsInRoot())
                    if (currentState == ButtonState.Enabled) {
                        button.assertIsEnabled().assertHasClickAction()
                    } else {
                        button.assertIsNotEnabled()
                    }
                    if (currentState == ButtonState.Loading) {
                        button.assert(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
                            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Loading"))
                    } else {
                        button.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ProgressBarRangeInfo))
                            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
                    }
                    compose.onNode(
                        hasAnyAncestor(hasTestTag(tag)) and
                            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
                    ).assertDoesNotExist()

                    val (container, content) = if (currentState == ButtonState.Disabled) {
                        val disabledContainer = if (variant == KButtonVariant.Tertiary) palette.page else palette.disabled
                        disabledContainer to palette.onDisabled
                    } else {
                        enabledColors
                    }
                    val pixels = button.captureToImage().toPixelMap()
                    assertPixel(container, pixels, pixels.width / 8, pixels.height / 3)
                    if (variant != KButtonVariant.Tertiary) {
                        val edge = if (variant == KButtonVariant.Secondary && currentState != ButtonState.Disabled) {
                            palette.border
                        } else {
                            container
                        }
                        val visualHeight = (pixels.height * (size.minHeight / 48.dp)).roundToInt()
                        val inset = (pixels.height - visualHeight) / 2
                        assertPixel(palette.page, pixels, pixels.width / 2, inset - 1)
                        assertPixel(edge, pixels, pixels.width / 2, inset)
                    }
                    if (currentState != ButtonState.Loading) assertContainsContentColor(content, pixels)
                    button.performTouchInput { click(Offset(centerX, 1f)) }
                }
            }
            compose.runOnIdle { assertEquals(tags, clicks) }
        }
    }

    @Test
    fun buttonDefaultAndExplicitSizesUseTheirOwnTextStylesAndPadding() {
        val label = "Continue"
        val sizes = listOf(null, KButtonSize.Lg, KButtonSize.Md, KButtonSize.Sm)
        val typography = NativeTypography.mobile
        val styles = listOf(typography.headline, typography.headline, typography.callout, typography.footnote)
        val padding = listOf(KoderaTokens.Space.s4, KoderaTokens.Space.s4, KoderaTokens.Space.s3, KoderaTokens.Space.s2)
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                Column {
                    sizes.forEach { size ->
                        val modifier = Modifier.testTag(size?.name ?: "default")
                        if (size == null) KButton(label, {}, modifier) else KButton(label, {}, modifier, size = size)
                    }
                }
            }
        }
        sizes.forEachIndexed { index, size ->
            val tag = size?.name ?: "default"
            val taggedText = compose.onNode(
                hasText(label) and hasAnyAncestor(hasTestTag(tag)),
                useUnmergedTree = true,
            )
            val layouts = mutableListOf<TextLayoutResult>()
            taggedText.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val style = layouts.single().layoutInput.style
            assertEquals(styles[index].fontSize, style.fontSize)
            assertEquals(styles[index].fontWeight, style.fontWeight)
            assertEquals(styles[index].lineHeight, style.lineHeight)
            val button = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            val labelBounds = taggedText.getUnclippedBoundsInRoot()
            assertEquals(padding[index].value, (labelBounds.left - button.left).value, 0.34f)
            assertEquals(padding[index].value, (button.right - labelBounds.right).value, 0.34f)
        }
    }

    @Test
    @Config(qualifiers = "fr-w393dp-h852dp-xxhdpi")
    fun loadingButtonAnnouncesTheFrenchState() {
        compose.setContent {
            KoderaTheme { KButton("Continue", {}, loading = true) }
        }
        compose.onNodeWithText("Continue").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Chargement"),
        )
    }

    @Test
    fun fullWidthPrimaryButtonUsesMonochromeTokensInEveryBaseTheme() {
        val themes = listOf(Theme.Dark, Theme.Black, Theme.Light)
        compose.setContent {
            Column(Modifier.width(240.dp)) {
                themes.forEach { theme ->
                    KoderaTheme(themeOverride = theme) {
                        KButton("Continue", {}, Modifier.testTag(theme.name), fullWidth = true)
                    }
                }
            }
        }
        themes.forEach { theme ->
            val pixels = compose.onNodeWithTag(theme.name).assertWidthIsEqualTo(240.dp)
                .captureToImage().toPixelMap()
            assertPixel(theme.palette.ink, pixels, pixels.width / 8, pixels.height / 2)
            assertContainsContentColor(theme.palette.page, pixels)
        }
    }

    @Test
    fun selectedIconButtonDrawsItsContrastingOutlineInAllThemes() {
        compose.setContent {
            Column {
                Theme.entries.forEach { theme ->
                    KoderaTheme(themeOverride = theme) {
                        Box(Modifier.background(theme.palette.page)) {
                            KIconButton(KIconName.Check, theme.name, {}, selected = true)
                        }
                    }
                }
            }
        }
        val inset = with(compose.density) { ((48.dp - KoderaTokens.Mobile.Composer.attachSize) / 2).roundToPx() }
        val stroke = with(compose.density) { 1.5.dp.toPx() }
        Theme.entries.forEach { theme ->
            val palette = theme.palette
            val pixels = compose.onNodeWithContentDescription(theme.name).captureToImage().toPixelMap()
            val y = pixels.height / 2
            assertPixel(palette.accentInk, pixels, inset + stroke.toInt() - 1, y)
            assertPixel(palette.accentSoft, pixels, inset + stroke.roundToInt() + 1, y)
            val luminance = listOf(palette.accentInk.luminance(), palette.accentSoft.luminance())
            val contrast = (luminance.max() + 0.05f) / (luminance.min() + 0.05f)
            assertTrue("${theme.name} selected outline contrast was $contrast", contrast >= 3f)
        }
    }

    @Test
    fun iconButtonExposesItsLabelAndSelectionAndHandlesTheFullTouchTarget() {
        val palette = Theme.Light.palette
        var selected by mutableStateOf(false)
        var enabled by mutableStateOf(true)
        var round by mutableStateOf(true)
        var clicks = 0
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                Row(Modifier.background(palette.page)) {
                    KIconButton(
                        icon = KIconName.Check,
                        contentDescription = "Select channel",
                        onClick = {
                            clicks++
                            selected = true
                        },
                        selected = selected,
                        enabled = enabled,
                        round = round,
                    )
                    KIconButton(KIconName.Close, "Close", onClick = {})
                }
            }
        }

        compose.onNodeWithContentDescription("Close").assertIsEnabled().assertHasClickAction()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
        val button = compose.onNodeWithContentDescription("Select channel")
        button.assertIsEnabled().assertIsNotSelected().assertHasClickAction()
            .assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        val normal = button.captureToImage().toPixelMap()
        assertPixel(palette.page, normal, normal.width / 4, normal.height / 2)
        assertContainsContentColor(palette.ink2, normal)

        button.performTouchInput { click(Offset(centerX, 1f)) }
        button.assertIsSelected()
        val active = button.captureToImage().toPixelMap()
        assertPixel(palette.accentSoft, active, active.width / 4, active.height / 2)
        val visualInset = with(compose.density) { ((48.dp - KoderaTokens.Mobile.Composer.attachSize) / 2).roundToPx() }
        assertPixel(palette.accentInk, active, visualInset + 2, active.height / 2)
        assertContainsContentColor(palette.accentInk, active)
        // This point is inside the rounded rectangle and outside the circle.
        val cornerX = active.width * 5 / 24
        val cornerY = active.height * 5 / 24
        assertPixel(palette.page, active, cornerX, cornerY)
        compose.runOnIdle { round = false }
        val rounded = button.assertIsSelected().captureToImage().toPixelMap()
        assertNotEquals(palette.page.toArgb(), rounded[cornerX, cornerY].toArgb())
        compose.runOnIdle { enabled = false }
        button.assertIsNotEnabled().assertIsSelected().performTouchInput { click() }
        val disabled = button.captureToImage().toPixelMap()
        assertPixel(palette.page, disabled, disabled.width / 4, disabled.height / 2)
        assertPixel(palette.page, disabled, visualInset + 2, disabled.height / 2)
        assertContainsContentColor(palette.onDisabled, disabled)
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun textFieldSupportsEditingImeActionsErrorsAndAnAccessibleClearButton() {
        val palette = Theme.Light.palette
        var value by mutableStateOf("")
        var errorMessage by mutableStateOf<String?>(" ")
        var clearDescription by mutableStateOf<String?>("Clear name")
        var enabled by mutableStateOf(true)
        var description by mutableStateOf<String?>(" ")
        lateinit var focusManager: FocusManager
        var clears = 0
        var edits = 0
        var submissions = 0
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                focusManager = LocalFocusManager.current
                KTextField(
                    value = value,
                    onValueChange = {
                        edits++
                        value = it
                    },
                    modifier = Modifier.testTag("name-field"),
                    label = "Name",
                    contentDescription = description,
                    placeholder = "Enter a name",
                    errorMessage = errorMessage,
                    clearContentDescription = clearDescription,
                    onClear = {
                        clears++
                        value = ""
                    },
                    enabled = enabled,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submissions++ }),
                )
            }
        }

        val field = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText))
        val clear = compose.onNodeWithContentDescription("Clear name")
        val placeholder = compose.onNodeWithText("Enter a name", useUnmergedTree = true)
        compose.onNodeWithText("Name").assertDoesNotExist()
        placeholder.assertIsDisplayed()
        field.assertHeightIsAtLeast(48.dp)
            .assert(hasContentDescription("Name"))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
        val emptyBounds = field.getUnclippedBoundsInRoot()
        fun labelShowsColor(color: Color): Boolean {
            val node = compose.onNodeWithTag("name-field")
            val pixels = node.captureToImage().toPixelMap()
            val labelHeight = with(compose.density) { (field.getUnclippedBoundsInRoot().top - node.getUnclippedBoundsInRoot().top).roundToPx() }
            return (0 until labelHeight).any { y ->
                (0 until pixels.width).any { x -> pixels[x, y].toArgb() == color.toArgb() }
            }
        }
        assertTrue(labelShowsColor(palette.ink2))
        clear.assertDoesNotExist()
        val unfocused = field.captureToImage().toPixelMap()
        assertOutlineColor(palette.borderInput, palette.sunken, unfocused)
        assertPixel(palette.sunken, unfocused, unfocused.width / 2, unfocused.height / 2)

        field.performClick().performTextInput("K")
        assertEquals(emptyBounds, field.getUnclippedBoundsInRoot())
        clear.assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
        field.performTextInput("odera")
        field.performImeAction()
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("Kodera")))
            .assert(hasContentDescription("Name"))
        compose.onAllNodesWithContentDescription("Name").assertCountEquals(1)
        placeholder.assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, submissions) }
        val focused = field.captureToImage().toPixelMap()
        assertTwoDpOutline(palette.action, palette.sunken, focused)

        compose.runOnIdle {
            description = "Display name"
            focusManager.clearFocus()
            errorMessage = "Name unavailable"
        }
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, "Name unavailable"))
            .assert(hasContentDescription("Display name"))
        compose.onNodeWithContentDescription("Name").assertDoesNotExist()
        compose.onNodeWithText("Name unavailable", useUnmergedTree = true).assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        val invalid = field.captureToImage().toPixelMap()
        assertTwoDpOutline(palette.bad, palette.sunken, invalid)

        val editsBeforeDisable = compose.runOnIdle {
            enabled = false
            edits
        }
        field.assertIsNotEnabled()
        assertTrue(labelShowsColor(palette.onDisabled))
        clear.assertDoesNotExist()
        val disabled = field.captureToImage().toPixelMap()
        assertOutlineColor(palette.borderSoft, palette.disabled, disabled)
        assertPixel(palette.disabled, disabled, disabled.width / 2, 2)
        assertPixel(palette.disabled, disabled, disabled.width / 2, disabled.height / 3)
        field.performTouchInput { click() }.performKeyInput { pressKey(Key.A) }
        compose.runOnIdle {
            assertEquals("Kodera", value)
            assertEquals(editsBeforeDisable, edits)
        }
        compose.runOnIdle {
            enabled = true
            clearDescription = " "
        }
        clear.assertDoesNotExist()
        compose.onNodeWithContentDescription(" ").assertDoesNotExist()
        compose.runOnIdle { clearDescription = null }
        clear.assertDoesNotExist()
        compose.runOnIdle { clearDescription = "Clear name" }
        clear.performTouchInput { click() }.assertDoesNotExist()
        placeholder.assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("", value)
            assertEquals(1, clears)
        }
    }

    @Test
    fun markTilesKeepTheNoirBackgroundAndInverseMonogramInLightTheme() {
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Light) {
                Row(Modifier.background(Theme.Light.palette.page)) {
                    KMarkTile(Modifier.testTag("decorative"))
                    KMarkTileSize.entries.forEach { size ->
                        KMarkTile(Modifier.testTag(size.name), size, "Kodera ${size.name}")
                    }
                }
            }
        }
        compose.onNode(
            hasAnyAncestor(hasTestTag("decorative")) and SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription),
            useUnmergedTree = true,
        ).assertDoesNotExist()
        KMarkTileSize.entries.zip(listOf(32.dp, 40.dp, 64.dp)).forEach { (size, side) ->
            val pixels = compose.onNodeWithTag(size.name).assertWidthIsEqualTo(side).assertHeightIsEqualTo(side)
                .captureToImage().toPixelMap()
            assertPixel(KoderaTokens.dark.page, pixels, pixels.width / 10, pixels.height / 2)
            assertPixel(Theme.Light.palette.page, pixels, 0, 0)
            assertContainsContentColor(KoderaTokens.dark.onInverse, pixels)
            compose.onNodeWithContentDescription("Kodera ${size.name}")
                .assertWidthIsEqualTo(side * 0.60f).assertHeightIsEqualTo(side * 0.60f)
        }
    }

    @Test
    fun flatAndElevatedCardsRenderTheirSurfaceAndContentColorsAcrossBaseThemes() {
        val themes = listOf(Theme.Dark, Theme.Black, Theme.Light)
        val contentColors = mutableMapOf<String, Color>()
        compose.setContent {
            Column {
                themes.forEach { theme ->
                    KoderaTheme(themeOverride = theme) {
                        Row(
                            modifier = Modifier.background(theme.palette.page),
                            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s6),
                        ) {
                            listOf(false, true).forEach { elevated ->
                                val tag = "${theme.name}-$elevated"
                                Box(Modifier.testTag("$tag-frame").padding(KoderaTokens.Space.s4)) {
                                    KCard(modifier = Modifier.testTag(tag), elevated = elevated) {
                                        val color = LocalContentColor.current
                                        SideEffect { contentColors[tag] = color }
                                        Box(Modifier.size(64.dp, 32.dp).testTag("$tag-content")) { Text("Card") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        themes.forEach { theme ->
            listOf(false, true).forEach { elevated ->
                val tag = "${theme.name}-$elevated"
                val card = compose.onNodeWithTag(tag)
                val child = compose.onNodeWithTag("$tag-content")
                card.assertIsDisplayed().assertWidthIsEqualTo(96.dp).assertHeightIsEqualTo(64.dp)
                val pixels = card.captureToImage().toPixelMap()
                assertPixel(theme.palette.surface, pixels, pixels.width / 2, pixels.height / 5)
                assertPixel(theme.palette.borderSoft, pixels, pixels.width / 2, 0)
                assertEquals(16.dp, child.getUnclippedBoundsInRoot().left - card.getUnclippedBoundsInRoot().left)
                compose.runOnIdle { assertEquals(theme.palette.ink, contentColors[tag]) }
            }
        }
        val flat = compose.onNodeWithTag("Light-false-frame").captureToImage().toPixelMap()
        val raised = compose.onNodeWithTag("Light-true-frame").captureToImage().toPixelMap()
        val belowCard = flat.height - with(compose.density) { 15.dp.roundToPx() }
        assertPixel(Theme.Light.palette.page, flat, flat.width / 2, belowCard)
        assertTrue(
            "Raised card casts a shadow below its surface",
            raised[raised.width / 2, belowCard] != flat[flat.width / 2, belowCard],
        )
    }

    @Test
    fun cardSpacesChildrenButListGroupKeepsItsRowsFlush() {
        compose.setContent {
            KoderaTheme {
                Column {
                    KCard {
                        Box(Modifier.size(20.dp).testTag("card-first"))
                        Box(Modifier.size(20.dp).testTag("card-second"))
                    }
                    KListGroup {
                        Box(Modifier.size(20.dp).testTag("group-first"))
                        Box(Modifier.size(20.dp).testTag("group-second"))
                    }
                }
            }
        }
        fun gap(prefix: String) = compose.onNodeWithTag("$prefix-second").getUnclippedBoundsInRoot().top -
            compose.onNodeWithTag("$prefix-first").getUnclippedBoundsInRoot().bottom
        assertEquals(KoderaTokens.Space.s3, gap("card"))
        assertEquals(0.dp, gap("group"))
    }

    private fun assertPixel(expected: Color, pixels: PixelMap, x: Int, y: Int) {
        assertEquals("Pixel at ($x, $y)", expected.toArgb(), pixels[x, y].toArgb())
    }

    private fun assertOutlineColor(expected: Color, container: Color, pixels: PixelMap) {
        val actual = pixels[pixels.width / 2, 0]
        // The hairline can partially cover the edge pixel after antialiasing.
        val matches = (128..255).any { coverage ->
            val blend = expected.copy(alpha = coverage / 255f).compositeOver(container)
            abs(blend.red - actual.red) <= 2f / 255f &&
                abs(blend.green - actual.green) <= 2f / 255f &&
                abs(blend.blue - actual.blue) <= 2f / 255f
        }
        assertTrue("Expected outline color $expected over $container, found $actual", matches)
    }

    private fun assertTwoDpOutline(outline: Color, container: Color, pixels: PixelMap) {
        val thickness = with(compose.density) { 2.dp.roundToPx() }
        val center = pixels.width / 2
        assertPixel(outline, pixels, center, thickness - 1)
        assertPixel(container, pixels, center, thickness)
    }

    private fun assertContainsContentColor(expected: Color, pixels: PixelMap) {
        val target = expected.toArgb()
        val found = (pixels.height / 4 until pixels.height * 3 / 4).any { y ->
            (pixels.width / 4 until pixels.width * 3 / 4).any { x -> pixels[x, y].toArgb() == target }
        }
        assertTrue("Expected content color $expected in the center of the control", found)
    }

    private enum class ButtonState { Enabled, Disabled, Loading }
}
