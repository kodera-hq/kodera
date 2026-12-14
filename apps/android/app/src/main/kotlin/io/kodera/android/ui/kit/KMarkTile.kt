package io.kodera.android.ui.kit

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import io.kodera.android.R
import io.kodera.tokens.KoderaTokens

internal enum class KMarkTileSize(val side: Dp) {
    Sm(KoderaTokens.Mobile.Avatar.md),
    Md(KoderaTokens.Mobile.Row.channel),
    Lg(KoderaTokens.Mobile.Avatar.xl),
}

@Composable
internal fun KMarkTile(
    modifier: Modifier = Modifier,
    size: KMarkTileSize = KMarkTileSize.Md,
    contentDescription: String? = null,
) {
    Box(
        modifier = modifier.size(size.side)
            .background(KoderaTokens.dark.page, RoundedCornerShape(size.side * 0.22f)),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(R.drawable.kodera_monogram),
            contentDescription = contentDescription,
            modifier = Modifier.size(size.side * 0.60f),
            colorFilter = ColorFilter.tint(KoderaTokens.dark.onInverse),
        )
    }
}
