package io.kodera.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import io.kodera.android.R
import io.kodera.android.client.KnownSpace
import io.kodera.android.client.orderKnownSpaces
import io.kodera.android.ui.kit.KCard
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KListDivider
import io.kodera.android.ui.kit.KListGroup
import io.kodera.android.ui.kit.KMarkTile
import io.kodera.android.ui.kit.KMarkTileSize
import io.kodera.android.ui.kit.KSettingsRow
import io.kodera.android.ui.kit.KSettingsRowAccessory
import io.kodera.android.ui.kit.KSettingsRowRole
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

@Composable
internal fun WorkspaceMenuSheet(
    workspaceName: String,
    channelCount: Int?,
    canRetryChannels: Boolean,
    isWorkspaceLoaded: Boolean,
    onRefresh: () -> Unit,
    onOpenProximity: (() -> Unit)?,
    onSignOutWorkspace: (() -> Unit)?,
    onDismiss: () -> Unit,
    onInviteWorkspace: (() -> Unit)? = null,
    onOpenWorkspaceSearch: (() -> Unit)? = null,
    spaces: List<KnownSpace> = emptyList(),
    activeSpaceKey: String? = null,
    onSelectSpace: ((KnownSpace) -> Unit)? = null,
    onJoinSpace: (() -> Unit)? = null,
) {
    val palette = LocalKoderaPalette.current
    val orderedSpaces = remember(spaces) { orderKnownSpaces(spaces) }
    KSheet(onDismissRequest = onDismiss, title = stringResource(R.string.workspace_menu_title), skipPartiallyExpanded = true) {
        KCard(Modifier.fillMaxWidth()) {
            Row(horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3)) {
                KMarkTile(size = KMarkTileSize.Md)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
                ) {
                    Text(
                        workspaceName,
                        modifier = Modifier.semantics { heading() },
                        style = NativeTypography.mobile.headline,
                        color = palette.ink,
                    )
                    val summary = when (channelCount) {
                        null -> null
                        0 -> stringResource(R.string.workspace_channel_count_zero)
                        1 -> stringResource(R.string.workspace_channel_count_one)
                        else -> stringResource(R.string.workspace_channel_count_many, channelCount)
                    }
                    if (summary != null) {
                        Text(summary, style = NativeTypography.mobile.footnote, color = palette.ink2)
                    }
                }
            }
        }
        if ((orderedSpaces.isNotEmpty() && onSelectSpace != null) || onJoinSpace != null) {
            KListGroup(header = stringResource(R.string.space_switcher_heading)) {
                orderedSpaces.forEachIndexed { index, space ->
                    if (index > 0) KListDivider()
                    val isActive = runCatching { space.spaceKey }.getOrNull() == activeSpaceKey
                    val value = when {
                        isActive -> stringResource(R.string.space_active_status)
                        space.needsReauth -> stringResource(R.string.space_needs_reauth_status)
                        space.lastKnownUnreadCount > 0 -> pluralStringResource(
                            R.plurals.space_unread_count,
                            space.lastKnownUnreadCount,
                            space.lastKnownUnreadCount,
                        )
                        else -> null
                    }
                    KSettingsRow(
                        title = space.name,
                        value = value,
                        icon = if (space.needsReauth) KIconName.Warning else if (isActive) KIconName.Check else KIconName.Chat,
                        accessory = if (isActive) KSettingsRowAccessory.None else KSettingsRowAccessory.Chevron,
                        onClick = {
                            onSelectSpace?.invoke(space)
                            onDismiss()
                        },
                    )
                }
                if (onJoinSpace != null) {
                    if (orderedSpaces.isNotEmpty()) KListDivider()
                    KSettingsRow(
                        title = stringResource(R.string.space_join_action),
                        icon = KIconName.Add,
                        accessory = KSettingsRowAccessory.Chevron,
                        onClick = {
                            onJoinSpace()
                            onDismiss()
                        },
                    )
                }
            }
        }
        KListGroup {
            KSettingsRow(
                title = stringResource(R.string.workspace_refresh),
                icon = KIconName.Refresh,
                enabled = canRetryChannels,
                onClick = {
                    onRefresh()
                    onDismiss()
                },
            )
            if (onOpenWorkspaceSearch != null) {
                KListDivider()
                KSettingsRow(
                    title = stringResource(R.string.search_workspace_action),
                    icon = KIconName.Search,
                    accessory = KSettingsRowAccessory.Chevron,
                    onClick = {
                        onOpenWorkspaceSearch()
                        onDismiss()
                    },
                )
            }
            if (isWorkspaceLoaded && onInviteWorkspace != null) {
                KListDivider()
                KSettingsRow(
                    title = stringResource(R.string.prod_invite_sheet_title),
                    icon = KIconName.PersonPlus,
                    accessory = KSettingsRowAccessory.Chevron,
                    onClick = {
                        onInviteWorkspace()
                        onDismiss()
                    },
                )
            }
            if (onOpenProximity != null) {
                KListDivider()
                KSettingsRow(
                    title = stringResource(R.string.workspace_proximity_card_title),
                    icon = KIconName.AroundMe,
                    accessory = KSettingsRowAccessory.Chevron,
                    onClick = {
                        onOpenProximity()
                        onDismiss()
                    },
                )
            }
            if (isWorkspaceLoaded && onSignOutWorkspace != null) {
                KListDivider()
                KSettingsRow(
                    title = stringResource(R.string.workspace_sign_out),
                    role = KSettingsRowRole.Destructive,
                    onClick = {
                        onSignOutWorkspace()
                        onDismiss()
                    },
                )
            }
        }
    }
}
