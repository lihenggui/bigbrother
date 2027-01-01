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

package li.mercury.bigbrother.feature.appdetail.impl

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.ClipboardProbes
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.ui.OpenChevron
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.SummaryCounts
import li.mercury.bigbrother.core.ui.animatedSegmentedShapes
import li.mercury.bigbrother.core.ui.clipboardSummary
import li.mercury.bigbrother.core.ui.isolateLtr
import li.mercury.bigbrother.core.ui.namedList
import li.mercury.bigbrother.core.ui.onLabel
import li.mercury.bigbrother.core.ui.shortTime
import li.mercury.bigbrother.core.ui.topicTitle
import li.mercury.bigbrother.core.ui.withheldAnswer

/** What the rows of the page lead to. */
internal class AppDetailActions(
    val onOpenFiles: (location: String?, showAllAccess: Boolean) -> Unit,
    val onOpenRecord: (topic: String) -> Unit,
    val onOpenAllRecords: () -> Unit,
    val onToggle: (KindsGroup) -> Unit,
)

@Composable
internal fun AppDetailRow(
    item: Item,
    state: AppDetailUiState,
    openRecord: String?,
    actions: AppDetailActions,
    modifier: Modifier = Modifier,
) {
    when (item) {
        is Item.Header -> SectionHeader(stringResource(item.title), modifier.padding(top = 8.dp))

        is Item.Kind -> KindRow(item, state, openRecord, actions, modifier)

        is Item.Group -> KindsRow(
            title = stringResource(item.group.title),
            icon = item.group.category.icon,
            supporting = { GroupSupporting(item) },
            expanded = item.expanded,
            index = item.index,
            count = item.count,
            onClick = { actions.onToggle(item.group) },
            modifier = modifier,
        )

        is Item.ClipboardProbe -> ClipboardProbeRow(item.probes, item.index, item.count, modifier)

        Item.AllRecords -> AllRecordsRow(actions.onOpenAllRecords, modifier.padding(top = 12.dp))

        is Item.Info -> InfoRow(item.label, item.value, item.index, item.count, modifier)

        Item.Launch -> LaunchButton(state.app.packageName, modifier)
    }
}

@Composable
private fun KindRow(item: Item.Kind, state: AppDetailUiState, openRecord: String?, actions: AppDetailActions, modifier: Modifier = Modifier) {
    val supporting = kindSupporting(item, state)
    when (val kind = item.kind) {
        is RecordKind.Files -> FilesRow(item, kind.summary, supporting, actions, modifier)

        is RecordKind.Topic -> TopicRow(
            group = kind.group,
            time = item.section.timeOf(kind.group.lastObtained, kind.group.lastWithheld, kind.group.lastSeen),
            index = item.index,
            count = item.count,
            selected = openRecord == kind.group.topic,
            onOpen = { actions.onOpenRecord(kind.group.topic) },
            modifier = modifier,
            supporting = supporting,
        )
    }
}

/** When what a section tells of last happened. */
private fun Section.timeOf(lastObtained: Long?, lastWithheld: Long?, lastSeen: Long): Long = when (this) {
    Section.OBTAINED -> lastObtained
    Section.WITHHELD -> lastWithheld
    Section.NOT_OBTAINED, Section.OTHER -> null
} ?: lastSeen

/** The line under a kind of data, which differs by section; null when there is nothing to add to its name. */
@Composable
private fun kindSupporting(item: Item.Kind, state: AppDetailUiState): (@Composable () -> Unit)? {
    val probeNote = clipboardProbeNote(item, state)
    val text = when (item.section) {
        Section.OBTAINED -> obtainedText(item.kind, state)
        Section.WITHHELD -> withheldAnswerText(item.kind)
        Section.NOT_OBTAINED -> return { RefusedText(item.kind, state.range, probeNote) }
        Section.OTHER -> return { OtherText(item.kind, state.range, probeNote) }
    }
    val combined = listOfNotNull(text, probeNote).takeIf { it.isNotEmpty() }?.joinToString(stringResource(R.string.time_separator))
        ?: return null
    return { Text(combined, maxLines = 2, overflow = TextOverflow.Ellipsis) }
}

@Composable
private fun clipboardProbeNote(item: Item.Kind, state: AppDetailUiState): String? {
    val records = state.records ?: return null
    val topic = (item.kind as? RecordKind.Topic)?.group?.topic
    if (topic != CLIPBOARD_TOPIC || records.clipboardProbeSection != item.section) return null
    val total = records.clipboardProbes.total
    if (total <= 0L) return null
    return clipboardProbeCountText(total)
}

@Composable
private fun clipboardProbeCountText(total: Long): String {
    val quantity = total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    return pluralStringResource(R.plurals.clipboard_probes_count, quantity, total)
}

