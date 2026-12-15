package io.kodera.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import io.kodera.android.R
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KIcon
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KIconSize
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

@Composable
internal fun VoiceSoonSheet(channelName: String, onDismiss: () -> Unit) {
    val palette = LocalKoderaPalette.current
    KSheet(onDismissRequest = onDismiss, title = stringResource(R.string.channel_voice_soon_title), skipPartiallyExpanded = true) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
        ) {
            KIcon(
                KIconName.Speaker,
                contentDescription = null,
                modifier = Modifier.background(palette.accentSoft, CircleShape).padding(KoderaTokens.Space.s4),
                size = KIconSize.Xl,
                tint = palette.accentInk,
            )
            Text(
                stringResource(R.string.channel_voice_soon_message, channelName),
                style = NativeTypography.mobile.body,
                color = palette.ink2,
                textAlign = TextAlign.Center,
            )
            KButton(label = stringResource(R.string.kit_sheet_close), onClick = onDismiss, fullWidth = true)
        }
    }
}
