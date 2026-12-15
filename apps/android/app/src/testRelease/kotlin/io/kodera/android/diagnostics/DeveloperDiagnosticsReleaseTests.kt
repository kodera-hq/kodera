package io.kodera.android.diagnostics

import io.kodera.android.session.ProfileSection
import io.kodera.android.session.profileSections
import org.junit.Assert.*
import org.junit.Test

class DeveloperDiagnosticsReleaseTests {
    @Test fun profileContainsOnlyTitleMemberPreferencesAndSignOut() {
        assertFalse(DeveloperDiagnostics.available)
        assertEquals(listOf(ProfileSection.TITLE, ProfileSection.MEMBER, ProfileSection.PREFERENCES,
            ProfileSection.SIGN_OUT), profileSections())
        assertFalse(ProfileSection.DIAGNOSTICS in profileSections())
    }

    @Test fun diagnosticSurfacesAreAbsentFromTheReleaseClasses() {
        for (name in listOf("VoiceCallDockCard", "PasskeyDeviceBindingCard", "DocsWorkspaceCard",
            "SoundPreferencesCard", "ChannelPollCard", "WorkspacePreferencesCard", "ChannelInviteSheet")) {
            assertThrows(ClassNotFoundException::class.java) {
                Class.forName("io.kodera.android.diagnostics.${name}Kt")
            }
            assertThrows(ClassNotFoundException::class.java) {
                Class.forName("io.kodera.android.session.${name}Kt")
            }
        }
    }
}
