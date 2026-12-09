package io.kodera.android.entry

import io.kodera.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EntryPresentationTests {
    @Test fun collapsingDuringManualOrDevelopmentSignInKeepsItsControlsUntilReturn() {
        for (start in listOf(EntryStart.MANUAL, EntryStart.DEVELOPMENT)) {
            assertTrue(otherWorkspaceContentVisible(expanded = false, busy = true, start = start))
            // The requested collapse takes effect once the attempt ends.
            assertFalse(otherWorkspaceContentVisible(expanded = false, busy = false, start = start))
        }
    }

    @Test fun communitySignInDoesNotOpenTheManualDisclosure() {
        for (start in listOf(EntryStart.COMMUNITY, EntryStart.CREATE)) {
            assertFalse(otherWorkspaceContentVisible(expanded = false, busy = true, start = start))
            assertTrue(otherWorkspaceContentVisible(expanded = true, busy = true, start = start))
        }
    }

    @Test fun clearedDiscoveryMetadataCannotHideARunningManualSignIn() {
        assertTrue(manualSignInButtonVisible(null, signingIn = true, start = EntryStart.MANUAL))
        assertFalse(manualSignInButtonVisible(null, signingIn = false, start = EntryStart.MANUAL))
        assertFalse(manualSignInButtonVisible(null, signingIn = true, start = EntryStart.COMMUNITY))
        assertTrue(manualSignInButtonVisible("selected", signingIn = false, start = EntryStart.MANUAL))
    }

    @Test fun failedWipeNoticeWinsOverACommunityLookupError() {
        val state = OrganisationEntryState(quickEntryError = R.string.discovery_offline)
        assertEquals(R.string.session_not_wiped, entryNoticeId(state,
            SignInPanel(configured = true, notice = R.string.session_not_wiped)))
    }

    @Test fun cancelledNoticeIsIndependentOfTheDisclosureAndStartingButton() {
        for (start in EntryStart.entries) {
            assertEquals(start == EntryStart.MANUAL || start == EntryStart.DEVELOPMENT,
                otherWorkspaceContentVisible(expanded = false, busy = true, start = start))
            // The one notice area has no disclosure or starting-button condition.
            assertEquals(R.string.signin_cancelled, entryNoticeId(OrganisationEntryState(),
                SignInPanel(configured = true, notice = R.string.signin_cancelled)))
        }
    }
}
