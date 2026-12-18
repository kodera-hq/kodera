package io.kodera.android.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.kodera.android.R
import io.kodera.android.client.KnownSpace
import io.kodera.android.client.orderKnownSpaces
import io.kodera.android.session.PendingSpaceSwitch
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KEmptyState
import io.kodera.android.ui.kit.KIcon
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KIconSize
import io.kodera.android.ui.kit.KListDivider
import io.kodera.android.ui.kit.KListGroup
import io.kodera.android.ui.kit.KMarkTile
import io.kodera.android.ui.kit.KMarkTileSize
import io.kodera.android.ui.kit.KSettingsRow
import io.kodera.android.ui.kit.KSettingsRowAccessory
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.kit.kHitTarget
import io.kodera.android.ui.kit.kInitialsOf
import io.kodera.android.ui.kit.kMemberTone
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

/** Adaptive shell layout modes computed via Compose `BoxWithConstraints` (zero external deps). */
internal enum class AdaptiveLayoutMode {
    /** `< 600.dp` — compact phone single-pane shell. */
    COMPACT,
    /** `600.dp <= width < 840.dp` — medium tablet 2-pane shell. */
    MEDIUM,
    /** `>= 840.dp` — expanded tablet 3-pane shell. */
    EXPANDED,
}

/** Centralized adaptive width thresholds and token-derived pane dimensions. */
internal object AdaptiveLayoutMetrics {
    val MediumMinWidth: Dp = 600.dp
    val ExpandedMinWidth: Dp = 840.dp
    val MediumRailWidth: Dp = KoderaTokens.Mobile.Avatar.xl
    val ExpandedRailWidth: Dp = KoderaTokens.Space.s12 + KoderaTokens.Space.s6
    val MediumListWidth: Dp = KoderaTokens.Space.shellSidebarWidth + KoderaTokens.Space.s4
    val ExpandedListWidth: Dp = KoderaTokens.Space.shellDockWidth - KoderaTokens.Space.s10
    val ActiveIndicatorWidth: Dp = KoderaTokens.Space.s1 - KoderaTokens.Mobile.Border.hairline
    val InactiveIndicatorHeight: Dp = 0.dp
}

internal fun resolveAdaptiveLayoutMode(maxWidth: Dp): AdaptiveLayoutMode = when {
    maxWidth >= AdaptiveLayoutMetrics.ExpandedMinWidth -> AdaptiveLayoutMode.EXPANDED
    maxWidth >= AdaptiveLayoutMetrics.MediumMinWidth -> AdaptiveLayoutMode.MEDIUM
    else -> AdaptiveLayoutMode.COMPACT
}

/**
 * Vertical Space Rail for tablet 2-pane (`64.dp`) and 3-pane (`72.dp`) layouts (`F7`).
 * Orders Community first, then remaining spaces deterministically, followed by `+ Join`.
 */
@Composable
internal fun SpaceRail(
    spaces: List<KnownSpace>,
    activeSpaceKey: String?,
    onSelectSpace: (KnownSpace) -> Unit,
    onJoinSpace: (() -> Unit)?,
    width: Dp,
    modifier: Modifier = Modifier,
    isPlaceholder: Boolean = false,
) {
    val palette = LocalKoderaPalette.current
    val ordered = remember(spaces, isPlaceholder) { if (isPlaceholder) spaces else orderKnownSpaces(spaces) }
    val railLabel = stringResource(R.string.space_rail_label)

    Surface(
        color = palette.sunken,
        contentColor = palette.ink,
        modifier = modifier
            .width(width)
            .fillMaxHeight()
            .testTag("space_rail")
            .semantics { contentDescription = railLabel },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(vertical = KoderaTokens.Space.s3),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                contentPadding = PaddingValues(vertical = KoderaTokens.Space.s1),
                verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            ) {
                items(ordered, key = { runCatching { it.spaceKey }.getOrDefault(it.organisationId) }) { space ->
                    val spaceKey = runCatching { space.spaceKey }.getOrNull()
                    val isActive = spaceKey != null && spaceKey == activeSpaceKey
                    SpaceRailTile(
                        space = space,
                        isActive = isActive,
                        enabled = !isPlaceholder,
                        onClick = { if (!isPlaceholder) onSelectSpace(space) },
                    )
                }
            }
            if (onJoinSpace != null) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s2),
                    color = palette.borderSoft,
                )
                val joinLabel = stringResource(R.string.space_join_action)
                val tileShape = RoundedCornerShape(KoderaTokens.Radius.md)
                Surface(
                    color = palette.surface,
                    contentColor = palette.ink,
                    shape = tileShape,
                    border = BorderStroke(Dp.Hairline, palette.borderStrong),
                    modifier = Modifier
                        .size(KoderaTokens.Mobile.Row.member)
                        .kHitTarget()
                        .clip(tileShape)
                        .testTag("space_rail_join")
                        .clickable(onClickLabel = joinLabel, role = Role.Button, onClick = onJoinSpace)
                        .semantics { contentDescription = joinLabel },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        KIcon(KIconName.Add, contentDescription = null, size = KIconSize.Md, tint = palette.ink)
                    }
                }
            }
        }
    }
}

