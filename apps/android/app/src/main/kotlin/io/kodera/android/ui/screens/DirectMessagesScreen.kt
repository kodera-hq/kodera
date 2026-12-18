package io.kodera.android.ui.screens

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import io.kodera.android.R
import io.kodera.android.client.MatrixDirectoryUser
import io.kodera.android.domain.DirectConversations
import io.kodera.android.domain.DirectSummary
import io.kodera.android.domain.MessageSearchMatcher
import io.kodera.android.domain.PendingDirectInvite
import io.kodera.android.session.DirectMessagesController
import io.kodera.android.ui.kit.KAvatar
import io.kodera.android.ui.kit.KAvatarSize
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonSize
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KCard
import io.kodera.android.ui.kit.KEmptyState
import io.kodera.android.ui.kit.KIconButton
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KMentionBadge
import io.kodera.android.ui.kit.KSectionHeader
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.kit.KTextField
import io.kodera.android.ui.kit.kHitTarget
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens
import java.time.ZoneId
import java.util.Locale

/**
 * Direct Messages tab (`B6` / Phase 4):
 * - Lists joined direct conversations with avatar initials, last preview/timestamp, unread badge
 * - Shows Pending DM Invitations banner with Accept (`/join` + `m.direct`) and Decline (`/leave`)
 * - Launches the "New message" member picker sheet backed by Core's memberships directory
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DirectMessagesScreen(
    controller: DirectMessagesController?,
    actionsEnabled: Boolean,
    onOpenDirect: (DirectSummary) -> Unit,
    onOpenWorkspaceSearch: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val palette = LocalKoderaPalette.current
    val locale = LocalConfiguration.current.locales[0] ?: Locale.ROOT
    val zoneId = remember { ZoneId.systemDefault() }
    var pickerOpen by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(controller) {
        if (controller != null && controller.directs.isEmpty() && !controller.isLoading) {
            controller.refresh()
        }
    }

    Column(modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s1),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
        ) {
            Text(
                text = stringResource(R.string.direct_messages_title),
                style = NativeTypography.mobile.headline,
                color = palette.ink,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() },
            )
            if (onOpenWorkspaceSearch != null) {
                KIconButton(
                    icon = KIconName.Search,
                    contentDescription = stringResource(R.string.search_workspace_action),
                    onClick = onOpenWorkspaceSearch,
                )
            }
            if (controller != null) {
                KIconButton(
                    icon = KIconName.Refresh,
                    contentDescription = stringResource(R.string.workspace_refresh),
                    onClick = controller::refresh,
                    enabled = !controller.isLoading,
                )
                KIconButton(
                    icon = KIconName.Add,
                    contentDescription = stringResource(R.string.direct_messages_new),
                    onClick = {
                        controller.loadDirectory()
                        pickerOpen = true
                    },
                    enabled = actionsEnabled && !controller.isMutating,
                )
            }
        }

        if (controller == null) {
            BoxEmptyDirects(onStart = null)
            return
        }

        PullToRefreshBox(
            isRefreshing = controller.isLoading,
            onRefresh = { if (!controller.isLoading) controller.refresh() },
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    horizontal = KoderaTokens.Space.s3,
                    vertical = KoderaTokens.Space.s2,
                ),
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            ) {
                controller.errorRes?.let { err ->
                    item(key = "dm:error") {
                        KBanner(
                            message = stringResource(err),
                            tone = KBannerTone.Warn,
                            actionLabel = stringResource(R.string.session_retry),
                            onAction = controller::refresh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }

                if (controller.pendingInvites.isNotEmpty()) {
                    item(key = "dm:pending-header") {
                        KSectionHeader(stringResource(R.string.direct_messages_pending_heading))
                    }
                    items(controller.pendingInvites, key = { "invite:${it.roomId}" }) { invite ->
                        PendingDirectInviteCard(
                            invite = invite,
                            enabled = actionsEnabled && !controller.isMutating,
                            onAccept = { controller.acceptInvite(invite, onAccepted = onOpenDirect) },
                            onDecline = { controller.declineInvite(invite) },
                        )
                    }
                }

                if (controller.isLoading && controller.directs.isEmpty() && controller.pendingInvites.isEmpty()) {
                    item(key = "dm:loading") {
                        Text(
                            text = stringResource(R.string.direct_messages_loading),
                            style = NativeTypography.mobile.footnote,
                            color = palette.ink2,
                            modifier = Modifier
                                .padding(KoderaTokens.Space.s4)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                } else if (controller.directs.isEmpty() && controller.pendingInvites.isEmpty()) {
                    item(key = "dm:empty") {
                        BoxEmptyDirects(
                            onStart = if (actionsEnabled) {
                                {
                                    controller.loadDirectory()
                                    pickerOpen = true
                                }
                            } else null,
                        )
                    }
                } else {
                    items(controller.directs, key = { "dm:${it.roomId}" }) { summary ->
                        DirectConversationRow(
                            summary = summary,
                            locale = locale,
                            zoneId = zoneId,
                            enabled = actionsEnabled,
                            onClick = { onOpenDirect(summary) },
                        )
                    }
                }
            }
        }
    }

    if (pickerOpen && controller != null) {
        NewDirectMessageSheet(
            users = controller.directoryUsers,
            isSearching = controller.isSearchingDirectory,
            isBusy = controller.isMutating,
            errorRes = controller.errorRes,
            onSearchQueryChanged = controller::searchDirectory,
            onStartConversation = { peers, nameHint ->
                controller.startConversation(peers, nameHint) { opened ->
                    pickerOpen = false
                    onOpenDirect(opened)
                }
            },
            onDismiss = { pickerOpen = false },
        )
    }
}

@Composable
private fun BoxEmptyDirects(onStart: (() -> Unit)?) {
    KEmptyState(
        icon = KIconName.Chat,
        title = stringResource(R.string.direct_messages_empty_title),
        body = stringResource(R.string.direct_messages_empty_body),
        actionLabel = onStart?.let { stringResource(R.string.direct_messages_new) },
        onAction = onStart,
        modifier = Modifier.padding(vertical = KoderaTokens.Space.s6, horizontal = KoderaTokens.Space.s4),
    )
}

@Composable
private fun PendingDirectInviteCard(
    invite: PendingDirectInvite,
    enabled: Boolean,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val senderLabel = invite.inviterDisplayName ?: invite.inviterUserId.removePrefix("@").substringBefore(":")
    KCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            ) {
                KAvatar(name = senderLabel, identity = invite.inviterUserId, size = KAvatarSize.Sm, decorative = true)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = invite.roomName ?: senderLabel,
                        style = NativeTypography.mobile.author,
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(R.string.direct_messages_invite_from, senderLabel),
                        style = NativeTypography.mobile.footnote,
                        color = palette.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                KButton(
                    label = stringResource(R.string.direct_messages_accept),
                    onClick = onAccept,
                    enabled = enabled,
                    size = KButtonSize.Sm,
                )
                KButton(
                    label = stringResource(R.string.direct_messages_decline),
                    onClick = onDecline,
                    enabled = enabled,
                    variant = KButtonVariant.Secondary,
                    size = KButtonSize.Sm,
                )
            }
        }
    }
}

@Composable
private fun DirectConversationRow(
    summary: DirectSummary,
    locale: Locale,
    zoneId: ZoneId,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val shape = RoundedCornerShape(KoderaTokens.Radius.md)
    val timeLabel = summary.lastTimestampMs?.let { formatConversationMessageTime(it, locale, zoneId) }
    Surface(
        color = palette.surface,
        shape = shape,
        modifier = Modifier
            .fillMaxWidth()
            .kHitTarget()
            .clip(shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {},
    ) {
        Row(
            modifier = Modifier.padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s2),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
        ) {
            KAvatar(
                name = summary.name,
                identity = summary.userIds.firstOrNull() ?: summary.roomId,
                size = KAvatarSize.Md,
                decorative = true,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1 / 2),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = summary.name,
                        style = NativeTypography.mobile.bodyCompact,
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (timeLabel != null) {
                        Text(
                            text = timeLabel,
                            style = NativeTypography.mobile.caption,
                            color = palette.ink3,
                        )
                    }
                }
                summary.lastPreview?.takeIf { it.isNotBlank() }?.let { preview ->
                    Text(
                        text = MessageSearchMatcher.excerptOf(preview, 96),
                        style = NativeTypography.mobile.footnote,
                        color = palette.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (summary.unread > 0) {
                KMentionBadge(count = summary.unread)
            }
        }
    }
}

@Composable
private fun NewDirectMessageSheet(
    users: List<MatrixDirectoryUser>,
    isSearching: Boolean,
    isBusy: Boolean,
    errorRes: Int?,
    onSearchQueryChanged: (String) -> Unit,
    onStartConversation: (List<String>, String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedUsers by remember { mutableStateOf<List<MatrixDirectoryUser>>(emptyList()) }

    LaunchedEffect(searchQuery) {
        onSearchQueryChanged(searchQuery)
    }

    KSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.direct_messages_picker_title),
        skipPartiallyExpanded = true,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
        ) {
            if (errorRes != null) {
                KBanner(
                    message = stringResource(errorRes),
                    tone = KBannerTone.Warn,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            KTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = stringResource(R.string.direct_messages_picker_search),
                contentDescription = stringResource(R.string.direct_messages_picker_search),
                clearContentDescription = stringResource(R.string.input_clear),
                onClear = { searchQuery = "" },
            )
            if (selectedUsers.isNotEmpty()) {
                Text(
                    text = stringResource(
                        R.string.direct_messages_picker_selected,
                        selectedUsers.size,
                        DirectConversations.MAX_DIRECT_PEOPLE,
                    ),
                    style = NativeTypography.mobile.footnote,
                    color = palette.ink2,
                )
            }
            KButton(
                label = stringResource(R.string.direct_messages_picker_start),
                onClick = {
                    val peers = selectedUsers.map { it.userId }
                    val nameHint = selectedUsers.joinToString(", ") { user ->
                        user.displayName?.takeIf { it.isNotBlank() }
                            ?: user.userId.removePrefix("@").substringBefore(":")
                    }
                    onStartConversation(peers, nameHint)
                },
                enabled = !isBusy && selectedUsers.isNotEmpty(),
                fullWidth = true,
            )

            if (isSearching && users.isEmpty()) {
                Text(
                    text = stringResource(R.string.direct_messages_picker_searching),
                    style = NativeTypography.mobile.footnote,
                    color = palette.ink2,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            } else if (users.isEmpty()) {
                Text(
                    text = stringResource(R.string.direct_messages_picker_empty),
                    style = NativeTypography.mobile.footnote,
                    color = palette.ink2,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1)) {
                    for (user in users.take(20)) {
                        val isSelected = selectedUsers.any { it.userId == user.userId }
                        val title = user.displayName?.takeIf { it.isNotBlank() }
                            ?: user.userId.removePrefix("@").substringBefore(":")
                        val shape = RoundedCornerShape(KoderaTokens.Radius.sm)
                        Surface(
                            color = if (isSelected) palette.accentSoft else palette.surface,
                            shape = shape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .kHitTarget()
                                .clip(shape)
                                .clickable(enabled = !isBusy, role = Role.Button) {
                                    selectedUsers = if (isSelected) {
                                        selectedUsers.filterNot { it.userId == user.userId }
                                    } else if (selectedUsers.size < DirectConversations.MAX_DIRECT_PEOPLE) {
                                        selectedUsers + user
                                    } else {
                                        selectedUsers
                                    }
                                },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s2),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                            ) {
                                KAvatar(name = title, identity = user.userId, size = KAvatarSize.Sm, decorative = true)
                                Text(
                                    text = title,
                                    style = NativeTypography.mobile.bodyCompact,
                                    color = if (isSelected) palette.accentInk else palette.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }

            KButton(
                label = stringResource(R.string.kit_sheet_close),
                onClick = onDismiss,
                variant = KButtonVariant.Secondary,
                fullWidth = true,
            )
        }
    }
}
