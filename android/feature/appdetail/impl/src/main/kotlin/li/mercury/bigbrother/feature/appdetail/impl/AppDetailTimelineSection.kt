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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.ui.LoadFailureMessage
import li.mercury.bigbrother.core.ui.Message
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.failureTitle
import java.time.LocalDate
import java.time.ZoneId
import li.mercury.bigbrother.core.ui.R as UiR

@Composable
internal fun TimelinePagingEffect(
    mode: AppDetailMode,
    timeline: AppDetailTimelineState,
    itemCount: Int,
    listState: LazyListState,
    onLoadMoreTimeline: () -> Unit,
) {
    val nearTimelineEnd by remember {
        derivedStateOf {
            val layout = listState.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= layout.totalItemsCount - TIMELINE_LOAD_AHEAD
        }
    }
    LaunchedEffect(mode, nearTimelineEnd, timeline.nextCursor, itemCount, timeline.loadMoreFailure) {
        if (mode == AppDetailMode.TIMELINE && nearTimelineEnd &&
            timeline.nextCursor != null && timeline.loadMoreFailure == null
        ) {
            onLoadMoreTimeline()
        }
    }
}

private const val TIMELINE_LOAD_AHEAD = 15

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun LazyListScope.timelineContentRows(
    state: AppDetailUiState,
    chart: AppTimelineChart?,
    items: List<AppTimelineItem>,
    info: List<Item>,
    zone: ZoneId,
    today: LocalDate,
    selectedTimelineEntryId: String?,
    onRetry: () -> Unit,
    onSelectWindow: (TimeWindow?, Long?) -> Unit,
    onLoadMore: () -> Unit,
    onOpenFiles: OpenTimelineFilesCallback,
    onInspectFiles: (AppTimelineEntry) -> Unit,
    onOpenTimelineRecord: OpenTimelineRecordCallback,
) {
    val timeline = state.timeline
    when {
        state.loadingTimeline -> item(key = "timeline:loading", contentType = "loading") {
            BigBrotherLoadingIndicator(
                Modifier.animatedRow(this, MaterialTheme.motionScheme).fillMaxWidth().padding(vertical = 96.dp),
            )
        }

        timeline.failure != null && timeline.focusedWindow == null -> item(key = "timeline:failure", contentType = "failure") {
            LoadFailureMessage(
                timeline.failure,
                onRetry,
                Modifier.animatedRow(this, MaterialTheme.motionScheme).fillParentMaxHeight(0.7f),
            )
        }

        else -> {
            if (chart != null) {
                item(key = "timeline:chart", contentType = "chart") {
                    AppDetailActivityChart(
                        chart = chart,
                        zone = zone,
                        today = today,
                        selectedWindow = timeline.focusedWindow,
                        onSelectWindow = onSelectWindow,
                        modifier = Modifier
                            .animatedRow(this, MaterialTheme.motionScheme)
                            .padding(top = 12.dp),
                    )
                }
            } else if (timeline.focusedWindow != null) {
                item(key = "timeline:focus-fallback", contentType = "focus-fallback") {
                    TimelineFocusFallbackBanner(
                        window = timeline.focusedWindow,
                        zone = zone,
                        today = today,
                        onClear = { onSelectWindow(null, null) },
                        modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
                    )
                }
            }
            timelineBodyRows(
                state = state,
                items = items,
                info = info,
                zone = zone,
                today = today,
                selectedTimelineEntryId = selectedTimelineEntryId,
                onRetry = onRetry,
                onSelectWindow = onSelectWindow,
                onLoadMore = onLoadMore,
                onOpenFiles = onOpenFiles,
                onInspectFiles = onInspectFiles,
                onOpenTimelineRecord = onOpenTimelineRecord,
            )
        }
    }
}

