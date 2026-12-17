package io.kodera.android.ui.kit

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import io.kodera.android.R
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

internal enum class KChannelKind(val icon: KIconName) {
    Text(KIconName.Hash),
    PrivateText(KIconName.Lock),
    ReadOnly(KIconName.Lock),
    Voice(KIconName.Speaker),
    AroundMe(KIconName.AroundMe),
}

/** Suppresses plaintext message excerpts on confidential or quarantined channel rows. */
internal fun redactChannelExcerpt(excerpt: String?, isConfidentialOrQuarantined: Boolean): String? =
    if (isConfidentialOrQuarantined) null else excerpt

@Immutable
internal data class KChannelRowColors(
    val background: Color,
    val selectionIndicator: Color?,
    val title: Color,
    val subtitle: Color,
    val icon: Color,
    val badgeBackground: Color,
    val badgeForeground: Color,
    val usesEmphasizedWeight: Boolean,
    val showsUnreadDot: Boolean,
    val showsMentionBadge: Boolean,
)

internal fun resolveKChannelRowColors(
    isUnread: Boolean,
    mentionCount: Int,
    isSelected: Boolean,
    isMuted: Boolean,
    isVoiceSoon: Boolean,
    palette: KoderaTokens.Palette,
    isArchived: Boolean = false,
): KChannelRowColors {
    val isDimmed = isMuted || isArchived
    val showsMentionBadge = mentionCount > 0 && !isVoiceSoon
    val showsUnreadDot = isUnread && !showsMentionBadge && !isDimmed && !isVoiceSoon
    val emphasized = isSelected || showsMentionBadge || showsUnreadDot

    return KChannelRowColors(
        background = if (isSelected) palette.muted else Color.Transparent,
        selectionIndicator = if (isSelected) palette.ink else null,
        title = when {
            isSelected -> palette.ink
            isVoiceSoon || isDimmed -> palette.ink3
            emphasized -> palette.ink
            else -> palette.ink2
        },
        subtitle = palette.ink3,
        icon = when {
            isSelected -> palette.ink
            isVoiceSoon -> palette.ink3
            isDimmed -> palette.ink4
            emphasized -> palette.ink2
            else -> palette.ink3
        },
        badgeBackground = if (isSelected) palette.surface else palette.muted,
        badgeForeground = palette.ink3,
        usesEmphasizedWeight = emphasized,
        showsUnreadDot = showsUnreadDot,
        showsMentionBadge = showsMentionBadge,
    )
}

