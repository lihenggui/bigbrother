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

package li.mercury.bigbrother.feature.timeline.impl

import android.text.format.DateFormat
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.designsystem.component.BigBrotherPullToRefreshBox
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimelineEntry
import li.mercury.bigbrother.core.ui.AppListItem
import li.mercury.bigbrother.core.ui.ContentKind
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.LoadFailureMessage
import li.mercury.bigbrother.core.ui.MenuFilterChip
import li.mercury.bigbrother.core.ui.Message
import li.mercury.bigbrother.core.ui.Reveal
import li.mercury.bigbrother.core.ui.SummaryCounts
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.dateWithWeekday
import li.mercury.bigbrother.core.ui.failureTitle
import li.mercury.bigbrother.core.ui.fileCount
import li.mercury.bigbrother.core.ui.namedListForms
import li.mercury.bigbrother.core.ui.rememberMenuOptions
import li.mercury.bigbrother.core.ui.timeOfDay
import li.mercury.bigbrother.core.ui.topicRecordsSummary
import li.mercury.bigbrother.core.ui.topicTitle
import li.mercury.bigbrother.core.ui.withOutcome
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import li.mercury.bigbrother.core.ui.R as UiR

@Composable
fun TimelineScreen(
    selectedUid: Int?,
    onOpenRow: (TimelineItem.Row, TimeRange) -> Unit,
    viewModel: TimelineViewModel,
) {
    var data by rememberSaveable(stateSaver = TimelineDataSaver) { mutableStateOf(TimelineData.Personal) }
    var includeLookups by rememberSaveable { mutableStateOf(false) }
    val zone = remember { ZoneId.systemDefault() }
    val lists = remember(viewModel, zone) {
        viewModel.present(snapshotFlow { TimelineFilter(data, includeLookups) }, zone)
    }
    val presentation by lists.collectAsStateWithLifecycle(initialValue = TimelinePresentation())
    LifecycleResumeEffect(Unit) {
        viewModel.refreshIfStale()
        onPauseOrDispose {}
    }
    TimelineScreen(
        presentation = presentation,
        selectedUid = selectedUid,
        onData = { data = it },
        onIncludeLookups = { includeLookups = it },
        onRefresh = viewModel::refresh,
        onLoadMore = viewModel::loadMore,
        onOpenRow = onOpenRow,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TimelineScreen(
    presentation: TimelinePresentation,
    selectedUid: Int?,
    onData: (TimelineData) -> Unit,
    onIncludeLookups: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onOpenRow: (TimelineItem.Row, TimeRange) -> Unit,
) {
    val (state, filter, items) = presentation
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding()),
        ) {
            Reveal(state.failure == null && state.entries != null) {
                Filters(filter, onData, onIncludeLookups)
            }
            BigBrotherPullToRefreshBox(
                isRefreshing = state.refreshing && state.entries != null,
                onRefresh = onRefresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                FadeThrough(presentation, kind = { ContentKind.of(it.state.failure, it.items) }) { shown ->
                    val shownState = shown.state
                    val shownItems = shown.items
                    when {
                        shownState.failure != null -> LoadFailureMessage(shownState.failure, onRetry = onRefresh)

                        shownItems == null -> BigBrotherLoadingIndicator(Modifier.fillMaxSize())

                        else -> Timeline(
                            state = shownState,
                            items = shownItems,
                            padding = padding,
                            selectedUid = selectedUid,
                            onLoadMore = onLoadMore,
                            onOpenRow = onOpenRow,
                        )
                    }
                }
            }
        }
    }
}

/** Saves the choice as its place in the menu. */
private val TimelineDataSaver = Saver<TimelineData, Int>(
    save = { TimelineData.options.indexOf(it) },
    restore = { TimelineData.options.getOrNull(it) },
)

private val lookupOptions = listOf(false, true)

