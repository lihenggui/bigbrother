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

package li.mercury.bigbrother.feature.jail.impl.storage

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.ui.ContentKind
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.LoadFailureMessage
import li.mercury.bigbrother.core.ui.Message
import li.mercury.bigbrother.core.ui.Reveal
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.feature.jail.impl.ErrorEffect
import li.mercury.bigbrother.feature.jail.impl.JailSnackbarHost
import li.mercury.bigbrother.feature.jail.impl.R
import li.mercury.bigbrother.feature.jail.impl.network.formatBytes

/** Actions wired from [SandboxFilesScreen] to its ViewModel or test callbacks. */
internal class SandboxFilesActions(
    val onBack: () -> Unit = {},
    val onPick: () -> Unit = {},
    val onConfirmImport: (List<String>) -> Unit = {},
    val onCancelImport: () -> Unit = {},
    val onRefresh: () -> Unit = {},
    val onToggleSelection: (String) -> Unit = {},
    val onSelectAll: () -> Unit = {},
    val onClearSelection: () -> Unit = {},
    val onExport: (all: Boolean, move: Boolean) -> Unit = { _, _ -> },
    val onClear: (all: Boolean) -> Unit = {},
    val onErrorDismiss: () -> Unit = {},
    val onMessageDismiss: () -> Unit = {},
)

