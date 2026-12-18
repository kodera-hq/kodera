package io.kodera.android.ui.kit

import android.content.ContextWrapper

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import io.kodera.android.settings.KeyValueBacking
import io.kodera.android.settings.ThemePreference
import io.kodera.android.settings.UiPreferencesRepository
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.theme.KoderaElevation
import io.kodera.android.ui.theme.KoderaMotion
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.LocalKoderaElevation
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.LocalKoderaTheme
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.android.ui.theme.elevation
import io.kodera.android.ui.theme.nativeElevation
import io.kodera.tokens.KoderaTokens
import io.kodera.tokens.KoderaTokens.ElevationSet
import io.kodera.tokens.KoderaTokens.Theme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class Phase1FoundationTests {
    @Test
    fun nativeElevationIncludesSpreadAndClampsNegativeResults() {
        Theme.entries.forEach { theme ->
            val raised = theme.elevation.raised.single()
            assertEquals(8.dp, raised.nativeElevation)
            assertEquals(2.dp, raised.copy(spread = -raised.blur).nativeElevation)
        }
    }

    @Test
    fun themePreferencesResolveUnderBothSystemSettings() {
        val expectedThemes = mapOf(
            ThemePreference.DARK to (Theme.Dark to Theme.Dark),
            ThemePreference.BLACK to (Theme.Black to Theme.Black),
            ThemePreference.LIGHT to (Theme.Light to Theme.Light),
            ThemePreference.SYSTEM to (Theme.Light to Theme.Dark),
        )
        assertEquals(ThemePreference.entries.toSet(), expectedThemes.keys)
        expectedThemes.forEach { (preference, expected) ->
            assertEquals(preference.name, expected.first, preference.resolveTheme(systemDarkTheme = false))
            assertEquals(preference.name, expected.second, preference.resolveTheme(systemDarkTheme = true))
        }
    }

    @Test
    fun themePreferencesRoundTripAndFallBackToDark() {
        assertEquals(ThemePreference.DARK, ThemePreference.Default)
        assertEquals(listOf("dark", "black", "light", "system"), ThemePreference.entries.map { it.storageValue })
        ThemePreference.entries.forEach { assertEquals(it, ThemePreference.fromStorage(it.storageValue)) }
        listOf(null, "", "unknown").forEach { assertEquals(ThemePreference.DARK, ThemePreference.fromStorage(it)) }
    }

    @Test
    fun repositoryPublishesChangesAndReadsTheSavedPreferenceOnConstruction() {
        val backing = MemoryBacking()
        val repository = UiPreferencesRepository(backing)
        assertEquals(ThemePreference.DARK, repository.themePreference.value)

        ThemePreference.entries.forEach { preference ->
            repository.setThemePreference(preference)
            assertEquals(preference, repository.themePreference.value)
            assertEquals(listOf(preference.storageValue), backing.values.values.toList())
            assertEquals(preference, UiPreferencesRepository(backing).themePreference.value)
        }
        backing.values.replaceAll { _, _ -> "invalid" }
        assertEquals(ThemePreference.DARK, UiPreferencesRepository(backing).themePreference.value)
    }

    @Test
    fun eachThemeExposesItsGeneratedElevationLayers() {
        val expectedElevation = mapOf(
            Theme.Dark to with(ElevationSet.dark) { KoderaElevation(raised, overlay, drawer, dialog) },
            Theme.Black to with(ElevationSet.black) { KoderaElevation(raised, overlay, drawer, dialog) },
            Theme.Light to with(ElevationSet.light) { KoderaElevation(raised, overlay, drawer, dialog) },
            Theme.Ciel to with(ElevationSet.ciel) { KoderaElevation(raised, overlay, drawer, dialog) },
            Theme.CielNuit to with(ElevationSet.cielNuit) { KoderaElevation(raised, overlay, drawer, dialog) },
        )
        assertEquals(expectedElevation, Theme.entries.associateWith { it.elevation })
        assertSame(Theme.Dark.elevation, Theme.Dark.elevation)
    }

    @Test
    fun motionHelpersExposeGeneratedDurationsAndEasing() {
        assertEquals(KoderaTokens.Duration.fast, KoderaMotion.fast)
        assertEquals(KoderaTokens.Duration.base, KoderaMotion.base)
        assertEquals(KoderaTokens.Duration.slow, KoderaMotion.slow)
        assertSame(KoderaTokens.Easing.out, KoderaMotion.out)
        assertSame(KoderaTokens.Easing.curtain, KoderaMotion.curtain)
    }

    @Test
    fun mobileTypographyKeepsGeneratedMetricsAndUsesBundledFonts() {
        val mobile = NativeTypography.mobile
        val sans = requireNotNull(NativeTypography.body.fontFamily)
        val mono = requireNotNull(NativeTypography.monoBody.fontFamily)
        val sansStyles = with(KoderaTokens.TextStyle) {
            mapOf(
                "largeTitle" to (largeTitle to mobile.largeTitle),
                "title" to (title to mobile.title),
                "headline" to (headline to mobile.headline),
                "body" to (body to mobile.body),
                "bodyCompact" to (bodyCompact to mobile.bodyCompact),
                "author" to (author to mobile.author),
                "callout" to (callout to mobile.callout),
                "footnote" to (footnote to mobile.footnote),
                "caption" to (caption to mobile.caption),
                "sectionLabel" to (sectionLabel to mobile.sectionLabel),
            )
        }
        sansStyles.forEach { (role, styles) ->
            assertSame(role, sans, styles.second.fontFamily)
            assertEquals(role, styles.first.copy(fontFamily = sans), styles.second)
        }
        assertSame(mono, mobile.mono.fontFamily)
        assertSame(mono, mobile.monoCaption.fontFamily)
        assertEquals(KoderaTokens.TextStyle.mono.copy(fontFamily = mono), mobile.mono)
        assertEquals(KoderaTokens.TextStyle.monoCaption.copy(fontFamily = mono), mobile.monoCaption)
    }

    @Test
    fun iconCatalogProvidesDistinctCachedVectorsAndTokenSizes() {
        val iconNames = (
            "Back Close ChevronRight ChevronDown More Settings Search Info Refresh " +
                "Hash Lock Speaker AroundMe Chat Person PersonPlus Add Send Reply React Copy Edit Trash " +
                "Mic MicOff Headphones PhoneEnd Check Warning Video VideoOff CameraFlip Pin"
            ).split(" ")
        assertEquals(iconNames, KIconName.entries.map { it.name })
        assertEquals(
            with(KoderaTokens.Mobile.Icon) { listOf(sm, md, lg, xl) },
            KIconSize.entries.map { it.dp },
        )

        val paths = KIconName.entries.map { icon ->
            val vector = icon.imageVector
            assertSame(icon.name, vector, icon.imageVector)
            assertEquals(icon.name, vector.name)
            assertEquals(24f, vector.viewportWidth, 0f)
            assertEquals(24f, vector.viewportHeight, 0f)
            val path = vector.root.single() as VectorPath
            assertTrue(icon.name, path.pathData.isNotEmpty())
            assertEquals(SolidColor(Color.White), path.stroke)
            assertEquals(1.75f, path.strokeLineWidth, 0f)
            assertEquals(StrokeCap.Round, path.strokeLineCap)
            assertEquals(StrokeJoin.Round, path.strokeLineJoin)
            path.pathData
        }
        assertEquals(iconNames.size, paths.toSet().size)
    }

    @Test
    fun directionalIconsMirrorInRtl() {
        assertTrue(KIconName.Back.imageVector.autoMirror)
        assertTrue(KIconName.ChevronRight.imageVector.autoMirror)
        assertTrue(KIconName.Reply.imageVector.autoMirror)
        assertFalse(KIconName.Hash.imageVector.autoMirror)
    }

    private class MemoryBacking : KeyValueBacking {
        val values = mutableMapOf<String, String>()

        override fun getString(key: String): String? = values[key]

        override fun putString(key: String, value: String) {
            values[key] = value
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase1PreferencesAndroidTests {
    @Test
    fun concurrentLookupsShareOneRepositoryAndPublishChangesAcrossContexts() {
        val app = RuntimeEnvironment.getApplication()
        val executor = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val requests = List(4) {
                executor.submit<UiPreferencesRepository> {
                    start.await()
                    UiPreferencesRepository.get(ContextWrapper(app))
                }
            }
            start.countDown()
            val repositories = requests.map { it.get(5, TimeUnit.SECONDS) }
            val repository = UiPreferencesRepository.get(app)
            repositories.forEach { assertSame(repository, it) }
            repositories.first().setThemePreference(ThemePreference.LIGHT)
            assertEquals(ThemePreference.LIGHT, repositories.last().themePreference.value)
        } finally {
            UiPreferencesRepository.get(app).setThemePreference(ThemePreference.DARK)
            executor.shutdownNow()
        }
    }

    @Test
    fun androidBackingRestoresThePreferenceAcrossRepositoryInstances() {
        val context = RuntimeEnvironment.getApplication()
        val repository = UiPreferencesRepository(context)
        assertEquals(ThemePreference.DARK, repository.themePreference.value)

        repository.setThemePreference(ThemePreference.BLACK)
        assertEquals(ThemePreference.BLACK, UiPreferencesRepository(context).themePreference.value)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase1FoundationComposeTests : DebugComposeTest() {
    @Test
    fun themeLocalsExposeTheActiveThemeAndElevationAfterEachChange() {
        val selected = mutableStateOf(Theme.Dark)
        var observedTheme: Theme? = null
        var observedElevation: KoderaElevation? = null
        compose.setContent {
            KoderaTheme(themeOverride = selected.value) {
                observedTheme = LocalKoderaTheme.current
                observedElevation = LocalKoderaElevation.current
            }
        }

        listOf(Theme.Dark, Theme.Black, Theme.Light).forEach { theme ->
            compose.runOnIdle { selected.value = theme }
            compose.runOnIdle {
                assertEquals(theme, observedTheme)
                assertEquals(theme.elevation, observedElevation)
            }
        }
    }

    @Test
    fun allIconSizesComposeInDarkTheme() = verifyIcons(Theme.Dark)

    @Test
    fun allIconSizesComposeInBlackTheme() = verifyIcons(Theme.Black)

    @Test
    fun allIconSizesComposeInLightTheme() = verifyIcons(Theme.Light)

    @Test
    fun hitTargetMakesSmallContentAtLeast48DpWideAndTall() {
        compose.setContent {
            KoderaTheme(themeOverride = Theme.Dark) {
                Column {
                    Box(Modifier.kHitTarget().testTag("hit-target")) {
                        KIcon(KIconName.Check, contentDescription = null, size = KIconSize.Sm)
                    }
                    Box(Modifier.heightIn(min = 40.dp).kHitTarget().testTag("upstream-min-hit-target"))
                    Box(Modifier.kHitTarget().size(32.dp).testTag("trailing-size-hit-target"))
                    Box(Modifier.kHitTarget().testTag("large-hit-target")) {
                        Box(Modifier.size(60.dp))
                    }
                }
            }
        }
        compose.onNodeWithTag("hit-target").assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        compose.onNodeWithTag("upstream-min-hit-target").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("trailing-size-hit-target").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("large-hit-target").assertWidthIsEqualTo(60.dp).assertHeightIsEqualTo(60.dp)
    }

    private fun verifyIcons(theme: Theme) {
        compose.setContent {
            KoderaTheme(themeOverride = theme) {
                val palette = LocalKoderaPalette.current
                Surface(color = palette.page, contentColor = palette.ink) {
                    Column {
                        KIconSize.entries.forEach { size ->
                            KIconName.entries.chunked(6).forEach { icons ->
                                Row {
                                    icons.forEach { icon ->
                                        KIcon(icon, contentDescription = iconDescription(icon, size), size = size)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        KIconSize.entries.forEach { size ->
            KIconName.entries.forEach { icon ->
                compose.onNodeWithContentDescription(iconDescription(icon, size))
                    .assertIsDisplayed()
                    .assertWidthIsEqualTo(size.dp)
                    .assertHeightIsEqualTo(size.dp)
            }
        }
    }

    private fun iconDescription(icon: KIconName, size: KIconSize) = "${icon.name} ${size.name}"
}