@Composable
private fun Filters(
    filter: TimelineFilter,
    onData: (TimelineData) -> Unit,
    onIncludeLookups: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val data = filter.data
        MenuFilterChip(
            label = stringResource(data.title),
            options = rememberMenuOptions(TimelineData.options) { it.title },
            selected = data,
            onSelect = onData,
            highlighted = data != TimelineData.Personal,
        )
        if (data.hasLookups) {
            val includeLookups = filter.includeLookups
            MenuFilterChip(
                label = stringResource(if (includeLookups) R.string.records_all else R.string.records_access),
                options = rememberMenuOptions(lookupOptions) { if (it) R.string.records_all else R.string.records_access },
                selected = includeLookups,
                onSelect = onIncludeLookups,
                highlighted = includeLookups,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Timeline(
    state: TimelineUiState,
    items: List<TimelineItem>,
    padding: PaddingValues,
    selectedUid: Int?,
    onLoadMore: () -> Unit,
    onOpenRow: (TimelineItem.Row, TimeRange) -> Unit,
) {
    val listState = rememberLazyListState()
    // Near the end, or with too little shown to scroll, the next page is loaded.
    val nearEnd by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= info.totalItemsCount - LOAD_AHEAD
        }
    }
    // Pages of records the filter hides add no row. After a few of them, going on is up to the user.
    var pagesWithoutRows by remember(items.size) { mutableIntStateOf(0) }
    val paused = pagesWithoutRows >= MAX_PAGES_WITHOUT_ROWS
    LaunchedEffect(nearEnd, state.nextBefore, items.size, state.loadMoreFailure, paused) {
        if (nearEnd && state.nextBefore != null && state.loadMoreFailure == null && !paused) {
            pagesWithoutRows++
            onLoadMore()
        }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp + padding.calculateBottomPadding()),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        if (items.isEmpty() && state.nextBefore == null) {
            item(key = "empty", contentType = "empty") {
                Message(stringResource(R.string.timeline_empty), "", Modifier.animatedRow(this, MaterialTheme.motionScheme).fillParentMaxHeight(0.7f))
            }
        }
        items(items, key = { it.key }, contentType = { it.javaClass }) { item ->
            val info = (item as? TimelineItem.Row)?.let { state.appInfo[it.first.packageName] }
            TimelineRow(item, info, selectedUid, onOpenRow)
        }
        pagingFooter(state, onLoadMore)
        if (paused && state.nextBefore != null && !state.loadingMore && state.loadMoreFailure == null) {
            item(key = "load-earlier", contentType = "load-earlier") {
                Box(Modifier.animatedRow(this, MaterialTheme.motionScheme).fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                    TextButton(onClick = { pagesWithoutRows = 0 }) { Text(stringResource(R.string.load_earlier)) }
                }
            }
        }
    }
}

