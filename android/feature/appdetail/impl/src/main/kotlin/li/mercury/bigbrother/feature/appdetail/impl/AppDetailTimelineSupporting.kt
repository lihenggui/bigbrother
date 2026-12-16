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

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.TimelineGranularity
import li.mercury.bigbrother.core.model.clipboardCounts
import li.mercury.bigbrother.core.ui.SummaryCounts
import li.mercury.bigbrother.core.ui.isolateLtr
import li.mercury.bigbrother.core.ui.namedList
import li.mercury.bigbrother.core.ui.pluralSelector
import li.mercury.bigbrother.core.ui.topicRecordsSummary
import java.text.NumberFormat
import li.mercury.bigbrother.core.ui.R as UiR

@Composable
internal fun EntrySupporting(entry: AppTimelineEntry) {
    val separator = stringResource(UiR.string.dot_separator)
    val suffix = entryMetadataSuffix(entry, separator)
    when (entry.category) {
        Category.STORAGE -> StorageSupporting(entry, suffix, separator)
        Category.PROVIDER -> ProviderSupporting(entry, suffix, separator)
        else -> TopicSupporting(entry, suffix, separator)
    }
}

/** Trailing metadata kept secondary so the key fact always leads the supporting line. */
@Composable
private fun entryMetadataSuffix(entry: AppTimelineEntry, separator: String): String {
    val parts = buildList {
        entryBurstDurationMinutes(entry)?.let { mins ->
            add(stringResource(R.string.duration_minutes, mins))
        }
        if (entry.granularity == TimelineGranularity.HOUR) {
            add(stringResource(R.string.timeline_hourly_summary))
        }
        when {
            entry.category == Category.PERMISSION -> add(stringResource(R.string.source_permissions))
            entry.fromIsolated -> add(stringResource(R.string.source_isolated))
        }
    }
    return if (parts.isEmpty()) "" else separator + parts.joinToString(separator)
}

@Composable
private fun StorageSupporting(entry: AppTimelineEntry, suffix: String, separator: String) {
    val folders = entry.folders.ifEmpty { listOfNotNull(entry.folder) }
    val folderText = if (folders.isNotEmpty()) {
        namedList(folders.map(::isolateLtr), total = maxOf(entry.folderCount, folders.size))
    } else {
        null
    }
    val folderSuffix = folderText?.let { separator + it }.orEmpty()
    if (entry.filesRead > 0L) {
        val openSummary = if (!Action.hasWrite(entry.modes)) {
            pluralStringResource(R.plurals.files_read, entry.filesRead.pluralSelector(), entry.filesRead)
        } else {
            pluralStringResource(R.plurals.timeline_media_opened, entry.filesRead.pluralSelector(), entry.filesRead)
        }
        val withDenied = appendDeniedIfAny(openSummary, entry.denied)
        Text(
            text = withDenied + folderSuffix + suffix,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        return
    }
    val looked = pluralStringResource(R.plurals.timeline_paths_looked, entry.paths.pluralSelector(), entry.paths)
    if (entry.allowed == 0L && entry.denied > 0L) {
        DeniedText(stringResource(R.string.outcome_denied) + separator + looked + folderSuffix + suffix, wrap = true)
    } else {
        Text(
            text = appendDeniedIfAny(looked, entry.denied) + folderSuffix + suffix,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ProviderSupporting(entry: AppTimelineEntry, suffix: String, separator: String) {
    if (entry.allowed == 0L && entry.denied > 0L) {
        val denied = pluralStringResource(R.plurals.total_blocked, entry.denied.pluralSelector(), entry.denied)
        DeniedText(denied + suffix, wrap = true)
        return
    }
    val summary = if (entry.isQuery) {
        formatQuerySummary(entry.allowed, entry.items, separator)
    } else {
        pluralStringResource(R.plurals.timeline_media_opened, entry.paths.pluralSelector(), entry.paths)
    }
    Text(
        text = appendDeniedIfAny(summary, entry.denied) + suffix,
        style = MaterialTheme.typography.bodyMedium,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun TopicSupporting(entry: AppTimelineEntry, suffix: String, separator: String) {
    val countsMode = if (entry.subjectsTruncated) SummaryCounts.NONE else SummaryCounts.FULL
    val skipAllowedOnlySummary = entry.allowed == 0L && entry.denied > 0L && entry.topic == SENSORS_TOPIC
    val recordSummary = if (skipAllowedOnlySummary) null else topicRecordsSummary(entry.topic, entry.subjects, countsMode)
    if (recordSummary != null) {
        if (entry.allowed == 0L && entry.denied > 0L) {
            DeniedText(recordSummary + suffix, wrap = true)
        } else {
            val withDenied = if (entry.topic == CLIPBOARD_TOPIC) {
                val counts = remember(entry.subjects) { clipboardCounts(entry.subjects) }
                val accounted = (counts?.readDenied ?: 0L) + (counts?.writeDenied ?: 0L)
                val unaccountedDenied = (entry.denied - accounted).coerceAtLeast(0L)
                appendDeniedIfAny(recordSummary, unaccountedDenied)
            } else {
                appendDeniedIfAny(recordSummary, entry.denied)
            }
            Text(
                text = withDenied + suffix,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        return
    }
    if (entry.allowed == 0L && entry.denied > 0L) {
        val denied = if (Action.singleActionOrNull(entry.modes) == Action.EXEC) {
            stringResource(R.string.outcome_not_run)
        } else {
            pluralStringResource(R.plurals.total_blocked, entry.denied.pluralSelector(), entry.denied)
        }
        DeniedText(denied + suffix, wrap = true)
        return
    }
    val base = formatActionSummary(entry, separator)
    Text(
        text = appendDeniedIfAny(base, entry.denied) + suffix,
        style = MaterialTheme.typography.bodyMedium,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun formatActionSummary(entry: AppTimelineEntry, separator: String): String {
    if (entry.category == Category.PERMISSION) {
        return pluralStringResource(R.plurals.total_used, entry.allowed.pluralSelector(), entry.allowed)
    }
    if (entry.topic == APP_PROBE) {
        val distinctApps = if (!entry.subjectsTruncated && entry.subjects.isNotEmpty()) {
            entry.subjects.mapNotNull { (recordDetail(it.path) as? RecordDetail.App)?.packageName }.distinct().size
        } else {
            null
        }
        if (distinctApps != null && distinctApps > 0) {
            return pluralStringResource(R.plurals.absent_apps_asked, distinctApps, distinctApps)
        }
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
private fun appendDeniedIfAny(base: String, denied: Long): String {
    if (denied <= 0L) return base
    val locale = LocalLocale.current.platformLocale
    val formatted = remember(locale, denied) { NumberFormat.getIntegerInstance(locale).format(denied) }
    return stringResource(R.string.timeline_partly_denied, base, formatted)
}

private const val SENSORS_TOPIC = "sensors"
private const val CLIPBOARD_TOPIC = "clipboard"
