package io.kodera.android.ui.kit

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.kodera.android.R
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

internal enum class KButtonVariant { Primary, Secondary, Tertiary, Destructive }

internal enum class KButtonSize(val minHeight: Dp, val horizontalPadding: Dp) {
    Lg(KoderaTokens.Mobile.Row.member, KoderaTokens.Space.s4),
    Md(KoderaTokens.Mobile.Composer.attachSize, KoderaTokens.Space.s3),
    Sm(KoderaTokens.Mobile.Icon.xl, KoderaTokens.Space.s2);

    val textStyle: TextStyle
        get() = with(NativeTypography.mobile) {
            when (this@KButtonSize) {
                Lg -> headline
                Md -> callout
                Sm -> footnote
            }
        }
}

@Composable
internal fun KButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: KButtonVariant = KButtonVariant.Primary,
    size: KButtonSize = KButtonSize.Lg,
    leadingIcon: KIconName? = null,
    loading: Boolean = false,
    enabled: Boolean = true,
    fullWidth: Boolean = false,
) {
    val palette = LocalKoderaPalette.current
    val interactionSource = remember { MutableInteractionSource() }
    val (containerColor, contentColor) = if (enabled) {
        when (variant) {
            KButtonVariant.Primary -> palette.ink to palette.page
            KButtonVariant.Secondary -> palette.muted to palette.ink
            KButtonVariant.Tertiary -> Color.Transparent to palette.ink
            KButtonVariant.Destructive -> palette.badSoft to palette.badInk
        }
    } else {
        val container = if (variant == KButtonVariant.Tertiary) Color.Transparent else palette.disabled
        container to palette.onDisabled
    }
    val shape = RoundedCornerShape(KoderaTokens.Radius.md)
    val width = if (fullWidth) Modifier.fillMaxWidth() else Modifier
    val border = if (variant == KButtonVariant.Secondary && enabled) {
        Modifier.border(BorderStroke(KoderaTokens.Mobile.Border.hairline, palette.border), shape)
    } else {
        Modifier
    }
    val loadingDescription = if (loading) stringResource(R.string.kit_loading) else null

    Box(
        modifier = modifier.then(width).kHitTarget()
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled && !loading,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics {
                if (loadingDescription != null) {
                    stateDescription = loadingDescription
                    progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = width.heightIn(min = size.minHeight)
                .clip(shape)
                .background(containerColor, shape)
                .then(border)
                .indication(interactionSource, LocalIndication.current),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier.alpha(if (loading) 0f else 1f).padding(
                    horizontal = size.horizontalPadding,
                    vertical = KoderaTokens.Space.s1,
                ),
                horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                leadingIcon?.let {
                    KIcon(
                        icon = it,
                        contentDescription = null,
                        size = if (size == KButtonSize.Sm) KIconSize.Sm else KIconSize.Md,
                        tint = contentColor,
                    )
                }
                Text(label, color = contentColor, style = size.textStyle)
            }
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(KIconSize.Sm.dp).clearAndSetSemantics {},
                    color = contentColor,
                    strokeWidth = KoderaTokens.Mobile.Presence.ringWidth,
                    trackColor = Color.Transparent,
                )
            }
        }
    }
}

@Composable
internal fun KIconButton(
    icon: KIconName,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean? = null,
    enabled: Boolean = true,
    round: Boolean = false,
    onClickLabel: String? = null,
) {
    val palette = LocalKoderaPalette.current
    val shape = if (round) CircleShape else RoundedCornerShape(KoderaTokens.Radius.md)
    val highlighted = selected == true && enabled
    val contentColor = when {
        !enabled -> palette.onDisabled
        highlighted -> palette.accentInk
        else -> palette.ink2
    }
    val selectedBorder = if (highlighted) Modifier.border(1.5.dp, palette.accentInk, shape) else Modifier

    Box(
        modifier = modifier.kHitTarget().clip(shape)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = onClickLabel, onClick = onClick)
            .semantics {
                this.contentDescription = contentDescription
                if (selected != null) this.selected = selected
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.size(KoderaTokens.Mobile.Composer.attachSize)
                .background(if (highlighted) palette.accentSoft else Color.Transparent, shape)
                .then(selectedBorder),
            contentAlignment = Alignment.Center,
        ) {
            KIcon(icon = icon, contentDescription = null, tint = contentColor)
        }
    }
}
