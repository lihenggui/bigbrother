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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.AccessPeriod
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.ui.collectionLabel
import li.mercury.bigbrother.core.ui.failureReason
import li.mercury.bigbrother.core.ui.ltrContent

/** True only for real filesystem files (not listed folders or content:// media collections). */
internal fun isViewableFilePath(path: String, periods: List<AccessPeriod>): Boolean = path.startsWith('/') && periods.none { it.action == Action.LIST }

/** When one file was accessed: runs of accesses, most recent first. Shown once the history has loaded. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun FileDetailsSheet(details: FileDetails, onOpen: () -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val collectionName = collectionLabel(details.path)?.let { stringResource(R.string.media_collection, stringResource(it)) }
            Text(
                text = collectionName ?: details.path.substringAfterLast('/'),
                style = if (collectionName != null) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleLarge.ltrContent(),
            )
            SelectionContainer {
                Text(
                    text = details.path,
                    style = MaterialTheme.typography.bodySmall.ltrContent(),
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val periods = details.periods.orEmpty()
            if (details.failure != null) {
                Text(text = failureReason(details.failure), color = MaterialTheme.colorScheme.error)
            } else {
                val runs = remember(periods) { accessRuns(periods, fromPermissions = false) }
                val listState = rememberLazyListState(
                    initialFirstVisibleItemIndex = details.highlightedRunIndex?.coerceIn(0, runs.lastIndex.coerceAtLeast(0)) ?: 0,
                )
                LazyColumn(
                    // Leaves room for the button below on a long history.
                    modifier = Modifier.weight(1f, fill = false),
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                ) {
                    itemsIndexed(runs, key = { _, run -> "run:${run.start}" }) { index, run ->
                        AccessRunItem(
                            run = run,
                            shapes = ListItemDefaults.segmentedShapes(index, runs.size),
                            highlighted = index == details.highlightedRunIndex,
                            highlightedTime = details.highlightedTimestamp.takeIf { index == details.highlightedRunIndex },
                        )
                    }
                    if (details.partial) {
                        item(key = "partial") {
                            Text(
                                text = stringResource(R.string.results_truncated),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
                    }
                }
            }
            // Only real filesystem files (not listed folders or content:// media collections) can open in a viewer.
            val viewable = isViewableFilePath(details.path, periods)
            if (viewable) {
                FilledTonalButton(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.open_file))
                }
            }
        }
    }
}
