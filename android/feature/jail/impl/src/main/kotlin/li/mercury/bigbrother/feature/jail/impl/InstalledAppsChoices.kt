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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.ui.AppIcon
import li.mercury.bigbrother.core.ui.GlobalPreset
import li.mercury.bigbrother.core.ui.appLabelArgument
import li.mercury.bigbrother.core.ui.R as UiR

internal data class VisibleAppsControls(
    val caller: String? = null,
    val inherited: Boolean = false,
    val preview: Map<String, AppInfo> = emptyMap(),
    val onEdit: () -> Unit = {},
)

/** Keep the dialog at the destination so recycling an expanded row cannot dismiss it. */
@Composable
internal fun visibleAppsControls(
    mode: SandboxMode?,
    onSave: (SandboxMode, (LoadFailure?) -> Unit) -> Unit,
    caller: String? = null,
    callerUid: Int? = null,
    resetTo: SandboxMode? = null,
    inherited: Boolean = false,
    viewModel: VisibleAppsViewModel = hiltViewModel(),
): VisibleAppsControls {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val names = remember(mode, resetTo) { (mode.previewNames() + resetTo.previewNames()).distinct() }
    val preview by produceState<Map<String, AppInfo>>(emptyMap(), names) {
        value = if (names.isEmpty()) emptyMap() else viewModel.preview(names)
    }
    val editor = state.visibility
    if (editor != null) {
        val query = rememberTextFieldState()
        LaunchedEffect(query) {
            snapshotFlow { query.text.toString() }.collect(viewModel::setQuery)
        }
        AppPickerDialog(
            state = state,
            query = query,
            onToggle = viewModel::toggle,
            onSelectedOnly = viewModel::showSelected,
            onRetry = viewModel::retry,
            onDismiss = viewModel::requestClose,
            onConfirm = { viewModel.save(onSave) },
        )
        if (editor.confirmDiscard) {
            SelectionConfirmation(title = stringResource(R.string.jail_visible_discard), onDismiss = viewModel::keepEditing, onConfirm = viewModel::close)
        }
    }
    return VisibleAppsControls(caller, inherited, preview) {
        if (mode != null) viewModel.open(callerUid, mode, caller, inherited)
    }
}

private const val PREVIEW_LIMIT = 3

private fun SandboxMode?.previewNames() = (this as? SandboxMode.Allow)?.packages.orEmpty().sorted().take(PREVIEW_LIMIT)

@Composable
internal fun InstalledAppsChoices(mode: SandboxMode, controls: VisibleAppsControls) {
    Column {
        val names = (mode as? SandboxMode.Allow)?.packages.orEmpty()
        if (controls.inherited) {
            Text(stringResource(R.string.jail_visible_inherited), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        if (names.isNotEmpty()) {
            Text(
                if (controls.caller == null) stringResource(R.string.jail_visible_global) else stringResource(R.string.jail_visible_caller, controls.caller),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(vertical = 6.dp),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (name in mode.previewNames()) {
                    val info = controls.preview[name]
                    val label = info?.label ?: name
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AppIcon(info, label, 24.dp)
                        Text(appLabelArgument(label, name), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (names.size > PREVIEW_LIMIT) Text("+${names.size - PREVIEW_LIMIT}", style = MaterialTheme.typography.bodyMedium)
            }
        }
        FilledTonalButton(onClick = controls.onEdit, modifier = Modifier.padding(vertical = 6.dp)) {
            Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            Text(
                stringResource(
                    when {
                        controls.inherited -> R.string.jail_visible_customize
                        names.isEmpty() -> R.string.jail_visible_choose
                        else -> R.string.jail_visible_edit
                    },
                ),
            )
        }
    }
}

@Composable
internal fun globalVisibilitySummary(mode: SandboxMode, controls: VisibleAppsControls): String {
    val summary = if (mode is SandboxMode.Allow) {
        val names = mode.previewNames().map { name -> appLabelArgument(controls.preview[name]?.label ?: name, name) }
        val others = mode.packages.size - names.size
        names.joinToString(stringResource(UiR.string.summary_separator)) + if (others > 0) " +$others" else ""
    } else {
        modeLabel(SandboxItem.INSTALLED_APPS, mode)
    }
    return listOf(stringResource(R.string.jail_global_settings), summary).joinToString(stringResource(R.string.jail_summary_separator))
}

@Composable
private fun lossTitle(apps: Boolean, contacts: Boolean): String? = when {
    apps && contacts -> stringResource(R.string.jail_replace_both)
    contacts -> stringResource(R.string.jail_contacts_replace)
    apps -> stringResource(R.string.jail_visible_replace)
    else -> null
}

@Composable
internal fun confirmSelectionLoss(apps: Boolean, contacts: Boolean, detail: String?, onConfirm: () -> Unit): () -> Unit {
    val title = lossTitle(apps, contacts) ?: return onConfirm
    var confirming by rememberSaveable { mutableStateOf(false) }
    if (confirming) {
        SelectionConfirmation(title, detail = detail, onDismiss = { confirming = false }) {
            confirming = false
            onConfirm()
        }
    }
    return { confirming = true }
}

@Composable
internal fun confirmPresetChange(global: Map<SandboxItem, SandboxMode>, onSelect: (GlobalPreset) -> Unit): (GlobalPreset) -> Unit {
    val apps = global[SandboxItem.INSTALLED_APPS] is SandboxMode.Allow
    val contacts = global[SandboxItem.CONTACTS] is SandboxMode.SelectedContacts
    val title = lossTitle(apps, contacts) ?: return onSelect
    var pending by rememberSaveable { mutableStateOf<GlobalPreset?>(null) }
    pending?.let { preset ->
        val detail = listOfNotNull(
            stringResource(R.string.jail_item_installed_apps_on_detail).takeIf { apps },
            stringResource(R.string.jail_contacts_preset).takeIf { contacts },
        ).joinToString("\n")
        SelectionConfirmation(title, detail = detail, onDismiss = { pending = null }) {
            pending = null
            onSelect(preset)
        }
    }
    return { pending = it }
}

@Composable
internal fun SelectionConfirmation(title: String, onDismiss: () -> Unit, detail: String? = null, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = detail?.let { { Text(it) } },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(android.R.string.ok)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.jail_cancel)) } },
    )
}
