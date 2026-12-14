package io.kodera.android.diagnostics

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.kodera.android.client.ChannelPollSession
import io.kodera.android.client.DocsWorkspaceSession
import io.kodera.android.client.SoundPreferencesSession
import io.kodera.android.client.VoiceCallDockSession
import io.kodera.android.client.WorkspacePreferencesSession
import io.kodera.android.session.PasskeySessionCoordinator
import io.kodera.android.session.TelecomPushCoordinator
import io.kodera.android.session.WorkspaceViewState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import io.kodera.android.R
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.client.WorkspacePreferencesScope
import io.kodera.android.domain.ChannelKind
import io.kodera.android.ui.kit.KListGroup
import io.kodera.android.ui.kit.KSettingsRow
import io.kodera.android.ui.kit.KSettingsRowAccessory
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

internal object DeveloperDiagnostics {
    const val available = true

    enum class Entry { VOICE, PASSKEY, DOCS, SOUND, POLL, PREFERENCES }
    val entries: List<Entry> = Entry.entries.toList()

    @Composable
    fun Row(onOpen: () -> Unit) {
        OutlinedButton(onClick = onOpen, modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)) {
            Text(stringResource(R.string.diagnostics_open), style = NativeTypography.emphasis,
                color = LocalKoderaPalette.current.ink)
        }
    }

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
    ) {
        var showGallery by remember { mutableStateOf(false) }
        if (showGallery) {
            KitGalleryScreen(onBack = { showGallery = false })
            return
        }

        Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier.widthIn(max = KoderaTokens.Space.shellDocumentMinWidth).fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = KoderaTokens.Space.s6, vertical = KoderaTokens.Space.s8),
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s8),
            ) {
                OutlinedButton(onClick = onBack, modifier = Modifier.heightIn(min = KoderaTokens.Space.s12)) {
                    Text(stringResource(R.string.diagnostics_back), style = NativeTypography.emphasis)
                }
                Text(stringResource(R.string.diagnostics_title), style = NativeTypography.title,
                    modifier = Modifier.semantics { heading() })
                Text(stringResource(R.string.diagnostics_notice), style = NativeTypography.caption,
                    color = LocalKoderaPalette.current.ink2)
                KListGroup {
                    KSettingsRow(
                        title = galleryText("Interface preview", "Aperçu de l’interface"),
                        accessory = KSettingsRowAccessory.Chevron,
                        onClick = { showGallery = true },
                    )
                }
                for (entry in entries) when (entry) {
                    Entry.VOICE -> VoiceCallDockCard(
                        session = voiceCallSession?.takeIf { session ->
                            workspace is WorkspaceViewState.Loaded && session.scope.organisationId == workspace.snapshot.organisationId &&
                                (workspace.snapshot.categories.flatMap { it.channels } + workspace.snapshot.uncategorisedChannels).any {
                                    it.id == session.scope.channelId && it.kind == ChannelKind.AUDIO &&
                                        it.lifecycle == WorkspaceChannelLifecycle.ACTIVE
                                }
                        },
                        telecomCoordinator = telecomCoordinator,
                    )
                    Entry.PASSKEY -> PasskeyDeviceBindingCard(coordinator = passkeyCoordinator)
                    Entry.DOCS -> DocsWorkspaceCard(docsSession?.takeIf { session ->
                        workspace is WorkspaceViewState.Loaded && session.scope.organisationId == workspace.snapshot.organisationId &&
                            (workspace.snapshot.categories.flatMap { it.channels } + workspace.snapshot.uncategorisedChannels).any {
                                it.id == session.scope.channelId && it.kind == ChannelKind.TEXT &&
                                    it.lifecycle == WorkspaceChannelLifecycle.ACTIVE
                            }
                    })
                    Entry.SOUND -> SoundPreferencesCard(soundPreferencesSession?.takeIf {
                        workspace is WorkspaceViewState.Loaded && it.scope.organisationId == workspace.snapshot.organisationId
                    })
                    Entry.POLL -> ChannelPollCard(pollSession?.takeIf { session ->
                        workspace is WorkspaceViewState.Loaded && session.scope.organisationId == workspace.snapshot.organisationId &&
                            (workspace.snapshot.categories.flatMap { it.channels } + workspace.snapshot.uncategorisedChannels).any {
                                it.id == session.scope.channelId && it.kind == ChannelKind.TEXT &&
                                    it.lifecycle == WorkspaceChannelLifecycle.ACTIVE
                            }
                    })
                    Entry.PREFERENCES -> WorkspacePreferencesCard(workspacePreferencesSession?.takeIf { session ->
                        workspace is WorkspaceViewState.Loaded && session.scope.organisationId == workspace.snapshot.organisationId &&
                            (workspace.snapshot.categories.flatMap { it.channels } + workspace.snapshot.uncategorisedChannels).any {
                                it.id == session.scope.channelId && it.kind == ChannelKind.TEXT &&
                                    it.lifecycle == WorkspaceChannelLifecycle.ACTIVE
                            }
                    }, previewScope = (workspace as? WorkspaceViewState.Loaded)?.snapshot?.let { snapshot ->
                        (snapshot.categories.flatMap { it.channels } + snapshot.uncategorisedChannels).firstOrNull {
                            it.kind == ChannelKind.TEXT && it.lifecycle == WorkspaceChannelLifecycle.ACTIVE
                        }?.let { channel -> runCatching { WorkspacePreferencesScope(snapshot.organisationId, channel.id) }.getOrNull() }
                    })
                }
            }
        }
    }
}
