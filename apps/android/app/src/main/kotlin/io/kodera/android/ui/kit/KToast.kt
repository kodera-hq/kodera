package io.kodera.android.ui.kit

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.kodera.android.R
import io.kodera.android.ui.theme.KoderaMotion
import io.kodera.android.ui.theme.LocalKoderaElevation
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.LocalKoderaReduceMotion
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.android.ui.theme.nativeElevation
import io.kodera.tokens.KoderaTokens

internal enum class KToastTone(val icon: KIconName) {
    Neutral(KIconName.Info),
    Ok(KIconName.Check),
    Warn(KIconName.Warning),
    Error(KIconName.Warning),
}

@Immutable
internal data class KToastColors(val background: Color, val foreground: Color, val border: Color)

internal fun resolveKToastColors(tone: KToastTone, palette: KoderaTokens.Palette): KToastColors = when (tone) {
    KToastTone.Neutral -> KToastColors(palette.inverse, palette.onInverse, palette.borderSoft)
    KToastTone.Ok -> KToastColors(palette.okSoft, palette.okInk, palette.okBorder)
    KToastTone.Warn -> KToastColors(palette.warnSoft, palette.warnInk, palette.warn)
    KToastTone.Error -> KToastColors(palette.badSoft, palette.badInk, palette.bad)
}

internal fun kToastShowsAction(actionLabel: String?, hasHandler: Boolean): Boolean =
    !actionLabel.isNullOrBlank() && hasHandler

private val ToastControlShape = RoundedCornerShape(KoderaTokens.Radius.sm)
private val ToastElevationLimit = 12.dp

@Composable
internal fun KToast(
    message: String,
    modifier: Modifier = Modifier,
    tone: KToastTone = KToastTone.Neutral,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    liveRegion: Boolean = true,
) {
    val colors = resolveKToastColors(tone, LocalKoderaPalette.current)
    val shape = RoundedCornerShape(KoderaTokens.Radius.md)
    val layer = LocalKoderaElevation.current.overlay.firstOrNull()
    val shadow = if (layer != null) {
        Modifier.shadow(
            elevation = layer.nativeElevation.coerceAtMost(ToastElevationLimit),
            shape = shape,
            clip = false,
            ambientColor = layer.color,
            spotColor = layer.color,
        )
    } else {
        Modifier
    }
    val action: (@Composable () -> Unit)? =
        if (kToastShowsAction(actionLabel, hasHandler = onAction != null) && actionLabel != null && onAction != null) {
            { KToastAction(actionLabel.trim(), colors.foreground, onAction) }
        } else {
            null
        }
    val stackAction = action != null && LocalDensity.current.fontScale >= 1.5f

    Column(
        modifier = modifier.fillMaxWidth()
            .then(shadow)
            .clip(shape).background(colors.background).border(Dp.Hairline, colors.border, shape)
            .semantics { if (liveRegion) this.liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = KoderaTokens.Space.s3, vertical = KoderaTokens.Space.s2),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KIcon(
                icon = tone.icon,
                contentDescription = null,
                modifier = Modifier.clearAndSetSemantics {},
                size = KIconSize.Md,
                tint = colors.foreground,
            )
            Text(
                text = message,
                modifier = Modifier.weight(1f),
                color = colors.foreground,
                style = NativeTypography.mobile.callout,
            )
            if (!stackAction) action?.invoke()
            if (onDismiss != null) {
                val dismissLabel = stringResource(R.string.kit_toast_dismiss)
                Box(
                    modifier = Modifier.kHitTarget().clip(ToastControlShape)
                        .clickable(role = Role.Button, onClick = onDismiss)
                        .semantics { contentDescription = dismissLabel },
                    contentAlignment = Alignment.Center,
                ) {
                    KIcon(KIconName.Close, contentDescription = null, size = KIconSize.Sm, tint = colors.foreground)
                }
            }
        }
        if (stackAction) action()
    }
}

@Composable
private fun KToastAction(label: String, foreground: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier.kHitTarget().clip(ToastControlShape).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = KoderaTokens.Space.s2),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = foreground,
            style = NativeTypography.mobile.author,
            textDecoration = TextDecoration.Underline,
        )
    }
}

@Composable
internal fun KToastHost(
    visible: Boolean,
    message: String,
    modifier: Modifier = Modifier,
    tone: KToastTone = KToastTone.Neutral,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    val useSlide = !LocalKoderaReduceMotion.current
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = if (useSlide) {
            fadeIn(tween(KoderaMotion.base)) +
                slideInVertically(tween(KoderaMotion.base, easing = KoderaMotion.out)) { height -> height }
        } else {
            fadeIn(snap())
        },
        exit = if (useSlide) {
            fadeOut(tween(KoderaMotion.fast)) +
                slideOutVertically(tween(KoderaMotion.fast, easing = KoderaMotion.out)) { height -> height }
        } else {
            fadeOut(snap())
        },
    ) {
        KToast(message, tone = tone, actionLabel = actionLabel, onAction = onAction, onDismiss = onDismiss)
    }
}