@Composable
private fun SpaceRailTile(
    space: KnownSpace,
    isActive: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val activeLabel = stringResource(R.string.space_active_status)
    val reauthLabel = stringResource(R.string.space_needs_reauth_status)
    val unreadLabel = if (!isActive && space.lastKnownUnreadCount > 0) {
        pluralStringResource(R.plurals.space_unread_count, space.lastKnownUnreadCount, space.lastKnownUnreadCount)
    } else null
    val accessibilityLabel = buildList {
        add(space.name)
        if (isActive) add(activeLabel)
        if (space.needsReauth) add(reauthLabel)
        if (unreadLabel != null) add(unreadLabel)
    }.joinToString(", ")

    val tileShape = RoundedCornerShape(KoderaTokens.Radius.md)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("space_rail_item_${space.slug}")
            .then(
                if (enabled) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier
            )
            .semantics(mergeDescendants = true) {
                contentDescription = accessibilityLabel
                selected = isActive
            }
            .padding(vertical = KoderaTokens.Mobile.Message.compactPadY),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left active indicator pill
        Box(
            modifier = Modifier
                .width(AdaptiveLayoutMetrics.ActiveIndicatorWidth)
                .height(if (isActive) KoderaTokens.Mobile.Icon.xl else AdaptiveLayoutMetrics.InactiveIndicatorHeight)
                .clip(RoundedCornerShape(topEnd = AdaptiveLayoutMetrics.ActiveIndicatorWidth, bottomEnd = AdaptiveLayoutMetrics.ActiveIndicatorWidth))
                .background(if (isActive) palette.accentInk else palette.sunken),
        )
        Spacer(Modifier.weight(1f))
        Box(modifier = Modifier.size(KoderaTokens.Space.s12), contentAlignment = Alignment.Center) {
            SpaceAvatarTile(space = space, isActive = isActive, shape = tileShape)
            // Inactive unread badge
            if (!isActive && space.lastKnownUnreadCount > 0) {
                val badgeText = if (space.lastKnownUnreadCount > 99) "99+" else space.lastKnownUnreadCount.toString()
                val density = LocalDensity.current
                Surface(
                    color = palette.action,
                    contentColor = palette.onInverse,
                    shape = CircleShape,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .testTag("space_rail_unread_${space.slug}"),
                ) {
                    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1f)) {
                        Text(
                            text = badgeText,
                            style = NativeTypography.mobile.caption,
                            color = palette.onInverse,
                            maxLines = 1,
                            modifier = Modifier.padding(
                                horizontal = KoderaTokens.Mobile.Badge.padX,
                                vertical = KoderaTokens.Mobile.Border.hairline,
                            ),
                        )
                    }
                }
            }
            // Re-auth indicator when dedicated-realm grant is missing or expired
            if (space.needsReauth) {
                Surface(
                    color = palette.warnSoft,
                    contentColor = palette.warnInk,
                    shape = CircleShape,
                    border = BorderStroke(KoderaTokens.Mobile.Border.hairline, palette.sunken),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(KoderaTokens.Mobile.Badge.minSize)
                        .testTag("space_rail_reauth_${space.slug}"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        KIcon(KIconName.Warning, contentDescription = null, size = KIconSize.Sm, tint = palette.warn)
                    }
                }
            }
        }
        Spacer(Modifier.weight(1f))
    }
}

