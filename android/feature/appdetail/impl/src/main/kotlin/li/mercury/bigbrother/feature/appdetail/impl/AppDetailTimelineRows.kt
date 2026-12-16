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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.ui.LocalShowsDetailBesideList
import li.mercury.bigbrother.core.ui.Tier
import li.mercury.bigbrother.core.ui.collectionLabel
import li.mercury.bigbrother.core.ui.dataCategoryOf
import li.mercury.bigbrother.core.ui.formatClockTime
import li.mercury.bigbrother.core.ui.formatDateWithWeekday
import li.mercury.bigbrother.core.ui.formatShortZoneOffset
import li.mercury.bigbrother.core.ui.ltrContent
import li.mercury.bigbrother.core.ui.rawTextSemantics
import li.mercury.bigbrother.core.ui.topicIcon
import li.mercury.bigbrother.core.ui.topicTier
import li.mercury.bigbrother.core.ui.topicTitle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AppTimelineRow(
    item: AppTimelineItem,
    zone: ZoneId,
    today: LocalDate,
    selectedEntryId: String?,
    onOpenFiles: OpenTimelineFilesCallback,
    onInspectFiles: (AppTimelineEntry) -> Unit,
    onOpenRecord: OpenTimelineRecordCallback,
    modifier: Modifier = Modifier,
) {
    when (item) {
        is AppTimelineItem.Day -> Text(
            text = timelineDayLabel(item.dayStart, zone, today),
            style = MaterialTheme.typography.titleMediumEmphasized,
            modifier = modifier
                .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
                .semantics { heading() },
        )

        is AppTimelineItem.Hour -> TimelineHourHeader(item, zone, modifier)

        is AppTimelineItem.Entry -> TimelineEntryRow(
            item = item,
            zone = zone,
            selectedEntryId = selectedEntryId,
            onOpenFiles = onOpenFiles,
            onInspectFiles = onInspectFiles,
            onOpenRecord = onOpenRecord,
            modifier = modifier,
        )
    }
}

@Composable
private fun TimelineHourHeader(
    item: AppTimelineItem.Hour,
    zone: ZoneId,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val instant = Instant.ofEpochSecond(item.hourStart)
    val baseClock = formatClockTime(context, instant, zone = zone)
    val label = if (item.showOffset) {
        "$baseClock (${formatShortZoneOffset(item.offset)})"
    } else {
        baseClock
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = TABULAR_FIGURES),
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = pluralStringResource(R.plurals.timeline_hour_count, item.entryCount, item.entryCount),
            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TABULAR_FIGURES),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TimelineEntryRow(
    item: AppTimelineItem.Entry,
    zone: ZoneId,
    selectedEntryId: String?,
    onOpenFiles: OpenTimelineFilesCallback,
    onInspectFiles: (AppTimelineEntry) -> Unit,
    onOpenRecord: OpenTimelineRecordCallback,
    modifier: Modifier = Modifier,
) {
    val entry = item.entry
    val target = remember(entry) { entryRecordTarget(entry) }
    val showsBeside = LocalShowsDetailBesideList.current
    val isSelected = selectedEntryId == entry.id && showsBeside
    val onClick: (() -> Unit)? = when {
        entry.category == Category.STORAGE && entry.subjects.isNotEmpty() -> {
            { onInspectFiles(entry) }
        }

        entry.category == Category.STORAGE || entry.category == Category.PROVIDER -> {
            { onOpenFiles(entryFileLocation(entry), entryPrefersAllFiles(entry), entry.samplePath, entry.firstSeen, entry.lastSeen) }
        }

        target != null -> {
            { onOpenRecord(entry.id, target.topic, target.source.name, entry.firstSeen, entry.lastSeen) }
        }

        else -> null
    }
    val shape = segmentShape(item.position)
    val containerColor = if (isSelected) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surface
    }
    val cardModifier = modifier
        .fillMaxWidth()
        .then(if (showsBeside) Modifier.semantics { selected = isSelected } else Modifier)
    val content: @Composable () -> Unit = {
        TimelineEntryCardBody(entry, zone)
    }
    if (onClick != null) {
        Surface(
            onClick = onClick,
            modifier = cardModifier,
            shape = shape,
            color = containerColor,
            content = content,
        )
    } else {
        Surface(
            modifier = cardModifier,
            shape = shape,
            color = containerColor,
            content = content,
        )
    }
}

/**
 * Decoupled 2-to-3-row layout inside a segmented card: the compact timestamp shares
 * only the headline row, giving the supporting summary and optional 1-line detail
 * preview the full width of the card.
 */
