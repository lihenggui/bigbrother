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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.designsystem.icon.CageIcons
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.ui.ExpandChevron
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.OpenChevron
import li.mercury.bigbrother.core.ui.Pop
import li.mercury.bigbrother.core.ui.categoriesSummary
import li.mercury.bigbrother.core.ui.dataCategories
import li.mercury.bigbrother.core.ui.label
import li.mercury.bigbrother.core.ui.title
import li.mercury.bigbrother.core.ui.R as UiR

/**
 * The first heading of the items, with the way back to the global settings at
 * its end. When space is tight, the reset button moves below it.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ItemsHeader(title: String, showReset: Boolean, onReset: () -> Unit, modifier: Modifier = Modifier) {
    FlowRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 4.dp, top = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmallEmphasized,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .padding(vertical = 10.dp)
                .semantics { heading() },
        )
        Pop(showReset) {
            TextButton(onClick = onReset) {
                Text(stringResource(R.string.jail_reset))
            }
        }
    }
}

@Composable
internal fun ShowAllToggle(showAll: Boolean, count: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    TextButton(onClick = onClick, modifier = modifier.fillMaxWidth()) {
        FadeThrough(showAll, kind = { it }) { shown ->
            Text(
                if (shown) {
                    stringResource(R.string.jail_fewer_items)
                } else {
                    pluralStringResource(R.plurals.jail_more_items, count, count)
                },
            )
        }
        Spacer(Modifier.size(6.dp))
        ExpandChevron(showAll)
    }
}

/**
 * The ways an item can be on, one to be chosen when there is more than one
 * (none chosen while it is off), or what its one way does; and, with
 * [resetTo], the way back to the global settings' mode.
 */
@Composable
internal fun ItemChoices(
    item: SandboxItem,
    mode: SandboxMode,
    onModes: List<SandboxMode>,
    askHint: Int?,
    decisions: ClipboardDecisions,
    clipboard: ClipboardControls,
    visibleApps: VisibleAppsControls,
    contacts: ContactControls,
    resetTo: SandboxMode?,
    onChoose: (SandboxMode?) -> Unit,
) {
    Column(Modifier.padding(start = 60.dp, end = 12.dp, bottom = 12.dp)) {
        if (item == SandboxItem.INSTALLED_APPS) {
            if (mode.isOn) {
                InstalledAppsChoices(mode, visibleApps)
            } else {
                Text(stringResource(R.string.jail_visible_off_detail), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else if (item == SandboxItem.CONTACTS) {
            ContactChoices(mode, contacts, onChoose)
        } else if (onModes.size > 1) {
            // Selecting a mode also enables the item in the same write.
            Column(Modifier.selectableGroup()) {
                for (choice in onModes) {
                    ModeChoice(
                        title = modeLabel(item, choice),
                        detail = if (choice == SandboxMode.ASK && askHint != null) stringResource(askHint) else modeDetail(item, choice),
                        enabled = choice != SandboxMode.ASK || askHint == null,
                        selected = mode == choice,
                        onClick = { onChoose(choice) },
                    )
                }
            }
        } else if (item.explained) {
            Text(
                modeDetail(item, mode.takeIf { it.isOn } ?: SandboxMode.ON),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        }
        if (item == SandboxItem.CLIPBOARD) {
            ClipboardSavedChoices(controls = clipboard, singleDecisions = decisions)
        }
        if (resetTo != null) {
            val target = if (item == SandboxItem.INSTALLED_APPS) globalVisibilitySummary(resetTo, visibleApps) else null
            TextButton(onClick = confirmSelectionLoss(mode is SandboxMode.Allow, mode is SandboxMode.SelectedContacts, target) { onChoose(null) }) {
                Icon(Icons.AutoMirrored.Outlined.Undo, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                if (item == SandboxItem.INSTALLED_APPS) {
                    Text(stringResource(R.string.jail_visible_reset))
                } else {
                    Text(stringResource(R.string.jail_reset_item, resetLabel(item, resetTo)))
                }
            }
            if (target != null) {
                Text(target, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 6.dp))
            }
        }
        if (item == SandboxItem.INSTALLED_APPS && mode.isOn) {
            Text(modeDetail(item, mode), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun ModeChoice(title: String, detail: String, selected: Boolean, onClick: () -> Unit, enabled: Boolean = true) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick, enabled = enabled)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The way to what the app accessed, with the kinds of data it accessed in the range that opens. */
@Composable
internal fun RecordsRow(records: AppSummary?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    LinkRow(
        // The window is named: App detail may have been showing another.
        title = listOf(stringResource(R.string.jail_records), stringResource(RECORDS_RANGE.label)).joinToString(stringResource(UiR.string.dot_separator)),
        supporting = records?.dataCategories()?.let { categoriesSummary(it).firstOrNull() },
        onClick = onClick,
        index = 0,
        count = 1,
        leading = { ShapedIcon(Icons.Outlined.History) },
        modifier = modifier,
        trailing = { OpenChevron() },
    )
}

/** Takes the app out of the sandbox; its isolated storage keeps what it saved. */
@Composable
internal fun ReleaseRow(onClick: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    LinkRow(
        title = stringResource(R.string.jail_release),
        supporting = stringResource(R.string.jail_release_all_summary),
        onClick = onClick,
        index = 0,
        count = 1,
        leading = { ShapedIcon(CageIcons.Open) },
        modifier = modifier,
        enabled = enabled,
    )
}