@Composable
internal fun SpaceAvatarTile(
    space: KnownSpace,
    isActive: Boolean,
    shape: RoundedCornerShape = RoundedCornerShape(KoderaTokens.Radius.md),
    size: Dp = KoderaTokens.Mobile.Row.member,
) {
    val palette = LocalKoderaPalette.current
    val border = if (isActive) {
        BorderStroke(KoderaTokens.Mobile.Presence.ringWidth, palette.accentInk)
    } else {
        BorderStroke(Dp.Hairline, palette.borderSoft)
    }
    if (space.isCommunity) {
        Surface(
            color = palette.surface,
            shape = shape,
            border = border,
            modifier = Modifier.size(size),
        ) {
            Box(contentAlignment = Alignment.Center) {
                KMarkTile(size = KMarkTileSize.Sm)
            }
        }
    } else {
        val tone = remember(space.organisationId) { kMemberTone(space.organisationId) }
        val initials = remember(space.name) { kInitialsOf(space.name).ifEmpty { space.slug.take(2).uppercase() } }
        val density = LocalDensity.current
        Surface(
            color = tone.containerColor(palette),
            contentColor = tone.contentColor(palette),
            shape = shape,
            border = border,
            modifier = Modifier.size(size),
        ) {
            Box(contentAlignment = Alignment.Center) {
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1f)) {
                    Text(
                        text = initials,
                        style = NativeTypography.mobile.callout,
                        fontWeight = KoderaTokens.FontWeight.semibold,
                        color = tone.contentColor(palette),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

/**
 * Compact space switcher sheet accessible from blocking/error states so a failed target
 * activation never strands the member away from healthy sibling workspaces.
 */
@Composable
internal fun SpaceSwitcherRecoverySheet(
    spaces: List<KnownSpace>,
    activeSpaceKey: String?,
    onSelectSpace: (KnownSpace) -> Unit,
    onJoinSpace: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val ordered = remember(spaces) { orderKnownSpaces(spaces) }
    KSheet(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.space_switcher_heading),
        skipPartiallyExpanded = true,
    ) {
        KListGroup {
            ordered.forEachIndexed { index, space ->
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
                        onSelectSpace(space)
                        onDismiss()
                    },
                )
            }
            if (onJoinSpace != null) {
                if (ordered.isNotEmpty()) KListDivider()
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
}

/**
 * `LeaveCallGuard` confirmation sheet shown when switching spaces or joining another workspace
 * during an active voice/video call.
 */
@Composable
internal fun LeaveCallGuardSheet(
    pending: PendingSpaceSwitch,
    onConfirmLeaveAndSwitch: () -> Unit,
    onCancel: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    KSheet(
        onDismissRequest = onCancel,
        title = stringResource(R.string.space_leave_call_title),
        skipPartiallyExpanded = true,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().testTag("leave_call_guard_sheet"),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
        ) {
            Text(
                text = stringResource(R.string.space_leave_call_body, pending.targetName),
                style = NativeTypography.mobile.body,
                color = palette.ink2,
            )
            Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                KButton(
                    label = stringResource(R.string.space_leave_call_confirm),
                    onClick = onConfirmLeaveAndSwitch,
                    variant = KButtonVariant.Destructive,
                    fullWidth = true,
                )
                KButton(
                    label = stringResource(R.string.space_leave_call_cancel),
                    onClick = onCancel,
                    variant = KButtonVariant.Secondary,
                    fullWidth = true,
                )
            }
        }
    }
}

/**
 * Inline re-auth sheet for dedicated-realm spaces whose stored OIDC grant is absent or expired.
 * Never wipes sibling spaces.
 */
@Composable
internal fun SpaceReauthSheet(
    space: KnownSpace,
    signingIn: Boolean,
    @StringRes notice: Int?,
    onSignIn: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    KSheet(
        onDismissRequest = { if (!signingIn) onDismiss() },
        title = stringResource(R.string.space_reauth_title, space.name),
        skipPartiallyExpanded = true,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().testTag("space_reauth_sheet"),
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
        ) {
            Text(
                text = stringResource(R.string.space_reauth_body),
                style = NativeTypography.mobile.body,
                color = palette.ink2,
            )
            if (notice != null) {
                KBanner(
                    message = stringResource(notice),
                    tone = KBannerTone.Warn,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2)) {
                KButton(
                    label = stringResource(R.string.signin_action),
                    onClick = onSignIn,
                    loading = signingIn,
                    enabled = !signingIn,
                    fullWidth = true,
                )
                KButton(
                    label = stringResource(R.string.space_leave_call_cancel),
                    onClick = onDismiss,
                    variant = KButtonVariant.Secondary,
                    enabled = !signingIn,
                    fullWidth = true,
                )
            }
        }
    }
}

/** Clean localized empty-selection detail placeholder for expanded 3-pane tablet layout. */
@Composable
internal fun SplitViewEmptyConversationPane(modifier: Modifier = Modifier) {
    val palette = LocalKoderaPalette.current
    Surface(
        color = palette.page,
        contentColor = palette.ink,
        modifier = modifier.fillMaxSize().testTag("split_view_empty_pane"),
    ) {
        Box(
            modifier = Modifier.fillMaxSize().padding(KoderaTokens.Space.s6),
            contentAlignment = Alignment.Center,
        ) {
            KEmptyState(
                icon = KIconName.Chat,
                title = stringResource(R.string.split_view_empty_title),
                body = stringResource(R.string.split_view_empty_body),
            )
        }
    }
}
