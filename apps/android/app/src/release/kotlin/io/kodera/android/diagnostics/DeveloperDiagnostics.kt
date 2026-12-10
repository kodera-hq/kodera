package io.kodera.android.diagnostics

import androidx.compose.runtime.Composable
import io.kodera.android.client.ChannelPollSession
import io.kodera.android.client.DocsWorkspaceSession
import io.kodera.android.client.SoundPreferencesSession
import io.kodera.android.client.VoiceCallDockSession
import io.kodera.android.client.WorkspacePreferencesSession
import io.kodera.android.session.PasskeySessionCoordinator
import io.kodera.android.session.TelecomPushCoordinator
import io.kodera.android.session.WorkspaceViewState

/** Release has neither an entry point nor diagnostic content. */
internal object DeveloperDiagnostics {
    const val available = false

    @Composable
    fun Row(onOpen: () -> Unit) = Unit

    @Composable
    fun Screen(
        workspace: WorkspaceViewState,
        voiceCallSession: VoiceCallDockSession?,
        docsSession: DocsWorkspaceSession?,
        soundPreferencesSession: SoundPreferencesSession?,
        pollSession: ChannelPollSession?,
        workspacePreferencesSession: WorkspacePreferencesSession?,
        telecomCoordinator: TelecomPushCoordinator?,
        passkeyCoordinator: PasskeySessionCoordinator?,
        onBack: () -> Unit,
    ) = Unit
}
