package io.kodera.android.ui.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

internal enum class KSettingsRowRole { Standard, Destructive }

@Immutable
internal sealed interface KSettingsRowAccessory {
    data object None : KSettingsRowAccessory
    data object Chevron : KSettingsRowAccessory
    data object Checkmark : KSettingsRowAccessory
    data class Badge(val count: Int) : KSettingsRowAccessory
}

@Immutable
internal data class KSettingsRowColors(
    val title: Color,
    val subtitle: Color,
    val value: Color,
    val iconTileBackground: Color,
    val iconForeground: Color,
    val accessory: Color,
    val badgeBackground: Color,
    val badgeForeground: Color,
)

internal fun resolveKSettingsRowColors(
    role: KSettingsRowRole,
    accessory: KSettingsRowAccessory,
    enabled: Boolean,
    palette: KoderaTokens.Palette,
): KSettingsRowColors {
    val destructive = role == KSettingsRowRole.Destructive
    return KSettingsRowColors(
        title = when {
            !enabled -> palette.onDisabled
            destructive -> palette.badInk
            else -> palette.ink
        },
        subtitle = if (enabled) palette.ink3 else palette.onDisabled,
        value = if (enabled) palette.ink3 else palette.onDisabled,
        iconTileBackground = when {
            !enabled -> palette.disabled
            destructive -> palette.badSoft
            else -> palette.muted
        },
        iconForeground = when {
            !enabled -> palette.onDisabled
            destructive -> palette.badInk
            else -> palette.ink2
        },
        accessory = when {
            !enabled -> palette.onDisabled
            accessory == KSettingsRowAccessory.Checkmark -> palette.action
            destructive -> palette.badInk
            else -> palette.ink3
        },
        badgeBackground = if (enabled) palette.action else palette.disabled,
        badgeForeground = if (enabled) palette.onInverse else palette.onDisabled,
    )
}

@Composable
internal fun KSettingsRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    value: String? = null,
    icon: KIconName? = null,
    role: KSettingsRowRole = KSettingsRowRole.Standard,
    accessory: KSettingsRowAccessory = KSettingsRowAccessory.None,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val palette = LocalKoderaPalette.current
    val colors = resolveKSettingsRowColors(role, accessory, enabled, palette)
    val valueText = value?.trim()?.takeIf(String::isNotEmpty)
    val largeText = LocalDensity.current.fontScale >= 1.5f
    val interaction = if (onClick != null) {
        Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
    } else {
        Modifier
    }

    Row(
        modifier = modifier.fillMaxWidth().heightIn(min = KoderaTokens.Mobile.Row.list)
            .then(interaction)
            .semantics(mergeDescendants = true) {
                if (accessory == KSettingsRowAccessory.Checkmark) selected = true
                if (!enabled) disabled()
            }
            .padding(horizontal = KoderaTokens.Space.s4, vertical = KoderaTokens.Space.s2),
        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
        verticalAlignment = if (largeText) Alignment.Top else Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Box(
                modifier = Modifier.size(KoderaTokens.Mobile.Icon.xl)
                    .background(colors.iconTileBackground, RoundedCornerShape(KoderaTokens.Radius.sm))
                    .clearAndSetSemantics {},
                contentAlignment = Alignment.Center,
            ) {
                KIcon(icon, contentDescription = null, size = KIconSize.Sm, tint = colors.iconForeground)
            }
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            val maxValueWidth = maxWidth * 0.42f
            Row(
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(title, color = colors.title, style = NativeTypography.mobile.body)
                    if (!subtitle.isNullOrBlank()) {
                        Text(subtitle, color = colors.subtitle, style = NativeTypography.mobile.footnote)
                    }
                    if (largeText && valueText != null) {
                        Text(valueText, color = colors.value, style = NativeTypography.mobile.footnote)
                    }
                }
                if (!largeText && valueText != null) {
                    Text(
                        text = valueText,
                        modifier = Modifier.widthIn(max = maxValueWidth),
                        color = colors.value,
                        style = NativeTypography.mobile.footnote,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        when (accessory) {
            KSettingsRowAccessory.None -> Unit
            KSettingsRowAccessory.Chevron -> KIcon(
                KIconName.ChevronRight, contentDescription = null, size = KIconSize.Sm, tint = colors.accessory,
            )
            KSettingsRowAccessory.Checkmark -> KIcon(
                KIconName.Check, contentDescription = null, size = KIconSize.Sm, tint = colors.accessory,
            )
            is KSettingsRowAccessory.Badge -> KSettingsBadge(accessory.count, colors)
        }
    }
}

@Composable
private fun KSettingsBadge(count: Int, colors: KSettingsRowColors) {
    val label = kFormatBadgeCount(count) ?: return
    val badge = KoderaTokens.Mobile.Badge
    Box(
        modifier = Modifier.sizeIn(minWidth = badge.minSize, minHeight = badge.minSize)
            .background(colors.badgeBackground, CircleShape)
            .padding(horizontal = badge.padX),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = colors.badgeForeground,
            style = NativeTypography.mobile.caption.copy(fontFeatureSettings = "tnum"),
            maxLines = 1,
            softWrap = false,
        )
    }
}
