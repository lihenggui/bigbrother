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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.feature.jail.impl.R

internal enum class StorageDialogKind {
    EXPORT_ALL,
    EXPORT_SELECTED,
    CLEAR_ALL,
    CLEAR_SELECTED,
}

@Composable
internal fun StorageDialogs(
    dialog: StorageDialogKind?,
    selectedCount: Int,
    defaultMove: Boolean,
    onExport: (all: Boolean, move: Boolean) -> Unit,
    onClear: (all: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    when (dialog) {
        StorageDialogKind.EXPORT_ALL -> ExportStorageDialog(
            selectedCount = null,
            defaultMove = defaultMove,
            onDismiss = onDismiss,
            onConfirm = { move ->
                onDismiss()
                onExport(true, move)
            },
        )

        StorageDialogKind.EXPORT_SELECTED -> ExportStorageDialog(
            selectedCount = selectedCount,
            defaultMove = defaultMove,
            onDismiss = onDismiss,
            onConfirm = { move ->
                onDismiss()
                onExport(false, move)
            },
        )

        StorageDialogKind.CLEAR_ALL -> ClearStorageDialog(
            selectedCount = null,
            onDismiss = onDismiss,
            onConfirm = {
                onDismiss()
                onClear(true)
            },
        )

        StorageDialogKind.CLEAR_SELECTED -> ClearStorageDialog(
            selectedCount = selectedCount,
            onDismiss = onDismiss,
            onConfirm = {
                onDismiss()
                onClear(false)
            },
        )

        null -> Unit
    }
}

@Composable
private fun ExportStorageDialog(
    selectedCount: Int?,
    defaultMove: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (move: Boolean) -> Unit,
) {
    var move by rememberSaveable(selectedCount, defaultMove) { mutableStateOf(defaultMove) }
    val title = if (selectedCount == null) {
        stringResource(R.string.jail_storage_export_all_title)
    } else {
        pluralStringResource(R.plurals.jail_storage_export_selected_title, selectedCount, selectedCount)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.jail_storage_export_note))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .toggleable(value = move, role = Role.Checkbox, onValueChange = { move = it })
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Checkbox(checked = move, onCheckedChange = null)
                    Text(
                        text = stringResource(R.string.jail_storage_export_move),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(move) }) {
                Text(stringResource(R.string.jail_storage_export))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.jail_cancel))
            }
        },
    )
}

@Composable
private fun ClearStorageDialog(
    selectedCount: Int?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val title = if (selectedCount == null) {
        stringResource(R.string.jail_storage_clear_all_title)
    } else {
        pluralStringResource(R.plurals.jail_storage_delete_selected_title, selectedCount, selectedCount)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(stringResource(R.string.jail_storage_delete_body)) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(stringResource(R.string.jail_storage_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.jail_cancel))
            }
        },
    )
}