@Composable
internal fun KChannelRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    kind: KChannelKind = KChannelKind.Text,
    isUnread: Boolean = false,
    mentionCount: Int = 0,
    isSelected: Boolean = false,
    isMuted: Boolean = false,
    isVoiceSoon: Boolean = false,
    trailingBadgeText: String? = null,
    enabled: Boolean = true,
    isArchived: Boolean = false,
    isConfidential: Boolean = false,
) {
    val palette = LocalKoderaPalette.current
    val colors = resolveKChannelRowColors(isUnread, mentionCount, isSelected, isMuted, isVoiceSoon, palette, isArchived)
    val state = kChannelRowStateDescription(kind, mentionCount, isUnread, isMuted, isVoiceSoon, colors, isConfidential)
    val pill = trailingBadgeText?.trim()?.takeIf {
        !colors.showsMentionBadge && !colors.showsUnreadDot && it.isNotEmpty()
    }
    val wraps = LocalDensity.current.fontScale >= 1.5f
    val trailing: (@Composable () -> Unit)? = when {
        colors.showsMentionBadge -> { { KMentionBadge(mentionCount, Modifier.clearAndSetSemantics {}) } }
        colors.showsUnreadDot -> { { KUnreadDot() } }
        !wraps && pill != null -> { { KChannelPill(pill, colors, wraps) } }
        else -> null
    }
    val maxLines = if (wraps) Int.MAX_VALUE else 1
    val overflow = if (wraps) TextOverflow.Clip else TextOverflow.Ellipsis
    val typography = NativeTypography.mobile
    val titleStyle = if (colors.usesEmphasizedWeight) typography.author else typography.bodyCompact
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(KoderaTokens.Radius.md)
    val interaction = if (enabled) {
        Modifier.clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
    } else {
        Modifier
    }

    Box(
        modifier = modifier.fillMaxWidth().kHitTarget().then(interaction)
            .semantics(mergeDescendants = true) {
                if (!enabled) {
                    role = Role.Button
                    disabled()
                }
                if (state.isNotEmpty()) stateDescription = state
                if (isSelected) selected = true
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.fillMaxWidth()
                .heightIn(min = KoderaTokens.Mobile.Row.channel)
                .clip(shape)
                .background(colors.background)
                .indication(interactionSource, LocalIndication.current),
            contentAlignment = Alignment.Center,
        ) {
            val alignment = if (wraps) Alignment.Top else Alignment.CenterVertically
            KInlineCappedTrailingLayout(
                modifier = Modifier.fillMaxWidth().padding(vertical = KoderaTokens.Space.s1),
                spacing = KoderaTokens.Space.s2,
                horizontalPadding = KoderaTokens.Space.s3,
                verticalAlignment = alignment,
                capTrailing = pill != null,
                trailing = trailing,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                    verticalAlignment = alignment,
                ) {
                    val leadingIcon = if (isConfidential && kind == KChannelKind.Text) KIconName.Lock else kind.icon
                    val leadingTint = if (isConfidential && !isArchived && !isMuted) palette.accentInk else colors.icon
                    KIcon(leadingIcon, contentDescription = null, tint = leadingTint)
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = title,
                            color = colors.title,
                            style = titleStyle,
                            maxLines = maxLines,
                            overflow = overflow,
                        )
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                text = subtitle,
                                color = colors.subtitle,
                                style = typography.footnote,
                                maxLines = maxLines,
                                overflow = overflow,
                            )
                        }
                        if (wraps && pill != null) {
                            KChannelPill(pill, colors, wraps, Modifier.padding(top = KoderaTokens.Space.s1))
                        }
                    }
                }
            }
            colors.selectionIndicator?.let { indicator ->
                Box(Modifier.matchParentSize().padding(vertical = KoderaTokens.Space.s2)) {
                    Box(
                        Modifier.width(KoderaTokens.Space.s1).fillMaxHeight()
                            .background(indicator, CircleShape),
                    )
                }
            }
        }
    }
}

@Composable
private fun kChannelRowStateDescription(
    kind: KChannelKind,
    mentionCount: Int,
    isUnread: Boolean,
    isMuted: Boolean,
    isVoiceSoon: Boolean,
    colors: KChannelRowColors,
    isConfidential: Boolean = false,
): String {
    val channelKind = when {
        isConfidential && kind == KChannelKind.Text -> stringResource(R.string.kit_channel_confidential)
        kind == KChannelKind.PrivateText -> stringResource(R.string.kit_channel_private)
        kind == KChannelKind.ReadOnly -> stringResource(R.string.kit_channel_read_only)
        kind == KChannelKind.Voice -> stringResource(R.string.kit_channel_voice)
        else -> null
    }
    val confidentialVoice = if (isConfidential && kind == KChannelKind.Voice) {
        stringResource(R.string.kit_channel_confidential)
    } else null
    val mentions = if (colors.showsMentionBadge) {
        when {
            mentionCount == 1 -> stringResource(R.string.kit_channel_mention_one)
            mentionCount > 99 -> stringResource(R.string.kit_channel_mentions_overflow)
            else -> stringResource(R.string.kit_channel_mentions_many, mentionCount)
        }
    } else null
    val unread = if (isUnread && !isVoiceSoon) stringResource(R.string.kit_channel_unread) else null
    val muted = if (isMuted) stringResource(R.string.kit_channel_muted) else null
    return listOfNotNull(channelKind, confidentialVoice, mentions, unread, muted).joinToString(", ")
}

@Composable
private fun KChannelPill(
    text: String,
    colors: KChannelRowColors,
    wraps: Boolean,
    modifier: Modifier = Modifier,
) {
    val shape = if (wraps) RoundedCornerShape(KoderaTokens.Radius.sm) else CircleShape
    Text(
        text = text,
        modifier = modifier.background(colors.badgeBackground, shape)
            .padding(horizontal = KoderaTokens.Space.s2, vertical = KoderaTokens.Space.s1 / 2),
        color = colors.badgeForeground,
        style = NativeTypography.mobile.caption,
        maxLines = if (wraps) Int.MAX_VALUE else 1,
        overflow = if (wraps) TextOverflow.Clip else TextOverflow.Ellipsis,
    )
}
