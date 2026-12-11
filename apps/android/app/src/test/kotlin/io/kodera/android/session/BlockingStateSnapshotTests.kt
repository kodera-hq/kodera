package io.kodera.android.session

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import io.kodera.android.R
import io.kodera.android.client.ProximityBrokerPeer
import io.kodera.android.proximity.*
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.snapshots.SnapshotReference
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.RootTheme
import io.kodera.android.ui.theme.LocalKoderaPalette
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "fr-w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BlockingStateSnapshotTests : DebugComposeTest() {
    @Test @Config(qualifiers = "fr-w393dp-h852dp-night-xxhdpi")
    fun dark() = blocking("dark", 1f)
    @Test @Config(qualifiers = "fr-w393dp-h852dp-notnight-xxhdpi")
    fun light() = blocking("light", 1f)
    @Test @Config(qualifiers = "fr-w393dp-h852dp-night-xxhdpi", fontScale = 2f)
    fun large() = blocking("large", 2f)

    private fun capture(state: String, variant: String) {
        SnapshotReference.capture("p0-blocking-android-$state-$variant",
            RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))) { path, options ->
            compose.onNodeWithTag("screen").captureRoboImage(filePath = path.path, roborazziOptions = options)
        }
    }

    private fun blocking(variant: String, scale: Float) {
        var state by mutableStateOf(blockingCases().getValue("initial"))
        var signOuts = 0
        compose.setContent {
            assertEquals(scale, LocalDensity.current.fontScale)
            KoderaTheme(themeOverride = RootTheme) { Box(Modifier.fillMaxSize().testTag("screen")) {
                BlockingStateContent(state, onSignOut = { signOuts++ })
            } }
        }
        for ((name, value) in blockingCases()) {
            compose.runOnIdle { state = value }
            value.title?.let { title ->
                val text = org.robolectric.RuntimeEnvironment.getApplication().getString(title)
                val node = compose.onNodeWithText(text)
                if (!value.terminal) node.assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.LiveRegion,
                    androidx.compose.ui.semantics.LiveRegionMode.Polite))
                if (value.terminal) {
                    node.assertIsFocused()
                    node.assert(SemanticsMatcher.keyNotDefined(androidx.compose.ui.semantics.SemanticsProperties.LiveRegion))
                } else compose.onAllNodes(isFocused()).assertCountEquals(0)
            }
            compose.onNodeWithText("Se déconnecter").assertIsDisplayed()
            // Its bottom edge must fit the viewport without any scroll action.
            val bounds = compose.onNodeWithText("Se déconnecter").fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.bottom <= compose.onNodeWithTag("screen").fetchSemanticsNode().boundsInRoot.bottom)
            capture(name, variant)
        }
        compose.onNodeWithText("Se déconnecter").performClick()
        compose.runOnIdle { assertEquals(1, signOuts) }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "fr-w393dp-h852dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProximityPeopleSnapshotTests : DebugComposeTest() {
    @Test @Config(qualifiers = "fr-w393dp-h852dp-night-xxhdpi")
    fun dark() = people("dark")
    @Test @Config(qualifiers = "fr-w393dp-h852dp-notnight-xxhdpi")
    fun light() = people("light")
    @Test @Config(qualifiers = "fr-w393dp-h852dp-night-xxhdpi", fontScale = 2f)
    fun large() = people("large")

    private fun people(variant: String) {
        val now = 1_800_000_100L
        val radio = VoluntaryProximitySessionController(
            object : ProximityBleRadioDriver {
                override var onPeerTokenObserved: ((ByteArray, Int) -> Unit)? = null
                override fun startAdvertisingAndScanning(ephemeralToken: ByteArray) {}
                override fun stopAll() {}
            }, object : ProximityNsdMdnsDriver {
                override var onPeerTxtObserved: ((Map<String, String>) -> Unit)? = null
                override fun startAdvertisingAndDiscovery(attributes: Map<String, String>, quicPort: Int) {}
                override fun stopAll() {}
            }, RuntimeProximityPermissionChecker({ 33 }, { true }),
            timer = ProximitySessionTimer { AutoCloseable {} }, clockUnixSeconds = { now })
        radio.provision("11111111-1111-4111-8111-111111111111", workspaceMasterKey = ByteArray(32) { 1 }, deviceSeed = ByteArray(32) { 2 })
        radio.grantForegroundConsent(); radio.startVoluntarySession(now)
        radio.mergeBrokerPeers(listOf(
            ProximityBrokerPeer("Ada", "", "peer-a", "ble", "near", 500, now + 500),
            ProximityBrokerPeer("Sam", "", "peer-b", "ble", "ambient", 500, now + 500)))
        var opens = 0
        var available by mutableStateOf(true)
        compose.setContent {
            KoderaTheme(themeOverride = RootTheme) { Box(Modifier.fillMaxSize().testTag("screen")) {
                Surface(color = LocalKoderaPalette.current.page) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        ProximityVoluntaryCheckInScreen(radio,
                            onOpenProximityChannel = if (available) ({ opens++ }) else null,
                            clearsProvisioningOnDisappear = false)
                    }
                }
            } }
        }
        for (duration in listOf("15 min", "30 min", "1 h", "2 h"))
            compose.onNodeWithText(duration).assertExists()
        compose.onNodeWithText("Sam").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Ada").assertIsDisplayed()
        val resources = org.robolectric.RuntimeEnvironment.getApplication().resources
        val openLabel = resources.getString(R.string.proximity_voluntary_open_thread)
        compose.onAllNodesWithText(openLabel).assertCountEquals(1)
        compose.onNodeWithText(openLabel).performScrollTo().performClick()
        assertEquals(1, opens)
        compose.onNodeWithText("Sam").performScrollTo()
        SnapshotReference.capture("p0-blocking-android-around-me-$variant",
            RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))) { path, options ->
            compose.onNodeWithTag("screen").captureRoboImage(filePath = path.path, roborazziOptions = options)
        }
        compose.runOnIdle { available = false }
        compose.onNodeWithText(openLabel).assertDoesNotExist()
        compose.runOnIdle { radio.close() }
    }
}
