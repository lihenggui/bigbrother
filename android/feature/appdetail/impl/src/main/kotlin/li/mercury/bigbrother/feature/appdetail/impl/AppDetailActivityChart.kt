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

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.TimeWindow
import java.text.NumberFormat
import java.time.LocalDate
import java.time.ZoneId

/**
 * Compact bar chart of an app's activity across the active time range:
 * allowed observations in [primary], refused observations stacked above in
 * [tertiary]. Direct taps on the bars and the accessible period-picker button
 * both select a [TimeWindow]; tapping the chosen bar or "View all" clears focus.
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
    var menuOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val chooseDescription = stringResource(R.string.timeline_chart_choose_period)
    val allLabel = stringResource(R.string.timeline_chart_all_periods)
    val selectedHeaderLabel = when {
        selectedIndex >= 0 -> formatBarHeaderLabel(context, chart.bars[selectedIndex], chart.kind, zone, today)
        selectedWindow != null -> formatWindowRange(context, selectedWindow, zone, today)
        else -> null
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 12.dp)) {
            ChartHeader(
                kind = chart.kind,
                selectedLabel = selectedHeaderLabel,
                chooseDescription = chooseDescription,
                onOpenMenu = { menuOpen = true },
                // Clearing via the explicit "View all" button always succeeds even for an unmatched focus.
                onClear = { onSelectWindow(null, null) },
            )
            ChartPlotArea(
                chart = chart,
                zone = zone,
                today = today,
                selectedWindow = selectedWindow,
                selectedIndex = selectedIndex,
                menuOpen = menuOpen,
                chooseDescription = chooseDescription,
                allLabel = allLabel,
                currentLabel = selectedHeaderLabel ?: allLabel,
                onOpenMenu = { menuOpen = true },
                onDismissMenu = { menuOpen = false },
                onSelectWindow = { window -> onSelectWindow(window, chart.generation) },
            )
        }
    }
}

@Composable
private fun ChartPlotArea(
    chart: AppTimelineChart,
    zone: ZoneId,
    today: LocalDate,
    selectedWindow: TimeWindow?,
    selectedIndex: Int,
    menuOpen: Boolean,
    chooseDescription: String,
    allLabel: String,
    currentLabel: String,
    onOpenMenu: () -> Unit,
    onDismissMenu: () -> Unit,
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

    Box(Modifier.padding(top = 6.dp, end = 4.dp)) {
        // Keep only the chronological plot and axis in LTR; menus follow ambient direction.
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
                    onOpenMenu = onOpenMenu,
                )
                ChartAxisLabels(chart, selectedWindow, zone, Modifier.padding(top = 6.dp))
            }
        }
        if (menuOpen && chart.bars.isNotEmpty()) {
            PeriodSelectionMenu(
                chart = chart,
                zone = zone,
                today = today,
                selected = selectedWindow,
                allLabel = allLabel,
                onSelect = onSelectWindow,
                onDismiss = onDismissMenu,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChartHeader(
    kind: ActivityBucketKind,
    selectedLabel: String?,
    chooseDescription: String,
    onOpenMenu: () -> Unit,
    onClear: () -> Unit,
) {
    val titleRes = when (kind) {
        ActivityBucketKind.HOUR -> R.string.timeline_chart_hourly
        ActivityBucketKind.DAY -> R.string.timeline_chart_daily
        ActivityBucketKind.MULTI_DAY -> R.string.timeline_chart_activity
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(2.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(titleRes),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 8.dp),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (selectedLabel != null) {
                Text(
                    text = stringResource(R.string.timeline_chart_only, selectedLabel),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                TextButton(
                    onClick = onClear,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Text(
                        text = stringResource(R.string.timeline_chart_view_all),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            } else {
                LegendChip(MaterialTheme.colorScheme.primary, stringResource(R.string.timeline_chart_allowed))
                LegendChip(MaterialTheme.colorScheme.tertiary, stringResource(R.string.timeline_chart_denied))
            }
            // Keep the period picker accessible whether or not a period is already focused.
            IconButton(onClick = onOpenMenu) {
                Icon(
                    imageVector = Icons.Outlined.DateRange,
                    contentDescription = chooseDescription,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun LegendChip(color: Color, label: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(end = 4.dp),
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

@Composable
private fun PeriodSelectionMenu(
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
    DropdownMenu(expanded = true, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            modifier = Modifier.semantics { this.selected = selected == null },
            text = { Text(allLabel) },
            onClick = {
                onDismiss()
                onSelect(null)
            },
        )
        chart.bars.forEach { bar ->
            val isSelected = bar.window == selected
            DropdownMenuItem(
                modifier = Modifier.semantics { this.selected = isSelected },
                text = {
                    Column {
                        Text(formatBarPeriod(context, bar, chart.kind, zone, today))
                        Text(
                            text = stringResource(
                                R.string.timeline_chart_period_counts,
                                numbers.format(bar.allowed),
                                numbers.format(bar.denied),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                onClick = {
                    onDismiss()
                    onSelect(bar.window.takeIf { !isSelected })
                },
            )
        }
    }
}

private const val UNFOCUSED_BAR_ALPHA = 0.3f
