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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.ui.LoadFailureMessage
import li.mercury.bigbrother.core.ui.Message
import li.mercury.bigbrother.core.ui.OpenChevron
import li.mercury.bigbrother.core.ui.Reveal
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.collectionLabel
import li.mercury.bigbrother.core.ui.isolateLtr
import li.mercury.bigbrother.core.ui.label
import li.mercury.bigbrother.core.ui.ltrContent
import li.mercury.bigbrother.core.ui.pluralSelector
import li.mercury.bigbrother.core.ui.rawTextSemantics
import li.mercury.bigbrother.core.ui.shortTime
import java.time.LocalDate
import li.mercury.bigbrother.core.ui.R as UiR

@Composable
private fun buildInfoItems(state: AppDetailUiState): List<Item> {
    val info = infoRows(state.app, state.packageDetails)
    val installed = state.packageDetails != null
    return remember(info, installed) {
        buildList {
            if (info.isNotEmpty()) {
                add(Item.Header(R.string.tab_info, null))
                info.forEachIndexed { i, (label, value) -> add(Item.Info(label, value, i, info.size)) }
            }
            if (installed) add(Item.Launch)
        }
    }
}

/**
 * The page under its title: the header, which stays whatever the records
 * do, then the records of the chosen range, or the loader or why they
 * could not be read.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AppDetailList(
    presentation: AppDetailPresentation,
    today: LocalDate,
    padding: PaddingValues,
    focusCategory: String?,
    openRecord: String?,
    selectedTimelineEntryId: String?,
    onRetry: () -> Unit,
    onMode: (AppDetailMode) -> Unit,
    onRange: (TimeRange) -> Unit,
    onSelectTimelineWindow: (TimeWindow?, Long?) -> Unit,
    onLoadMoreTimeline: () -> Unit,
    onOpenFiles: OpenTimelineFilesCallback,
    onInspectFiles: (AppTimelineEntry) -> Unit,
    onOpenRecord: (topic: String, source: String) -> Unit,
    onOpenTimelineRecord: OpenTimelineRecordCallback,
    onOpenJail: (packageName: String) -> Unit,
    onIsolate: () -> Unit,
) {
    val state = presentation.state
    val records = state.records?.takeUnless { state.loadingRecords }
    val info = buildInfoItems(state)
    val listState = rememberLazyListState()
    CategoryFocusEffect(state.mode, records, focusCategory, listState)
    TimelinePagingEffect(state.mode, state.timeline, presentation.timelineItems.size, listState, onLoadMoreTimeline)
    val motion = MaterialTheme.motionScheme
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = padding.calculateTopPadding(),
            bottom = 24.dp + padding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        // One item, so that what joins the header later never lands above the first visible row.
        item(key = HEADER_KEY, contentType = "header") {
            AppDetailHeader(state, onMode, onRange, onOpenJail, onIsolate, Modifier.animatedRow(this, motion))
        }
        when (state.mode) {
            AppDetailMode.TIMELINE -> timelineContentRows(
                state = state,
                chart = presentation.timelineChart,
                items = presentation.timelineItems,
                info = info,
                zone = presentation.zone,
                today = today,
                selectedTimelineEntryId = selectedTimelineEntryId,
                onRetry = onRetry,
                onSelectWindow = onSelectTimelineWindow,
                onLoadMore = onLoadMoreTimeline,
                onOpenFiles = onOpenFiles,
                onInspectFiles = onInspectFiles,
                onOpenTimelineRecord = onOpenTimelineRecord,
            )

            AppDetailMode.CATEGORIES -> categoryContentRows(
                state,
                records,
                info,
                openRecord,
                onRetry,
                { location, showAll -> onOpenFiles(location, showAll, null, null, null) },
                onOpenRecord,
            )
        }
    }
}

@Composable
private fun CategoryFocusEffect(
    mode: AppDetailMode,
    records: AppDetailRecords?,
    focusCategory: String?,
    listState: LazyListState,
) {
    // Opened for one kind of data, the page starts at it, once.
    var focused by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(mode, records, focusCategory) {
        if (focused || mode != AppDetailMode.CATEGORIES || focusCategory == null || records == null) {
            return@LaunchedEffect
        }
        records.indexOf(focusCategory)?.let { listState.scrollToItem(records.listIndex(it)) }
        focused = true
    }
}

private fun LazyListScope.categoryContentRows(
    state: AppDetailUiState,
    records: AppDetailRecords?,
    info: List<Item>,
    openRecord: String?,
    onRetry: () -> Unit,
    onOpenFiles: (location: String?, showAllAccess: Boolean) -> Unit,
    onOpenRecord: (topic: String, source: String) -> Unit,
) {
    val failure = state.failure
    when {
        state.loadingRecords -> item(key = "loading", contentType = "loading") {
            BigBrotherLoadingIndicator(
                Modifier.animatedRow(this, MaterialTheme.motionScheme).fillMaxWidth().padding(vertical = 96.dp),
            )
        }

        failure != null -> item(key = "failure", contentType = "failure") {
            LoadFailureMessage(failure, onRetry, Modifier.animatedRow(this, MaterialTheme.motionScheme).fillParentMaxHeight(0.7f))
        }

        records != null -> recordRows(records, info, state, openRecord, onOpenFiles, onOpenRecord)
    }
}

/** What stays above the records: isolation status, view mode switch, and time range. */
@Composable
private fun AppDetailHeader(
    state: AppDetailUiState,
    onMode: (AppDetailMode) -> Unit,
    onRange: (TimeRange) -> Unit,
    onOpenJail: (packageName: String) -> Unit,
    onIsolate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        // Until known, nothing is said. An isolated app is shown as such even
        // when it cannot be isolated from here, as for another Android user.
        val isolation = state.isolation?.takeIf { it is Isolation.Isolated || state.canOpenJail }
        Reveal(isolation != null) {
            // Kept through the exit transition, so that the row collapses with its content.
            var shown by remember { mutableStateOf(isolation) }
            if (isolation != null) shown = isolation
            shown?.let {
                IsolationRow(
                    isolation = it,
                    busy = state.jailAction != null,
                    onOpenJail = onOpenJail,
                    onIsolate = onIsolate,
                    modifier = Modifier.padding(top = 8.dp, bottom = 12.dp),
                )
            }
        }
        val controlsTop = if (isolation == null) 8.dp else 0.dp
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .padding(top = controlsTop),
        ) {
            if (maxWidth >= WIDE_CONTROLS_MIN_WIDTH) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AppDetailModeToggle(state.mode, onMode, Modifier.weight(1f))
                    AppDetailRangeSelector(state.range, onRange, Modifier.widthIn(max = 280.dp).weight(1f))
                }
            } else {
                Column(Modifier.fillMaxWidth()) {
                    AppDetailModeToggle(state.mode, onMode)
                    Spacer(Modifier.height(8.dp))
                    AppDetailRangeSelector(state.range, onRange)
                }
            }
        }
    }
}

