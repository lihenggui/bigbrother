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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.model.SubjectCount
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.VOLUME_ROOT
import li.mercury.bigbrother.core.ui.isolateLtr
import li.mercury.bigbrother.core.ui.ltrContent
import li.mercury.bigbrother.core.ui.namedList
import li.mercury.bigbrother.core.ui.pluralSelector
import java.text.NumberFormat
import java.time.LocalDate
import java.time.ZoneId
import li.mercury.bigbrother.core.ui.R as UiR

/**
 * Bottom sheet for the files of an hour on the timeline: those opened, which
 * open with [onOpenFile] when tapped, those opened in the app's isolated
 * storage and those only looked for, with a link to the full folder browser.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TimelineFilesSheet(
    row: TimelineRow,
    files: TimelineFiles,
    appName: String,
    zone: ZoneId,
    today: LocalDate,
    onOpenFile: (String) -> Unit,
    onBrowseAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth()) {
            LazyColumn(
                modifier = Modifier.weight(1f, fill = false),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                item(key = "header") {
                    FilesSheetHeader(row, files, appName, zone, today, onDismiss)
                }
                filesSection(
                    keyPrefix = "read",
                    titleRes = if (files.hasWrite) R.string.timeline_files_opened_title else R.string.filter_read,
                    total = files.openedTotal,
                    files = files.opened,
                    openable = true,
                    onOpenFile = onOpenFile,
                )
                filesSection("withheld", R.string.section_withheld, files.withheldTotal, files.withheld, openable = false, onOpenFile)
                filesSection("looked", R.string.timeline_files_looked_section, files.lookedForTotal, files.lookedFor, openable = false, onOpenFile)
            }
            OutlinedButton(
                onClick = onBrowseAll,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 20.dp),
            ) {
                Text(stringResource(R.string.browse_files))
            }
        }
    }
}

@Composable
private fun FilesSheetHeader(
    row: TimelineRow,
    files: TimelineFiles,
    appName: String,
    zone: ZoneId,
    today: LocalDate,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val timeLabel = remember(row, zone, today, context) { formatSpan(context, row.firstSeen, row.lastSeen, zone, today) }
    Column(Modifier.padding(start = 8.dp, bottom = 8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ShapedIcon(Icons.Outlined.Folder, size = 48.dp, iconSize = 24.dp)
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.files_title),
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = appName + stringResource(UiR.string.dot_separator) + timeLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.close))
            }
        }
        FilesSummaryLine(files, Modifier.padding(top = 12.dp, end = 8.dp))
    }
}

@Composable
private fun FilesSummaryLine(files: TimelineFiles, modifier: Modifier = Modifier) {
    val parts = buildList {
        // Totals that are not exact are left to the sections, which mark them.
        val (opened, withheld, lookedFor) = Triple(files.openedTotal, files.withheldTotal, files.lookedForTotal)
        if (opened.any && opened.exact) {
            val plural = if (files.hasWrite) R.plurals.timeline_media_opened else R.plurals.files_read
            add(pluralStringResource(plural, opened.count.pluralSelector(), opened.count))
        }
        if (withheld.any && withheld.exact) add(withheldText(fileCount(withheld.count), refused = 0L))
        if (lookedFor.any && lookedFor.exact) {
            val plural = if (opened.any) R.plurals.paths_looked_for else R.plurals.timeline_paths_looked
            add(pluralStringResource(plural, lookedFor.count.pluralSelector(), lookedFor.count))
        }
        namedList(files.folders.map(::isolateLtr), total = files.folderCount)?.let(::add)
    }
    Text(
        text = parts.joinToString(stringResource(UiR.string.dot_separator)),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun LazyListScope.filesSection(
    keyPrefix: String,
    titleRes: Int,
    total: FileTotal,
    files: List<SubjectCount>,
    openable: Boolean,
    onOpenFile: (String) -> Unit,
) {
    if (files.isEmpty()) return
    item(key = "$keyPrefix:header", contentType = "section") {
        SectionHeader(
            title = stringResource(titleRes),
            trailing = if (total.exact) total.count.toString() else "${total.count}+",
        )
    }
    itemsIndexed(files, key = { _, sub -> "$keyPrefix:${sub.path}" }, contentType = { _, _ -> "file" }) { index, sub ->
        val relative = relativeStoragePath(sub.path)
        val name = relative.substringAfterLast('/').ifEmpty { relative }
        val parent = relative.substringBeforeLast('/', missingDelimiterValue = "")
        val canOpen = openable && sub.path.startsWith('/')
        val shapes = ListItemDefaults.segmentedShapes(index, files.size)
        val colors = ListItemDefaults.segmentedColors()
        val leading: @Composable () -> Unit = {
            Icon(fileTypeIcon(name, openable), contentDescription = null)
        }
        val trailing: (@Composable () -> Unit)? = if (canOpen) {
            {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                    contentDescription = stringResource(R.string.open_file),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        } else {
            null
        }
        val supportingSlot: (@Composable () -> Unit)? = if (parent.isNotEmpty() || sub.allowed > 1L || sub.denied > 0L) {
            { FileRowSupporting(parent, sub) }
        } else {
            null
        }
        val headline: @Composable () -> Unit = {
            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge.ltrContent())
        }
        if (canOpen) {
            ListItem(
                onClick = { onOpenFile(sub.path) },
                shapes = shapes,
                colors = colors,
                leadingContent = leading,
                supportingContent = supportingSlot,
                trailingContent = trailing,
                content = headline,
            )
        } else {
            ListItem(
                shapes = shapes,
                colors = colors,
                leadingContent = leading,
                supportingContent = supportingSlot,
                content = headline,
            )
        }
    }
}

@Composable
private fun FileRowSupporting(parent: String, subject: SubjectCount) {
    val separator = stringResource(UiR.string.dot_separator)
    val locale = LocalLocale.current.platformLocale
    val numbers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val parentPrefix = if (parent.isNotEmpty()) isolateLtr(parent) + separator else ""
    when {
        subject.allowed == 0L && subject.denied > 0L -> {
            val deniedText = if (subject.denied == 1L) {
                stringResource(R.string.outcome_denied)
            } else {
                pluralStringResource(R.plurals.total_blocked, subject.denied.pluralSelector(), subject.denied)
            }
            DeniedText(parentPrefix + deniedText, wrap = true)
        }

        subject.allowed > 0L && subject.denied > 0L -> {
            val allowedLabel = "${numbers.format(subject.allowed)}×"
            val mixed = stringResource(R.string.timeline_partly_denied, allowedLabel, numbers.format(subject.denied))
            Text(parentPrefix + mixed, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }

        subject.allowed > 1L -> {
            Text("$parentPrefix${numbers.format(subject.allowed)}×", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }

        parent.isNotEmpty() -> {
            Text(isolateLtr(parent), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun relativeStoragePath(path: String): String {
    val root = VOLUME_ROOT.find(path)?.value ?: return path
    return path.removePrefix(root).trimStart('/')
}

private fun fileTypeIcon(name: String, isFile: Boolean): ImageVector {
    if (!isFile) return Icons.Outlined.Folder
    return when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp", "dng" -> Icons.Outlined.Image
        "mp4", "mkv", "mov", "webm", "avi", "3gp" -> Icons.Outlined.VideoFile
        "mp3", "m4a", "flac", "wav", "ogg", "opus", "aac" -> Icons.Outlined.AudioFile
        else -> Icons.Outlined.Description
    }
}
