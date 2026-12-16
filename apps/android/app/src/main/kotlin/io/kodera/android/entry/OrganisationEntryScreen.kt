package io.kodera.android.entry

import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import io.kodera.android.R
import io.kodera.android.client.AnonymousDiscoveryState
import io.kodera.android.client.AuthPrompt
import io.kodera.android.client.DiscoveryPresentation
import io.kodera.android.client.TransportFailure
import io.kodera.android.ui.kit.KIconButton
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.theme.KoderaMotion
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

/**
 * Anonymous entry: one tap into Kodera Community, or a pushed screen to find another workspace.
 */
@Composable
fun OrganisationEntryScreen(
    state: OrganisationEntryState,
    onSlugChanged: (String) -> Unit,
    onLookup: () -> Unit,
    onClear: () -> Unit,
    onCancel: () -> Unit,
    onSelect: (String) -> Unit,
    signIn: SignInPanel = SignInPanel(),
    signOutFinishing: Boolean = false,
    onSignOutRetry: () -> Unit = {},
    onSignIn: (issuer: String, organisationId: String?, organisationSlug: String?) -> Unit = { _, _, _ -> },
    onCancelSignIn: () -> Unit = {},
    /** One tap into Community: `null` signs in, [AuthPrompt.CREATE] opens account creation. */
    onCommunityAccess: (AuthPrompt?) -> Unit = {},
    onSelectRecent: (RecentWorkspace) -> Unit = {},
    onClearRecents: () -> Unit = {},
    joinPrefillEvent: Int = 0,
) {
    val palette = LocalKoderaPalette.current
    val animate = rememberEntryShouldAnimate()
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val busy = state.quickEntryBusy || signIn.signingIn
    var start by rememberSaveable { mutableStateOf(EntryStart.COMMUNITY) }
    val busyStart = if (state.quickEntryBusy) {
        if (state.quickEntryPrompt == AuthPrompt.CREATE) EntryStart.CREATE else EntryStart.COMMUNITY
    } else start
    var joinWorkspaceOpen by rememberSaveable { mutableStateOf(state.organisationSlug.isNotEmpty()) }
    var previousSlug by remember { mutableStateOf(state.organisationSlug) }
    var previousJoinPrefillEvent by rememberSaveable { mutableStateOf(joinPrefillEvent) }
    LaunchedEffect(joinPrefillEvent) {
        if (joinPrefillEvent > 0 && joinPrefillEvent != previousJoinPrefillEvent) joinWorkspaceOpen = true
        previousJoinPrefillEvent = joinPrefillEvent
    }
    LaunchedEffect(state.organisationSlug) {
        if (state.organisationSlug != previousSlug && state.organisationSlug.isNotEmpty()) joinWorkspaceOpen = true
        previousSlug = state.organisationSlug
    }
    val workspaceAttempt = busyStart == EntryStart.MANUAL || busyStart == EntryStart.DEVELOPMENT
    if (otherWorkspaceContentVisible(joinWorkspaceOpen, busy, busyStart) && (!busy || workspaceAttempt)) {
        JoinWorkspaceScreen(
            state = state, signIn = signIn, busyStart = busyStart,
            onBack = { joinWorkspaceOpen = false }, onSlugChanged = onSlugChanged,
            onLookup = onLookup, onClear = onClear, onCancel = onCancel, onSelect = onSelect,
            onSignIn = { issuer, orgId, orgSlug ->
                start = if (orgId != null) EntryStart.MANUAL else EntryStart.DEVELOPMENT
                onSignIn(issuer, orgId, orgSlug)
            },
            onCancelSignIn = onCancelSignIn, onSelectRecent = onSelectRecent, onClearRecents = onClearRecents,
            signOutFinishing = signOutFinishing, onSignOutRetry = onSignOutRetry,
        )
        return
    }
    BackHandler(enabled = busy) { onCancelSignIn() }
    Surface(modifier = Modifier.fillMaxSize(), color = palette.page, contentColor = palette.ink) {
        Box(
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier.widthIn(max = KoderaTokens.Space.shellDocumentMinWidth)
                    .fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = KoderaTokens.Space.s6, vertical = KoderaTokens.Space.s8),
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s8),
            ) {
                if (signOutFinishing) io.kodera.android.session.SignOutFinishingBanner(onSignOutRetry)
                EntryHero(animate)
                CommunityCard(state = state, signIn = signIn, busyStart = busyStart, onCommunityAccess = { prompt ->
                    start = if (prompt == AuthPrompt.CREATE) EntryStart.CREATE else EntryStart.COMMUNITY
                    keyboard?.hide(); focusManager.clearFocus(); onCommunityAccess(prompt)
                }, onCancelSignIn = onCancelSignIn, onOtherWorkspace = { joinWorkspaceOpen = true })
            }
        }
    }
}

