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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.model.SandboxEffect
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SystemHooks
import li.mercury.bigbrother.core.model.effect
import li.mercury.bigbrother.core.model.restart
import li.mercury.bigbrother.core.ui.ExpandChevron
import li.mercury.bigbrother.core.ui.RevealNotNull
import li.mercury.bigbrother.core.ui.SandboxItemGroup
import li.mercury.bigbrother.core.ui.afterRestart
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.animatedSegmentedShapes
import li.mercury.bigbrother.core.ui.notInEffectSummary

/** Which item shows its choices, and whether the folded items and the advanced options are open. */
@Stable
internal class ItemGroupsState(expanded: SandboxItem?, foldedOpen: Boolean, advancedOpen: Boolean) {
    var expanded: SandboxItem? by mutableStateOf(expanded)
    var foldedOpen: Boolean by mutableStateOf(foldedOpen)
    var advancedOpen: Boolean by mutableStateOf(advancedOpen)

    companion object {
        val Saver: Saver<ItemGroupsState, Any> = listSaver(
            save = { listOf(it.expanded, it.foldedOpen, it.advancedOpen) },
            restore = { (expanded, foldedOpen, advancedOpen) -> ItemGroupsState(expanded as SandboxItem?, foldedOpen as Boolean, advancedOpen as Boolean) },
        )
    }
}

@Composable
internal fun rememberItemGroupsState(
    expanded: SandboxItem? = null,
    foldedOpen: Boolean = false,
    advancedOpen: Boolean = expanded in SandboxItemGroup.ADVANCED.items,
): ItemGroupsState = rememberSaveable(saver = ItemGroupsState.Saver) { ItemGroupsState(expanded, foldedOpen, advancedOpen) }

/** The items of a group that are on but not enforced, whether a restart puts others in effect, and those enforced only in part. */
@Immutable
internal data class UnmetItems(
    val notInEffect: List<SandboxItem> = emptyList(),
    val restart: SandboxEffect? = null,
    val partly: List<SandboxItem> = emptyList(),
)

internal fun SandboxItemGroup.unmetItems(modeOf: (SandboxItem) -> SandboxMode, unmetOf: (SandboxItem) -> Set<SandboxPart>, hooks: SystemHooks): UnmetItems {
    val byEffect = items.filter { modeOf(it).isOn }.groupBy { it.effect(unmetOf(it), hooks) }
    return UnmetItems(
        notInEffect = byEffect[SandboxEffect.NONE].orEmpty(),
        restart = byEffect.keys.restart(),
        partly = byEffect[SandboxEffect.PARTLY].orEmpty(),
    )
}

/**
 * The items under the headings of their groups, then a button that shows the
 * [folded] ones below it, and last the advanced options behind a row that opens
 * to them. Closed, that row tells what is [advancedUnmet].
 */
internal fun LazyListScope.itemGroups(
    groups: ItemGroupsState,
    advancedUnmet: UnmetItems,
    folded: List<SandboxItem> = emptyList(),
    header: @Composable (group: SandboxItemGroup, modifier: Modifier) -> Unit,
    row: @Composable (item: SandboxItem, index: Int, count: Int, modifier: Modifier) -> Unit,
) {
    for (group in SandboxItemGroup.entries - SandboxItemGroup.ADVANCED) {
        val items = group.items - folded.toSet()
        if (items.isEmpty()) continue
        item(key = group.name, contentType = "section") { header(group, Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
        itemRows(items, first = 0, count = items.size, row)
    }
    if (folded.isNotEmpty()) {
        item(key = "folded", contentType = "show-all") {
            ShowAllToggle(groups.foldedOpen, folded.size, onClick = { groups.foldedOpen = !groups.foldedOpen }, Modifier.animatedRow(this, MaterialTheme.motionScheme))
        }
        if (groups.foldedOpen) itemRows(folded, first = 0, count = folded.size, row)
    }
    val advanced = SandboxItemGroup.ADVANCED
    val count = if (groups.advancedOpen) advanced.items.size + 1 else 1
    item(key = advanced.name, contentType = "advanced") {
        AdvancedOptionsRow(
            expanded = groups.advancedOpen,
            onExpandedChange = { groups.advancedOpen = it },
            unmet = advancedUnmet,
            count = count,
            modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(top = 16.dp),
        )
    }
    if (groups.advancedOpen) itemRows(advanced.items, first = 1, count = count, row)
}

private fun LazyListScope.itemRows(
    items: List<SandboxItem>,
    first: Int,
    count: Int,
    row: @Composable (item: SandboxItem, index: Int, count: Int, modifier: Modifier) -> Unit,
) {
    items.forEachIndexed { index, item ->
        item(key = item.id, contentType = "jail-item") { row(item, first + index, count, Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
    }
}

/** The first of [count] rows: the others are the options it opens to. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AdvancedOptionsRow(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    unmet: UnmetItems,
    count: Int,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val state = stringResource(if (expanded) R.string.jail_choices_shown else R.string.jail_choices_hidden)
    ListItem(
        onClick = { onExpandedChange(!expanded) },
        modifier = modifier.semantics {
            role = Role.Button
            stateDescription = state
        },
        shapes = animatedSegmentedShapes(0, count),
        colors = ListItemDefaults.segmentedColors(),
        leadingContent = { ShapedIcon(Icons.Outlined.Tune) },
        trailingContent = { ExpandChevron(expanded, tint = colors.onSurfaceVariant) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // In line with the items below, which leave more space after the icon.
        Column(Modifier.padding(start = 4.dp)) {
            Text(stringResource(SandboxItemGroup.ADVANCED.title))
            // Opened, the rows below say this themselves.
            UnmetLine(unmet.notInEffect.takeIf { !expanded && it.isNotEmpty() }, colors.error) { notInEffectSummary(it) }
            UnmetLine(unmet.restart?.afterRestart.takeIf { !expanded }, colors.onSurfaceVariant) { stringResource(it) }
            UnmetLine(unmet.partly.takeIf { !expanded && it.isNotEmpty() }, colors.onSurfaceVariant) { items ->
                items.map { stringResource(it.partlyInEffect) }.joinToString("\n")
            }
        }
    }
}

@Composable
private fun <T : Any> UnmetLine(content: T?, color: Color, text: @Composable (T) -> String) {
    RevealNotNull(content) { Text(text(it), style = MaterialTheme.typography.bodyMedium, color = color) }
}
