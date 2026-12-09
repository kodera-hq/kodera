package io.kodera.android.snapshots

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import io.kodera.android.entry.KoderaMonogramTile
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.tokens.KoderaTokens
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
open class WitnessSnapshotTests : DebugComposeTest() {
    @Test @Config(qualifiers = "w393dp-h852dp-night-xxhdpi")
    fun dark() = snapshot("dark", dark = true)

    @Test @Config(qualifiers = "w393dp-h852dp-notnight-xxhdpi")
    fun light() = snapshot("light", dark = false)

    @Test @Config(qualifiers = "w393dp-h852dp-night-xxhdpi", fontScale = 2f)
    fun large() = snapshot("large", dark = true, fontScale = 2f)

    private fun snapshot(variant: String, dark: Boolean, fontScale: Float = 1f) {
        compose.setContent {
            assertEquals(fontScale, LocalDensity.current.fontScale)
            // The production tile has no text: pass the trait through a scaled
            // metric so the large witness exercises a visibly different layout.
            val tileSize = KoderaTokens.Space.s12 * LocalDensity.current.fontScale
            KoderaTheme(darkTheme = dark) {
                Box(Modifier.testTag("tile").size(tileSize + KoderaTokens.Space.s4)
                    .background(LocalKoderaPalette.current.page).padding(KoderaTokens.Space.s2)) {
                    KoderaMonogramTile(tileSize = tileSize)
                }
            }
        }
        SnapshotReference.capture(
            "p0-testinfra-android-monogram-$variant",
            RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.01f)),
        ) { path, options ->
            compose.onNodeWithTag("tile").captureRoboImage(
                filePath = path.path,
                roborazziOptions = options,
            )
        }
    }
}
