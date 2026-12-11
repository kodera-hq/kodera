package io.kodera.android.ui.theme

import io.kodera.tokens.KoderaTokens
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app root is dark whatever the system setting (p0-theme R1, R3). */
class RootThemeTests {
    private val activity = File("src/main/kotlin/io/kodera/android/MainActivity.kt")

    @Test
    fun rootThemeIsTheDarkTokenTheme() {
        assertEquals(KoderaTokens.Theme.Dark, RootTheme)
        assertTrue(RootTheme.isDark)
        assertEquals(KoderaTokens.dark, RootTheme.palette)
    }

    @Test
    fun mainActivityRendersTheRootThemeInsteadOfTheSystemSetting() {
        val source = activity.readText()
        assertTrue(source.contains("KoderaTheme(themeOverride = RootTheme)"))
        assertFalse("MainActivity must not follow the system setting", source.contains("isSystemInDarkTheme"))
        assertFalse("every KoderaTheme call at the root passes RootTheme", Regex("""KoderaTheme\s*\{""").containsMatchIn(source))
    }

    @Test
    fun mainActivityKeepsSystemBarIconsLight() {
        val source = activity.readText()
        val call = Regex("""enableEdgeToEdge\(([^)]*\([^)]*\)[^)]*)*\)""").find(source)?.value
            ?: error("MainActivity does not call enableEdgeToEdge")
        assertTrue(call, call.contains("statusBarStyle = SystemBarStyle.dark("))
        assertTrue(call, call.contains("navigationBarStyle = SystemBarStyle.dark("))
        assertFalse(call, call.contains("SystemBarStyle.auto") || call.contains("SystemBarStyle.light"))
    }
}
