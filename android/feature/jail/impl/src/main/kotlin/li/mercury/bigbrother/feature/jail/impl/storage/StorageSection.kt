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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.failureReason
import li.mercury.bigbrother.feature.jail.impl.LinkRow
import li.mercury.bigbrother.feature.jail.impl.R
import li.mercury.bigbrother.feature.jail.impl.network.formatBytes

/** Summary of one app's isolated storage as shown on its Jail page. */
@Immutable
sealed interface AppStorageSummaryState {
    data object Loading : AppStorageSummaryState

    data class Ready(
        val fileCount: Int,
        val totalBytes: Long,
        val truncated: Boolean = false,
        val omitted: Int = 0,
        val installId: String = "",
    ) : AppStorageSummaryState {
        val hasContent: Boolean get() = fileCount > 0 || omitted > 0 || truncated
    }

    data object Locked : AppStorageSummaryState

    data class Unavailable(val failure: LoadFailure = LoadFailure.Operation.COMMAND_FAILED) : AppStorageSummaryState
}

/** Confirmation shown when ending isolation on an app whose isolated storage may hold files. */
@Immutable
sealed interface ReleasePrompt {
    data class WithFiles(
        val fileCount: Int,
        val totalBytes: Long,
        val omitted: Int = 0,
        val truncated: Boolean = false,
        val installId: String = "",
    ) : ReleasePrompt

    data class StorageUnavailable(
        val failure: LoadFailure,
        val installId: String = "",
    ) : ReleasePrompt
}

/**
 * Isolated storage entry row on an app's Jail page, shown whenever storage
 * isolation is on or the app already has saved files in isolated storage.
 */
internal fun LazyListScope.storageSection(
    app: SandboxedApp,
    storage: AppStorageSummaryState?,
    onOpenStorage: () -> Unit,
) {
    if (storage == null) return
    val hasContent = (storage as? AppStorageSummaryState.Ready)?.hasContent == true
    val show = app.modeOf(SandboxItem.STORAGE).isOn || hasContent || storage is AppStorageSummaryState.Locked
    if (!show) return

    item(key = "storage_header", contentType = "section") {
        SectionHeader(
            stringResource(R.string.jail_storage_title),
            Modifier.animatedRow(this, MaterialTheme.motionScheme),
        )
    }
    item(key = "storage_link", contentType = "storage-link") {
        LinkRow(
            title = stringResource(R.string.jail_storage_title),
            supporting = storageSummaryText(storage),
            onClick = onOpenStorage,
            index = 0,
            count = 1,
            leading = { ShapedIcon(Icons.Outlined.Folder) },
            modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
        )
    }
}

@Composable
internal fun storageSummaryText(storage: AppStorageSummaryState): String = when (storage) {
    AppStorageSummaryState.Loading -> stringResource(R.string.jail_status_checking)

    AppStorageSummaryState.Locked -> stringResource(R.string.jail_storage_locked_summary)

    is AppStorageSummaryState.Unavailable -> failureReason(storage.failure)

    is AppStorageSummaryState.Ready -> {
        if (!storage.hasContent) {
            stringResource(R.string.jail_storage_empty_summary)
        } else {
            val count = storage.fileCount
            val countText = if (storage.truncated) {
                pluralStringResource(R.plurals.jail_storage_file_count_plus, count, count)
            } else {
                pluralStringResource(R.plurals.jail_storage_file_count, count, count)
            }
            listOf(countText, formatBytes(storage.totalBytes))
                .joinToString(stringResource(R.string.jail_summary_separator))
        }
    }
}

/** Renders the release confirmation dialog when isolated storage has files or could not be checked. */
@Composable
internal fun JailAppReleaseDialog(
    prompt: ReleasePrompt?,
    onExportAndRelease: () -> Unit,
    onReleaseOnly: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (prompt) {
        is ReleasePrompt.WithFiles -> ReleaseWithFilesDialog(
            prompt = prompt,
            onExportAndRelease = onExportAndRelease,
            onReleaseOnly = onReleaseOnly,
            onDismiss = onDismiss,
        )

        is ReleasePrompt.StorageUnavailable -> ReleaseUnavailableDialog(
            failure = prompt.failure,
            onReleaseOnly = onReleaseOnly,
            onDismiss = onDismiss,
        )

        null -> Unit
    }
}

@Composable
private fun ReleaseWithFilesDialog(
    prompt: ReleasePrompt.WithFiles,
    onExportAndRelease: () -> Unit,
    onReleaseOnly: () -> Unit,
    onDismiss: () -> Unit,
) {
    val canExport = prompt.fileCount > 0 || prompt.truncated
    val body = buildString {
        if (prompt.fileCount > 0) {
            append(
                pluralStringResource(
                    R.plurals.jail_storage_release_body,
                    prompt.fileCount,
                    prompt.fileCount,
                    formatBytes(prompt.totalBytes),
                ),
            )
        } else if (prompt.truncated) {
            append(stringResource(R.string.jail_storage_export_more_remain))
        }
        if (prompt.omitted > 0) {
            if (isNotEmpty()) append("\n\n")
            append(pluralStringResource(R.plurals.jail_storage_omitted_note, prompt.omitted, prompt.omitted))
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.jail_storage_release_title)) },
        text = { Text(body) },
        confirmButton = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (canExport) {
                    FilledTonalButton(onClick = onExportAndRelease) {
                        Text(stringResource(R.string.jail_storage_release_export))
                    }
                }
                TextButton(onClick = onReleaseOnly) {
                    Text(stringResource(R.string.jail_storage_release_only))
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.jail_cancel))
                }
            }
        },
    )
}

@Composable
private fun ReleaseUnavailableDialog(
    failure: LoadFailure,
    onReleaseOnly: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.jail_storage_release_title)) },
        text = { Text(failureReason(failure)) },
        confirmButton = {
            TextButton(onClick = onReleaseOnly) {
                Text(stringResource(R.string.jail_storage_release_only))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.jail_cancel))
            }
        },
    )
}