@Composable
private fun LazyItemScope.TimelineRow(
    item: TimelineItem,
    info: AppInfo?,
    selectedUid: Int?,
    onOpenRow: (TimelineItem.Row, TimeRange) -> Unit,
) {
    val modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme)
    when (item) {
        is TimelineItem.Day -> Text(
            text = dayLabel(item.dayStart),
            style = MaterialTheme.typography.titleMediumEmphasized,
            modifier = modifier
                .padding(start = 16.dp, top = 16.dp, bottom = 4.dp)
                .semantics { heading() },
        )

        is TimelineItem.Row -> AppListItem(
            app = remember(item) { item.toAppSummary() },
            info = info,
            supporting = rowSummary(item),
            trailing = timeSpan(item.firstSeen, item.lastSeen),
            index = item.index,
            count = item.count,
            // The app open beside the timeline is marked in every run.
            selected = selectedUid == item.first.uid,
            isolated = item.outcome == EntryOutcome.WITHHELD,
            onClick = { onOpenRow(item, rangeCovering(item.since, System.currentTimeMillis() / 1000)) },
            modifier = modifier,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun LazyListScope.pagingFooter(state: TimelineUiState, onLoadMore: () -> Unit) {
    if (state.loadingMore) {
        item(key = "loading-more", contentType = "loading") {
            Row(Modifier.animatedRow(this, MaterialTheme.motionScheme).fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.Center) {
                LoadingIndicator()
            }
        }
    }
    if (state.loadMoreFailure != null) {
        item(key = "load-more-failed", contentType = "paging-failure") {
            Row(
                modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).fillMaxWidth().padding(start = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = failureTitle(state.loadMoreFailure),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onLoadMore) { Text(stringResource(UiR.string.retry)) }
            }
        }
    }
}

/** Pages in a row that may add nothing to the list before the user is asked to go on. */
private const val MAX_PAGES_WITHOUT_ROWS = 10

/** Rows from the end at which the next page starts loading. */
private const val LOAD_AHEAD = 20

/** "Today", "Yesterday", or the date with its weekday. */
@Composable
private fun dayLabel(dayStart: Long): String {
    // By calendar date: a day is not always 24 hours long.
    val zone = ZoneId.systemDefault()
    val day = Instant.ofEpochSecond(dayStart).atZone(zone).toLocalDate()
    val today = LocalDate.now(zone)
    return when (day) {
        today -> stringResource(R.string.today)
        today.minusDays(1) -> stringResource(R.string.yesterday)
        else -> dateWithWeekday(dayStart)
    }
}

/**
 * "14:41", or "09:02–14:41" when it took longer than a minute. The end goes
 * on a line of its own where both would leave too little room for the app's
 * name: in the 12-hour clock and in large text.
 */
@Composable
private fun timeSpan(start: Long, end: Long): String {
    val context = LocalContext.current
    val to = timeOfDay(context, end)
    if (start / SECONDS_PER_MINUTE == end / SECONDS_PER_MINUTE) return to
    val onTwoLines = !DateFormat.is24HourFormat(context) || LocalDensity.current.fontScale > LARGE_TEXT
    return stringResource(R.string.time_span, timeOfDay(context, start), if (onTwoLines) "\n$to" else to)
}

private const val LARGE_TEXT = 1.3f

private const val SECONDS_PER_MINUTE = 60

/** The most kinds a row names before it counts the rest. */
private const val KINDS_NAMED = 3

/** The kinds of data in a row, and what came of them: "Contacts, 2 files", "Clipboard, Location · Isolated". */
@Composable
private fun rowSummary(row: TimelineItem.Row): List<String> {
    val names = namedListForms(kindNames(row), most = KINDS_NAMED)
    return when (row.outcome) {
        EntryOutcome.WITHHELD -> withOutcome(names, stringResource(UiR.string.summary_isolated))
        EntryOutcome.REFUSED -> withOutcome(names, stringResource(R.string.denied))
        EntryOutcome.OBTAINED, EntryOutcome.NO_DATA -> names
    }
}

@Composable
private fun kindNames(row: TimelineItem.Row): List<String> {
    val filesRead = row.entries.filter { it.category == Category.STORAGE && it.filesRead > 0 }
    return buildList {
        // The same file can be in the entries of several hours, so only those of one are counted.
        if (filesRead.size == 1) add(fileCount(filesRead.single().filesRead))
        if (filesRead.size > 1) add(stringResource(DataCategory.FILES.title))
        for (entry in row.entries) {
            when {
                entry in filesRead -> Unit

                entry.category == Category.STORAGE -> add(stringResource(R.string.looked_for_files))

                // Files and media, named above, include it.
                entry.category == Category.PROVIDER -> if (filesRead.size < 2) add(stringResource(UiR.string.summary_media_library))

                else -> add(topicName(entry, row.outcome))
            }
        }
    }.distinct()
}

/** The name of an entry's topic. Of the kinds that get an app nothing, the clipboard says that it was written. */
@Composable
private fun topicName(entry: TimelineEntry, outcome: EntryOutcome): String {
    val title = stringResource(entry.topic?.let { topicTitle(it) } ?: entry.dataCategory.title)
    val written = if (outcome == EntryOutcome.NO_DATA) topicRecordsSummary(entry.topic, entry.subjects, SummaryCounts.NONE) else null
    return listOfNotNull(title, written).joinToString(stringResource(UiR.string.dot_separator))
}
