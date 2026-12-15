package io.kodera.android.ui.kit

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import kotlin.math.roundToInt

/** Measures one main child and an optional trailing child in reading order. */
@Composable
internal fun KInlineCappedTrailingLayout(
    spacing: Dp,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 0.dp,
    verticalAlignment: Alignment.Vertical = Alignment.CenterVertically,
    capTrailing: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    main: @Composable () -> Unit,
) {
    val policy = remember(spacing, horizontalPadding, verticalAlignment, capTrailing) {
        object : MeasurePolicy {
            override fun MeasureScope.measure(
                measurables: List<Measurable>,
                constraints: Constraints,
            ): MeasureResult {
                val padding = horizontalPadding.roundToPx()
                val inner = constraints.offset(horizontal = -2 * padding).copy(minWidth = 0, minHeight = 0)
                val trailingLimit = if (capTrailing && constraints.hasBoundedWidth) {
                    (constraints.maxWidth * 0.42f).roundToInt().coerceAtMost(inner.maxWidth)
                } else {
                    inner.maxWidth
                }
                val end = measurables.getOrNull(1)?.measure(inner.copy(maxWidth = trailingLimit))
                val endWidth = end?.width ?: 0
                val gap = if (end != null) spacing.roundToPx().coerceAtMost(inner.maxWidth - endWidth) else 0
                val mainWidth = if (inner.hasBoundedWidth) inner.maxWidth - endWidth - gap else Constraints.Infinity
                val start = measurables[0].measure(
                    inner.copy(minWidth = if (inner.hasBoundedWidth) mainWidth else 0, maxWidth = mainWidth),
                )
                val width = constraints.constrainWidth(2 * padding + start.width + gap + endWidth)
                val height = constraints.constrainHeight(maxOf(start.height, end?.height ?: 0))
                return layout(width, height) {
                    start.placeRelative(padding, verticalAlignment.align(start.height, height))
                    end?.placeRelative(padding + start.width + gap, verticalAlignment.align(end.height, height))
                }
            }

            override fun IntrinsicMeasureScope.minIntrinsicHeight(
                measurables: List<IntrinsicMeasurable>,
                width: Int,
            ): Int = intrinsicHeight(measurables, width, useMin = true)

            override fun IntrinsicMeasureScope.maxIntrinsicHeight(
                measurables: List<IntrinsicMeasurable>,
                width: Int,
            ): Int = intrinsicHeight(measurables, width, useMin = false)

            private fun IntrinsicMeasureScope.intrinsicHeight(
                measurables: List<IntrinsicMeasurable>,
                width: Int,
                useMin: Boolean,
            ): Int {
                val main = measurables.firstOrNull() ?: return 0
                val end = measurables.getOrNull(1)
                if (width == Constraints.Infinity) {
                    val mainH = if (useMin) main.minIntrinsicHeight(width) else main.maxIntrinsicHeight(width)
                    val endH = end?.let { if (useMin) it.minIntrinsicHeight(width) else it.maxIntrinsicHeight(width) } ?: 0
                    return maxOf(mainH, endH)
                }
                val padding = horizontalPadding.roundToPx()
                val innerWidth = (width - 2 * padding).coerceAtLeast(0)
                val trailingLimit = if (capTrailing) {
                    (width * 0.42f).roundToInt().coerceAtMost(innerWidth)
                } else {
                    innerWidth
                }
                val endWidth = end?.let {
                    val raw = if (useMin) it.minIntrinsicWidth(Constraints.Infinity) else it.maxIntrinsicWidth(Constraints.Infinity)
                    raw.coerceIn(0, trailingLimit)
                } ?: 0
                val gap = if (end != null) spacing.roundToPx().coerceAtMost((innerWidth - endWidth).coerceAtLeast(0)) else 0
                val mainWidth = (innerWidth - endWidth - gap).coerceAtLeast(0)
                val mainH = if (useMin) main.minIntrinsicHeight(mainWidth) else main.maxIntrinsicHeight(mainWidth)
                val endH = end?.let { if (useMin) it.minIntrinsicHeight(endWidth) else it.maxIntrinsicHeight(endWidth) } ?: 0
                return maxOf(mainH, endH)
            }
        }
    }

    Layout(
        modifier = modifier,
        content = {
            main()
            trailing?.invoke()
        },
        measurePolicy = policy,
    )
}