/** Monogram tile, wordmark and welcome copy; the tile settles in once, and never moves under reduced motion. */
@Composable
private fun EntryHero(animate: Boolean) {
    val palette = LocalKoderaPalette.current
    var appeared by remember { mutableStateOf(!animate) }
    LaunchedEffect(Unit) { appeared = true }
    val progress by animateFloatAsState(
        targetValue = if (appeared) 1f else 0f,
        animationSpec = if (animate) KoderaMotion.gentleSpring<Float>() else snap<Float>(),
        label = "entryHeroEntrance",
    )
    Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4)) {
        KoderaMonogramTile(
            // The s16 step (64 dp), composed from generated spacing tokens.
            tileSize = KoderaTokens.Space.s12 + KoderaTokens.Space.s4,
            modifier = Modifier.graphicsLayer {
                alpha = progress
                val scale = 0.92f + 0.08f * progress
                scaleX = scale; scaleY = scale
            },
        )
        Text(stringResource(R.string.brand_name), style = NativeTypography.wordmark, color = palette.ink,
            modifier = Modifier.semantics { heading() })
        Text(stringResource(R.string.welcome_title), style = NativeTypography.title, modifier = Modifier.semantics { heading() })
        Text(stringResource(R.string.welcome_description), style = NativeTypography.body, color = palette.ink2)
    }
}

/**
 * The official monogram on its invariant Dark Precision tile (`#08090A`, the dark palette's page), with a
 * hairline border so the tile stays crisp on light and dark pages alike.
 */
@Composable
internal fun KoderaMonogramTile(tileSize: Dp, modifier: Modifier = Modifier) {
    val palette = LocalKoderaPalette.current
    Surface(
        modifier = modifier.size(tileSize),
        color = KoderaTokens.dark.page,
        shape = RoundedCornerShape(KoderaTokens.Radius.lg),
        border = BorderStroke(Dp.Hairline, palette.borderStrong),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(tileSize / 4)) {
            Image(painterResource(R.drawable.kodera_monogram), contentDescription = null)
        }
    }
}

/** The primary card: enter Community, or create a Community account, each in one tap. */
@Composable
private fun CommunityCard(
    state: OrganisationEntryState,
    signIn: SignInPanel,
    busyStart: EntryStart,
    onCommunityAccess: (AuthPrompt?) -> Unit,
    onCancelSignIn: () -> Unit,
    onOtherWorkspace: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val canStart = signIn.canSignIn && !state.quickEntryBusy && !signIn.signingIn
    Surface(color = palette.surface, shape = RoundedCornerShape(KoderaTokens.Radius.lg),
        border = BorderStroke(Dp.Hairline, palette.borderSoft)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(KoderaTokens.Space.s5),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                Text(stringResource(R.string.welcome_community_title), style = NativeTypography.heading,
                    modifier = Modifier.semantics { heading() })
                Text(stringResource(R.string.welcome_community_subtitle), style = NativeTypography.body, color = palette.ink2)
            }
            val enterHint = stringResource(R.string.welcome_community_enter_hint)
            Button(
                colors = entryButtonColors(),
                onClick = { onCommunityAccess(null) },
                enabled = canStart,
                modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)
                    .semantics { if (!((state.quickEntryBusy || signIn.signingIn) && busyStart == EntryStart.COMMUNITY)) contentDescription = enterHint },
            ) {
                QuickEntryLabel(R.string.welcome_community_enter,
                    busy = (state.quickEntryBusy || signIn.signingIn) && busyStart == EntryStart.COMMUNITY)
            }
            if ((state.quickEntryBusy || signIn.signingIn) && busyStart == EntryStart.COMMUNITY) {
                CancelSignInButton(signIn.cancelling, onCancelSignIn)
            }
            Text(enterHint, style = NativeTypography.caption, color = palette.ink3)
            OutlinedButton(
                onClick = onOtherWorkspace,
                enabled = !state.quickEntryBusy && !signIn.signingIn,
                colors = entryOutlinedButtonColors(),
                border = BorderStroke(Dp.Hairline, palette.borderStrong),
                modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12),
            ) {
                Text(stringResource(R.string.welcome_other_workspace), style = NativeTypography.emphasis)
            }
            val createHint = stringResource(R.string.welcome_community_create_hint)
            OutlinedButton(
                colors = entryOutlinedButtonColors(),
                onClick = { onCommunityAccess(AuthPrompt.CREATE) },
                enabled = canStart,
                border = BorderStroke(Dp.Hairline, palette.borderStrong),
                modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)
                    .semantics { if (!((state.quickEntryBusy || signIn.signingIn) && busyStart == EntryStart.CREATE)) contentDescription = createHint },
            ) {
                QuickEntryLabel(R.string.welcome_community_create,
                    busy = (state.quickEntryBusy || signIn.signingIn) && busyStart == EntryStart.CREATE,
                    color = if (canStart) palette.accentInk else palette.ink3)
            }
            if ((state.quickEntryBusy || signIn.signingIn) && busyStart == EntryStart.CREATE) {
                CancelSignInButton(signIn.cancelling, onCancelSignIn)
            }
            EntryNotice(state, signIn)
        }
    }
}

