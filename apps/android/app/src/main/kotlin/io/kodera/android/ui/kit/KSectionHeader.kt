package io.kodera.android.ui.kit

import android.provider.Settings
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import io.kodera.android.R
import io.kodera.android.ui.theme.KoderaMotion
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

@Composable
internal fun KSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    isCollapsed: Boolean? = null,
    onToggle: (() -> Unit)? = null,
    trailingIcon: KIconName = KIconName.Add,
    trailingContentDescription: String? = null,
    onTrailingAction: (() -> Unit)? = null,
) {
    val palette = LocalKoderaPalette.current
    val locale = LocalLocale.current.platformLocale
    val wraps = LocalDensity.current.fontScale >= 1.5f
    val sectionState = when (isCollapsed) {
        true -> stringResource(R.string.kit_section_collapsed)
        false -> stringResource(R.string.kit_section_expanded)
        null -> null
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val labelModifier = if (onToggle != null) {
            Modifier.weight(1f).kHitTarget().clickable(role = Role.Button, onClick = onToggle)
        } else {
            Modifier.weight(1f).heightIn(min = KoderaTokens.Mobile.Row.sectionHeader)
        }
        Row(
            modifier = labelModifier
                .semantics(mergeDescendants = true) {
                    heading()
                    if (sectionState != null) stateDescription = sectionState
                }
                .padding(start = KoderaTokens.Space.s4, end = KoderaTokens.Space.s2),
            horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isCollapsed != null) {
                val context = LocalContext.current
                val shouldAnimate = remember(context) {
                    val scale = Settings.Global.getFloat(
                        context.contentResolver,
                        Settings.Global.ANIMATOR_DURATION_SCALE,
                        1f,
                    )
                    KoderaMotion.shouldAnimate(scale)
                }
                val collapsedRotation = if (LocalLayoutDirection.current == LayoutDirection.Rtl) 90f else -90f
                val rotation by animateFloatAsState(
                    targetValue = if (isCollapsed) collapsedRotation else 0f,
                    animationSpec = if (shouldAnimate) tween(KoderaMotion.fast, easing = KoderaMotion.out) else snap(),
                    label = "section chevron",
                )
                KIcon(
                    icon = KIconName.ChevronDown,
                    contentDescription = null,
                    modifier = Modifier.rotate(rotation),
                    size = KIconSize.Sm,
                    tint = palette.ink3,
                )
            }
            Text(
                text = title.uppercase(locale),
                color = palette.ink3,
                style = NativeTypography.mobile.sectionLabel,
                maxLines = if (wraps) Int.MAX_VALUE else 1,
                overflow = if (wraps) TextOverflow.Clip else TextOverflow.Ellipsis,
            )
        }
        if (!trailingContentDescription.isNullOrBlank() && onTrailingAction != null) {
            KIconButton(trailingIcon, trailingContentDescription, onTrailingAction)
        }
    }
}
