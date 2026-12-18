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
import io.kodera.android.ui.kit.KMarkTile
import io.kodera.android.ui.kit.KMarkTileSize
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

internal fun resolveAdaptiveLayoutMode(maxWidth: Dp): AdaptiveLayoutMode = when {
    maxWidth >= 840.dp -> AdaptiveLayoutMode.EXPANDED
    maxWidth >= 600.dp -> AdaptiveLayoutMode.MEDIUM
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
) {
    val palette = LocalKoderaPalette.current
    val ordered = remember(spaces) { orderKnownSpaces(spaces) }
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
                items(ordered, key = { it.spaceKey }) { space ->
                    val isActive = space.spaceKey == activeSpaceKey
                    SpaceRailTile(
                        space = space,
                        isActive = isActive,
                        onClick = { onSelectSpace(space) },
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
                        .size(44.dp)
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
    onClick: () -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val activeLabel = stringResource(R.string.space_active_status)
    val reauthLabel = stringResource(R.string.space_needs_reauth_status)
    val unreadLabel = if (!isActive && space.lastKnownUnreadCount > 0) {
        stringResource(R.string.space_unread_count, space.lastKnownUnreadCount)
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
            .clickable(role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = accessibilityLabel
                selected = isActive
            }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left active indicator pill
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(if (isActive) 28.dp else 0.dp)
                .clip(RoundedCornerShape(topEnd = 3.dp, bottomEnd = 3.dp))
                .background(if (isActive) palette.accentInk else palette.sunken),
        )
        Spacer(Modifier.weight(1f))
        Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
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
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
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
                    border = BorderStroke(1.dp, palette.sunken),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(18.dp)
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
    size: Dp = 44.dp,
) {
    val palette = LocalKoderaPalette.current
    val border = if (isActive) {
        BorderStroke(2.dp, palette.accentInk)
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
 * `LeaveCallGuard` confirmation sheet shown when switching spaces during an active call.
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
                text = stringResource(R.string.space_leave_call_body, pending.target.name),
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
