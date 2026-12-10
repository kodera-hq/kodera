package io.kodera.android.session

import org.junit.Assert.*
import org.junit.Test

class WorkspaceNavigationStateTests {
    @Test fun backFromAChannelConversationReturnsToChannelsBeforeLeavingTheShell() {
        val state = WorkspaceNavigationState()
        assertTrue(state.canGoBack(conversationOpen = true))
        val returned = state.back(conversationOpen = true)
        assertEquals(WorkspaceTab.CHANNELS, returned.selectedTab)
        assertFalse(returned.canGoBack(conversationOpen = false))
    }

    @Test fun backFromANearbyThreadOrCallPreservesProximityAndItsOrigin() {
        for (origin in listOf(WorkspaceTab.CHANNELS, WorkspaceTab.PROFILE)) {
            val state = WorkspaceNavigationState().select(origin).select(WorkspaceTab.PROXIMITY)
            val returned = state.back(conversationOpen = true)
            assertEquals(state, returned)
            assertEquals(WorkspaceTab.PROXIMITY, returned.selectedTab)
            assertTrue(returned.canGoBack(conversationOpen = false))
            assertEquals(origin, returned.back(conversationOpen = false).selectedTab)
        }
    }

    @Test fun backFromProximityReturnsToItsPreviousTab() {
        for (origin in listOf(WorkspaceTab.CHANNELS, WorkspaceTab.PROFILE)) {
            val state = WorkspaceNavigationState().select(origin).select(WorkspaceTab.PROXIMITY)
            assertTrue(state.canGoBack(conversationOpen = false))
            assertEquals(origin, state.back(conversationOpen = false).selectedTab)
        }
    }

    @Test fun selectingProximityAgainDoesNotReplaceItsReturnDestination() {
        val state = WorkspaceNavigationState().select(WorkspaceTab.PROFILE).select(WorkspaceTab.PROXIMITY)
        assertEquals(WorkspaceTab.PROFILE, state.select(WorkspaceTab.PROXIMITY).back(false).selectedTab)
    }

    @Test fun aLaterProximityVisitUsesItsLatestOrigin() {
        val state = WorkspaceNavigationState().select(WorkspaceTab.PROFILE).select(WorkspaceTab.PROXIMITY)
            .select(WorkspaceTab.CHANNELS).select(WorkspaceTab.PROXIMITY)
        assertEquals(WorkspaceTab.CHANNELS, state.back(false).selectedTab)
    }

    @Test fun rootAllowsSystemBackAndProfileReturnsToChannels() {
        assertFalse(WorkspaceNavigationState().canGoBack(false))
        val profile = WorkspaceNavigationState().select(WorkspaceTab.PROFILE)
        assertTrue(profile.canGoBack(false))
        assertEquals(WorkspaceTab.CHANNELS, profile.back(false).selectedTab)
    }

    @Test fun diagnosticsBackReturnsToProfileThenChannels() {
        val opened = WorkspaceNavigationState().select(WorkspaceTab.PROFILE).openDiagnostics()
        assertTrue(opened.diagnosticsOpen)
        assertTrue(opened.canGoBack(conversationOpen = false))
        val profile = opened.back(conversationOpen = false)
        assertFalse(profile.diagnosticsOpen)
        assertEquals(WorkspaceTab.PROFILE, profile.selectedTab)
        assertTrue(profile.canGoBack(conversationOpen = false))
        val channels = profile.back(conversationOpen = false)
        assertEquals(WorkspaceTab.CHANNELS, channels.selectedTab)
        assertFalse(channels.canGoBack(conversationOpen = false))
    }

    @Test fun diagnosticsFromMemberFallbackAlsoReturnsToProfile() {
        val opened = WorkspaceNavigationState().openDiagnostics()
        assertEquals(WorkspaceTab.PROFILE, opened.back(false).selectedTab)
        assertFalse(opened.back(false).diagnosticsOpen)
    }

    @Test fun conversationBackPrecedesDiagnosticsBack() {
        val opened = WorkspaceNavigationState().openDiagnostics()
        assertEquals(opened, opened.back(conversationOpen = true))
    }
}
