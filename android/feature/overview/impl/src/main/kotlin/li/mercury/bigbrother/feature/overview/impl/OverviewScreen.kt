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

import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import li.mercury.bigbrother.core.data.repository.ModuleUpdate
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.designsystem.component.BigBrotherPullToRefreshBox
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.ui.DataKind
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.LoadFailureMessage
import li.mercury.bigbrother.core.ui.TimeRangeChip
import li.mercury.bigbrother.core.ui.UserSettingsWriter
import li.mercury.bigbrother.core.ui.rememberSettingsWriteSnackbar

@Composable
fun OverviewScreen(
    onOpenKind: (DataKind) -> Unit,
    onOpenApps: () -> Unit,
    onOpenJail: () -> Unit,
    viewModel: OverviewViewModel,
    onOpenScopes: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    // The app counts as started once the overview shows records, or why it
    // can't (`am start -W`, startup benchmarks).
    ReportDrawnWhen { uiState.summary != null || uiState.failure != null }
    // Records keep accumulating in the background, so reload on return.
    LifecycleResumeEffect(Unit) {
        viewModel.onScreenResumed()
        onPauseOrDispose { viewModel.onScreenPaused() }
    }
    OverviewScreen(
        state = uiState,
        onOpenScopes = onOpenScopes,
        onShowScopeReminder = viewModel::setShowScopeReminder,
        onRange = viewModel::setRange,
        onRefresh = viewModel::refresh,
        onOpenKind = onOpenKind,
        onOpenApps = onOpenApps,
        onOpenJail = onOpenJail,
        onInstallModule = viewModel::installModule,
        onUpdateModule = viewModel::updateModule,
        onStartDaemon = viewModel::startDaemon,
        onSettingsWriteResult = viewModel::onMessageShown,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OverviewScreen(
    state: OverviewUiState,
    onRange: (TimeRange) -> Unit,
    onRefresh: () -> Unit,
    onOpenKind: (DataKind) -> Unit,
    onOpenApps: () -> Unit,
    onOpenJail: () -> Unit,
    onInstallModule: () -> Unit,
    onUpdateModule: () -> Unit,
    onStartDaemon: () -> Unit,
    onOpenScopes: () -> Unit = {},
    onShowScopeReminder: (Boolean) -> Unit = {},
    onSettingsWriteResult: (UserSettingsWriter.Failure, Boolean) -> Unit = { _, _ -> },
) {
    val snackbar = rememberSettingsWriteSnackbar(state.message, onSettingsWriteResult)
    val dismiss = rememberDismissScopeReminder(state, snackbar, onShowScopeReminder)
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        val summary = state.summary
        BigBrotherPullToRefreshBox(
            isRefreshing = state.refreshing && summary != null,
            onRefresh = onRefresh,
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding()),
        ) {
            FadeThrough(state, kind = { it.kind() }) { shown ->
                val shownSummary = shown.summary
                when (shown.kind()) {
                    OverviewKind.ModuleSetup -> ModuleSetupMessage(shown.moduleSetup, shown.modulePendingReboot, onInstallModule)

                    OverviewKind.ModuleUpdate -> Box(Modifier.overviewInsets()) {
                        ModuleUpdateCard(shown.moduleUpdate, onUpdateModule, onStartDaemon)
                    }

                    OverviewKind.Failure -> LoadFailureMessage(checkNotNull(shown.failure), onRetry = onRefresh)

                    OverviewKind.Loading -> BigBrotherLoadingIndicator(Modifier.fillMaxSize())

                    OverviewKind.Content -> Content(
                        shown, checkNotNull(shownSummary), padding, onRange, OverviewActions(onOpenKind, onOpenApps, onOpenJail), onUpdateModule,
                        onStartDaemon, onOpenScopes, dismiss,
                    )
                }
            }
        }
    }
}

// The search bar leaves 4 dp below its field. A notice or chip adds another 8 dp.
private fun Modifier.overviewInsets() = padding(start = 16.dp, end = 16.dp, top = 4.dp)

@Composable
private fun Content(
    state: OverviewUiState,
    summary: OverviewSummary,
    padding: PaddingValues,
    onRange: (TimeRange) -> Unit,
    actions: OverviewActions,
    onUpdateModule: () -> Unit,
    onStartDaemon: () -> Unit,
    onOpenScopes: () -> Unit,
    onDismiss: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Wider windows use the room for columns rather than longer lines.
        val columns = when {
            maxWidth >= 1200.dp -> 3
            maxWidth >= 600.dp -> 2
            else -> 1
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .overviewInsets()
                .padding(bottom = 24.dp + padding.calculateBottomPadding()),
        ) {
            RecorderStatusCards(state, onUpdateModule, onStartDaemon)
            ScopeReminder(state.scopeReminder, onOpenScopes, onDismiss)
            TimeRangeChip(
                range = state.range,
                onRange = onRange,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            PersonalDataCard(summary, state.appInfo, wide = columns > 1, onClick = actions.onOpenApps)
            Kinds(summary, state.appInfo, columns, actions)
        }
    }
}

/** What the screen shows at the top level: a setup step, a failure, the loader or the records. */
private enum class OverviewKind { ModuleSetup, ModuleUpdate, Failure, Loading, Content }

private fun OverviewUiState.kind(): OverviewKind = when {
    failure == LoadFailure.ModuleMissing -> OverviewKind.ModuleSetup
    failure == LoadFailure.ModuleOutdated && moduleUpdate != ModuleUpdate.Idle -> OverviewKind.ModuleUpdate
    failure != null -> OverviewKind.Failure
    summary == null -> OverviewKind.Loading
    else -> OverviewKind.Content
}