private val WIDE_CONTROLS_MIN_WIDTH = 560.dp
private const val HEADER_KEY = "header"

/** The position in the list of [index] in [AppDetailRecords.items]: after the header, and the message of an empty range. */
private fun AppDetailRecords.listIndex(index: Int): Int = 1 + (if (empty) 1 else 0) + index

private fun LazyListScope.recordRows(
    records: AppDetailRecords,
    info: List<Item>,
    state: AppDetailUiState,
    openRecord: String?,
    onOpenFiles: (location: String?, showAllAccess: Boolean) -> Unit,
    onOpenRecord: (topic: String, source: String) -> Unit,
) {
    if (records.empty) {
        item(key = "empty", contentType = "empty") {
            Message(stringResource(UiR.string.empty_title), "", Modifier.animatedRow(this, MaterialTheme.motionScheme).fillParentMaxHeight(0.7f))
        }
    }
    fun itemAt(index: Int) = records.items.getOrNull(index) ?: info[index - records.items.size]
    items(
        count = records.items.size + info.size,
        key = { itemAt(it).key },
        contentType = { itemAt(it).javaClass },
    ) { index ->
        val modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme)
        AppDetailRow(itemAt(index), state.range, openRecord, state.app.packageName, onOpenFiles, onOpenRecord, modifier)
    }
    if (state.truncated) {
        item(key = "truncated", contentType = "note") {
            Text(
                text = stringResource(R.string.results_truncated),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun AppDetailRow(
    item: Item,
    range: TimeRange,
    openRecord: String?,
    launchPackage: String,
    onOpenFiles: (location: String?, showAllAccess: Boolean) -> Unit,
    onOpenRecord: (topic: String, source: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (item) {
        is Item.Header -> SectionHeader(
            title = stringResource(item.title),
            trailing = item.lastSeen?.let { stringResource(R.string.last_access, shortTime(it)) },
            modifier = modifier.padding(top = 8.dp),
        )

        is Item.Folder -> FolderRow(item, onClick = { onOpenFiles(item.folder.path, item.folder.hasWrite) }, modifier = modifier)

        is Item.Collection -> CollectionSummaryRow(item, range, onClick = { onOpenFiles(Location.MEDIA, false) }, modifier = modifier)

        is Item.BrowseFiles -> BrowseFilesRow(item, onClick = { onOpenFiles(null, item.totals.hasWrite) }, modifier = modifier)

        is Item.Topic -> TopicRow(
            group = item.group,
            range = range,
            index = item.index,
            count = item.count,
            selected = openRecord == item.group.key,
            onOpen = { onOpenRecord(item.group.topic, item.group.source.name) },
            modifier = modifier,
        )

        is Item.Info -> InfoRow(item.label, item.value, item.index, item.count, modifier)

        Item.Launch -> LaunchButton(launchPackage, modifier)
    }
}

/** "**Read** 23 files": the verb in bold, since reading is what matters most. */
@Composable
internal fun readFiles(count: Long) = buildAnnotatedString {
    val text = pluralStringResource(R.plurals.files_read, count.pluralSelector(), count)
    val verb = stringResource(R.string.action_read)
    val start = text.indexOf(verb)
    if (start < 0) {
        append(text)
    } else {
        append(text.substring(0, start))
        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)) {
            append(verb)
        }
        append(text.substring(start + verb.length))
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FolderRow(item: Item.Folder, onClick: () -> Unit, modifier: Modifier = Modifier) {
    ListItem(
        onClick = onClick,
        modifier = modifier,
        shapes = ListItemDefaults.segmentedShapes(item.index, item.count),
        colors = ListItemDefaults.segmentedColors(),
        leadingContent = { Icon(Icons.Filled.Folder, contentDescription = null) },
        supportingContent = {
            if (item.folder.hasWrite) {
                Text(pluralStringResource(R.plurals.timeline_media_opened, item.folder.filesRead, item.folder.filesRead))
            } else {
                Text(readFiles(item.folder.filesRead.toLong()))
            }
        },
        trailingContent = { Text(shortTime(item.folder.lastSeen), style = MaterialTheme.typography.labelMedium) },
    ) {
        Text(item.folder.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = LocalTextStyle.current.ltrContent())
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CollectionSummaryRow(item: Item.Collection, range: TimeRange, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val access = item.access
    val label = collectionLabel(access.path)
    ListItem(
        onClick = onClick,
        modifier = modifier,
        shapes = ListItemDefaults.segmentedShapes(item.index, item.count),
        colors = ListItemDefaults.segmentedColors(),
        leadingContent = { Icon(Icons.Outlined.PhotoLibrary, contentDescription = null) },
        supportingContent = {
            if (access.allowed == 0) {
                DeniedText(withFrequency(stringResource(R.string.outcome_denied), access.deniedOn, range), wrap = true)
            } else {
                // The most entries a query returned is not known for one
                // split at the start of the range.
                val done = when {
                    access.action != Action.QUERY -> actionLabel(access.action, viaProvider = false)
                    access.items > 0 -> pluralStringResource(R.plurals.query_up_to, access.items, access.items)
                    else -> stringResource(R.string.action_query)
                }
                Text(withFrequency(done, access.allowedOn, range))
            }
        },
        trailingContent = { Text(shortTime(access.lastSeen), style = MaterialTheme.typography.labelMedium) },
    ) {
        val text = stringResource(R.string.media_collection, label?.let { stringResource(it) } ?: isolateLtr(access.path))
        Text(
            text,
            modifier = Modifier.rawTextSemantics(text),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BrowseFilesRow(item: Item.BrowseFiles, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val totals = item.totals
    val parts = buildList {
        if (totals.read > 0) {
            val plural = if (totals.hasWrite) R.plurals.timeline_media_opened else R.plurals.files_read
            add(pluralStringResource(plural, totals.read, totals.read))
        }
        if (totals.lookedFor > 0) {
            add(pluralStringResource(R.plurals.paths_looked_for, totals.lookedFor, totals.lookedFor))
        }
    }
    ListItem(
        onClick = onClick,
        modifier = modifier,
        shapes = ListItemDefaults.segmentedShapes(item.index, item.count),
        colors = ListItemDefaults.segmentedColors(),
        leadingContent = { Icon(Icons.Outlined.AccountTree, contentDescription = null) },
        supportingContent = parts.takeIf { it.isNotEmpty() }?.let {
            { Text(it.joinToString(stringResource(R.string.time_separator))) }
        },
        trailingContent = { OpenChevron() },
    ) {
        Text(stringResource(R.string.browse_files))
    }
}

/** Opens the app, when it has a screen to open. */
@Composable
internal fun LaunchButton(packageName: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val launch = remember(packageName) { context.packageManager.getLaunchIntentForPackage(packageName) }
        ?: return
    OutlinedButton(
        onClick = { context.startActivity(launch) },
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 12.dp),
    ) {
        Text(stringResource(R.string.info_launch))
    }
}
