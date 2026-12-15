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

package li.mercury.bigbrother.feature.jail.impl

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxMode

internal class ContactControls(
    val global: Boolean = true,
    val inherited: Boolean = false,
    val available: Boolean = true,
    val onOpen: (Boolean) -> Unit = {},
)

@Composable
internal fun contactControls(
    mode: SandboxMode,
    onSave: (SandboxMode, (LoadFailure?) -> Unit) -> Unit,
    caller: String? = null,
    primary: Boolean = true,
    inherited: Boolean = false,
    viewModel: ContactPickerViewModel = hiltViewModel(),
): ContactControls {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val available = primary && viewModel.primaryUser
    if (state.open && available) {
        // Never save a search term in the activity's saved instance state.
        val query = remember { TextFieldState(state.query) }
        LaunchedEffect(query) {
            snapshotFlow { query.text.toString() }.collect(viewModel::search)
        }
        ContactPickerDialog(
            state = state,
            query = query,
            caller = caller,
            inherited = inherited,
            onClose = viewModel::requestClose,
            onToggle = viewModel::toggle,
            onSelectedOnly = viewModel::showSelected,
            onPreview = viewModel::showPreview,
            onClear = viewModel::clear,
            onRemoveUnavailable = viewModel::removeUnavailable,
            onRetry = viewModel::retry,
            onSave = { viewModel.save(onSave) },
        )
        state.confirmation?.let {
            val title = if (it == ContactConfirmation.DISCARD) R.string.jail_visible_discard else R.string.jail_contacts_clear_question
            SelectionConfirmation(stringResource(title), viewModel::dismissConfirmation, onConfirm = viewModel::confirm)
        }
    }
    return ContactControls(caller == null, inherited, available) { preview -> viewModel.open(mode, inherited, preview) }
}

@Composable
internal fun ContactChoices(mode: SandboxMode, controls: ContactControls, onChoose: (SandboxMode?) -> Unit) {
    val selected = mode is SandboxMode.SelectedContacts
    val empty = stringResource(R.string.jail_item_contacts_on)
    val chooseEmpty = confirmSelectionLoss(false, selected && !controls.inherited, empty) { onChoose(SandboxMode.ON) }
    Column {
        Column(Modifier.selectableGroup()) {
            ModeChoice(empty, stringResource(R.string.jail_item_contacts_on_detail), mode == SandboxMode.ON, chooseEmpty)
            if (controls.available) {
                ModeChoice(
                    title = stringResource(R.string.jail_contacts_selected),
                    detail = stringResource(R.string.jail_contacts_detail),
                    selected = selected,
                    onClick = { controls.onOpen(false) },
                )
            }
        }
        if (!controls.available) {
            Text(stringResource(R.string.jail_contacts_primary), style = MaterialTheme.typography.bodySmall)
        } else if (selected) {
            if (controls.inherited) {
                Text(stringResource(R.string.jail_visible_inherited), style = MaterialTheme.typography.bodySmall)
            }
            FlowRow(Modifier.padding(vertical = 4.dp)) {
                FilledTonalButton(onClick = { controls.onOpen(false) }) {
                    Text(
                        stringResource(
                            when {
                                controls.global -> R.string.jail_contacts_manage_global
                                controls.inherited -> R.string.jail_contacts_customize
                                else -> R.string.jail_contacts_manage
                            },
                        ),
                    )
                }
                TextButton(onClick = { controls.onOpen(true) }) { Text(stringResource(R.string.jail_contacts_preview)) }
            }
        }
    }
}