/** That an isolated app is let have it, before which files or how often. */
@Composable
private fun obtainedText(kind: RecordKind, state: AppDetailUiState): String? {
    val app = (state.isolation as? Isolation.Isolated)?.app
    val open = if (app != null && kind.leftOpenTo(app)) stringResource(R.string.isolation_not_isolated) else null
    val what = when (kind) {
        is RecordKind.Files -> {
            val separator = stringResource(R.string.time_separator)
            kind.summary.mainFolder?.let { isolateLtr(it.label) + separator + fileCount(it.files.toLong()) } ?: stringResource(R.string.group_media)
        }

        is RecordKind.Topic -> frequencyAlone(kind.group.obtainedOn, state.range)
    }
    return listOfNotNull(open, what).takeIf { it.isNotEmpty() }?.joinToString(stringResource(R.string.time_separator))
}

/** What the app got in place of the data. */
@Composable
private fun withheldAnswerText(kind: RecordKind): String? = when (kind) {
    is RecordKind.Files -> kind.sandboxItem.onLabel
    is RecordKind.Topic -> withheldAnswer(kind.group.topic)
}?.let { stringResource(it) }

@Composable
private fun RefusedText(kind: RecordKind, range: TimeRange, probeNote: String?) {
    when (kind) {
        is RecordKind.Files -> DeniedText(stringResource(R.string.outcome_denied))

        is RecordKind.Topic -> {
            if (probeNote == null) {
                TopicSummary(kind.group, range)
            } else {
                Text(probeNote, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun OtherText(kind: RecordKind, range: TimeRange, probeNote: String?) {
    when (kind) {
        is RecordKind.Files -> {
            val count = kind.summary.lookedFor
            Text(pluralStringResource(R.plurals.timeline_paths_looked, count, count))
        }

        is RecordKind.Topic -> {
            val written = kind.group.clipboard?.takeIf { kind.group.onlyWritten }
            if (written != null) {
                val summary = listOfNotNull(clipboardSummary(written, SummaryCounts.NONE), probeNote)
                    .joinToString(stringResource(R.string.time_separator))
                Text(summary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            } else {
                TopicSummary(kind.group, range)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ClipboardProbeRow(probes: ClipboardProbes, index: Int, count: Int, modifier: Modifier = Modifier) {
    ListItem(
        modifier = modifier,
        shapes = animatedSegmentedShapes(index, count),
        colors = ListItemDefaults.segmentedColors(),
        leadingContent = { Icon(Icons.Outlined.ContentPaste, contentDescription = null) },
        supportingContent = { Text(clipboardProbeCountText(probes.total)) },
        trailingContent = probes.lastSeen?.let { ts -> { Text(shortTime(ts), style = MaterialTheme.typography.labelMedium) } },
    ) {
        Text(stringResource(R.string.clipboard_probes_title))
    }
}

/** The kinds that track by name, which are few, and how many tell about the device. */
@Composable
private fun GroupSupporting(item: Item.Group) {
    if (item.group == KindsGroup.DEVICE) {
        Text(itemCount(item.kinds.size))
        return
    }
    val obtained = item.kinds.filter { it.obtained }
    val names = namedList(obtained.ifEmpty { item.kinds }.map { kindName(it) }).orEmpty()
    if (obtained.isEmpty()) {
        DeniedText(stringResource(R.string.outcome_denied) + stringResource(R.string.time_separator) + names, wrap = true)
    } else {
        Text(names, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun kindName(kind: RecordKind): String = when (kind) {
    is RecordKind.Files -> stringResource(kind.category.title)
    is RecordKind.Topic -> topicTitle(kind.group.topic)?.let { stringResource(it) } ?: isolateLtr(kind.group.topic)
}

/** The files of an app, which open in the file browser. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FilesRow(
    item: Item.Kind,
    files: FilesSummary,
    supporting: (@Composable () -> Unit)?,
    actions: AppDetailActions,
    modifier: Modifier = Modifier,
) {
    val time = item.section.timeOf(files.lastObtained, files.lastWithheld, files.lastSeen)
    ListItem(
        // Only what was read shows there otherwise.
        onClick = { actions.onOpenFiles(null, files.hasWrite || item.section != Section.OBTAINED) },
        modifier = modifier,
        shapes = animatedSegmentedShapes(item.index, item.count),
        colors = ListItemDefaults.segmentedColors(),
        leadingContent = { Icon(Icons.Outlined.Folder, contentDescription = null) },
        supportingContent = supporting,
        trailingContent = { Text(shortTime(time), style = MaterialTheme.typography.labelMedium) },
    ) {
        Text(stringResource(item.kind.category.title))
    }
}

/** Leads to every record in time order. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AllRecordsRow(onClick: () -> Unit, modifier: Modifier = Modifier) {
    ListItem(
        onClick = onClick,
        modifier = modifier,
        shapes = ListItemDefaults.segmentedShapes(0, 1),
        colors = ListItemDefaults.segmentedColors(),
        leadingContent = { Icon(Icons.Outlined.History, contentDescription = null) },
        trailingContent = { OpenChevron() },
    ) {
        Text(stringResource(R.string.all_records))
    }
}

/** Opens the app, when it has a screen to open. */
@Composable
internal fun LaunchButton(packageName: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val launch = remember(packageName) { context.packageManager.getLaunchIntentForPackage(packageName) }
        ?: return
    OutlinedButton(
        onClick = { context.startActivity(launch) },
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 12.dp),
    ) {
        Text(stringResource(R.string.info_launch))
    }
}
