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

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.TimeWindow
import java.text.NumberFormat
import java.time.LocalDate
import java.time.ZoneId

/**
 * Compact bar chart of an app's activity across the active time range:
 * allowed observations in [primary], refused observations stacked above in
 * [tertiary]. Tapping or scrubbing across the bars selects a [TimeWindow];
 * stepping or tapping the active bar clears or shifts focus. Screen readers
 * and keyboard users activate the chart to open a [ModalBottomSheet] picker.
 */
@Composable
internal fun AppDetailActivityChart(
    chart: AppTimelineChart,
    zone: ZoneId,
    today: LocalDate,
    selectedWindow: TimeWindow?,
    onSelectWindow: (TimeWindow?, Long?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val selectedIndex = remember(chart, selectedWindow) {
        if (selectedWindow == null) -1 else chart.bars.indexOfFirst { it.window == selectedWindow }
    }
    var pickerOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val chooseDescription = stringResource(R.string.timeline_chart_choose_period)
    val allLabel = stringResource(R.string.timeline_chart_all_periods)
    val selectedBar = chart.bars.getOrNull(selectedIndex)
    val selectedHeaderLabel = when {
        selectedBar != null -> formatBarPeriod(context, selectedBar, chart.kind, zone, today)
        selectedWindow != null -> formatWindowRange(context, selectedWindow, zone, today)
        else -> null
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            ChartHeader(
                kind = chart.kind,
                selectedBar = selectedBar,
                selectedLabel = selectedHeaderLabel,
                canStepPrevious = selectedIndex > 0,
                canStepNext = selectedIndex in 0 until chart.bars.lastIndex,
                onStepPrevious = {
                    if (selectedIndex > 0) onSelectWindow(chart.bars[selectedIndex - 1].window, chart.generation)
                },
                onStepNext = {
                    if (selectedIndex in 0 until chart.bars.lastIndex) {
                        onSelectWindow(chart.bars[selectedIndex + 1].window, chart.generation)
                    }
                },
                onClear = { onSelectWindow(null, null) },
            )
            ChartPlotArea(
                chart = chart,
                zone = zone,
                selectedWindow = selectedWindow,
                selectedIndex = selectedIndex,
                chooseDescription = chooseDescription,
                currentLabel = selectedHeaderLabel ?: allLabel,
                onOpenPicker = { pickerOpen = true },
                onSelectWindow = { window -> onSelectWindow(window, chart.generation) },
            )
        }
    }

    if (pickerOpen && chart.bars.isNotEmpty()) {
        PeriodPickerSheet(
            chart = chart,
            zone = zone,
            today = today,
            selected = selectedWindow,
            allLabel = allLabel,
            onSelect = { window -> onSelectWindow(window, chart.generation) },
            onDismiss = { pickerOpen = false },
        )
    }
}

@Composable
private fun ChartPlotArea(
    chart: AppTimelineChart,
    zone: ZoneId,
    selectedWindow: TimeWindow?,
    selectedIndex: Int,
    chooseDescription: String,
    currentLabel: String,
    onOpenPicker: () -> Unit,
    onSelectWindow: (TimeWindow?) -> Unit,
) {
    var anchorIndex by remember(chart.bars.size) { mutableIntStateOf(selectedIndex.coerceAtLeast(0)) }
    if (selectedIndex >= 0) anchorIndex = selectedIndex
    // Spatial spring slides the highlight band between bars; effects curve fades emphasis smoothly.
    val animatedIndex by animateFloatAsState(
        targetValue = anchorIndex.toFloat(),
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "timelineChartBandIndex",
    )
    val bandAlpha by animateFloatAsState(
        targetValue = if (selectedIndex >= 0) 1f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "timelineChartBandAlpha",
    )
    val fadedAlpha by animateFloatAsState(
        targetValue = if (selectedIndex >= 0) UNFOCUSED_BAR_ALPHA else 1f,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "timelineChartFade",
    )
    val maxTotal = remember(chart) { chart.bars.maxOfOrNull { it.total }?.coerceAtLeast(1L) ?: 1L }

    Box(Modifier.padding(top = 8.dp)) {
        // Keep only the chronological plot and axis in LTR; sheets follow ambient direction.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column {
                ChartBarCanvas(
                    bars = chart.bars,
                    selectedWindow = selectedWindow,
                    animatedIndex = animatedIndex,
                    bandAlpha = bandAlpha,
                    fadedAlpha = fadedAlpha,
                    maxTotal = maxTotal,
                    chooseDescription = chooseDescription,
                    currentLabel = currentLabel,
                    onSelectWindow = onSelectWindow,
                    onOpenPicker = onOpenPicker,
                )
                ChartAxisLabels(chart, selectedWindow, zone, Modifier.padding(top = 8.dp))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ChartHeader(
    kind: ActivityBucketKind,
    selectedBar: AppTimelineChartBar?,
    selectedLabel: String?,
    canStepPrevious: Boolean,
    canStepNext: Boolean,
    onStepPrevious: () -> Unit,
    onStepNext: () -> Unit,
    onClear: () -> Unit,
) {
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = selectedLabel != null,
        transitionSpec = {
            val enter = fadeIn(motion.defaultEffectsSpec()) +
                slideInVertically(motion.fastSpatialSpec()) { -it / 4 }
            enter togetherWith fadeOut(motion.fastEffectsSpec()) using
                SizeTransform(clip = false) { _, _ -> motion.defaultSpatialSpec() }
        },
        label = "timelineChartHeader",
    ) { hasSelection ->
        if (hasSelection && selectedLabel != null) {
            SelectedPeriodHeader(
                label = selectedLabel,
                bar = selectedBar,
                canStepPrevious = canStepPrevious,
                canStepNext = canStepNext,
                onStepPrevious = onStepPrevious,
                onStepNext = onStepNext,
                onClear = onClear,
            )
        } else {
            DefaultChartHeader(kind)
        }
    }
}

@Composable
private fun DefaultChartHeader(kind: ActivityBucketKind) {
    val titleRes = when (kind) {
        ActivityBucketKind.HOUR -> R.string.timeline_chart_hourly
        ActivityBucketKind.DAY -> R.string.timeline_chart_daily
        ActivityBucketKind.MULTI_DAY -> R.string.timeline_chart_activity
    }
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Text(
            text = stringResource(titleRes),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(end = 12.dp),
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LegendChip(MaterialTheme.colorScheme.primary, stringResource(R.string.timeline_chart_allowed))
            LegendChip(MaterialTheme.colorScheme.tertiary, stringResource(R.string.timeline_chart_denied))
        }
    }
}

