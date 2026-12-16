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
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.AppTimelineEntry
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
 * Bottom sheet for a coalesced shared-storage burst on the timeline: lists the
 * files touched in that burst (opened files first, then looked-for paths) so
 * tapping any file opens it directly via [onOpenFile], with a link to the full
 * folder browser.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TimelineFileBurstSheet(
    entry: AppTimelineEntry,
    appName: String,
    zone: ZoneId,
    today: LocalDate,
    onOpenFile: (String) -> Unit,
    onBrowseAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val openedCount = entry.filesRead.coerceAtMost(entry.subjects.size.toLong()).toInt()
    val openedFiles = remember(entry, openedCount) { entry.subjects.take(openedCount) }
    val lookedFiles = remember(entry, openedCount) { entry.subjects.drop(openedCount) }
    val lookedTotal = (entry.paths - entry.filesRead).coerceAtLeast(0L)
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
                    FileBurstHeader(entry, appName, zone, today, onDismiss)
                }
                if (openedFiles.isNotEmpty()) {
                    fileBurstSection(
                        keyPrefix = "read",
                        titleRes = if (Action.hasWrite(entry.modes)) R.string.timeline_files_opened_title else R.string.filter_read,
                        totalCount = entry.filesRead,
                        files = openedFiles,
                        openable = true,
                        onOpenFile = onOpenFile,
                    )
                }
                if (lookedFiles.isNotEmpty()) {
                    fileBurstSection(
                        keyPrefix = "looked",
                        titleRes = R.string.timeline_files_looked_section,
                        totalCount = lookedTotal,
                        files = lookedFiles,
                        openable = false,
                        onOpenFile = onOpenFile,
                    )
                }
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
private fun FileBurstHeader(
    entry: AppTimelineEntry,
    appName: String,
    zone: ZoneId,
    today: LocalDate,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val timeLabel = remember(entry, zone, today, context) {
        formatEntryTimestamp(context, entry, zone, today)
    }
    val (containerColor, contentColor) = entryIconColors(entry)
    Column(Modifier.padding(start = 8.dp, bottom = 8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ShapedIcon(
                icon = storageEntryIcon(entry),
                size = 48.dp,
                iconSize = 24.dp,
                containerColor = containerColor,
                contentColor = contentColor,
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = storageEntryTitle(entry),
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
        FileBurstSummaryLine(entry, Modifier.padding(top = 12.dp, end = 8.dp))
    }
}

@Composable
private fun FileBurstSummaryLine(entry: AppTimelineEntry, modifier: Modifier = Modifier) {
    val separator = stringResource(UiR.string.dot_separator)
    val parts = buildList {
        if (entry.filesRead > 0L) {
            val plural = if (Action.hasWrite(entry.modes)) R.plurals.timeline_media_opened else R.plurals.files_read
            add(pluralStringResource(plural, entry.filesRead.pluralSelector(), entry.filesRead))
        }
        val folders = entry.folders.ifEmpty { listOfNotNull(entry.folder) }
        if (folders.isNotEmpty()) {
            namedList(folders.map(::isolateLtr), total = maxOf(entry.folderCount, folders.size))?.let(::add)
        }
        val extraLooked = (entry.paths - entry.filesRead).coerceAtLeast(0L)
        if (entry.filesRead == 0L && entry.paths > 0L) {
            add(pluralStringResource(R.plurals.timeline_paths_looked, entry.paths.pluralSelector(), entry.paths))
        } else if (extraLooked > 0L) {
            add(pluralStringResource(R.plurals.paths_looked_for, extraLooked.pluralSelector(), extraLooked))
        }
    }
    if (parts.isNotEmpty()) {
        Text(
            text = parts.joinToString(separator),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun LazyListScope.fileBurstSection(
    keyPrefix: String,
    titleRes: Int,
    totalCount: Long,
    files: List<SubjectCount>,
    openable: Boolean,
    onOpenFile: (String) -> Unit,
) {
    item(key = "$keyPrefix:header", contentType = "section") {
        SectionHeader(
            title = stringResource(titleRes),
            trailing = totalCount.toString(),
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
            { FileBurstRowSupporting(parent, sub) }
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
private fun FileBurstRowSupporting(parent: String, subject: SubjectCount) {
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
