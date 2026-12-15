package io.kodera.android.ui.theme

import android.os.Looper
import android.provider.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.kodera.android.settings.ThemePreference
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.tokens.KoderaTokens
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The app root defaults to dark and applies the saved appearance preference explicitly. */
class RootThemeTests {
    private val activity = File("src/main/kotlin/io/kodera/android/MainActivity.kt")

    @Test
    fun rootThemeIsTheDarkTokenTheme() {
        assertEquals(KoderaTokens.Theme.Dark, RootTheme)
        assertTrue(RootTheme.isDark)
        assertEquals(KoderaTokens.dark, RootTheme.palette)
        assertEquals(RootTheme, ThemePreference.Default.resolveTheme(false))
        assertEquals(RootTheme, ThemePreference.Default.resolveTheme(true))
    }

    @Test
    fun mainActivityRendersTheThemeResolvedFromUiPreferences() {
        val source = activity.readText()
        assertTrue(source.contains("uiPreferences = UiPreferencesRepository.get(this)"))
        assertTrue(source.contains("CompositionLocalProvider(LocalUiPreferences provides uiPreferences)"))
        assertTrue(source.contains("val themePreference by uiPreferences.themePreference.collectAsState()"))
        assertTrue(source.contains("val activeTheme = themePreference.resolveTheme(isSystemInDarkTheme())"))
        assertTrue(source.contains("KoderaTheme(themeOverride = activeTheme)"))
        assertFalse(
            "Every root KoderaTheme call must pass an explicit themeOverride",
            Regex("""\bKoderaTheme\s*(?!\(\s*themeOverride\s*=)[({]""").containsMatchIn(source),
        )
    }

    @Test
    fun mainActivitySetsSystemBarStylesExplicitly() {
        val source = activity.readText()
        assertTrue(source.contains("SystemBarStyle.dark(Color.TRANSPARENT)"))
        assertTrue(source.contains("SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)"))
        assertTrue(source.contains("enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)"))
        assertFalse(source.contains("SystemBarStyle.auto"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RootThemeMotionTests : DebugComposeTest() {
    @Test
    fun themeObservesAnimatorScaleUntilDisposedAndReusesColorsAndShapes() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val settings = shadowOf(resolver)
        val key = Settings.Global.ANIMATOR_DURATION_SCALE
        val uri = Settings.Global.getUriFor(key)
        val previous = Settings.Global.getString(resolver, key)
        Settings.Global.putFloat(resolver, key, 0f)

        var mounted by mutableStateOf(false)
        var observedReduceMotion: Boolean? = null
        var colors: Any? = null
        var shapes: Any? = null
        try {
            compose.setContent {
                if (mounted) {
                    KoderaTheme {
                        val reduceMotion = LocalKoderaReduceMotion.current
                        val colorScheme = MaterialTheme.colorScheme
                        val materialShapes = MaterialTheme.shapes
                        SideEffect {
                            observedReduceMotion = reduceMotion
                            colors = colorScheme
                            shapes = materialShapes
                        }
                    }
                }
            }
            val before = compose.runOnIdle { settings.getContentObservers(uri).toSet() }
            compose.runOnIdle { mounted = true }
            val after = compose.runOnIdle { settings.getContentObservers(uri).toSet() }
            assertEquals(1, (after - before).size)
            assertEquals(true, observedReduceMotion)
            val initialColors = colors
            val initialShapes = shapes

            for (scale in listOf(1f, 0f)) {
                compose.runOnIdle {
                    Settings.Global.putFloat(resolver, key, scale)
                    resolver.notifyChange(uri, null)
                }
                shadowOf(Looper.getMainLooper()).idle()
                compose.runOnIdle {
                    assertEquals(scale == 0f, observedReduceMotion)
                    assertSame(initialColors, colors)
                    assertSame(initialShapes, shapes)
                }
            }
            compose.runOnIdle { mounted = false }
            compose.runOnIdle { assertEquals(before, settings.getContentObservers(uri).toSet()) }
        } finally {
            Settings.Global.putString(resolver, key, previous)
        }
    }
}
