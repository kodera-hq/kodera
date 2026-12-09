package io.kodera.android.session

/** Tab history belongs to the shell, so returning from proximity never ends nearby presence. */
internal data class WorkspaceNavigationState(
    val selectedTab: WorkspaceTab = WorkspaceTab.CHANNELS,
    val proximityOrigin: WorkspaceTab = WorkspaceTab.CHANNELS,
) {
    fun select(tab: WorkspaceTab): WorkspaceNavigationState = when {
        tab == selectedTab -> this
        tab == WorkspaceTab.PROXIMITY -> copy(selectedTab = tab, proximityOrigin = selectedTab)
        else -> copy(selectedTab = tab)
    }

    fun canGoBack(conversationOpen: Boolean): Boolean = conversationOpen || selectedTab != WorkspaceTab.CHANNELS

    fun back(conversationOpen: Boolean): WorkspaceNavigationState = when {
        conversationOpen -> WorkspaceNavigationState()
        selectedTab == WorkspaceTab.PROXIMITY -> copy(selectedTab = proximityOrigin)
        else -> WorkspaceNavigationState()
    }
}
