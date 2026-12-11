package io.kodera.android.ui.theme

import android.content.res.Configuration
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.onRoot
import androidx.core.view.WindowCompat
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import io.kodera.android.entry.OrganisationEntryScreen
import io.kodera.android.entry.OrganisationEntryState
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.snapshots.SnapshotReference
import io.kodera.tokens.KoderaTokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The entry screen under the root theme renders dark even when the system setting is light (p0-theme criterion 6). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RootThemeSnapshotTests : DebugComposeTest() {
    @Test @Config(qualifiers = "w393dp-h852dp-night-xxhdpi")
    fun dark() = snapshot("dark", systemDark = true)

    @Test @Config(qualifiers = "w393dp-h852dp-notnight-xxhdpi")
    fun light() = snapshot("light", systemDark = false)

    @Test @Config(qualifiers = "w393dp-h852dp-notnight-xxhdpi", fontScale = 2f)
    fun large() = snapshot("large", systemDark = false, fontScale = 2f)

    /** The bar styles MainActivity passes keep the icons light while the system is light. */
    @Test @Config(qualifiers = "notnight")
    fun darkBarStylesKeepIconsLightWithALightSystem() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        assertFalse(bars.isAppearanceLightStatusBars)
        assertFalse(bars.isAppearanceLightNavigationBars)
    }

    private fun snapshot(variant: String, systemDark: Boolean, fontScale: Float = 1f) {
        compose.setContent {
            val night = LocalConfiguration.current.uiMode and Configuration.UI_MODE_NIGHT_MASK
            assertEquals(if (systemDark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO, night)
            assertEquals(systemDark, isSystemInDarkTheme())
            assertEquals(fontScale, LocalDensity.current.fontScale)
            KoderaTheme(themeOverride = RootTheme) {
                assertEquals(KoderaTokens.dark, LocalKoderaPalette.current)
                OrganisationEntryScreen(
                    state = OrganisationEntryState(),
                    onSlugChanged = {},
                    onLookup = {},
                    onClear = {},
                    onCancel = {},
                    onSelect = {},
                )
            }
        }
        compose.waitForIdle()
        SnapshotReference.capture(
            "p0-theme-android-entry-$variant",
            RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.01f)),
        ) { path, options ->
            compose.onRoot().captureRoboImage(filePath = path.path, roborazziOptions = options)
        }
    }
}
