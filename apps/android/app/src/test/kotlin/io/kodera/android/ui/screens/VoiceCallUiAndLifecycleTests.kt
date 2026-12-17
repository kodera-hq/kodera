package io.kodera.android.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kodera.android.R
import io.kodera.android.client.VoiceAudioRoute
import io.kodera.android.client.VoiceCallSnapshot
import io.kodera.android.client.VoiceCallTarget
import io.kodera.android.client.VoiceParticipant
import io.kodera.android.client.VoiceSessionPhase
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
}