@Composable
private fun QuickEntryLabel(@StringRes label: Int, busy: Boolean, color: androidx.compose.ui.graphics.Color? = null) {
    val palette = LocalKoderaPalette.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(KoderaTokens.Space.s4).clearAndSetSemantics {},
                color = palette.ink2, strokeWidth = KoderaTokens.Space.s1 / 2)
        }
        val text = stringResource(if (busy) R.string.signin_in_progress else label)
        val announcement = if (busy) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
        if (color != null) Text(text, style = NativeTypography.emphasis, color = color, modifier = announcement)
        else Text(text, style = NativeTypography.emphasis, modifier = announcement)
    }
}

/** The manual search: identifier, workspace address or work email, with the resolved slug when it differs. */
@Composable
internal fun ManualDiscovery(
    state: OrganisationEntryState,
    message: String,
    focus: FocusRequester,
    expansionSettled: Boolean,
    submit: () -> Unit,
    onSlugChanged: (String) -> Unit,
    onClear: () -> Unit,
    onCancel: () -> Unit,
    enabled: Boolean,
) {
    val palette = LocalKoderaPalette.current
    val bringIntoView = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    val keyboardBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(focused, keyboardBottom, state.organisationSlug, expansionSettled) {
        if (focused && expansionSettled) {
            // Insets and the final expanded height must participate in layout before scrolling.
            withFrameNanos { }
            bringIntoView.bringIntoView()
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4)) {
        Text(stringResource(R.string.organisation_title), style = NativeTypography.heading, modifier = Modifier.semantics { heading() })
        Column(modifier = Modifier.bringIntoViewRequester(bringIntoView),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4)) {
            OutlinedTextField(
                enabled = enabled,
                value = state.organisationSlug,
                onValueChange = onSlugChanged,
                label = { Text(stringResource(R.string.organisation_label)) },
                placeholder = { Text(stringResource(R.string.organisation_placeholder)) },
                supportingText = {
                    val preview = state.resolvedSlugPreview
                    when {
                        state.discovery != AnonymousDiscoveryState.Editing -> Text(message,
                            style = NativeTypography.caption, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        preview != null -> Text(stringResource(R.string.organisation_resolved, preview), style = NativeTypography.caption,
                            color = palette.accentInk)
                        else -> Text(stringResource(R.string.organisation_hint), style = NativeTypography.caption)
                    }
                },
                isError = state.discovery is AnonymousDiscoveryState.Unavailable || state.discovery == AnonymousDiscoveryState.NoMatch,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = palette.ink, unfocusedTextColor = palette.ink, disabledTextColor = palette.ink3,
                    focusedLabelColor = palette.accentInk, unfocusedLabelColor = palette.ink2, disabledLabelColor = palette.ink3,
                    focusedPlaceholderColor = palette.ink3, unfocusedPlaceholderColor = palette.ink3,
                    focusedSupportingTextColor = palette.ink2, unfocusedSupportingTextColor = palette.ink2,
                    disabledSupportingTextColor = palette.ink3, errorSupportingTextColor = palette.badInk,
                    errorLabelColor = palette.badInk, errorTextColor = palette.ink,
                    cursorColor = palette.accentInk, errorCursorColor = palette.badInk,
                ),
                trailingIcon = if (state.organisationSlug.isNotEmpty() && enabled) {
                    { KIconButton(KIconName.Close, stringResource(R.string.input_clear), {
                        onClear(); focus.requestFocus()
                    }) }
                } else null,
                textStyle = NativeTypography.body,
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Email,
                    imeAction = ImeAction.Search,
                ),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
                modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12).focusRequester(focus).onFocusChanged { focused = it.isFocused },
            )
            if (state.isLoading) {
                Button(onClick = {}, enabled = false, colors = entryButtonColors(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                        CircularProgressIndicator(modifier = Modifier.size(KoderaTokens.Space.s4).clearAndSetSemantics {},
                            color = palette.ink2, strokeWidth = KoderaTokens.Space.s1 / 2)
                        Text(stringResource(R.string.discovery_loading), style = NativeTypography.emphasis)
                    }
                }
                Button(onClick = onCancel, colors = entryButtonColors(), modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)) {
                    Text(stringResource(R.string.discovery_cancel), style = NativeTypography.emphasis)
                }
            } else {
                Button(onClick = submit, colors = entryButtonColors(), enabled = enabled && state.organisationSlug.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)) {
                    Text(stringResource(R.string.discovery_action), style = NativeTypography.emphasis)
                }
            }
        }
    }
}

