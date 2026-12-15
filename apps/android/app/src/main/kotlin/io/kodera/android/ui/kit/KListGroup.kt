package io.kodera.android.ui.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

@Composable
internal fun KListDivider(
    modifier: Modifier = Modifier,
    insetStart: Dp = KoderaTokens.Space.s4,
) {
    val hairline = with(LocalDensity.current) { 1f.toDp() }
    Box(
        modifier = modifier.fillMaxWidth()
            .padding(start = insetStart)
            .height(hairline)
            .background(LocalKoderaPalette.current.borderSoft)
            .clearAndSetSemantics {},
    )
}

@Composable
internal fun KListGroup(
    modifier: Modifier = Modifier,
    header: String? = null,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s2),
    ) {
        if (!header.isNullOrBlank()) {
            KSectionHeader(header)
        }
        KCard(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(),
            verticalArrangement = Arrangement.Top,
            content = content,
        )
        if (!footer.isNullOrBlank()) {
            Text(
                text = footer,
                modifier = Modifier.padding(horizontal = KoderaTokens.Space.s4),
                color = LocalKoderaPalette.current.ink3,
                style = NativeTypography.mobile.footnote,
            )
        }
    }
}