private fun LazyListScope.timelineBodyRows(
    state: AppDetailUiState,
    items: List<AppTimelineItem>,
    info: List<Item>,
    zone: ZoneId,
    today: LocalDate,
    selectedTimelineEntryId: String?,
    onRetry: () -> Unit,
    onSelectWindow: (TimeWindow?, Long?) -> Unit,
    onLoadMore: () -> Unit,
    onOpenFiles: OpenTimelineFilesCallback,
    onInspectFiles: (AppTimelineEntry) -> Unit,
    onOpenTimelineRecord: OpenTimelineRecordCallback,
) {
    val timeline = state.timeline
    when {
        timeline.loadingFocus -> item(key = "timeline:loading-focus", contentType = "loading") {
            BigBrotherLoadingIndicator(
                Modifier.animatedRow(this, MaterialTheme.motionScheme).fillMaxWidth().padding(vertical = 64.dp),
            )
        }

        timeline.failure != null -> item(key = "timeline:focus-failure", contentType = "failure") {
            LoadFailureMessage(
                timeline.failure,
                onRetry,
                Modifier.animatedRow(this, MaterialTheme.motionScheme).fillParentMaxHeight(0.5f),
            )
        }

        items.isEmpty() && timeline.nextCursor == null -> {
            item(key = "timeline:empty", contentType = "empty") {
                val motion = MaterialTheme.motionScheme
                if (timeline.focusedWindow != null) {
                    Column(
                        modifier = Modifier.animatedRow(this, motion).fillMaxWidth().padding(vertical = 48.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Message(stringResource(R.string.timeline_focused_empty), "", Modifier.fillMaxWidth())
                        Spacer(Modifier.height(4.dp))
                        TextButton(onClick = { onSelectWindow(null, null) }) {
                            Text(stringResource(R.string.timeline_chart_view_all))
                        }
                    }
                } else {
                    Message(
                        stringResource(UiR.string.empty_title),
                        "",
                        Modifier.animatedRow(this, motion).fillParentMaxHeight(0.7f),
                    )
                }
            }
            if (timeline.focusedWindow == null) infoSectionRows(info, state.app.packageName)
        }

        else -> {
            items(items, key = { it.key }, contentType = { it.javaClass }) { item ->
                AppTimelineRow(
                    item = item,
                    zone = zone,
                    today = today,
                    selectedEntryId = selectedTimelineEntryId,
                    onOpenFiles = onOpenFiles,
                    onInspectFiles = onInspectFiles,
                    onOpenRecord = onOpenTimelineRecord,
                    modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
                )
            }
            timelinePagingFooter(timeline.loadingMore, timeline.loadMoreFailure, onLoadMore)
            if (timeline.nextCursor == null && timeline.focusedWindow == null) {
                infoSectionRows(info, state.app.packageName)
            }
        }
    }
}

private fun LazyListScope.infoSectionRows(info: List<Item>, launchPackage: String) {
    items(info, key = { it.key }, contentType = { it.javaClass }) { item ->
        val modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme)
        when (item) {
            is Item.Header -> SectionHeader(
                title = stringResource(item.title),
                trailing = null,
                modifier = modifier.padding(top = 8.dp),
            )

            is Item.Info -> InfoRow(item.label, item.value, item.index, item.count, modifier)

            Item.Launch -> LaunchButton(launchPackage, modifier)

            else -> Unit
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun LazyListScope.timelinePagingFooter(
    loadingMore: Boolean,
    loadMoreFailure: LoadFailure?,
    onLoadMore: () -> Unit,
) {
    if (loadingMore) {
        item(key = "timeline:loading-more", contentType = "loading") {
            Row(
                modifier = Modifier
                    .animatedRow(this, MaterialTheme.motionScheme)
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                LoadingIndicator()
            }
        }
    }
    if (loadMoreFailure != null) {
        item(key = "timeline:load-more-failed", contentType = "paging-failure") {
            Row(
                modifier = Modifier
                    .animatedRow(this, MaterialTheme.motionScheme)
                    .fillMaxWidth()
                    .padding(start = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = failureTitle(loadMoreFailure),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onLoadMore) { Text(stringResource(UiR.string.retry)) }
            }
        }
    }
}

/** Defensive fallback banner so a focused window can always be cleared even without a chart. */
@Composable
private fun TimelineFocusFallbackBanner(
    window: TimeWindow,
    zone: ZoneId,
    today: LocalDate,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.timeline_chart_only, formatWindowRange(LocalContext.current, window, zone, today)),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onClear) {
            Text(stringResource(R.string.timeline_chart_view_all))
        }
    }
}