/** What organisation entry needs to know about sign-in; it holds no session or token. */
data class SignInPanel(
    val configured: Boolean = false,
    val canSignIn: Boolean = false,
    val signingIn: Boolean = false,
    val cancelling: Boolean = false,
    /** Debug builds only: the local realm issuer offered without Core discovery. */
    val developmentIssuer: String? = null,
    @StringRes val notice: Int? = null,
)

/** Sign-in for an organisation found by the manual search; progress stays in its starting button. */
@Composable
internal fun SignInSection(
    panel: SignInPanel,
    selectedIssuer: String?,
    busyStart: EntryStart,
    busy: Boolean,
    onCancelSignIn: () -> Unit,
    onSignIn: (String, String?, String?) -> Unit,
    selectedOrganisationId: String? = null,
    selectedOrganisationSlug: String? = null,
) {
    val palette = LocalKoderaPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3)) {
        if (manualSignInButtonVisible(selectedIssuer, panel.signingIn, busyStart)) {
            Button(colors = entryButtonColors(), onClick = { selectedIssuer?.let { onSignIn(it, selectedOrganisationId, selectedOrganisationSlug) } }, enabled = panel.canSignIn && !busy, modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)) {
                QuickEntryLabel(R.string.signin_action, panel.signingIn && busyStart == EntryStart.MANUAL)
            }
            if (panel.signingIn && busyStart == EntryStart.MANUAL) CancelSignInButton(panel.cancelling, onCancelSignIn)
            Text(stringResource(R.string.signin_hint), style = NativeTypography.caption, color = palette.ink3)
        }
        panel.developmentIssuer?.let { issuer ->
            OutlinedButton(colors = entryOutlinedButtonColors(), onClick = { onSignIn(issuer, null, null) }, enabled = panel.canSignIn && !busy, modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)) {
                QuickEntryLabel(R.string.signin_development, panel.signingIn && busyStart == EntryStart.DEVELOPMENT,
                    if (panel.canSignIn && !busy) palette.accentInk else palette.ink3)
            }
            if (panel.signingIn && busyStart == EntryStart.DEVELOPMENT) CancelSignInButton(panel.cancelling, onCancelSignIn)
            Text(stringResource(R.string.signin_development_hint), style = NativeTypography.caption, color = palette.ink3)
        }
    }
}

/** System animator scale: zero ("Remove animations") turns every entry animation into an instant change. */
@Composable
private fun rememberEntryShouldAnimate(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        KoderaMotion.shouldAnimate(runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f)
        }.getOrDefault(1.0f))
    }
}

