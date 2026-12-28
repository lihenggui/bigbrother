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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import li.mercury.bigbrother.core.model.ContactGrant
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.ui.R as UiR

internal class ContactControls(
    val global: Boolean = true,
    val inherited: Boolean = false,
    val available: Boolean = true,
    val status: HookStatusUiState = HookStatusUiState(contacts = ContactCheck.READY),
    val checkWhenCollapsed: Boolean = false,
    val onInspect: (Boolean) -> Unit = {},
    val onOpen: (Boolean) -> Unit = {},
) {
    fun globalUnmet(mode: SandboxMode): Set<SandboxPart> {
        if (!available || mode !is SandboxMode.SelectedContacts) return emptySet()
        return when (status.contacts) {
            ContactCheck.READY, ContactCheck.CHECKING -> emptySet()
            ContactCheck.MISSING -> setOf(SandboxPart.CONTACTS_HOOK)
            ContactCheck.UNKNOWN -> setOf(SandboxPart.CONTACTS_UNKNOWN)
        }
    }

    fun globalHint(mode: SandboxMode): Int? = if (global && available && mode is SandboxMode.SelectedContacts) status.contactHint else null
}

// A lazy row leaves composition as it scrolls off screen. Keep the check tied to the expanded setting.
@Composable
internal fun ObserveContacts(controls: ContactControls, expanded: SandboxItem?) {
    val needed = controls.available && (controls.checkWhenCollapsed || expanded == SandboxItem.CONTACTS)
    DisposableEffect(needed, controls.onInspect) {
        controls.onInspect(needed)
        onDispose { controls.onInspect(false) }
    }
}

// Users can always narrow an existing list, including when the provider cannot be reached.
internal fun addsContacts(mode: SandboxMode, selected: Set<ContactGrant>): Boolean = selected.any { (mode as? SandboxMode.SelectedContacts)?.rows?.get(it.rowId) != it }

@Composable
internal fun contactControls(
    hooks: HookControls,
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
            onClose = viewModel::requestClose,
            onToggle = viewModel::toggle,
            onSelectedOnly = viewModel::showSelected,
            onPreview = viewModel::showPreview,
            onClear = viewModel::clear,
            onRemoveUnavailable = viewModel::removeUnavailable,
            onRetry = viewModel::retry,
            saveHint = hooks.status.contactHint.takeIf { addsContacts(mode, state.selected) },
            onSave = { viewModel.save(onSave) },
        )
        state.confirmation?.let {
            val title = if (it == ContactConfirmation.DISCARD) R.string.jail_visible_discard else R.string.jail_contacts_clear_question
            SelectionConfirmation(stringResource(title), viewModel::dismissConfirmation, onConfirm = viewModel::confirm)
        }
    }
    return ContactControls(
        global = caller == null,
        inherited = inherited,
        available = available,
        status = hooks.status,
        checkWhenCollapsed = state.open || (caller == null && mode is SandboxMode.SelectedContacts),
        onInspect = hooks.onInspect,
        onOpen = { preview -> viewModel.open(mode, inherited, preview) },
    )
}

@Composable
internal fun ContactChoices(mode: SandboxMode, controls: ContactControls, onChoose: (SandboxMode?) -> Unit) {
    val selected = mode is SandboxMode.SelectedContacts
    val empty = stringResource(UiR.string.jail_item_contacts_on)
    val chooseEmpty = confirmSelectionLoss(false, selected && !controls.inherited, empty) { onChoose(SandboxMode.ON) }
    Column {
        Column(Modifier.selectableGroup()) {
            ModeChoice(empty, stringResource(R.string.jail_item_contacts_on_detail), mode == SandboxMode.ON, chooseEmpty)
            if (controls.available) {
                ModeChoice(
                    title = stringResource(R.string.jail_contacts_selected),
                    detail = stringResource(controls.status.contactHint ?: R.string.jail_contacts_detail),
                    enabled = selected || controls.status.contacts == ContactCheck.READY,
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
