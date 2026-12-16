/*
 * Copyright (C) 2026 Mercury Li
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 3 as
 * published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package li.mercury.bigbrother.feature.appdetail.impl

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.TimeWindow
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

private data class BarGeometry(val barWidth: Float, val gap: Float) {
    fun leftOf(index: Float): Float = index * (barWidth + gap)
    fun centerOf(index: Int): Float = index * (barWidth + gap) + barWidth / 2f
}

private fun barGeometry(totalWidth: Float, count: Int, density: Float): BarGeometry {
    val gapDp = when {
        count <= 8 -> 10f
        count <= 16 -> 6f
        else -> 3f
    }
    val gap = gapDp * density
    val barWidth = ((totalWidth - gap * (count - 1)) / count).coerceAtLeast(2f * density)
    return BarGeometry(barWidth, gap)
}

@Composable
internal fun ChartBarCanvas(
    bars: List<AppTimelineChartBar>,
    selectedWindow: TimeWindow?,
    animatedIndex: Float,
    bandAlpha: Float,
    fadedAlpha: Float,
    maxTotal: Long,
    chooseDescription: String,
    currentLabel: String,
    onSelectWindow: (TimeWindow?) -> Unit,
    onOpenPicker: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(CHART_HEIGHT)
            .chartSelection(bars, selectedWindow, haptics, onSelectWindow, chooseDescription, currentLabel, onOpenPicker),
    ) {
        drawActivityBars(
            bars = bars,
            animatedIndex = animatedIndex,
            bandAlpha = bandAlpha,
            fadedAlpha = fadedAlpha,
            maxTotal = maxTotal,
            allowedColor = colors.primary,
            deniedColor = colors.tertiary,
            bandColor = colors.secondaryContainer,
            axisColor = colors.outlineVariant,
        )
    }
}

private fun Modifier.chartSelection(
    bars: List<AppTimelineChartBar>,
    selected: TimeWindow?,
    haptics: HapticFeedback,
    onSelect: (TimeWindow?) -> Unit,
    description: String,
    currentPeriod: String,
    onOpenPicker: () -> Unit,
): Modifier {
    if (bars.isEmpty()) return this
    return clickable(role = Role.Button, onClick = onOpenPicker)
        .semantics {
            contentDescription = description
            stateDescription = currentPeriod
        }
        .pointerInput(bars, selected) {
            detectTapGestures { offset ->
                val index = barIndexAt(offset.x, size.width.toFloat(), bars.size, density)
                val tapped = bars[index].window
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onSelect(tapped.takeIf { it != selected })
            }
        }
        .pointerInput(bars) {
            var lastDragged = -1
            detectHorizontalDragGestures(
                onDragStart = { offset ->
                    val index = barIndexAt(offset.x, size.width.toFloat(), bars.size, density)
                    lastDragged = index
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onSelect(bars[index].window)
                },
                onDragEnd = { lastDragged = -1 },
                onDragCancel = { lastDragged = -1 },
                onHorizontalDrag = { change, _ ->
                    change.consume()
                    val index = barIndexAt(change.position.x, size.width.toFloat(), bars.size, density)
                    if (index != lastDragged) {
                        lastDragged = index
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelect(bars[index].window)
                    }
                },
            )
        }
}

private fun barIndexAt(x: Float, width: Float, count: Int, density: Float): Int {
    val geom = barGeometry(width, count, density)
    val step = geom.barWidth + geom.gap
    return ((x + geom.gap / 2f) / step).toInt().coerceIn(0, count - 1)
}

private fun DrawScope.drawActivityBars(
    bars: List<AppTimelineChartBar>,
    animatedIndex: Float,
    bandAlpha: Float,
    fadedAlpha: Float,
    maxTotal: Long,
    allowedColor: Color,
    deniedColor: Color,
    bandColor: Color,
    axisColor: Color,
) {
    if (bars.isEmpty()) return
    val geom = barGeometry(size.width, bars.size, density)
    val radius = (geom.barWidth / 2f).coerceAtMost(4.dp.toPx())
    val minHeight = 4.dp.toPx()
    val deniedGap = 1.5.dp.toPx()
    val bottomPadding = 2.dp.toPx()
    val maxBarHeight = (size.height - bottomPadding - 2.dp.toPx()).coerceAtLeast(minHeight)

    drawLine(
        color = axisColor,
        start = Offset(0f, size.height - bottomPadding),
        end = Offset(size.width, size.height - bottomPadding),
        strokeWidth = 1.dp.toPx(),
    )

    if (bandAlpha > 0.01f) {
        val bandLeft = (geom.leftOf(animatedIndex) - geom.gap * 0.35f).coerceAtLeast(0f)
        val bandWidth = (geom.barWidth + geom.gap * 0.7f).coerceAtMost(size.width - bandLeft)
        drawRoundRect(
            color = bandColor.copy(alpha = 0.65f * bandAlpha),
            topLeft = Offset(bandLeft, 0f),
            size = Size(bandWidth, size.height - bottomPadding),
            cornerRadius = CornerRadius(6.dp.toPx()),
        )
    }

    bars.forEachIndexed { index, bar ->
        val total = bar.total
        if (total <= 0L) return@forEachIndexed
        val x = geom.leftOf(index.toFloat())
        // Interpolate emphasis by distance to the sliding selection band so bar switches transition smoothly.
        val emphasis = (1f - abs(index - animatedIndex)).coerceIn(0f, 1f)
        val alpha = fadedAlpha + (1f - fadedAlpha) * emphasis
        val scaledHeight = (total.toDouble() / maxTotal.toDouble() * maxBarHeight).toFloat().coerceAtLeast(minHeight)
        val baseline = size.height - bottomPadding

        if (bar.denied > 0L && bar.allowed > 0L) {
            val deniedHeight = max(minHeight * 0.75f, scaledHeight * (bar.denied.toFloat() / total.toFloat()))
            val allowedHeight = (scaledHeight - deniedHeight - deniedGap).coerceAtLeast(minHeight * 0.75f)
            drawRoundRect(
                color = allowedColor.copy(alpha = alpha),
                topLeft = Offset(x, baseline - allowedHeight),
                size = Size(geom.barWidth, allowedHeight),
                cornerRadius = CornerRadius(radius),
            )
            drawRoundRect(
                color = deniedColor.copy(alpha = alpha),
                topLeft = Offset(x, (baseline - allowedHeight - deniedGap - deniedHeight).coerceAtLeast(0f)),
                size = Size(geom.barWidth, deniedHeight),
                cornerRadius = CornerRadius(radius),
            )
        } else {
            val fill = if (bar.denied > 0L) deniedColor else allowedColor
            drawRoundRect(
                color = fill.copy(alpha = alpha),
                topLeft = Offset(x, baseline - scaledHeight),
                size = Size(geom.barWidth, scaledHeight),
                cornerRadius = CornerRadius(radius),
            )
        }
    }
}

@Composable
internal fun ChartAxisLabels(
    chart: AppTimelineChart,
    selected: TimeWindow?,
    zone: ZoneId,
    modifier: Modifier = Modifier,
) {
    val bars = chart.bars
    if (bars.isEmpty()) return
    val context = LocalContext.current
    val density = LocalDensity.current
    val sparse = density.fontScale >= 1.3f
    val style = MaterialTheme.typography.labelSmall
    val defaultColor = MaterialTheme.colorScheme.onSurfaceVariant
    val selectedColor = MaterialTheme.colorScheme.primary

    val indices = remember(chart.kind, bars.size, sparse) {
        when {
            chart.kind == ActivityBucketKind.DAY && bars.size <= 8 && !sparse -> bars.indices.toList()
            bars.size < 2 -> listOf(0)
            sparse -> listOf(0, bars.size / 2, bars.lastIndex).distinct()
            else -> listOf(0, bars.size / 4, bars.size / 2, bars.size * 3 / 4, bars.lastIndex).distinct()
        }
    }
    val labels = indices.map { idx ->
        val isLastHour = idx == bars.lastIndex && chart.kind == ActivityBucketKind.HOUR
        val text = if (isLastHour) {
            stringResource(R.string.timeline_chart_now)
        } else {
            formatBarAxisTick(context, bars[idx], chart.kind, zone)
        }
        Triple(idx, text, bars[idx].window == selected)
    }

    // Place each tick using the exact bar centers from barGeometry() so labels stay aligned.
    Layout(
        modifier = modifier.fillMaxWidth(),
        content = {
            labels.forEach { (_, text, chosen) ->
                Text(
                    text = text,
                    style = if (chosen) style.copy(fontWeight = FontWeight.SemiBold) else style,
                    color = if (chosen) selectedColor else defaultColor,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val geom = barGeometry(width.toFloat(), bars.size, density.density)
        val slotWidth = (width / labels.size.coerceAtLeast(1)).coerceAtLeast(1)
        val childConstraints = constraints.copy(minWidth = 0, maxWidth = slotWidth)
        val placeables = measurables.map { it.measure(childConstraints) }
        val height = placeables.maxOfOrNull { it.height } ?: 0
        layout(width, height) {
            placeables.forEachIndexed { i, placeable ->
                val barIndex = labels[i].first
                val x = when {
                    i == 0 && barIndex == 0 && labels.size < bars.size -> 0

                    i == labels.lastIndex && barIndex == bars.lastIndex && labels.size < bars.size ->
                        (width - placeable.width).coerceAtLeast(0)

                    else -> (geom.centerOf(barIndex) - placeable.width / 2f)
                        .roundToInt()
                        .coerceIn(0, (width - placeable.width).coerceAtLeast(0))
                }
                placeable.placeRelative(x, 0)
            }
        }
    }
}

private val CHART_HEIGHT = 64.dp
