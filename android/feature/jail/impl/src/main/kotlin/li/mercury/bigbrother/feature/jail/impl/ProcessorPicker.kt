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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import li.mercury.bigbrother.core.model.Chip
import li.mercury.bigbrother.core.model.ChipMaker
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.title
import li.mercury.bigbrother.core.ui.R as UiR

/** Whether a tap on the item's row opens a sheet instead of expanding the row. */
internal val SandboxItem.opensSheet: Boolean get() = this == SandboxItem.CPU_INFO

private val ChipRowHeight = 64.dp

/**
 * The processors an app can be shown, by maker. [mode] is what applies. With
 * [resetTo], the global mode of an app with one of its own, choosing the chip
 * of that mode counts even if it is shown already. Those in [exceeding] have instructions the
 * device lacks and get a warning, but can be chosen.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ProcessorSheet(
    mode: SandboxMode,
    resetTo: SandboxMode?,
    exceeding: Set<Chip>,
    onChoose: (SandboxMode) -> Unit,
    onDismiss: () -> Unit,
) {
    val shown = mode.shownChip
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val scope = rememberCoroutineScope()
    var maker by rememberSaveable { mutableStateOf((shown ?: Chip.DEFAULT).maker) }
    // Each choice restarts the app, so only the first tap counts while the sheet closes.
    var closing by remember { mutableStateOf(false) }
    // The background of the page behind it, so that the rows look the same on both.
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.jail_processor_title),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(horizontal = 8.dp).semantics { heading() },
            )
            ConnectedButtons(
                options = ChipMaker.entries,
                selected = maker,
                onSelect = { maker = it },
                label = { stringResource(it.title) },
                compact = true,
                colors = ToggleButtonDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceBright),
            )
            FadeThrough(maker, kind = { it }) { of ->
                ChipRows(of, shown, exceeding) { chip ->
                    if (!closing) {
                        closing = true
                        val chosen = SandboxMode.showing(chip)
                        if (chosen != mode || chosen == resetTo) onChoose(chosen)
                        scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ChipRows(maker: ChipMaker, shown: Chip?, exceeding: Set<Chip>, onClick: (Chip) -> Unit) {
    val chips = remember(maker) { Chip.entries.filter { it.maker == maker } }
    // The same height for every maker, so that the buttons above do not move.
    val most = remember { Chip.entries.groupingBy { it.maker }.eachCount().values.max() }
    Column(
        modifier = Modifier
            .selectableGroup()
            .heightIn(min = ChipRowHeight * most + ListItemDefaults.SegmentedGap * (most - 1)),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        chips.forEachIndexed { index, chip ->
            ListItem(
                selected = chip == shown,
                onClick = { onClick(chip) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = ChipRowHeight),
                shapes = ListItemDefaults.segmentedShapes(index, chips.size),
                colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceBright),
                supportingContent = when (chip) {
                    in exceeding -> {
                        { Text(stringResource(R.string.jail_processor_may_crash), color = MaterialTheme.colorScheme.tertiary) }
                    }

                    Chip.DEFAULT -> {
                        { Text(stringResource(R.string.jail_processor_default)) }
                    }

                    else -> null
                },
                trailingContent = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(chip.year.toString(), style = MaterialTheme.typography.bodyMedium)
                        if (chip == shown) Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    }
                },
                verticalAlignment = Alignment.CenterVertically,
            ) { Text(stringResource(chip.title)) }
        }
    }
}

/** [status] of the item's row, with the warning about the chip it names. */
@Composable
internal fun withCrashWarning(status: String): AnnotatedString {
    // Non-breaking spaces keep the warning on one line.
    val warning = stringResource(UiR.string.dot_separator) + stringResource(R.string.jail_processor_may_crash).replace(' ', '\u00A0')
    val style = SpanStyle(color = MaterialTheme.colorScheme.tertiary)
    return buildAnnotatedString {
        append(status)
        withStyle(style) { append(warning) }
    }
}
