package io.kodera.android.ui.kit

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import io.kodera.android.ui.theme.LocalKoderaElevation
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.nativeElevation
import io.kodera.tokens.KoderaTokens

@Composable
internal fun KCard(
    modifier: Modifier = Modifier,
    elevated: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(KoderaTokens.Space.s4),
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(KoderaTokens.Space.s3),
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val shape = RoundedCornerShape(KoderaTokens.Radius.lg)
    val layer = if (elevated) LocalKoderaElevation.current.raised.firstOrNull() else null
    val surfaceModifier = if (layer != null) {
        modifier.shadow(
            elevation = layer.nativeElevation,
            shape = shape,
            clip = false,
            ambientColor = layer.color,
            spotColor = layer.color,
        )
    } else {
        modifier
    }

    Surface(
        modifier = surfaceModifier,
        color = palette.surface,
        contentColor = palette.ink,
        shape = shape,
        border = BorderStroke(KoderaTokens.Mobile.Border.hairline, palette.borderSoft),
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            verticalArrangement = verticalArrangement,
            content = content,
        )
    }
}
