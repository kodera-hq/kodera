package io.kodera.android.entry

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import io.kodera.android.R
import io.kodera.android.client.AnonymousDiscoveryState
import io.kodera.android.ui.kit.KIconButton
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

/** Local navigation only; cached workspaces are hints and never sign-in authority. */
@Composable
internal fun JoinWorkspaceScreen(
    state: OrganisationEntryState,
    signIn: SignInPanel,
    busyStart: EntryStart,
    onBack: () -> Unit,
    onSlugChanged: (String) -> Unit,
    onLookup: () -> Unit,
    onClear: () -> Unit,
    onCancel: () -> Unit,
    onSelect: (String) -> Unit,
    onSignIn: (String, String?, String?) -> Unit,
    onCancelSignIn: () -> Unit,
    onSelectRecent: (RecentWorkspace) -> Unit,
    onClearRecents: () -> Unit,
    signOutFinishing: Boolean = false,
    onSignOutRetry: () -> Unit = {},
) {
    val palette = LocalKoderaPalette.current
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val busy = state.quickEntryBusy || signIn.signingIn
    val locked = busy && (busyStart == EntryStart.MANUAL || busyStart == EntryStart.DEVELOPMENT)
    val enabled = state.configured && state.active && !busy && !state.isLoading
    val selected = (state.discovery as? AnonymousDiscoveryState.Selected)?.metadata
    val latestBusy by rememberUpdatedState(busy)
    val cancelLookup by rememberUpdatedState(onCancel)
    DisposableEffect(Unit) {
        onDispose { if (!latestBusy) cancelLookup() }
    }
    val leave = { keyboard?.hide(); focusManager.clearFocus(); onBack() }
    BackHandler(enabled = true) { if (busy) onCancelSignIn() else leave() }
    var requestedFocus by remember { mutableStateOf(false) }
    LaunchedEffect(enabled, selected) {
        if (!requestedFocus && enabled && selected == null) {
            withFrameNanos { }
            focus.requestFocus()
            requestedFocus = true
        }
    }
    val submit = {
        if (enabled && state.organisationSlug.isNotBlank()) {
            keyboard?.hide(); focusManager.clearFocus(); onLookup()
        }
    }
    Surface(modifier = Modifier.fillMaxSize(), color = palette.page, contentColor = palette.ink) {
        Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding(),
            contentAlignment = Alignment.TopCenter) {
            Column(modifier = Modifier.widthIn(max = KoderaTokens.Space.shellDocumentMinWidth).fillMaxWidth()
                .padding(horizontal = KoderaTokens.Space.s6, vertical = KoderaTokens.Space.s4),
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4)) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                    if (!locked) KIconButton(KIconName.Back, stringResource(R.string.conversation_back), leave, enabled = !busy)
                    Text(stringResource(R.string.welcome_other_workspace), style = NativeTypography.heading,
                        modifier = Modifier.weight(1f).semantics { heading() })
                }
                Column(modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s5)) {
                    if (signOutFinishing) io.kodera.android.session.SignOutFinishingBanner(onSignOutRetry)
                    Text(stringResource(R.string.welcome_other_workspace_hint), style = NativeTypography.body, color = palette.ink2)
                    ManualDiscovery(state, stringResource(discoveryMessageId(state.discovery)), focus,
                        expansionSettled = true, submit = submit, onSlugChanged = onSlugChanged,
                        onClear = onClear, onCancel = onCancel, enabled = enabled)
                    when (val discovery = state.discovery) {
                        is AnonymousDiscoveryState.Choosing -> discovery.choices.forEach { organisation ->
                            key(organisation.organisationId) {
                                OutlinedButton(onClick = {
                                    keyboard?.hide(); focusManager.clearFocus(); onSelect(organisation.organisationId)
                                }, enabled = state.active && enabled, colors = entryOutlinedButtonColors(),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)) {
                                    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                                        Text(organisation.displayName, style = NativeTypography.emphasis)
                                        Text(organisation.organisationSlug, style = NativeTypography.monoCaption)
                                    }
                                }
                            }
                        }
                        is AnonymousDiscoveryState.Selected -> Surface(color = palette.sunken, shape = RoundedCornerShape(KoderaTokens.Radius.md)) {
                            Column(modifier = Modifier.fillMaxWidth().padding(KoderaTokens.Space.s4),
                                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                                Text(discovery.metadata.displayName, style = NativeTypography.heading)
                                Text(discovery.metadata.organisationSlug, style = NativeTypography.monoCaption, color = palette.ink2)
                            }
                        }
                        else -> Unit
                    }
                    SignInSection(signIn.copy(canSignIn = signIn.canSignIn && !state.isLoading), selected?.issuer, busyStart, busy, onCancelSignIn,
                        onSignIn = { issuer, orgId, orgSlug ->
                            onCancel(); keyboard?.hide(); focusManager.clearFocus(); onSignIn(issuer, orgId, orgSlug)
                        }, selectedOrganisationId = selected?.organisationId, selectedOrganisationSlug = selected?.organisationSlug)
                    EntryNotice(state.copy(quickEntryError = null), signIn)
                    if (state.recentWorkspaces.isNotEmpty() && !busy) {
                        Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                            Text(stringResource(R.string.welcome_recent_workspaces), style = NativeTypography.heading,
                                modifier = Modifier.semantics { heading() })
                            TextButton(onClick = onClearRecents, colors = entryOutlinedButtonColors(),
                                modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)) {
                                Text(stringResource(R.string.welcome_recent_clear), style = NativeTypography.body,
                                    textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                            }
                            state.recentWorkspaces.forEach { recent -> key(recent.slug) {
                                OutlinedButton(onClick = {
                                    keyboard?.hide(); focusManager.clearFocus(); onSelectRecent(recent)
                                }, enabled = enabled && state.active, colors = entryOutlinedButtonColors(),
                                    border = BorderStroke(Dp.Hairline, palette.borderStrong),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)) {
                                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3)) {
                                        Surface(color = palette.sunken, contentColor = palette.ink,
                                            shape = RoundedCornerShape(KoderaTokens.Radius.md)) {
                                            Box(modifier = Modifier.size(KoderaTokens.Space.s12 * LocalDensity.current.fontScale.coerceAtLeast(1f)),
                                                contentAlignment = Alignment.Center) {
                                                Text(recent.displayName.substring(0, recent.displayName.offsetByCodePoints(0, 1)),
                                                    style = NativeTypography.emphasis)
                                            }
                                        }
                                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1)) {
                                            Text(recent.displayName, style = NativeTypography.emphasis, color = palette.ink)
                                            Text(recent.slug, style = NativeTypography.monoCaption, color = palette.ink2)
                                        }
                                    }
                                }
                            } }
                        }
                    }
                }
            }
        }
    }
}
