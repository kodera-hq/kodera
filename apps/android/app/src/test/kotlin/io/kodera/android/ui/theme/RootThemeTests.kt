package io.kodera.android.ui.theme

import io.kodera.android.settings.ThemePreference
import io.kodera.tokens.KoderaTokens
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
        assertTrue(source.contains("uiPreferences = UiPreferencesRepository(this)"))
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
