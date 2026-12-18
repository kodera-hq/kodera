package io.kodera.android.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import io.kodera.android.R
import io.kodera.android.client.KnownSpace
import io.kodera.android.client.VoiceCallSnapshot
import io.kodera.android.client.VoiceSessionPhase
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceSetupState
import io.kodera.android.client.WorkspaceState
import io.kodera.android.domain.ChannelKind
import io.kodera.android.session.WorkspaceViewState
import io.kodera.android.session.channelRowPresentation
import io.kodera.android.session.workspaceRoomLabel
import io.kodera.android.settings.ChannelSectionCollapseStore
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KChannelKind
import io.kodera.android.ui.kit.KChannelRow
import io.kodera.android.ui.kit.KEmptyState
import io.kodera.android.ui.kit.KIcon
import io.kodera.android.ui.kit.KIconButton
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KIconSize
import io.kodera.android.ui.kit.KMarkTile
import io.kodera.android.ui.kit.KMarkTileSize
import io.kodera.android.ui.kit.KSectionHeader
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.kit.KSkeleton
import io.kodera.android.ui.kit.KTextField
import io.kodera.android.ui.kit.kHitTarget
import io.kodera.android.ui.kit.redactChannelExcerpt
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens
import java.text.Normalizer
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChannelListScreen(
    organisationName: String?,
    workspace: WorkspaceViewState,
    actionsEnabled: Boolean,
    onRefresh: () -> Unit,
    onOpenProximity: (() -> Unit)?,
    modifier: Modifier = Modifier,
    presentation: WorkspaceViewState.Loaded? = null,
    onOpenChannel: ((WorkspaceChannel, String) -> Unit)? = null,
    voiceCall: VoiceCallSnapshot = VoiceCallSnapshot(),
    onEnterVoiceChannel: ((WorkspaceChannel, String) -> Unit)? = null,
    onOpenActiveVoiceCall: (() -> Unit)? = null,
    onSignOutWorkspace: (() -> Unit)? = null,
    collapseStore: ChannelSectionCollapseStore? = null,
    proximityCard: (@Composable () -> Unit)? = null,
    @StringRes workspaceSignOutNotice: Int? = null,
    isChannelConfidentialOrQuarantined: (WorkspaceChannel, String) -> Boolean = { channel, _ ->
        channel.isConfidential == true
    },
    onInviteWorkspace: (() -> Unit)? = null,
    onOpenWorkspaceSearch: (() -> Unit)? = null,
    spaces: List<KnownSpace> = emptyList(),
    activeSpaceKey: String? = null,
    onSelectSpace: ((KnownSpace) -> Unit)? = null,
    onJoinSpace: (() -> Unit)? = null,
) {
    val snapshot = when (workspace) {
        is WorkspaceViewState.Loaded -> workspace
        is WorkspaceViewState.Rereading -> workspace.presentation.workspace
        is WorkspaceViewState.Unavailable -> workspace.presentation?.workspace ?: presentation
        WorkspaceViewState.Loading -> presentation
        WorkspaceViewState.Hidden, WorkspaceViewState.TargetUnavailable -> null
    }?.snapshot
    val organisationId = snapshot?.organisationId
    val refreshing = workspace == WorkspaceViewState.Loading || workspace is WorkspaceViewState.Rereading
    val failure = when (workspace) {
        is WorkspaceViewState.Unavailable -> workspace.message
        WorkspaceViewState.TargetUnavailable -> R.string.workspace_service_unavailable
        else -> null
    }
    val workspaceName = organisationName?.takeIf { it.isNotBlank() } ?: stringResource(R.string.workspace_title)
    val context = LocalContext.current
    val store = remember(context, collapseStore) { collapseStore ?: ChannelSectionCollapseStore(context) }
    var collapsedSections by remember(store, organisationId) {
        mutableStateOf(organisationId?.let(store::collapsedSections).orEmpty())
    }
    var isSearchVisible by rememberSaveable(organisationId) { mutableStateOf(false) }
    var searchQuery by rememberSaveable(organisationId) { mutableStateOf("") }
    var didAutoFocus by rememberSaveable(organisationId) { mutableStateOf(false) }
    var sheet by rememberSaveable(organisationId, stateSaver = channelListSheetSaver) {
        mutableStateOf<ChannelListSheet?>(null)
    }
    val query = remember(searchQuery) { searchQuery.trim().channelSearchKey() }
    val isSearching = query.isNotEmpty()
    val uncategorised = stringResource(R.string.workspace_uncategorised)
    val sections = remember(snapshot, uncategorised, query) {
        val all = buildList {
            if (snapshot != null) {
                if (snapshot.uncategorisedChannels.isNotEmpty()) {
                    add(ChannelSection("uncategorised", uncategorised, snapshot.uncategorisedChannels))
                }
                snapshot.categories.forEach { add(ChannelSection(it.id, it.name, it.channels)) }
            }
        }
        if (isSearching) {
            all.mapNotNull { section ->
                val matches = if (section.title.channelSearchKey().contains(query)) {
                    section.channels
                } else {
                    section.channels.filter { it.name.channelSearchKey().contains(query) }
                }
                if (matches.isEmpty()) null else section.copy(channels = matches)
            }
        } else {
            all
        }
    }
    val channelCount = snapshot?.let { it.uncategorisedChannels.size + it.categories.sumOf { category -> category.channels.size } }
    val loadingLabel = stringResource(R.string.workspace_loading)
    val refreshState = rememberPullToRefreshState()

    Column(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = KoderaTokens.Space.s2)) {
            WorkspaceBar(
                workspaceName = workspaceName,
                isSearchVisible = isSearchVisible,
                refreshing = refreshing,
                onOpenMenu = { sheet = ChannelListSheet.WorkspaceMenu },
                onToggleSearch = {
                    isSearchVisible = !isSearchVisible
                    if (!isSearchVisible) {
                        searchQuery = ""
                        didAutoFocus = false
                    }
                },
                onRefresh = onRefresh,
            )
            if (isSearchVisible) {
                val focusRequester = remember { FocusRequester() }
                ChannelSearchField(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    modifier = Modifier.focusRequester(focusRequester),
                )
                if (onOpenWorkspaceSearch != null) {
                    KButton(
                        label = stringResource(R.string.search_workspace_action),
                        onClick = onOpenWorkspaceSearch,
                        modifier = Modifier.padding(bottom = KoderaTokens.Space.s1),
                        fullWidth = true,
                    )
                }
                LaunchedEffect(focusRequester) {
                    if (!didAutoFocus) {
                        didAutoFocus = true
                        focusRequester.requestFocus()
                    }
                }
            }
            proximityCard?.invoke()
        }
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { if (!refreshing) onRefresh() },
            state = refreshState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            indicator = {
                if (snapshot != null || !refreshing) {
                    val announcement = if (refreshing) Modifier.semantics {
                        contentDescription = loadingLabel
                        liveRegion = LiveRegionMode.Polite
                    } else Modifier
                    PullToRefreshDefaults.Indicator(
                        state = refreshState,
                        isRefreshing = refreshing,
                        modifier = Modifier.align(Alignment.TopCenter).then(announcement),
                        containerColor = LocalKoderaPalette.current.surface,
                        color = LocalKoderaPalette.current.accentInk,
                    )
                }
            },
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = KoderaTokens.Space.s2,
                    end = KoderaTokens.Space.s2,
                    top = KoderaTokens.Space.s1,
                    bottom = KoderaTokens.Space.s2,
                ),
            ) {
                if (workspaceSignOutNotice != null) {
                    item {
                        KBanner(
                            message = stringResource(workspaceSignOutNotice),
                            tone = KBannerTone.Info,
                            modifier = Modifier.fillMaxWidth().padding(bottom = KoderaTokens.Space.s2)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
                if (failure != null) {
                    item {
                        val retry = onRefresh.takeIf { workspace is WorkspaceViewState.Unavailable }
                        KBanner(
                            message = stringResource(failure),
                            tone = KBannerTone.Warn,
                            modifier = Modifier.fillMaxWidth().padding(bottom = KoderaTokens.Space.s2),
                            actionLabel = retry?.let { stringResource(R.string.session_retry) },
                            onAction = retry,
                        )
                    }
                }
                if (snapshot == null) {
                    if (refreshing) item { ChannelLoadingRows(loadingLabel) }
                } else {
                    val setupBanner = when (snapshot.setup.state) {
                        WorkspaceSetupState.PENDING -> R.string.workspace_setup_pending
                        WorkspaceSetupState.RUNNING -> R.string.workspace_setup_running
                        WorkspaceSetupState.FAILED -> R.string.workspace_setup_failed
                        WorkspaceSetupState.READY -> R.string.workspace_not_initialised
                            .takeIf { snapshot.state == WorkspaceState.NOT_INITIALISED }
                    }
                    if (setupBanner != null) {
                        item {
                            KBanner(
                                message = stringResource(setupBanner),
                                tone = if (snapshot.setup.state == WorkspaceSetupState.FAILED) KBannerTone.Warn else KBannerTone.Info,
                                modifier = Modifier.fillMaxWidth().padding(bottom = KoderaTokens.Space.s2),
                            )
                        }
                    }
                    if (snapshot.state == WorkspaceState.INITIALISED) {
                        if (sections.all { it.channels.isEmpty() }) {
                            item { ChannelListEmptyState(isSearching) }
                        } else {
                            for (section in sections) {
                                val collapsed = section.id in collapsedSections
                                item(key = "section:${section.id}", contentType = "section") {
                                    if (isSearching) {
                                        KSectionHeader(section.title)
                                    } else {
                                        KSectionHeader(section.title, isCollapsed = collapsed, onToggle = {
                                            collapsedSections = store.toggle(snapshot.organisationId, section.id)
                                        })
                                    }
                                }
                                if (isSearching || !collapsed) {
                                    items(
                                        section.channels,
                                        key = { "channel:${section.id}:${it.id}" },
                                        contentType = { "channel" },
                                    ) { channel ->
                                        val confidentialRow = isChannelConfidentialOrQuarantined(channel, snapshot.organisationId)
                                        val isActiveVoiceChannel = voiceCall.isActive &&
                                            voiceCall.target?.organisationId == snapshot.organisationId &&
                                            voiceCall.target?.channelId == channel.id
                                        WorkspaceChannelRow(
                                            channel = channel,
                                            isConfidentialOrQuarantined = confidentialRow,
                                            activeVoicePhase = voiceCall.phase.takeIf { isActiveVoiceChannel },
                                            onOpen = onOpenChannel
                                                ?.takeIf { actionsEnabled && !refreshing && failure == null }
                                                ?.let { open -> { open(channel, snapshot.organisationId) } },
                                            onEnterVoice = when {
                                                isActiveVoiceChannel -> onOpenActiveVoiceCall
                                                actionsEnabled && !refreshing && failure == null ->
                                                    onEnterVoiceChannel?.let { enter -> { enter(channel, snapshot.organisationId) } }
                                                else -> null
                                            },
                                            onConfidentialVoiceRefused = {
                                                sheet = ChannelListSheet.ConfidentialCallsRefused
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    when (sheet) {
        ChannelListSheet.WorkspaceMenu -> WorkspaceMenuSheet(
            workspaceName = workspaceName,
            channelCount = channelCount,
            canRetryChannels = !refreshing,
            isWorkspaceLoaded = workspace is WorkspaceViewState.Loaded,
            onRefresh = onRefresh,
            onOpenProximity = onOpenProximity,
            onSignOutWorkspace = onSignOutWorkspace,
            onDismiss = { sheet = null },
            onInviteWorkspace = onInviteWorkspace?.takeIf { snapshot?.effectiveCanInvite == true },
            onOpenWorkspaceSearch = onOpenWorkspaceSearch,
            spaces = spaces,
            activeSpaceKey = activeSpaceKey,
            onSelectSpace = onSelectSpace,
            onJoinSpace = onJoinSpace,
        )
        ChannelListSheet.ConfidentialCallsRefused -> ConfidentialCallsRefusedSheet(onDismiss = { sheet = null })
        null -> Unit
    }
}

private data class ChannelSection(val id: String, val title: String, val channels: List<WorkspaceChannel>)

private sealed interface ChannelListSheet {
    data object WorkspaceMenu : ChannelListSheet
    data object ConfidentialCallsRefused : ChannelListSheet
}

private val channelListSheetSaver = listSaver<ChannelListSheet?, String>(
    save = { sheet ->
        when (sheet) {
            null -> emptyList()
            ChannelListSheet.WorkspaceMenu -> listOf("workspace")
            ChannelListSheet.ConfidentialCallsRefused -> listOf("confidential-calls-refused")
        }
    },
    restore = { saved ->
        when (saved.firstOrNull()) {
            "workspace" -> ChannelListSheet.WorkspaceMenu
            "confidential-calls-refused" -> ChannelListSheet.ConfidentialCallsRefused
            else -> null
        }
    },
)

private val channelSearchMarks = Regex("\\p{M}+")

private fun String.channelSearchKey(): String =
    Normalizer.normalize(this, Normalizer.Form.NFD).replace(channelSearchMarks, "").lowercase(Locale.ROOT)

@Composable
private fun WorkspaceBar(
    workspaceName: String,
    isSearchVisible: Boolean,
    refreshing: Boolean,
    onOpenMenu: () -> Unit,
    onToggleSearch: () -> Unit,
    onRefresh: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val wraps = LocalDensity.current.fontScale >= 1.5f
    val menuHint = stringResource(R.string.workspace_menu_hint)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
    ) {
        Row(
            modifier = Modifier.weight(1f).kHitTarget()
                .clickable(onClickLabel = menuHint, role = Role.Button, onClick = onOpenMenu)
                .semantics(mergeDescendants = true) { heading() }
                .padding(start = KoderaTokens.Space.s1),
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KMarkTile(size = KMarkTileSize.Sm)
            Text(
                workspaceName,
                modifier = Modifier.weight(1f, fill = false),
                style = NativeTypography.mobile.headline,
                color = palette.ink,
                maxLines = if (wraps) 2 else 1,
                overflow = TextOverflow.Ellipsis,
            )
            KIcon(KIconName.ChevronDown, contentDescription = null, size = KIconSize.Sm, tint = palette.ink3)
        }
        KIconButton(
            KIconName.Search,
            stringResource(R.string.channels_search_placeholder),
            onClick = onToggleSearch,
            selected = isSearchVisible,
        )
        KIconButton(
            KIconName.Refresh,
            stringResource(R.string.workspace_refresh),
            onClick = onRefresh,
            enabled = !refreshing,
        )
    }
}

@Composable
private fun ChannelSearchField(query: String, onQueryChange: (String) -> Unit, modifier: Modifier) {
    val hint = stringResource(R.string.channels_search_placeholder)
    val focusManager = LocalFocusManager.current
    KTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.padding(vertical = KoderaTokens.Space.s1).then(modifier),
        placeholder = hint,
        contentDescription = hint,
        clearContentDescription = stringResource(R.string.input_clear),
        onClear = { onQueryChange("") },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
    )
}

@Composable
private fun ChannelLoadingRows(label: String) {
    Column(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            contentDescription = label
            liveRegion = LiveRegionMode.Polite
        },
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
    ) {
        repeat(5) {
            Row(
                modifier = Modifier.kHitTarget().padding(horizontal = KoderaTokens.Space.s3),
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                KSkeleton(width = KoderaTokens.Mobile.Icon.md)
                KSkeleton(width = KoderaTokens.Space.s8 * 4)
            }
        }
    }
}

@Composable
private fun ChannelListEmptyState(isSearching: Boolean) {
    KEmptyState(
        icon = if (isSearching) KIconName.Search else KIconName.Chat,
        title = stringResource(if (isSearching) R.string.channels_no_matches else R.string.workspace_empty),
        body = if (isSearching) stringResource(R.string.channels_try_another_search) else null,
        modifier = Modifier.padding(vertical = KoderaTokens.Space.s4),
    )
}

@Composable
private fun WorkspaceChannelRow(
    channel: WorkspaceChannel,
    isConfidentialOrQuarantined: Boolean,
    activeVoicePhase: VoiceSessionPhase?,
    onOpen: (() -> Unit)?,
    onEnterVoice: (() -> Unit)?,
    onConfidentialVoiceRefused: () -> Unit,
) {
    val presentation = channelRowPresentation(channel)
    val isVoice = channel.kind == ChannelKind.AUDIO
    val isConfidentialVoice = isVoice && presentation.isActive && isConfidentialOrQuarantined
    val isJoinedVoice = isVoice && activeVoicePhase != null
    val rawSubtitle = when {
        !presentation.isActive -> stringResource(R.string.workspace_channel_archived)
        isConfidentialOrQuarantined -> null
        !isVoice -> workspaceRoomLabel(channel.roomState)?.let { stringResource(it) }
        else -> null
    }
    val subtitle = when {
        !presentation.isActive -> rawSubtitle
        isConfidentialOrQuarantined -> stringResource(R.string.confidential_channel_row_redacted)
        else -> redactChannelExcerpt(rawSubtitle, isConfidentialOrQuarantined = false)
    }
    val action = when {
        !presentation.isActive -> null
        isConfidentialVoice -> onConfidentialVoiceRefused
        isVoice -> onEnterVoice
        else -> onOpen
    }
    val activeVoiceBadge = when (activeVoicePhase) {
        VoiceSessionPhase.JOINING -> stringResource(R.string.voice_call_status_joining)
        VoiceSessionPhase.CONNECTED -> stringResource(R.string.voice_call_connected_badge)
        VoiceSessionPhase.RECONNECTING -> stringResource(R.string.voice_call_status_reconnecting)
        VoiceSessionPhase.HELD -> stringResource(R.string.voice_call_status_held)
        else -> null
    }
    val rowKind = if (isVoice) KChannelKind.Voice else KChannelKind.Text
    KChannelRow(
        title = presentation.name,
        onClick = { action?.invoke() },
        subtitle = subtitle,
        kind = rowKind,
        isSelected = isJoinedVoice,
        isArchived = !presentation.isActive,
        trailingBadgeText = activeVoiceBadge,
        enabled = action != null,
        isConfidential = isConfidentialOrQuarantined,
    )
}

@Composable
private fun ConfidentialCallsRefusedSheet(onDismiss: () -> Unit) {
    val palette = LocalKoderaPalette.current
    KSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.confidential_unsupported_calls_title),
        skipPartiallyExpanded = true,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
        ) {
            Text(
                text = stringResource(R.string.confidential_unsupported_calls),
                style = NativeTypography.mobile.body,
                color = palette.ink2,
            )
            KButton(label = stringResource(R.string.kit_sheet_close), onClick = onDismiss, fullWidth = true)
        }
    }
}
