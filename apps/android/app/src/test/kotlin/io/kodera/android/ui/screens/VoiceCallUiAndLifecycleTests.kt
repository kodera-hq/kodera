package io.kodera.android.ui.screens

import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kodera.android.R
import io.kodera.android.calls.KeyedVideoSurfaceHost
import io.kodera.android.calls.VideoRendererLifecycleAdapter
import io.kodera.android.client.VoiceAudioRoute
import io.kodera.android.client.VoiceCallSnapshot
import io.kodera.android.client.VoiceCallTarget
import io.kodera.android.client.VoiceCameraFacing
import io.kodera.android.client.VoiceCameraState
import io.kodera.android.client.VoiceParticipant
import io.kodera.android.client.VoiceSessionPhase
import io.kodera.android.client.VoiceVideoFeed
import io.kodera.android.client.VoiceVideoProblem
import io.kodera.android.client.VoiceVideoSource
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.client.WorkspaceSetup
import io.kodera.android.client.WorkspaceSetupState
import io.kodera.android.client.WorkspaceSnapshot
import io.kodera.android.client.WorkspaceState
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.session.MemberState
import io.kodera.android.session.SignedInScreen
import io.kodera.android.session.WorkspaceViewState
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.theme.KoderaTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w393dp-h844dp-night-xxhdpi", fontScale = 1f)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceCallUiAndLifecycleTests : DebugComposeTest() {

    private fun text(id: Int, vararg args: Any) = RuntimeEnvironment.getApplication().getString(id, *args)

    @Test
    fun persistentVoiceCallBarSurvivesTabSwitchesAndExpandsToVoiceCallSheet() {
        val voiceChannel = WorkspaceChannel(
            id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            kind = ChannelKind.AUDIO,
            name = "Office Hours",
            templateKey = null,
            topic = "",
            lifecycle = WorkspaceChannelLifecycle.ACTIVE,
            roomState = ChannelRoomState.READY,
            isConfidential = false,
        )
        val workspace = WorkspaceViewState.Loaded(
            WorkspaceSnapshot(
                organisationId = "11111111-1111-4111-8111-111111111111",
                state = WorkspaceState.INITIALISED,
                setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
                canInitialise = false,
                id = "22222222-2222-4222-8222-222222222222",
                categories = emptyList(),
                uncategorisedChannels = listOf(voiceChannel),
            )
        )
        var muteToggles = 0
        var selectedRoute: VoiceAudioRoute? = null
        var leaveCalls = 0
        var voiceCall by mutableStateOf(
            VoiceCallSnapshot(
                phase = VoiceSessionPhase.CONNECTED,
                target = VoiceCallTarget(
                    organisationId = "11111111-1111-4111-8111-111111111111",
                    channelId = voiceChannel.id,
                    channelName = voiceChannel.name,
                    matrixRoomId = "!voice:team.kodera.io",
                ),
                participants = listOf(
                    VoiceParticipant("@alice:team.kodera.io", "Alice", isLocal = true, isMuted = false, isSpeaking = false),
                    VoiceParticipant("@bob:team.kodera.io", "Bob", isLocal = false, isMuted = false, isSpeaking = true),
                ),
                activeSpeakers = setOf("@bob:team.kodera.io"),
                isMuted = false,
                audioRoute = VoiceAudioRoute.SPEAKER,
                availableRoutes = setOf(VoiceAudioRoute.SPEAKER, VoiceAudioRoute.EARPIECE, VoiceAudioRoute.BLUETOOTH),
                connectedAtEpochMs = System.currentTimeMillis() - 65_000L,
            )
        )

        compose.setContent {
            KoderaTheme {
                SignedInScreen(
                    member = MemberState.Loaded("Member Profile", "Kodera"),
                    workspace = workspace,
                    onRetry = {},
                    onCheckAgain = {},
                    onWorkspaceRetry = {},
                    onSignOut = {},
                    voiceCall = voiceCall,
                    onToggleVoiceMute = {
                        muteToggles++
                        voiceCall = voiceCall.copy(isMuted = !voiceCall.isMuted)
                    },
                    onSelectVoiceAudioRoute = { route ->
                        selectedRoute = route
                        voiceCall = voiceCall.copy(audioRoute = route)
                    },
                    onLeaveVoiceChannel = {
                        leaveCalls++
                        voiceCall = VoiceCallSnapshot()
                    },
                )
            }
        }

        // Persistent VoiceCallBar is displayed on Channels tab
        compose.onNodeWithTag("voice-call-bar").assertIsDisplayed()
        compose.onNodeWithText("Bob · ${text(R.string.voice_call_speaking)}").assertIsDisplayed()

        // Switch to Profile tab: VoiceCallBar persists above WorkspaceNavigationBar
        val tab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        compose.onNode(hasText(text(R.string.workspace_tab_profile)) and tab).performClick()
        compose.onNodeWithTag("voice-call-bar").assertIsDisplayed()

        // Mute button in bar toggles mute
        compose.onNodeWithTag("voice-bar-mute").performClick()
        compose.runOnIdle { assertEquals(1, muteToggles) }

        // Tap bar to expand VoiceCallSheet showing participants and route picker
        compose.onNodeWithText("Office Hours").performClick()
        compose.onNodeWithTag("voice-call-sheet").assertIsDisplayed()
        compose.onNodeWithText("Alice").assertIsDisplayed()
        compose.onNodeWithText("Bob").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.voice_call_route_bluetooth)).performClick()
        compose.runOnIdle { assertEquals(VoiceAudioRoute.BLUETOOTH, selectedRoute) }

        // Leave call from VoiceCallSheet dismisses sheet and hides VoiceCallBar
        compose.onNodeWithText(text(R.string.voice_call_leave)).performClick()
        compose.runOnIdle { assertEquals(1, leaveCalls) }
        compose.onNodeWithTag("voice-call-bar").assertDoesNotExist()
    }

    @Test
    fun videoStageRendersGridSpotlightCameraControlsAndUnmirroredPipOverlay() {
        val localCam = VoiceVideoFeed("k-local", "@alice:team.kodera.io", VoiceVideoSource.CAMERA, isLocal = true, isMirrored = true)
        val remoteCam = VoiceVideoFeed("k-bob", "@bob:team.kodera.io", VoiceVideoSource.CAMERA, isLocal = false, isMirrored = false)
        val remoteScreen = VoiceVideoFeed("k-screen", "@bob:team.kodera.io", VoiceVideoSource.SCREEN_SHARE, isLocal = false, isMirrored = false)

        var cameraToggles = 0
        var flipCalls = 0
        var pinnedKey: String? = null
        val renderedMirroredStates = mutableMapOf<String, Boolean>()
        var showPip by mutableStateOf(false)
        var snapshot by mutableStateOf(
            VoiceCallSnapshot(
                phase = VoiceSessionPhase.CONNECTED,
                target = VoiceCallTarget("org-1", "ch-1", "Design Sync", "!room:team.kodera.io"),
                participants = listOf(
                    VoiceParticipant("@alice:team.kodera.io", "Alice", isLocal = true),
                    VoiceParticipant("@bob:team.kodera.io", "Bob", isLocal = false, isSpeaking = true),
                ),
                activeSpeakers = setOf("@bob:team.kodera.io"),
                videos = listOf(remoteScreen, remoteCam, localCam),
                cameraState = VoiceCameraState.ON,
                cameraFacing = VoiceCameraFacing.FRONT,
                videoProblem = VoiceVideoProblem.CAMERA_DENIED,
            )
        )

        compose.setContent {
            KoderaTheme {
                val renderer: VoiceVideoSurfaceRenderer = { feed, mirrored, modifier ->
                    renderedMirroredStates["${feed.key}:$showPip"] = mirrored
                    Box(modifier = modifier.testTag("surface-${feed.key}-${if (showPip) "pip" else "stage"}"))
                }
                if (showPip) {
                    VoiceCallPipOverlay(snapshot = snapshot, videoSurface = renderer)
                } else {
                    VoiceCallSheet(
                        snapshot = snapshot,
                        onToggleMute = {},
                        onSelectAudioRoute = {},
                        onLeave = {},
                        onDismiss = {},
                        onToggleCamera = { cameraToggles++ },
                        onFlipCamera = { flipCalls++ },
                        onPinVideo = { key ->
                            pinnedKey = key
                            snapshot = snapshot.copy(pinnedVideoKey = key)
                        },
                        videoSurface = renderer,
                    )
                }
            }
        }

        // Video stage shows shared screen in spotlight automatically, plus video problem banner & camera controls
        // In spotlight mode, spotlight AND thumbnail strip are both un-mirrored (P2-8: mirroring is grid-only!).
        compose.onNodeWithTag("video-stage").assertIsDisplayed()
        compose.onNodeWithTag("video-spotlight-k-screen").assertIsDisplayed()
        compose.onNodeWithTag("voice-video-problem-banner").assertIsDisplayed()
        compose.onNodeWithTag("voice-sheet-camera-toggle").performClick()
        compose.onNodeWithTag("voice-sheet-camera-flip").performClick()
        compose.runOnIdle {
            assertEquals(1, cameraToggles)
            assertEquals(1, flipCalls)
            assertEquals(false, renderedMirroredStates["k-local:false"])
            assertEquals(false, renderedMirroredStates["k-screen:false"])
        }

        // Remove shared screen -> enters grid mode where local front camera IS mirrored (P2-8)
        snapshot = snapshot.copy(videos = listOf(remoteCam, localCam), pinnedVideoKey = null)
        compose.runOnIdle {
            assertEquals(true, renderedMirroredStates["k-local:false"])
            assertEquals(false, renderedMirroredStates["k-bob:false"])
        }

        // Pin local camera into spotlight: spotlight MUST be un-mirrored (P2-03)
        compose.onNodeWithTag("video-tile-k-local").performClick()
        compose.onNodeWithTag("video-spotlight-k-local").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("k-local", pinnedKey)
            assertEquals(false, renderedMirroredStates["k-local:false"])
        }

        // Tap remote camera tile to pin it into spotlight
        compose.onNodeWithTag("video-tile-k-bob").performClick()
        compose.runOnIdle { assertEquals("k-bob", pinnedKey) }
        compose.onNodeWithTag("video-spotlight-k-bob").assertIsDisplayed()

        // Listen-only hides camera toggle & flip buttons
        snapshot = snapshot.copy(isListenOnly = true, cameraState = VoiceCameraState.OFF)
        compose.onNodeWithTag("voice-sheet-camera-toggle").assertDoesNotExist()
        compose.onNodeWithTag("voice-sheet-camera-flip").assertDoesNotExist()

        // PiP overlay renders un-mirrored remote video cleanly
        showPip = true
        compose.onNodeWithTag("voice-call-pip-overlay").assertIsDisplayed()
        compose.onNodeWithTag("surface-k-bob-pip").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(false, renderedMirroredStates["k-bob:true"])
        }

        // P2-04 & P2-09: When only local camera exists, PiP NEVER falls back to local self-preview
        // and shows neutral copy (NEVER leaking workspace channel name "Design Sync"!)
        snapshot = snapshot.copy(videos = listOf(localCam), pinnedVideoKey = "k-local")
        compose.onNodeWithTag("voice-pip-audio-placeholder").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.voice_pip_audio_only)).assertIsDisplayed()
        compose.onNodeWithText("Design Sync").assertDoesNotExist()
        compose.onNodeWithTag("surface-k-local-pip").assertDoesNotExist()

        // P2-04: When call ends while in PiP, renders neutral call-ended placeholder
        snapshot = VoiceCallSnapshot(phase = VoiceSessionPhase.ENDED)
        compose.onNodeWithTag("voice-pip-ended-placeholder").assertIsDisplayed()
    }

    @Test
    fun keyedVideoSurfaceHostDetachesAndReleasesOnSameSidTrackReplacementAndPiPMirrorToggle() {
        var createCount = 0
        var updateCount = 0
        var releaseCount = 0
        val attachedTokens = mutableListOf<String>()
        val releasedTokens = mutableListOf<String>()
        val observedMirrors = mutableListOf<Boolean>()

        val adapter = object : VideoRendererLifecycleAdapter<View, String> {
            override fun createAndAttach(context: Context, binding: String, mirrored: Boolean, fitInside: Boolean): View {
                createCount++
                attachedTokens += binding
                observedMirrors += mirrored
                return View(context)
            }

            override fun update(view: View, mirrored: Boolean, fitInside: Boolean) {
                updateCount++
                observedMirrors += mirrored
            }

            override fun detachAndRelease(view: View, binding: String) {
                releaseCount++
                releasedTokens += binding
            }
        }

        var visible by mutableStateOf(true)
        var connId by mutableLongStateOf(1L)
        var bindingId by mutableLongStateOf(101L)
        var bindingLabel by mutableStateOf("track-v1")
        var mirrored by mutableStateOf(true)

        compose.setContent {
            if (visible) {
                KeyedVideoSurfaceHost(
                    connectionId = connId,
                    bindingId = bindingId,
                    binding = bindingLabel,
                    mirrored = mirrored,
                    fitInside = false,
                    adapter = adapter,
                )
            }
        }

        compose.runOnIdle {
            assertEquals(1, createCount)
            assertEquals(0, releaseCount)
            assertEquals(listOf("track-v1"), attachedTokens)
        }

        // Mirror toggle (grid -> spotlight / PiP) updates in place without EGL recreate
        mirrored = false
        compose.runOnIdle {
            assertEquals(1, createCount)
            assertEquals(0, releaseCount)
            assertEquals(false, observedMirrors.last())
        }

        // Same-SID track replacement (monotonic bindingId changes) cleanly releases old track and attaches new track
        bindingId = 202L
        bindingLabel = "track-v2"
        compose.runOnIdle {
            assertEquals(2, createCount)
            assertEquals(1, releaseCount)
            assertEquals(listOf("track-v1"), releasedTokens)
            assertEquals(listOf("track-v1", "track-v2"), attachedTokens)
        }

        // Teardown releases final renderer (0 leaks)
        visible = false
        compose.runOnIdle {
            assertEquals(2, releaseCount)
            assertEquals(listOf("track-v1", "track-v2"), releasedTokens)
        }
    }
}
