package io.kodera.android.ui.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

@Composable
internal fun KUnreadDot(modifier: Modifier = Modifier, contentDescription: String? = null) {
    Box(
        modifier = modifier.size(KoderaTokens.Mobile.Badge.dot)
            .background(LocalKoderaPalette.current.ink, CircleShape)
            .clearAndSetSemantics {
                if (contentDescription != null) this.contentDescription = contentDescription
            },
    )
}

internal fun kFormatBadgeCount(count: Int): String? = when {
    count <= 0 -> null
    count > 99 -> "99+"
    else -> count.toString()
}

@Composable
internal fun KMentionBadge(
    count: Int,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    val label = kFormatBadgeCount(count) ?: return
    val palette = LocalKoderaPalette.current
    val badge = KoderaTokens.Mobile.Badge
    val accessibility = if (contentDescription != null) {
        Modifier.clearAndSetSemantics { this.contentDescription = contentDescription }
    } else {
        Modifier
    }

    Box(
        modifier = modifier.sizeIn(minWidth = badge.minSize, minHeight = badge.minSize)
            .background(palette.action, RoundedCornerShape(KoderaTokens.Radius.full))
            .padding(horizontal = badge.padX)
            .then(accessibility),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = palette.onInverse,
            style = NativeTypography.mobile.caption.copy(fontFeatureSettings = "tnum"),
            maxLines = 1,
            softWrap = false,
        )
    }
}
