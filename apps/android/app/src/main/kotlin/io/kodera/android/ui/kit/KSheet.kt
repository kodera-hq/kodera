package io.kodera.android.ui.kit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import io.kodera.android.R
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

private val SheetShape = RoundedCornerShape(
    topStart = KoderaTokens.Radius.xl,
    topEnd = KoderaTokens.Radius.xl,
)

internal fun kSheetScrollsHeader(fontScale: Float, availableHeight: Dp): Boolean =
    fontScale >= 1.5f || availableHeight < 280.dp

@Composable
internal fun KSheetContent(
    modifier: Modifier = Modifier,
    title: String? = null,
    subtitle: String? = null,
    onDismiss: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = LocalKoderaPalette.current
    val hasHeaderText = !title.isNullOrBlank() || !subtitle.isNullOrBlank()

    Surface(modifier.fillMaxWidth(), shape = SheetShape, color = palette.surface, contentColor = palette.ink) {
        BoxWithConstraints {
            val scrollsHeader = kSheetScrollsHeader(LocalDensity.current.fontScale, maxHeight)
            Column {
                if (onDismiss != null || (!scrollsHeader && hasHeaderText)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(
                            horizontal = KoderaTokens.Space.s4,
                            vertical = if (scrollsHeader) KoderaTokens.Space.s1 else KoderaTokens.Space.s3,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s3, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (!scrollsHeader && hasHeaderText) {
                            KSheetHeading(title, subtitle, Modifier.weight(1f))
                        }
                        if (onDismiss != null) {
                            KIconButton(KIconName.Close, stringResource(R.string.kit_sheet_close), onDismiss)
                        }
                    }
                    KListDivider(insetStart = 0.dp)
                }

                Column(
                    modifier = Modifier.weight(1f, fill = false).fillMaxWidth()
                        .verticalScroll(rememberScrollState()).padding(KoderaTokens.Space.s4),
                    verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s4),
                ) {
                    if (scrollsHeader && hasHeaderText) {
                        KSheetHeading(title, subtitle)
                    }
                    content()
                }
            }
        }
    }
}

@Composable
private fun KSheetHeading(title: String?, subtitle: String?, modifier: Modifier = Modifier) {
    val palette = LocalKoderaPalette.current
    Column(modifier) {
        if (!title.isNullOrBlank()) {
            Text(
                text = title,
                modifier = Modifier.semantics { heading() },
                color = palette.ink,
                style = NativeTypography.mobile.headline,
            )
        }
        if (!subtitle.isNullOrBlank()) {
            Text(subtitle, color = palette.ink3, style = NativeTypography.mobile.footnote)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun KSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    subtitle: String? = null,
    skipPartiallyExpanded: Boolean = false,
    securePolicy: SecureFlagPolicy = SecureFlagPolicy.Inherit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = LocalKoderaPalette.current
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = skipPartiallyExpanded),
        shape = SheetShape,
        containerColor = palette.surface,
        contentColor = palette.ink,
        scrimColor = palette.scrim,
        dragHandle = { BottomSheetDefaults.DragHandle(color = palette.ink3) },
        properties = ModalBottomSheetProperties(securePolicy = securePolicy),
    ) {
        KSheetContent(title = title, subtitle = subtitle, onDismiss = onDismissRequest, content = content)
    }
}
