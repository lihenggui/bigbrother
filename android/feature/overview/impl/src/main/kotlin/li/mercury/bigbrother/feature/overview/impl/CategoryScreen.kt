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

package li.mercury.bigbrother.feature.overview.impl

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.ui.AppListItem
import li.mercury.bigbrother.core.ui.ContentKind
import li.mercury.bigbrother.core.ui.DataKind
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.KindOutcome
import li.mercury.bigbrother.core.ui.LoadFailureMessage
import li.mercury.bigbrother.core.ui.Message
import li.mercury.bigbrother.core.ui.Note
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.kindDetail
import li.mercury.bigbrother.core.ui.label
import li.mercury.bigbrother.core.ui.shortTime
import li.mercury.bigbrother.core.ui.R as UiR

/** The apps that asked for one kind of data, by what they got of it. */
@Composable
fun CategoryScreen(
    selectedUid: Int?,
    onBack: () -> Unit,
    onOpenApp: (AppSummary, TimeRange) -> Unit,
    viewModel: CategoryViewModel,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) {
        viewModel.refreshIfStale()
        onPauseOrDispose {}
    }
    CategoryScreen(uiState, selectedUid, onBack, viewModel::refresh, onOpenApp)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CategoryScreen(
    state: CategoryUiState,
    selectedUid: Int?,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onOpenApp: (AppSummary, TimeRange) -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val background = MaterialTheme.colorScheme.surfaceContainer
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = background,
        topBar = {
            MediumFlexibleTopAppBar(
                title = { Text(stringResource(state.kind.title)) },
                subtitle = { Text(stringResource(state.range.label)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(UiR.string.back))
                    }
                },
                actions = { ShapedIcon(state.kind.icon, Modifier.padding(end = 12.dp)) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = background, scrolledContainerColor = background),
                scrollBehavior = scrollBehavior,
            )
        },
    ) { padding ->
        FadeThrough(state, kind = { ContentKind.of(it.failure, it.apps) }) { shown ->
            val apps = shown.apps
            when {
                shown.failure != null -> LoadFailureMessage(shown.failure, onRetry, Modifier.padding(padding))
                apps == null -> BigBrotherLoadingIndicator(Modifier.fillMaxSize().padding(padding))
                else -> AppsByOutcome(shown, apps, selectedUid, padding, onOpenApp)
            }
        }
    }
}

@Composable
private fun AppsByOutcome(
    state: CategoryUiState,
    apps: Map<KindOutcome, List<AppSummary>>,
    selectedUid: Int?,
    padding: PaddingValues,
    onOpenApp: (AppSummary, TimeRange) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = padding.calculateTopPadding(),
            bottom = 24.dp + padding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        if (apps.isEmpty() && state.processes.isEmpty()) {
            item(key = "empty", contentType = "empty") {
                Message(stringResource(UiR.string.empty_title), "", Modifier.animatedRow(this, MaterialTheme.motionScheme).fillParentMaxHeight(0.7f))
            }
        }
        for ((outcome, members) in apps) {
            item(key = "header:$outcome", contentType = "section") {
                OutcomeHeader(outcome, state.kind, members.size, Modifier.animatedRow(this, MaterialTheme.motionScheme))
            }
            appRows(members, state, selectedUid, isolated = outcome == KindOutcome.WITHHELD, onOpenApp)
        }
        if (state.processes.isNotEmpty()) {
            item(key = "header:processes", contentType = "section") {
                SectionHeader(
                    stringResource(UiR.string.unknown_processes),
                    Modifier.animatedRow(this, MaterialTheme.motionScheme),
                    trailing = state.processes.size.toString(),
                )
            }
            appRows(state.processes, state, selectedUid, isolated = false, onOpenApp)
        }
    }
}

private fun LazyListScope.appRows(
    apps: List<AppSummary>,
    state: CategoryUiState,
    selectedUid: Int?,
    isolated: Boolean,
    onOpenApp: (AppSummary, TimeRange) -> Unit,
) {
    itemsIndexed(apps, key = { _, app -> app.uid }, contentType = { _, _ -> "app" }) { index, app ->
        AppListItem(
            app = app,
            info = state.appInfo[app.packageName],
            supporting = kindDetail(app, state.kind),
            trailing = shortTime(app.lastSeen),
            index = index,
            count = apps.size,
            selected = app.uid == selectedUid,
            isolated = isolated,
            onClick = { onOpenApp(app, state.range) },
            modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
        )
    }
}

@Composable
private fun OutcomeHeader(outcome: KindOutcome, kind: DataKind, count: Int, modifier: Modifier = Modifier) {
    Column(modifier) {
        when (outcome) {
            KindOutcome.OBTAINED -> SectionHeader(stringResource(R.string.group_obtained), trailing = count.toString())

            KindOutcome.WITHHELD -> {
                SectionHeader(stringResource(UiR.string.isolated_apps), trailing = count.toString())
                Note(stringResource(UiR.string.isolated_apps_note))
            }

            KindOutcome.NOT_OBTAINED -> if (kind == DataKind.Files) {
                SectionHeader(pluralStringResource(R.plurals.category_group_looked_only, count, count))
                Note(stringResource(R.string.looked_only_note))
            } else {
                SectionHeader(stringResource(UiR.string.not_obtained), trailing = count.toString())
            }
        }
    }
}