@Composable
private fun SelectedPeriodHeader(
    label: String,
    bar: AppTimelineChartBar?,
    canStepPrevious: Boolean,
    canStepNext: Boolean,
    onStepPrevious: () -> Unit,
    onStepNext: () -> Unit,
    onClear: () -> Unit,
) {
    val locale = LocalLocale.current.platformLocale
    val numbers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = TABULAR_FIGURES),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (bar != null) {
                    IconButton(onClick = onStepPrevious, enabled = canStepPrevious) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowLeft,
                            contentDescription = stringResource(R.string.timeline_chart_previous_period),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(onClick = onStepNext, enabled = canStepNext) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                            contentDescription = stringResource(R.string.timeline_chart_next_period),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                IconButton(onClick = onClear) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.timeline_chart_view_all),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        if (bar != null) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CountDot(
                    color = MaterialTheme.colorScheme.primary,
                    text = stringResource(R.string.timeline_chart_allowed_count, numbers.format(bar.allowed)),
                )
                if (bar.denied > 0L) {
                    CountDot(
                        color = MaterialTheme.colorScheme.tertiary,
                        text = stringResource(R.string.timeline_chart_denied_count, numbers.format(bar.denied)),
                    )
                }
            }
        }
    }
}

@Composable
private fun CountDot(color: Color, text: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(color),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TABULAR_FIGURES),
            color = color,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun LegendChip(color: Color, label: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(color),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PeriodPickerSheet(
    chart: AppTimelineChart,
    zone: ZoneId,
    today: LocalDate,
    selected: TimeWindow?,
    allLabel: String,
    onSelect: (TimeWindow?) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val locale = LocalLocale.current.platformLocale
    val numbers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val populatedBars = remember(chart) { chart.bars.asReversed().filter { it.total > 0L } }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
        ) {
            item(key = "header") {
                Text(
                    text = stringResource(R.string.timeline_chart_choose_period),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                )
            }
            item(key = "all") {
                val isSelected = selected == null
                ListItem(
                    selected = isSelected,
                    onClick = {
                        onDismiss()
                        onSelect(null)
                    },
                    modifier = Modifier.semantics { this.selected = isSelected },
                    shapes = ListItemDefaults.segmentedShapes(0, populatedBars.size + 1),
                    colors = ListItemDefaults.segmentedColors(),
                    trailingContent = if (isSelected) {
                        { Icon(Icons.Filled.Check, contentDescription = null) }
                    } else {
                        null
                    },
                ) {
                    Text(allLabel)
                }
            }
            itemsIndexed(populatedBars, key = { _, bar -> "${bar.window.since}:${bar.window.until}" }) { index, bar ->
                val isSelected = bar.window == selected
                ListItem(
                    selected = isSelected,
                    onClick = {
                        onDismiss()
                        onSelect(bar.window.takeIf { !isSelected })
                    },
                    modifier = Modifier.semantics { this.selected = isSelected },
                    shapes = ListItemDefaults.segmentedShapes(index + 1, populatedBars.size + 1),
                    colors = ListItemDefaults.segmentedColors(),
                    supportingContent = {
                        Text(
                            text = stringResource(
                                R.string.timeline_chart_period_counts,
                                numbers.format(bar.allowed),
                                numbers.format(bar.denied),
                            ),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = TABULAR_FIGURES),
                        )
                    },
                    trailingContent = if (isSelected) {
                        { Icon(Icons.Filled.Check, contentDescription = null) }
                    } else {
                        null
                    },
                ) {
                    Text(formatBarPeriod(context, bar, chart.kind, zone, today))
                }
            }
        }
    }
}

private const val UNFOCUSED_BAR_ALPHA = 0.3f
private const val TABULAR_FIGURES = "tnum"
