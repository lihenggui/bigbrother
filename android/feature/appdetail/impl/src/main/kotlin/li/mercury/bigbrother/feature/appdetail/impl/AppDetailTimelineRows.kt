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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.TimelineGranularity
import li.mercury.bigbrother.core.model.clipboardCounts
import li.mercury.bigbrother.core.ui.LocalShowsDetailBesideList
import li.mercury.bigbrother.core.ui.SummaryCounts
import li.mercury.bigbrother.core.ui.Tier
import li.mercury.bigbrother.core.ui.collectionLabel
import li.mercury.bigbrother.core.ui.dataCategoryOf
import li.mercury.bigbrother.core.ui.formatClockTime
import li.mercury.bigbrother.core.ui.formatDateWithWeekday
import li.mercury.bigbrother.core.ui.formatShortZoneOffset
import li.mercury.bigbrother.core.ui.isolateLtr
import li.mercury.bigbrother.core.ui.ltrContent
import li.mercury.bigbrother.core.ui.pluralSelector
import li.mercury.bigbrother.core.ui.rawTextSemantics
import li.mercury.bigbrother.core.ui.topicIcon
import li.mercury.bigbrother.core.ui.topicRecordsSummary
import li.mercury.bigbrother.core.ui.topicTier
import li.mercury.bigbrother.core.ui.topicTitle
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import li.mercury.bigbrother.core.ui.R as UiR

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AppTimelineRow(
    item: AppTimelineItem,
    zone: ZoneId,
    today: LocalDate,
    selectedEntryId: String?,
    onOpenFiles: OpenTimelineFilesCallback,
    onOpenRecord: OpenTimelineRecordCallback,
    modifier: Modifier = Modifier,
) {
    when (item) {
        is AppTimelineItem.Day -> Text(
            text = timelineDayLabel(item.dayStart, zone, today),
            style = MaterialTheme.typography.titleMediumEmphasized,
            modifier = modifier
                .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 2.dp)
                .semantics { heading() },
        )

        is AppTimelineItem.Hour -> TimelineHourHeader(item, zone, modifier)

        is AppTimelineItem.Entry -> TimelineEntryRow(
            item = item,
            zone = zone,
            today = today,
            selectedEntryId = selectedEntryId,
            onOpenFiles = onOpenFiles,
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
            .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp),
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
    today: LocalDate,
    selectedEntryId: String?,
    onOpenFiles: OpenTimelineFilesCallback,
    onOpenRecord: OpenTimelineRecordCallback,
    modifier: Modifier = Modifier,
) {
    val entry = item.entry
    val target = remember(entry) { entryRecordTarget(entry) }
    val isFile = entry.category == Category.STORAGE || entry.category == Category.PROVIDER
    val selected = selectedEntryId == entry.id && LocalShowsDetailBesideList.current
    val largeFont = LocalDensity.current.fontScale >= LARGE_FONT_SCALE
    val onClick: (() -> Unit)? = when {
        isFile -> {
            { onOpenFiles(entryFileLocation(entry), entryPrefersAllFiles(entry), entry.samplePath, entry.firstSeen, entry.lastSeen) }
        }

        target != null -> {
            { onOpenRecord(entry.id, target.topic, target.source.name, entry.firstSeen, entry.lastSeen) }
        }

        else -> null
    }
    val (containerColor, contentColor) = entryIconColors(entry)
    val headline = entryHeadline(entry)
    val shapes = segmentShapes(item.position)
    val colors = ListItemDefaults.segmentedColors()
    val leading: @Composable () -> Unit = { ShapedIcon(icon = entryIcon(entry), containerColor = containerColor, contentColor = contentColor) }
    val supporting: @Composable () -> Unit = {
        if (largeFont) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                EntrySupporting(entry)
                EntryTimestampInline(entry, zone, today)
            }
        } else {
            EntrySupporting(entry)
        }
    }
    val trailing: (@Composable () -> Unit)? = if (largeFont) null else ({ EntryTimestamp(entry, zone, today) })
    val content: @Composable () -> Unit = {
        Text(
            text = headline.text,
            modifier = if (headline.rawSemantics) Modifier.rawTextSemantics(headline.text) else Modifier,
            style = LocalTextStyle.current.ltrContent(headline.ltr),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (onClick != null) {
        ListItem(selected, onClick, modifier, shapes = shapes, colors = colors, leadingContent = leading, supportingContent = supporting, trailingContent = trailing, content = content)
    } else {
        ListItem(modifier = modifier, shapes = shapes, colors = colors, leadingContent = leading, supportingContent = supporting, trailingContent = trailing, content = content)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun segmentShapes(position: SegmentPosition) = when (position) {
    SegmentPosition.SINGLE -> ListItemDefaults.segmentedShapes(0, 1)
    SegmentPosition.FIRST -> ListItemDefaults.segmentedShapes(0, 2)
    SegmentPosition.MIDDLE -> ListItemDefaults.segmentedShapes(1, 3)
    SegmentPosition.LAST -> ListItemDefaults.segmentedShapes(1, 2)
}

private data class EntryHeadline(val text: String, val ltr: Boolean = false, val rawSemantics: Boolean = false)

@Composable
private fun entryHeadline(entry: AppTimelineEntry): EntryHeadline = when (entry.category) {
    Category.STORAGE -> entry.folder?.let { EntryHeadline(it, ltr = true) }
        ?: EntryHeadline(stringResource(R.string.storage_root))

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
    Category.STORAGE -> Icons.Outlined.Folder
    Category.PROVIDER -> Icons.Outlined.PhotoLibrary
    else -> topicIcon(entry.topic)
}

@Composable
private fun entryIconColors(entry: AppTimelineEntry): Pair<Color, Color> {
    val scheme = MaterialTheme.colorScheme
    return when {
        entry.allowed == 0L && entry.denied > 0L -> scheme.tertiaryContainer to scheme.onTertiaryContainer

        entry.category == Category.PERSONAL || entry.topic?.let(::topicTier) == Tier.PERSONAL ->
            scheme.primaryContainer to scheme.onPrimaryContainer

        else -> scheme.secondaryContainer to scheme.onSecondaryContainer
    }
}

@Composable
private fun EntrySupporting(entry: AppTimelineEntry) {
    val separator = stringResource(UiR.string.dot_separator)
    val prefix = when {
        entry.category == Category.PERMISSION -> stringResource(R.string.source_permissions) + separator
        entry.fromIsolated -> stringResource(R.string.source_isolated) + separator
        else -> ""
    }
    when (entry.category) {
        Category.STORAGE -> StorageSupporting(entry, prefix, separator)
        Category.PROVIDER -> ProviderSupporting(entry, prefix, separator)
        else -> TopicSupporting(entry, prefix, separator)
    }
}

@Composable
private fun StorageSupporting(entry: AppTimelineEntry, prefix: String, separator: String) {
    val sampleName = remember(entry.samplePath) {
        entry.samplePath?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }
    }
    if (entry.filesRead > 0L) {
        // Distinguish confirmed read-only opens from write-only or read-write file opens.
        val openSummary = if (!Action.hasWrite(entry.modes)) {
            readFiles(entry.filesRead)
        } else {
            pluralStringResource(R.plurals.timeline_media_opened, entry.filesRead.pluralSelector(), entry.filesRead)
        }
        val deniedSuffix = if (entry.denied > 0L) separator + formatDeniedPart(entry.denied) else ""
        val fileSuffix = sampleName?.let { separator + isolateLtr(it) }.orEmpty()
        Text(
            text = buildAnnotatedString {
                if (prefix.isNotEmpty()) append(prefix)
                append(openSummary)
                if (deniedSuffix.isNotEmpty()) append(deniedSuffix)
                if (fileSuffix.isNotEmpty()) append(fileSuffix)
            },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        return
    }
    val looked = pluralStringResource(R.plurals.timeline_paths_looked, entry.paths.pluralSelector(), entry.paths)
    if (entry.allowed == 0L && entry.denied > 0L) {
        DeniedText(prefix + looked + separator + stringResource(R.string.outcome_denied), wrap = true)
    } else {
        val base = appendDeniedIfAny(prefix + looked, entry.denied)
        val suffix = sampleName?.let { separator + isolateLtr(it) }.orEmpty()
        Text(base + suffix, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ProviderSupporting(entry: AppTimelineEntry, prefix: String, separator: String) {
    if (entry.allowed == 0L && entry.denied > 0L) {
        val denied = pluralStringResource(R.plurals.total_blocked, entry.denied.pluralSelector(), entry.denied)
        DeniedText(prefix + denied, wrap = true)
        return
    }
    val summary = if (entry.isQuery) {
        formatQuerySummary(entry.allowed, entry.items, separator)
    } else {
        pluralStringResource(R.plurals.timeline_media_opened, entry.paths.pluralSelector(), entry.paths)
    }
    Text(appendDeniedIfAny(prefix + summary, entry.denied), maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun TopicSupporting(entry: AppTimelineEntry, prefix: String, separator: String) {
    val countsMode = if (entry.subjectsTruncated) SummaryCounts.NONE else SummaryCounts.FULL
    val skipAllowedOnlySummary = entry.allowed == 0L && entry.denied > 0L && entry.topic == SENSORS_TOPIC
    val recordSummary = if (skipAllowedOnlySummary) null else topicRecordsSummary(entry.topic, entry.subjects, countsMode)
    if (recordSummary != null) {
        if (entry.allowed == 0L && entry.denied > 0L) {
            DeniedText(prefix + recordSummary, wrap = true)
        } else {
            val withDenied = if (entry.topic == CLIPBOARD_TOPIC) {
                val counts = remember(entry.subjects) { clipboardCounts(entry.subjects) }
                val accounted = (counts?.readDenied ?: 0L) + (counts?.writeDenied ?: 0L)
                val unaccountedDenied = (entry.denied - accounted).coerceAtLeast(0L)
                appendDeniedIfAny(prefix + recordSummary, unaccountedDenied)
            } else {
                appendDeniedIfAny(prefix + recordSummary, entry.denied)
            }
            Text(withDenied, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        return
    }
    if (entry.allowed == 0L && entry.denied > 0L) {
        val denied = if (Action.singleActionOrNull(entry.modes) == Action.EXEC) {
            stringResource(R.string.outcome_not_run)
        } else {
            pluralStringResource(R.plurals.total_blocked, entry.denied.pluralSelector(), entry.denied)
        }
        DeniedText(prefix + denied, wrap = true)
        return
    }
    val base = formatActionSummary(entry, separator)
    Text(appendDeniedIfAny(prefix + base, entry.denied), maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun formatActionSummary(entry: AppTimelineEntry, separator: String): String {
    if (entry.category == Category.PERMISSION) {
        return pluralStringResource(R.plurals.total_used, entry.allowed.pluralSelector(), entry.allowed)
    }
    val action = Action.singleActionOrNull(entry.modes)
    return when (action) {
        Action.QUERY -> formatQuerySummary(entry.allowed, entry.items, separator)

        Action.CALL -> pluralStringResource(R.plurals.total_requested, entry.allowed.pluralSelector(), entry.allowed)

        Action.CONNECT -> pluralStringResource(R.plurals.total_contacted, entry.allowed.pluralSelector(), entry.allowed)

        Action.EXEC -> pluralStringResource(R.plurals.total_ran, entry.allowed.pluralSelector(), entry.allowed)

        Action.READ -> pluralStringResource(R.plurals.total_allowed, entry.allowed.pluralSelector(), entry.allowed)

        Action.WRITE, Action.READ_WRITE, Action.LIST, Action.PROBE, Action.WATCH -> {
            val locale = LocalLocale.current.platformLocale
            val count = remember(locale, entry.allowed) { NumberFormat.getIntegerInstance(locale).format(entry.allowed) }
            stringResource(R.string.timeline_action_times, actionLabel(action, entry.viaProvider), count)
        }

        // Combined operations in one burst (e.g. query + write) stay neutral rather than misstating the action.
        null -> pluralStringResource(R.plurals.total_used, entry.allowed.pluralSelector(), entry.allowed)
    }
}

@Composable
private fun formatQuerySummary(allowed: Long, items: Long?, separator: String): String {
    val queried = pluralStringResource(R.plurals.timeline_queried_times, allowed.pluralSelector(), allowed)
    if (items == null || items <= 0L) return queried
    val returned = pluralStringResource(R.plurals.timeline_returned_entries, items.pluralSelector(), items)
    return queried + separator + returned
}

@Composable
private fun formatDeniedPart(denied: Long): String = pluralStringResource(R.plurals.total_blocked, denied.pluralSelector(), denied)

@Composable
private fun appendDeniedIfAny(base: String, denied: Long): String {
    if (denied <= 0L) return base
    val locale = LocalLocale.current.platformLocale
    val formatted = remember(locale, denied) { NumberFormat.getIntegerInstance(locale).format(denied) }
    return stringResource(R.string.timeline_partly_denied, base, formatted)
}

@Composable
private fun EntryTimestamp(entry: AppTimelineEntry, zone: ZoneId, today: LocalDate) {
    val label = formatEntryTimestamp(LocalContext.current, entry, zone, today)
    Column(horizontalAlignment = Alignment.End) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = TABULAR_FIGURES),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (entry.granularity == TimelineGranularity.HOUR) {
            Text(
                text = stringResource(R.string.timeline_hourly_summary),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
                textAlign = TextAlign.End,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun EntryTimestampInline(entry: AppTimelineEntry, zone: ZoneId, today: LocalDate) {
    val label = formatEntryTimestamp(LocalContext.current, entry, zone, today)
    val text = if (entry.granularity == TimelineGranularity.HOUR) {
        label + stringResource(UiR.string.dot_separator) + stringResource(R.string.timeline_hourly_summary)
    } else {
        label
    }
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TABULAR_FIGURES),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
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

private const val LARGE_FONT_SCALE = 1.3f
private const val TABULAR_FIGURES = "tnum"
private const val SENSORS_TOPIC = "sensors"
private const val CLIPBOARD_TOPIC = "clipboard"
