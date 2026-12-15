package io.kodera.android.ui.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

internal enum class KBannerTone { Info, Warn, Error, Ok }

@Composable
internal fun KBanner(
    message: String,
    tone: KBannerTone,
    modifier: Modifier = Modifier,
    icon: KIconName? = null,
    actionLabel: String? = null,
    announce: Boolean = tone == KBannerTone.Warn || tone == KBannerTone.Error,
    onAction: (() -> Unit)? = null,
) {
    val palette = LocalKoderaPalette.current
    val (container, content, defaultIcon) = when (tone) {
        KBannerTone.Info -> Triple(palette.accentSoft, palette.accentInk, KIconName.Info)
        KBannerTone.Warn -> Triple(palette.warnSoft, palette.warnInk, KIconName.Warning)
        KBannerTone.Error -> Triple(palette.badSoft, palette.badInk, KIconName.Warning)
        KBannerTone.Ok -> Triple(palette.okSoft, palette.okInk, KIconName.Check)
    }
    val announcement = if (announce) {
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    } else {
        Modifier
    }

    val bannerModifier = modifier.heightIn(min = KoderaTokens.Mobile.Row.member)
        .background(container, RoundedCornerShape(KoderaTokens.Radius.md))
        .padding(KoderaTokens.Space.s3)
        .then(announcement)
    val spacing = Arrangement.spacedBy(KoderaTokens.Space.s2)
    val messageContent: @Composable RowScope.() -> Unit = {
        KIcon(icon ?: defaultIcon, contentDescription = null, size = KIconSize.Md, tint = content)
        Text(message, modifier = Modifier.weight(1f), color = content, style = NativeTypography.mobile.footnote)
    }
    val action: (@Composable () -> Unit)? = if (!actionLabel.isNullOrBlank() && onAction != null) {
        {
            KButton(label = actionLabel, onClick = onAction, variant = KButtonVariant.Tertiary, size = KButtonSize.Sm)
        }
    } else {
        null
    }

    if (action != null && LocalDensity.current.fontScale >= 1.5f) {
        Column(modifier = bannerModifier, verticalArrangement = spacing) {
            Row(horizontalArrangement = spacing, verticalAlignment = Alignment.CenterVertically, content = messageContent)
            action()
        }
    } else {
        Row(modifier = bannerModifier, horizontalArrangement = spacing, verticalAlignment = Alignment.CenterVertically) {
            messageContent()
            action?.invoke()
        }
    }
}
