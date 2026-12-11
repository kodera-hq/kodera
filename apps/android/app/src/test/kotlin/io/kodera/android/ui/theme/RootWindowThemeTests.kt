package io.kodera.android.ui.theme

import android.R as AndroidR
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import androidx.compose.ui.graphics.toArgb
import io.kodera.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The merged `Theme.Kodera` resolves dark while the system is light (p0-theme R3, R4). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RootWindowThemeTests {
    @Test @Config(qualifiers = "notnight")
    fun launchWindowIsDarkWithALightSystem() = assertDarkWindow(Configuration.UI_MODE_NIGHT_NO)

    @Test @Config(qualifiers = "night")
    fun launchWindowIsDarkWithADarkSystem() = assertDarkWindow(Configuration.UI_MODE_NIGHT_YES)

    private fun assertDarkWindow(systemNight: Int) {
        val application = RuntimeEnvironment.getApplication()
        assertEquals(systemNight, application.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        val page = RootTheme.palette.page.toArgb()
        val attributes = intArrayOf(
            AndroidR.attr.windowBackground,
            AndroidR.attr.statusBarColor,
            AndroidR.attr.navigationBarColor,
            AndroidR.attr.windowLightStatusBar,
            AndroidR.attr.windowLightNavigationBar,
            AndroidR.attr.isLightTheme,
        )
        val values = ContextThemeWrapper(application, R.style.Theme_Kodera).obtainStyledAttributes(attributes.sortedArray())
        try {
            fun index(attribute: Int) = attributes.sortedArray().indexOf(attribute)
            assertEquals(page, values.getColor(index(AndroidR.attr.windowBackground), 0))
            assertEquals(page, values.getColor(index(AndroidR.attr.statusBarColor), 0))
            assertEquals(page, values.getColor(index(AndroidR.attr.navigationBarColor), 0))
            // The dark platform parent leaves both unset, which the platform reads as light icons.
            assertFalse(values.getBoolean(index(AndroidR.attr.windowLightStatusBar), false))
            assertFalse(values.getBoolean(index(AndroidR.attr.windowLightNavigationBar), false))
            assertFalse(values.getBoolean(index(AndroidR.attr.isLightTheme), true))
        } finally {
            values.recycle()
        }
    }
}
