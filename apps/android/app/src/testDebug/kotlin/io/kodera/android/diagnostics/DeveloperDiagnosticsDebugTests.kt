package io.kodera.android.diagnostics

import io.kodera.android.session.ProfileSection
import io.kodera.android.session.profileSections
import org.junit.Assert.*
import org.junit.Test

class DeveloperDiagnosticsDebugTests {
    @Test fun diagnosticsRowFollowsSignOut() {
        assertTrue(DeveloperDiagnostics.available)
        assertEquals(listOf(ProfileSection.TITLE, ProfileSection.MEMBER, ProfileSection.PREFERENCES,
            ProfileSection.SIGN_OUT, ProfileSection.DIAGNOSTICS), profileSections())
    }

    @Test fun diagnosticsRendersTheSixEntriesInOrderWithoutInvitations() {
        assertEquals(listOf(DeveloperDiagnostics.Entry.VOICE, DeveloperDiagnostics.Entry.PASSKEY,
            DeveloperDiagnostics.Entry.DOCS, DeveloperDiagnostics.Entry.SOUND,
            DeveloperDiagnostics.Entry.POLL, DeveloperDiagnostics.Entry.PREFERENCES), DeveloperDiagnostics.entries)
    }
}
