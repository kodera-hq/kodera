package io.kodera.android.ui.kit

import android.provider.Settings
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import io.kodera.android.ui.theme.KoderaMotion
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

@Composable
internal fun KEmptyState(
    icon: KIconName,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val palette = LocalKoderaPalette.current
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3),
    ) {
        Box(
            modifier = Modifier.size(KoderaTokens.Mobile.Avatar.xl + KoderaTokens.Space.s2)
                .background(palette.muted, CircleShape)
                .testTag("empty-state-icon"),
            contentAlignment = Alignment.Center,
        ) {
            KIcon(icon, contentDescription = null, size = KIconSize.Xl, tint = palette.ink3)
        }
        Text(
            text = title,
            modifier = Modifier.semantics { heading() },
            color = palette.ink,
            textAlign = TextAlign.Center,
            style = NativeTypography.mobile.headline,
        )
        Text(body, color = palette.ink2, textAlign = TextAlign.Center, style = NativeTypography.mobile.footnote)
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            KButton(label = actionLabel, onClick = onAction, variant = KButtonVariant.Primary, size = KButtonSize.Lg)
        }
    }
}

@Composable
internal fun KSkeleton(
    modifier: Modifier = Modifier,
    width: Dp? = null,
    height: Dp = KoderaTokens.Space.s4,
    cornerRadius: Dp = KoderaTokens.Radius.sm,
    animate: Boolean? = null,
) {
    val palette = LocalKoderaPalette.current
    val context = LocalContext.current
    val shouldAnimate = animate ?: remember(context) {
        val scale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        KoderaMotion.shouldAnimate(scale)
    }
    val pulse = if (shouldAnimate) {
        rememberInfiniteTransition(label = "skeleton").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = KoderaMotion.slow * 3, easing = KoderaMotion.curtain),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "skeleton pulse",
        )
    } else {
        null
    }

    val widthModifier = if (width != null) Modifier.width(width) else Modifier.fillMaxWidth()
    Box(
        modifier = modifier.then(widthModifier).height(height)
            .drawWithCache {
                val radius = CornerRadius(cornerRadius.toPx())
                onDrawBehind {
                    val color = if (pulse == null) palette.muted else lerp(palette.muted, palette.muted2, pulse.value)
                    drawRoundRect(color, cornerRadius = radius)
                }
            }
            .clearAndSetSemantics {},
    )
}
