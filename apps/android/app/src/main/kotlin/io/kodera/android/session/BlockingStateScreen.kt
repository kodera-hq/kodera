package io.kodera.android.session

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import io.kodera.android.R
import io.kodera.android.client.WorkspaceSetupState
import io.kodera.android.client.WorkspaceState
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KMarkTile
import io.kodera.android.ui.kit.KMarkTileSize
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens
import kotlinx.coroutines.delay

internal data class BlockingViewState(
    val title: Int? = null,
    val body: Int? = null,
    val action: Int? = null,
    val spinner: Boolean = false,
    val terminal: Boolean = false,
    val signOut: Int = R.string.session_sign_out,
)

/** Pure initial-workspace presentation. Elapsed time spans the whole member → workspace chain. */
internal fun blockingViewState(member: MemberState, workspace: WorkspaceViewState, elapsedMillis: Long): BlockingViewState {
    fun unavailable() = BlockingViewState(R.string.shell_blocked_unavailable_title,
        R.string.shell_blocked_unavailable_body, R.string.session_retry, terminal = true)
    fun noWorkspace() = BlockingViewState(R.string.shell_blocked_no_workspace_title,
        R.string.shell_blocked_no_workspace_body, R.string.session_check_again, terminal = true)
    fun loading() = when {
        elapsedMillis < 400 -> BlockingViewState()
        elapsedMillis < 5_000 -> BlockingViewState(R.string.shell_blocked_loading, spinner = true)
        else -> BlockingViewState(R.string.shell_blocked_loading, R.string.shell_blocked_slow, R.string.session_retry)
    }
    return when (member) {
        MemberState.Loading -> loading()
        MemberState.CoreUnavailable -> unavailable()
        MemberState.NoOrganisationYet -> noWorkspace()
        is MemberState.Loaded -> when (workspace) {
            WorkspaceViewState.Hidden, WorkspaceViewState.Loading, is WorkspaceViewState.Rereading -> loading()
            WorkspaceViewState.TargetUnavailable -> unavailable()
            is WorkspaceViewState.Unavailable -> if (workspace.message == R.string.workspace_unavailable) noWorkspace() else unavailable()
            is WorkspaceViewState.Loaded -> when {
                workspace.snapshot.setup.state == WorkspaceSetupState.FAILED -> BlockingViewState(
                    R.string.shell_blocked_failed_title, R.string.shell_blocked_failed_body, R.string.session_check_again, terminal = true)
                workspace.snapshot.state == WorkspaceState.NOT_INITIALISED ||
                    workspace.snapshot.setup.state in listOf(WorkspaceSetupState.PENDING, WorkspaceSetupState.RUNNING) -> BlockingViewState(
                    R.string.shell_blocked_not_ready_title, R.string.shell_blocked_not_ready_body, R.string.session_check_again, terminal = true)
                else -> BlockingViewState()
            }
        }
    }
}

@Composable
internal fun BlockingStateScreen(member: MemberState, workspace: WorkspaceViewState,
    onRetry: () -> Unit, onCheckAgain: () -> Unit, onSignOut: () -> Unit, readAttemptId: Long = 0L) {
    val loading = member == MemberState.Loading || (member is MemberState.Loaded &&
        (workspace == WorkspaceViewState.Hidden || workspace == WorkspaceViewState.Loading))
    var elapsed by remember(loading, readAttemptId) { mutableLongStateOf(0L) }
    LaunchedEffect(loading, readAttemptId) {
        elapsed = 0
        if (loading) {
            delay(400L)
            elapsed = 400L
            delay(4_600L)
            elapsed = 5_000L
        }
    }
    BlockingStateContent(blockingViewState(member, workspace, elapsed), onRetry, onCheckAgain, onSignOut)
}

@Composable
internal fun BlockingStateContent(state: BlockingViewState, onRetry: () -> Unit = {},
    onCheckAgain: () -> Unit = {}, onSignOut: () -> Unit = {}) {
    val palette = LocalKoderaPalette.current
    val titleFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    // Terminal focus announces the title; only loading uses a live region, avoiding two announcements.
    LaunchedEffect(state.title, state.terminal) {
        if (state.terminal && state.title != null) titleFocus.requestFocus()
        else focusManager.clearFocus(force = true)
    }
    Surface(Modifier.fillMaxSize(), color = palette.page, contentColor = palette.ink) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(KoderaTokens.Space.s6), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4)) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4)) {
                KMarkTile(modifier = Modifier.testTag("blocking-mark"), size = KMarkTileSize.Lg)
                state.title?.let { title ->
                    Text(stringResource(title), style = NativeTypography.mobile.title,
                        modifier = Modifier.focusRequester(titleFocus).focusable(enabled = state.terminal).semantics {
                            heading()
                            if (!state.terminal) liveRegion = LiveRegionMode.Polite
                        })
                }
                state.body?.let { body ->
                    Text(
                        text = stringResource(body),
                        style = NativeTypography.mobile.body,
                        color = palette.ink2,
                        modifier = Modifier.semantics { if (!state.terminal) liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (state.spinner) CircularProgressIndicator(Modifier.size(KoderaTokens.Space.s6).clearAndSetSemantics {}, color = palette.accentInk)
                state.action?.let { action ->
                    KButton(
                        label = stringResource(action),
                        onClick = if (action == R.string.session_check_again) onCheckAgain else onRetry,
                        variant = KButtonVariant.Primary,
                        fullWidth = true,
                    )
                }
            }
            // Fixed footer: even the longest body at large text cannot push sign-out offscreen.
            SignOutBlock(onSignOut)
        }
    }
}