@Composable
private fun TimelineEntryCardBody(entry: AppTimelineEntry, zone: ZoneId) {
    val context = LocalContext.current
    val (iconContainer, iconContent) = entryIconColors(entry)
    val headline = entryHeadline(entry)
    val timeLabel = remember(entry, zone, context) { formatEntryCompactTime(context, entry, zone) }
    val preview = timelineEntryPreview(entry)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.Top,
    ) {
        ShapedIcon(icon = entryIcon(entry), containerColor = iconContainer, contentColor = iconContent)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = headline.text,
                    modifier = Modifier
                        .weight(1f)
                        .then(if (headline.rawSemantics) Modifier.rawTextSemantics(headline.text) else Modifier),
                    style = MaterialTheme.typography.bodyLarge.ltrContent(headline.ltr),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = timeLabel,
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = TABULAR_FIGURES),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
                EntrySupporting(entry)
            }
            if (preview != null) {
                EntryDetailPreview(preview)
            }
        }
    }
}

@Composable
private fun EntryDetailPreview(preview: TimelinePreview) {
    if (preview.monospace) {
        Surface(
            modifier = Modifier.padding(top = 4.dp),
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Text(
                text = preview.text,
                style = MaterialTheme.typography.bodySmall.ltrContent(),
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    } else {
        Text(
            text = preview.text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun segmentShape(position: SegmentPosition) = when (position) {
    SegmentPosition.SINGLE -> ListItemDefaults.segmentedShapes(0, 1).shape
    SegmentPosition.FIRST -> ListItemDefaults.segmentedShapes(0, 2).shape
    SegmentPosition.MIDDLE -> ListItemDefaults.segmentedShapes(1, 3).shape
    SegmentPosition.LAST -> ListItemDefaults.segmentedShapes(1, 2).shape
}

private data class EntryHeadline(val text: String, val ltr: Boolean = false, val rawSemantics: Boolean = false)

@Composable
internal fun storageEntryTitle(entry: AppTimelineEntry): String = when {
    entry.filesRead > 0L && Action.hasWrite(entry.modes) -> stringResource(R.string.timeline_files_opened_title)
    entry.filesRead > 0L -> stringResource(R.string.timeline_files_read_title)
    entry.allowed == 0L && entry.denied > 0L -> stringResource(R.string.timeline_files_access_title)
    else -> stringResource(R.string.timeline_files_looked_title)
}

internal fun storageEntryIcon(entry: AppTimelineEntry): ImageVector = if (entry.filesRead > 0L) Icons.Outlined.Description else Icons.Outlined.Folder

@Composable
private fun entryHeadline(entry: AppTimelineEntry): EntryHeadline = when (entry.category) {
    Category.STORAGE -> EntryHeadline(storageEntryTitle(entry))

    Category.PROVIDER -> {
        val label = entry.samplePath?.let(::collectionLabel)?.let { stringResource(it) }
        if (label != null) {
            EntryHeadline(stringResource(R.string.media_collection, label), rawSemantics = true)
        } else {
            EntryHeadline(stringResource(R.string.group_media))
        }
    }

    else -> {
        val knownTitle = entry.topic?.let(::topicTitle)?.let { stringResource(it) }
        when {
            knownTitle != null -> EntryHeadline(knownTitle)
            entry.samplePath != null -> EntryHeadline(entry.samplePath.orEmpty(), ltr = true)
            else -> EntryHeadline(stringResource(dataCategoryOf(entry.topic, entry.category).title))
        }
    }
}

private fun entryIcon(entry: AppTimelineEntry): ImageVector = when (entry.category) {
    Category.STORAGE -> storageEntryIcon(entry)
    Category.PROVIDER -> Icons.Outlined.PhotoLibrary
    else -> topicIcon(entry.topic)
}

@Composable
internal fun entryIconColors(entry: AppTimelineEntry): Pair<Color, Color> {
    val scheme = MaterialTheme.colorScheme
    return when {
        entry.allowed == 0L && entry.denied > 0L -> scheme.tertiaryContainer to scheme.onTertiaryContainer

        entry.category == Category.STORAGE && entry.filesRead > 0L ->
            scheme.primaryContainer to scheme.onPrimaryContainer

        entry.category == Category.PERSONAL || entry.topic?.let(::topicTier) == Tier.PERSONAL ->
            scheme.primaryContainer to scheme.onPrimaryContainer

        else -> scheme.secondaryContainer to scheme.onSecondaryContainer
    }
}

@Composable
private fun timelineDayLabel(dayStart: Long, zone: ZoneId, today: LocalDate): String {
    val instant = Instant.ofEpochSecond(dayStart)
    val day = instant.atZone(zone).toLocalDate()
    return when (day) {
        today -> stringResource(R.string.timeline_today)
        today.minusDays(1) -> stringResource(R.string.timeline_yesterday)
        else -> formatDateWithWeekday(LocalContext.current, instant, zone)
    }
}

private const val TABULAR_FIGURES = "tnum"
