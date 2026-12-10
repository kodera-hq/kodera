package io.kodera.android.session

/** Tab history belongs to the shell, so returning from proximity never ends nearby presence. */
internal data class WorkspaceNavigationState(
    val selectedTab: WorkspaceTab = WorkspaceTab.CHANNELS,
    val proximityOrigin: WorkspaceTab = WorkspaceTab.CHANNELS,
    val diagnosticsOpen: Boolean = false,
) {
    fun select(tab: WorkspaceTab): WorkspaceNavigationState = when {
        tab == selectedTab -> this
        tab == WorkspaceTab.PROXIMITY -> copy(selectedTab = tab, proximityOrigin = selectedTab, diagnosticsOpen = false)
        else -> copy(selectedTab = tab, diagnosticsOpen = false)
    }

    fun openDiagnostics(): WorkspaceNavigationState = copy(selectedTab = WorkspaceTab.PROFILE, diagnosticsOpen = true)

    fun canGoBack(conversationOpen: Boolean): Boolean = conversationOpen || diagnosticsOpen || selectedTab != WorkspaceTab.CHANNELS

    fun back(conversationOpen: Boolean): WorkspaceNavigationState = when {
        conversationOpen -> this
        diagnosticsOpen -> copy(diagnosticsOpen = false)
        selectedTab == WorkspaceTab.PROXIMITY -> copy(selectedTab = proximityOrigin)
        else -> WorkspaceNavigationState()
    }
}
