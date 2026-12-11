package io.kodera.android.session

import io.kodera.android.R
import io.kodera.android.client.*
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import org.junit.Assert.*
import org.junit.Test

internal val blockingMember = MemberState.Loaded("Member", "Workspace")
internal fun blockingWorkspace(setup: WorkspaceSetupState = WorkspaceSetupState.READY,
    state: WorkspaceState = WorkspaceState.INITIALISED) = WorkspaceViewState.Loaded(WorkspaceSnapshot(
    "11111111-1111-4111-8111-111111111111", state, WorkspaceSetup(setup, null), false,
    "22222222-2222-4222-8222-222222222222", emptyList(), listOf(WorkspaceChannel(
        "33333333-3333-4333-8333-333333333333", ChannelKind.TEXT, "General", null, "",
        WorkspaceChannelLifecycle.ACTIVE, ChannelRoomState.READY))))

internal fun blockingCases(): Map<String, BlockingViewState> = linkedMapOf(
    "initial" to BlockingViewState(),
    "loading" to BlockingViewState(R.string.shell_blocked_loading, spinner = true),
    "slow" to BlockingViewState(R.string.shell_blocked_loading, R.string.shell_blocked_slow, R.string.session_retry),
    "unavailable" to BlockingViewState(R.string.shell_blocked_unavailable_title,
        R.string.shell_blocked_unavailable_body, R.string.session_retry, terminal = true),
    "no-workspace" to BlockingViewState(R.string.shell_blocked_no_workspace_title,
        R.string.shell_blocked_no_workspace_body, R.string.session_check_again, terminal = true),
    "not-ready" to BlockingViewState(R.string.shell_blocked_not_ready_title,
        R.string.shell_blocked_not_ready_body, R.string.session_check_again, terminal = true),
    "failed" to BlockingViewState(R.string.shell_blocked_failed_title,
        R.string.shell_blocked_failed_body, R.string.session_check_again, terminal = true),
)

class BlockingStatePresentationTests {
    @Test fun loadingTimersCoverBothReadsAndExactBoundaries() {
        for ((member, workspace) in listOf(MemberState.Loading to WorkspaceViewState.Hidden,
            blockingMember to WorkspaceViewState.Loading)) {
            for (elapsed in listOf(0L, 399L)) {
                val state = blockingViewState(member, workspace, elapsed)
                assertNull(state.title); assertFalse(state.spinner); assertNull(state.action)
            }
            for (elapsed in listOf(400L, 4_999L)) {
                val state = blockingViewState(member, workspace, elapsed)
                assertEquals(R.string.shell_blocked_loading, state.title); assertTrue(state.spinner)
                assertFalse(state.terminal); assertNull(state.body)
            }
            val slow = blockingViewState(member, workspace, 5_000)
            assertEquals(R.string.shell_blocked_slow, slow.body)
            assertEquals(R.string.session_retry, slow.action); assertFalse(slow.terminal)
        }
    }

    @Test fun everyTerminalRowHasItsTitleBodyActionAndSignOut() {
        fun check(member: MemberState, workspace: WorkspaceViewState, expected: BlockingViewState) {
            assertEquals(expected, blockingViewState(member, workspace, 0))
            assertTrue(expected.terminal); assertNotNull(expected.body)
        }
        val cases = blockingCases()
        check(MemberState.CoreUnavailable, WorkspaceViewState.Hidden, cases.getValue("unavailable"))
        check(MemberState.NoOrganisationYet, WorkspaceViewState.Hidden, cases.getValue("no-workspace"))
        check(blockingMember, WorkspaceViewState.TargetUnavailable, cases.getValue("unavailable"))
        for (setup in listOf(WorkspaceSetupState.PENDING, WorkspaceSetupState.RUNNING))
            check(blockingMember, blockingWorkspace(setup), cases.getValue("not-ready"))
        check(blockingMember, blockingWorkspace(state = WorkspaceState.NOT_INITIALISED), cases.getValue("not-ready"))
        check(blockingMember, blockingWorkspace(WorkspaceSetupState.FAILED), cases.getValue("failed"))
        for (failure in listOf(WorkspaceFailure.Forbidden, WorkspaceFailure.NotFound))
            check(blockingMember, WorkspaceViewState.of(failure), cases.getValue("no-workspace"))
        for (failure in listOf(WorkspaceFailure.ProtocolViolation, WorkspaceFailure.ServiceUnavailable,
            WorkspaceFailure.IdentityUnavailable, WorkspaceFailure.Transport(TransportFailure.TIMEOUT)))
            check(blockingMember, WorkspaceViewState.of(failure), cases.getValue("unavailable"))
        cases.values.forEach { assertEquals(R.string.session_sign_out, it.signOut) }
        assertNotNull(shellPresentation(blockingMember, blockingWorkspace()))
        assertNull(shellPresentation(blockingMember, blockingWorkspace(WorkspaceSetupState.PENDING)))
    }
}
