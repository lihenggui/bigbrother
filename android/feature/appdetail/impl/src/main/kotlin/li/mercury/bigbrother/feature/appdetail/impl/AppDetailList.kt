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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.ui.LoadFailureMessage
import li.mercury.bigbrother.core.ui.Message
import li.mercury.bigbrother.core.ui.Reveal
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.label
import li.mercury.bigbrother.core.ui.R as UiR

@Composable
private fun buildInfoItems(state: AppDetailUiState): List<Item> {
    val info = infoRows(state.app, state.packageDetails)
    val installed = state.packageDetails != null
    return remember(info, installed) {
        buildList {
            if (info.isNotEmpty()) {
                add(Item.Header(R.string.tab_info))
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
    state: AppDetailUiState,
    padding: PaddingValues,
    focusCategory: String?,
    openRecord: String?,
    onRetry: () -> Unit,
    onRange: (TimeRange) -> Unit,
    onOpenFiles: (location: String?, showAllAccess: Boolean) -> Unit,
    onOpenRecord: (topic: String) -> Unit,
    onOpenAllRecords: () -> Unit,
    onOpenJail: (packageName: String) -> Unit,
    onIsolate: () -> Unit,
) {
    val records = state.records?.takeUnless { state.loadingRecords }
    val info = buildInfoItems(state)
    val listState = rememberLazyListState()
    var expanded by rememberSaveable { mutableStateOf(emptySet<KindsGroup>()) }
    val rows = remember(records, info, expanded) { records?.items(expanded).orEmpty() + info }
    val actions = AppDetailActions(
        onOpenFiles = onOpenFiles,
        onOpenRecord = onOpenRecord,
        onOpenAllRecords = onOpenAllRecords,
        onToggle = { expanded = if (it in expanded) expanded - it else expanded + it },
    )
    CategoryFocusEffect(records, rows, focusCategory, listState, onExpand = { expanded = expanded + it })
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
            AppDetailHeader(state, onRange, onOpenJail, onIsolate, Modifier.animatedRow(this, motion))
        }
        recordContentRows(state, records, rows, openRecord, onRetry, actions)
    }
}

/** Opened for one kind of data, the page starts at it, once, with the group it is in open. */
@Composable
private fun CategoryFocusEffect(
    records: AppDetailRecords?,
    rows: List<Item>,
    focusCategory: String?,
    listState: LazyListState,
    onExpand: (KindsGroup) -> Unit,
) {
    var focused by rememberSaveable { mutableStateOf(false) }
    val expand by rememberUpdatedState(onExpand)
    LaunchedEffect(records, rows, focusCategory) {
        if (focused || focusCategory == null || records == null) return@LaunchedEffect
        records.focusOn(focusCategory)?.let { focus ->
            val index = rows.indexOfFirst { it.key == focus.key }
            if (index < 0) {
                // The list has the row once the group is open, which runs this again.
                focus.group?.let(expand)
                return@LaunchedEffect
            }
            // A header above the row belongs to it.
            listState.scrollToItem(records.listIndex(if (rows.getOrNull(index - 1) is Item.Header) index - 1 else index))
        }
        focused = true
    }
}

private fun LazyListScope.recordContentRows(
    state: AppDetailUiState,
    records: AppDetailRecords?,
    rows: List<Item>,
    openRecord: String?,
    onRetry: () -> Unit,
    actions: AppDetailActions,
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

        records != null -> recordRows(records, rows, state, openRecord, actions)
    }
}

/** What stays above the records: the isolation status and the time range. */
@Composable
private fun AppDetailHeader(
    state: AppDetailUiState,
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
        AppDetailRangeSelector(state.range, onRange, Modifier.padding(top = if (isolation == null) 8.dp else 0.dp))
    }
}

private const val HEADER_KEY = "header"

/** The position in the list of [index] of the rows: after the header, and the message of an empty range. */
private fun AppDetailRecords.listIndex(index: Int): Int = 1 + (if (empty) 1 else 0) + index

private fun LazyListScope.recordRows(
    records: AppDetailRecords,
    items: List<Item>,
    state: AppDetailUiState,
    openRecord: String?,
    actions: AppDetailActions,
) {
    if (records.empty) {
        item(key = "empty", contentType = "empty") {
            Message(stringResource(UiR.string.empty_title), "", Modifier.animatedRow(this, MaterialTheme.motionScheme).fillParentMaxHeight(0.7f))
        }
    }
    items(count = items.size, key = { items[it].key }, contentType = { items[it].javaClass }) { index ->
        AppDetailRow(items[index], state, openRecord, actions, Modifier.animatedRow(this, MaterialTheme.motionScheme))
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