/** Isolated storage file browser for one isolated or released app. */
@Composable
fun SandboxFilesScreen(
    onBack: () -> Unit,
    viewModel: SandboxFilesViewModel,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { selection ->
        viewModel.pick(selection.map { it.toString() })
    }
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose {}
    }
    SandboxFilesScreen(
        state = state,
        actions = SandboxFilesActions(
            onBack = onBack,
            onRefresh = viewModel::refresh,
            onPick = { picker.launch(arrayOf("*/*")) },
            onConfirmImport = viewModel::confirmImport,
            onCancelImport = viewModel::cancelImport,
            onToggleSelection = viewModel::toggleSelection,
            onSelectAll = viewModel::selectAll,
            onClearSelection = viewModel::clearSelection,
            onExport = viewModel::export,
            onClear = viewModel::clear,
            onErrorDismiss = viewModel::dismissError,
            onMessageDismiss = viewModel::dismissMessage,
        ),
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SandboxFilesScreen(
    state: SandboxFilesUiState,
    actions: SandboxFilesActions,
    modifier: Modifier = Modifier,
    initialDialog: StorageDialogKind? = null,
) {
    val snackbar = remember { SnackbarHostState() }
    ErrorEffect(state.error, snackbar, actions.onErrorDismiss)
    StorageMessageEffect(state.message, snackbar, actions.onMessageDismiss)
    BackHandler(enabled = state.selecting && !state.busy, onBack = actions.onClearSelection)
    // Never persist destructive confirmations across process restoration.
    var dialog by remember { mutableStateOf(initialDialog) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val background = MaterialTheme.colorScheme.surfaceContainer

    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = background,
        snackbarHost = { JailSnackbarHost(snackbar) },
        topBar = {
            Column {
                StorageTopBar(
                    state = state,
                    background = background,
                    scrollBehavior = scrollBehavior,
                    onBack = actions.onBack,
                    onPick = actions.onPick,
                    onSelectAll = actions.onSelectAll,
                    onClearSelection = actions.onClearSelection,
                )
                Reveal(state.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        },
    ) { padding ->
        FadeThrough(state, kind = { it.contentKind() }) { shown ->
            when {
                shown.failure != null -> LoadFailureMessage(
                    shown.failure,
                    onRetry = actions.onRefresh,
                    modifier = Modifier.padding(padding),
                )

                shown.loading -> BigBrotherLoadingIndicator(Modifier.fillMaxSize().padding(padding))

                shown.files.isEmpty() && shown.omitted == 0 && !shown.truncated -> Message(
                    title = stringResource(R.string.jail_storage_empty_title),
                    body = stringResource(R.string.jail_storage_empty_body),
                    modifier = Modifier.padding(padding),
                )

                else -> SandboxFilesList(
                    state = shown,
                    padding = padding,
                    onToggleSelection = actions.onToggleSelection,
                    onOpenDialog = { dialog = it },
                )
            }
        }
    }
    ImportDialog(state, actions)
    StorageDialogs(
        dialog = dialog,
        selectedCount = state.selected.size,
        // Default to copy while the app is still isolated, and move once released.
        defaultMove = !state.enabled,
        onExport = actions.onExport,
        onClear = actions.onClear,
        onDismiss = { dialog = null },
    )
}

@Composable
private fun SandboxFilesList(
    state: SandboxFilesUiState,
    padding: PaddingValues,
    onToggleSelection: (String) -> Unit,
    onOpenDialog: (StorageDialogKind) -> Unit,
) {
    val summaryHeader = storageHeaderSummary(state)
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .wrapContentWidth(Alignment.CenterHorizontally)
            .widthIn(max = 840.dp),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = padding.calculateTopPadding(),
            bottom = 24.dp + padding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        item(key = "actions", contentType = "actions") {
            StorageActionsBar(
                selecting = state.selecting,
                hasFiles = state.files.isNotEmpty(),
                busy = state.busy,
                onExportAll = { onOpenDialog(StorageDialogKind.EXPORT_ALL) },
                onExportSelection = { onOpenDialog(StorageDialogKind.EXPORT_SELECTED) },
                onClearAll = { onOpenDialog(StorageDialogKind.CLEAR_ALL) },
                onClearSelection = { onOpenDialog(StorageDialogKind.CLEAR_SELECTED) },
                modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
            )
        }
        if (state.truncated) {
            item(key = "truncated", contentType = "notice") {
                val text = if (state.files.isEmpty()) {
                    stringResource(R.string.jail_storage_export_more_remain)
                } else {
                    pluralStringResource(R.plurals.jail_storage_truncated_note, state.files.size, state.files.size)
                }
                StorageNoticeBanner(
                    text = text,
                    modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(bottom = 8.dp),
                )
            }
        }
        if (state.omitted > 0) {
            item(key = "omitted", contentType = "notice") {
                StorageNoticeBanner(
                    text = pluralStringResource(R.plurals.jail_storage_omitted_note, state.omitted, state.omitted),
                    modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(bottom = 8.dp),
                )
            }
        }
        if (state.files.isNotEmpty()) {
            item(key = "files_header", contentType = "section") {
                SectionHeader(summaryHeader, Modifier.animatedRow(this, MaterialTheme.motionScheme))
            }
            state.files.forEachIndexed { index, file ->
                item(key = "file:${file.path}", contentType = "file") {
                    SandboxFileRow(
                        file = file,
                        selected = file.path in state.selected,
                        selecting = state.selecting,
                        busy = state.busy,
                        index = index,
                        count = state.files.size,
                        onToggle = { onToggleSelection(file.path) },
                        modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
                    )
                }
            }
        }
    }
}

@Composable
private fun storageHeaderSummary(state: SandboxFilesUiState): String {
    val count = state.files.size
    val countText = if (state.truncated) {
        pluralStringResource(R.plurals.jail_storage_file_count_plus, count, count)
    } else {
        pluralStringResource(R.plurals.jail_storage_file_count, count, count)
    }
    return listOf(countText, formatBytes(state.totalBytes))
        .joinToString(stringResource(R.string.jail_summary_separator))
}

@Composable
private fun StorageMessageEffect(
    message: StorageActionMessage?,
    snackbar: SnackbarHostState,
    onDismiss: () -> Unit,
) {
    val text = message?.let { formatStorageMessage(it) }
    LaunchedEffect(message) {
        if (text == null) return@LaunchedEffect
        snackbar.showSnackbar(text)
        onDismiss()
    }
}

@Composable
private fun formatStorageMessage(message: StorageActionMessage): String {
    val separator = stringResource(R.string.jail_summary_separator)
    return when (message) {
        is StorageActionMessage.Exported -> {
            if (message.exported == 0) {
                stringResource(R.string.jail_storage_export_none)
            } else {
                listOfNotNull(
                    pluralStringResource(R.plurals.jail_storage_exported_count, message.exported, message.exported),
                    pluralStringResource(R.plurals.jail_storage_kept_count, message.kept, message.kept).takeIf { message.kept > 0 },
                    pluralStringResource(R.plurals.jail_storage_skipped_count, message.skipped, message.skipped).takeIf { message.skipped > 0 },
                    stringResource(R.string.jail_storage_export_more_remain).takeIf { message.truncated },
                ).joinToString(separator)
            }
        }

        is StorageActionMessage.Cleared -> listOfNotNull(
            pluralStringResource(R.plurals.jail_storage_deleted_count, message.deleted, message.deleted),
            formatBytes(message.freedBytes).takeIf { message.freedBytes > 0 },
            stringResource(R.string.jail_storage_export_more_remain).takeIf { message.truncated },
        ).joinToString(separator)
    }
}

private fun SandboxFilesUiState.contentKind(): ContentKind = when {
    failure != null -> ContentKind.Failure
    loading -> ContentKind.Loading
    files.isEmpty() && omitted == 0 && !truncated -> ContentKind.Empty
    else -> ContentKind.Content
}