/** The message for a discovery state; shared by the manual search and the one-tap Community entry. */
@StringRes
internal fun discoveryMessageId(state: AnonymousDiscoveryState): Int = when (val presentation = DiscoveryPresentation.of(state)) {
    DiscoveryPresentation.Ready -> R.string.discovery_ready
    DiscoveryPresentation.Searching -> R.string.discovery_loading
    DiscoveryPresentation.NoOrganisation -> R.string.discovery_no_match
    DiscoveryPresentation.Cancelled -> R.string.discovery_cancelled
    is DiscoveryPresentation.SeveralCandidates -> R.string.discovery_choose
    is DiscoveryPresentation.Found -> R.string.discovery_selected_explanation
    // A quota answer is never retried by the app: the member searches again later.
    DiscoveryPresentation.TryAgainLater -> R.string.discovery_rate_limited
    is DiscoveryPresentation.NetworkError -> when (presentation.reason) {
        TransportFailure.TIMEOUT -> R.string.discovery_timeout
        TransportFailure.OFFLINE -> R.string.discovery_offline
        TransportFailure.TLS, TransportFailure.AUTHENTICATION_CHALLENGE, TransportFailure.OTHER -> R.string.discovery_connection_unavailable
    }
    DiscoveryPresentation.ServiceUnavailable -> R.string.discovery_service_unavailable
    DiscoveryPresentation.RequestRefused -> R.string.discovery_request_refused
    DiscoveryPresentation.InvalidResponse -> R.string.discovery_invalid_response
    DiscoveryPresentation.InvalidInput -> R.string.discovery_input_rules
    DiscoveryPresentation.NotConfigured -> R.string.discovery_unavailable
}

internal enum class EntryStart { COMMUNITY, CREATE, MANUAL, DEVELOPMENT }

/** A running workspace attempt keeps its screen and cancellation controls visible. */
internal fun otherWorkspaceContentVisible(expanded: Boolean, busy: Boolean, start: EntryStart): Boolean =
    expanded || (busy && (start == EntryStart.MANUAL || start == EntryStart.DEVELOPMENT))

/** A running attempt keeps its button even if discovery metadata is unavailable. */
internal fun manualSignInButtonVisible(issuer: String?, signingIn: Boolean, start: EntryStart): Boolean =
    issuer != null || (signingIn && start == EntryStart.MANUAL)

@Composable
private fun CancelSignInButton(cancelling: Boolean, onCancel: () -> Unit) {
    val hint = stringResource(R.string.signin_cancel_hint)
    OutlinedButton(colors = entryOutlinedButtonColors(), onClick = onCancel, enabled = !cancelling,
        modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Space.s12)
            .semantics { stateDescription = hint }) {
        Text(stringResource(R.string.signin_cancel), style = NativeTypography.emphasis)
    }
}

/** Failed cleanup remains the entry notice until the vault is successfully wiped. */
@StringRes
internal fun entryNoticeId(state: OrganisationEntryState, signIn: SignInPanel): Int? =
    if (signIn.notice == R.string.session_not_wiped) signIn.notice
    else state.quickEntryError ?: signIn.notice ?: if (!signIn.configured) R.string.login_unavailable else null

/** One notice area shared by the entry screens; callers scope which failures belong there. */
@Composable
internal fun EntryNotice(state: OrganisationEntryState, signIn: SignInPanel) {
    val palette = LocalKoderaPalette.current
    val notice = entryNoticeId(state, signIn)
    notice?.let {
        val neutral = state.quickEntryError == null &&
            (it == R.string.signin_cancelled || it == R.string.session_ended || it == R.string.login_unavailable)
        Surface(color = if (neutral) palette.surface else palette.badSoft,
            contentColor = if (neutral) palette.ink2 else palette.badInk,
            shape = RoundedCornerShape(KoderaTokens.Radius.md), modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(it), style = NativeTypography.body,
                modifier = Modifier.padding(KoderaTokens.Space.s3).semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

@Composable
internal fun entryButtonColors() = with(LocalKoderaPalette.current) {
    ButtonDefaults.buttonColors(containerColor = ink, contentColor = page,
        disabledContainerColor = disabled, disabledContentColor = onDisabled)
}

@Composable
internal fun entryOutlinedButtonColors() = with(LocalKoderaPalette.current) {
    ButtonDefaults.outlinedButtonColors(contentColor = accentInk, disabledContentColor = ink3)
}
