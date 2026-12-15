package io.kodera.android.session

import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ShellPresentationTests {
    @Test fun channelNamesAndConfidentialityNeverAddAudienceBadgesOrInvitationActions() {
        for (name in listOf("general", "strategy", "dev", "ops-oncall", "kodera-git-tracker",
            "partner-onboarding", "partner-feedback", "Core Kodera", "Design Partners", "Customer space")) {
            for (confidential in listOf(false, true)) {
                for (lifecycle in WorkspaceChannelLifecycle.entries) {
                    for (kind in ChannelKind.entries) {
                        val channel = WorkspaceChannel(
                            id = "22222222-2222-4222-8222-222222222222", kind = kind,
                            name = name, templateKey = null, topic = "Topic", lifecycle = lifecycle,
                            roomState = ChannelRoomState.READY, isConfidential = confidential,
                        )
                        assertEquals(ChannelRowPresentation(name, lifecycle == WorkspaceChannelLifecycle.ACTIVE),
                            channelRowPresentation(channel))
                    }
                }
            }
        }
    }

    @Test fun shippedShellCannotReachDiagnosticCardsOrOpenInvitations() {
        val main = File("src/main/kotlin")
        assertTrue(main.isDirectory)
        val surfaces = listOf("VoiceCallDockCard", "PasskeyDeviceBindingCard", "DocsWorkspaceCard",
            "SoundPreferencesCard", "ChannelPollCard", "WorkspacePreferencesCard", "ChannelInviteSheet")
        for (file in main.walkTopDown().filter { it.extension == "kt" }) {
            for (surface in surfaces) {
                assertFalse("${file.path} reaches $surface", Regex("\\b$surface\\b").containsMatchIn(file.readText()))
            }
        }
        val shell = File(main, "io/kodera/android/session/SignedInScreen.kt").readText()
        val channels = File(main, "io/kodera/android/ui/screens/ChannelListScreen.kt").readText()
        for (source in listOf(shell, channels)) {
            assertFalse(source.contains("R.string.invite_"))
            assertFalse(source.contains("R.string.community_"))
        }
        assertFalse(channels.contains("CielBadgePill"))
        assertFalse(channels.contains("OutlinedButton"))
        assertFalse(shell.contains("BuildConfig.DEBUG"))
        // The retained debug sheet has no caller, including from diagnostics.
        val debug = File("src/debug/kotlin")
        val calls = (main.walkTopDown() + debug.walkTopDown()).filter { it.extension == "kt" }
            .flatMap { Regex("\\bChannelInviteSheet\\s*\\(").findAll(it.readText()) }.count()
        assertEquals(1, calls) // Its declaration only.
    }
}
