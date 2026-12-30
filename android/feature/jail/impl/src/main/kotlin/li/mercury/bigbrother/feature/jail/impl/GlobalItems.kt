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

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.InstallMobile
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.SegmentedSwitchRow
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.ui.GlobalPreset
import li.mercury.bigbrother.core.ui.Note
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.matchingGlobalPreset
import li.mercury.bigbrother.feature.jail.impl.network.globalNetworkSection

/** What is isolated by default, and how: every item, whether new apps are, and the presets. */
internal fun LazyListScope.globalItemsSection(
    state: JailSettingsUiState,
    global: Map<SandboxItem, SandboxMode>,
    groups: ItemGroupsState,
    onSetOn: (SandboxItem, Boolean) -> Unit,
    onChoose: (SandboxItem, SandboxMode) -> Unit,
    clipboard: ClipboardControls,
    visibleApps: VisibleAppsControls,
    contacts: ContactControls,
    onSetAutoIsolate: (Boolean) -> Unit,
    onSelectPreset: (GlobalPreset) -> Unit,
) {
    item(key = "auto_isolate", contentType = "switch") {
        SegmentedSwitchRow(
            title = stringResource(R.string.jail_auto_isolate),
            checked = state.autoIsolate,
            onCheckedChange = onSetAutoIsolate,
            leadingContent = { ShapedIcon(Icons.Outlined.InstallMobile) },
            modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(top = 8.dp, bottom = 12.dp),
            showThumbIcon = true,
        )
    }
    item(key = "preset", contentType = "preset") {
        GlobalPresetCard(
            active = when (val pending = state.pendingPreset) {
                PendingPreset.None -> matchingGlobalPreset(global)
                is PendingPreset.Selected -> pending.preset
                PendingPreset.Custom -> null
            },
            applying = state.applyingPreset,
            onSelect = confirmPresetChange(global, onSelectPreset),
            modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(bottom = 4.dp),
        )
    }
    itemGroups(
        groups = groups,
        advancedUnmet = state.advancedUnmet,
        header = { group, modifier -> SectionHeader(stringResource(group.title), modifier) },
        row = { item, index, count, modifier ->
            GlobalItemRow(item, index, count, state, groups, onSetOn, onChoose, clipboard, visibleApps, contacts, modifier)
        },
    )
    item(key = "restart", contentType = "note") { Note(stringResource(R.string.jail_restart_note), Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(top = 8.dp)) }
    globalNetworkSection(
        mode = state.modeOf(SandboxItem.NETWORK),
        unmet = state.status?.unmet(SandboxItem.NETWORK).orEmpty(),
        onSetBlocked = { blocked -> onSetOn(SandboxItem.NETWORK, blocked) },
    )
}

@Composable
private fun GlobalItemRow(
    item: SandboxItem,
    index: Int,
    count: Int,
    state: JailSettingsUiState,
    groups: ItemGroupsState,
    onSetOn: (SandboxItem, Boolean) -> Unit,
    onChoose: (SandboxItem, SandboxMode) -> Unit,
    clipboard: ClipboardControls,
    visibleApps: VisibleAppsControls,
    contacts: ContactControls,
    modifier: Modifier = Modifier,
) {
    val mode = state.modeOf(item)
    ItemRow(
        item = item,
        mode = mode,
        canAsk = state.status?.let { status ->
            (status.hookHealth[SandboxPart.CLIPBOARD_HOOK] == SandboxHookState.WORKING)
                .takeIf { item == SandboxItem.CLIPBOARD }
        },
        clipboard = if (item == SandboxItem.CLIPBOARD) clipboard else ClipboardControls(),
        visibleApps = visibleApps,
        contacts = contacts,
        resetTo = null,
        unmet = state.status?.unmet(item, mode).orEmpty() + contacts.globalUnmet(mode),
        systemScope = state.systemScope,
        hookHealth = state.status?.hookHealth.orEmpty(),
        exceedingChips = state.status?.exceedingChips.orEmpty(),
        expanded = groups.expanded == item,
        onExpandedChange = { open -> groups.expanded = item.takeIf { open } },
        onCheckedChange = { on -> onSetOn(item, on) },
        onChoose = { chosen ->
            if (chosen != null && (item != SandboxItem.CLIPBOARD || chosen != mode)) {
                onChoose(item, chosen)
            }
        },
        index = index,
        count = count,
        modifier = modifier,
    )
}
