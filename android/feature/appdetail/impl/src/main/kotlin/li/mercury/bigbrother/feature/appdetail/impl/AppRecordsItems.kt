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

import android.content.Context
import androidx.compose.runtime.Immutable
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.ui.VOLUME_ROOT
import li.mercury.bigbrother.core.ui.formatClockTime
import li.mercury.bigbrother.core.ui.formatDateAndClockTime
import li.mercury.bigbrother.core.ui.formatShortZoneOffset
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/** One row in the per-app chronological timeline, newest first. */
@Immutable
internal sealed interface AppTimelineItem {
    val key: String

    data class Day(val dayStart: Long, val runIndex: Int = 0) : AppTimelineItem {
        override val key: String get() = "timeline:day:$dayStart:$runIndex"
    }

    data class Hour(
        val hourStart: Long,
        val offset: ZoneOffset = ZoneOffset.UTC,
        /** True when another hour on the same day shares the same local clock hour (DST fall-back). */
        val showOffset: Boolean = false,
        val runIndex: Int = 0,
    ) : AppTimelineItem {
        override val key: String get() = "timeline:hour:$hourStart:${offset.totalSeconds}:$runIndex"
    }

    /** Row [index] of the [count] of its hour. */
    data class Entry(val row: TimelineRow, val index: Int, val count: Int) : AppTimelineItem {
        override val key: String get() = row.id
    }

    /** What an hour's records say about the device and its environment, in one row that opens to [rows]. */
    data class DeviceFacts(override val key: String, val rows: List<TimelineRow>, val index: Int, val count: Int) : AppTimelineItem
}

internal data class TimelineHourKey(
    val date: LocalDate,
    val hour: Int,
    val offset: ZoneOffset,
)

internal data class TimelineHourGroup(
    val key: TimelineHourKey,
    val dayStart: Long,
    val hourStart: Long,
    val entries: List<AppTimelineEntry>,
    val ambiguousInZone: Boolean,
)

internal fun groupConsecutiveHours(entries: List<AppTimelineEntry>, zone: ZoneId): List<TimelineHourGroup> {
    val groups = ArrayList<TimelineHourGroup>()
    var index = 0
    while (index < entries.size) {
        val firstZdt = Instant.ofEpochSecond(entries[index].lastSeen).atZone(zone)
        val groupKey = TimelineHourKey(firstZdt.toLocalDate(), firstZdt.hour, firstZdt.offset)
        var end = index + 1
        var ambiguous = isAmbiguousLocalHour(firstZdt, zone)
        while (end < entries.size) {
            val zdt = Instant.ofEpochSecond(entries[end].lastSeen).atZone(zone)
            if (zdt.toLocalDate() != groupKey.date || zdt.hour != groupKey.hour || zdt.offset != groupKey.offset) {
                break
            }
            if (!ambiguous && isAmbiguousLocalHour(zdt, zone)) ambiguous = true
            end++
        }
        val dayStart = groupKey.date.atStartOfDay(zone).toEpochSecond()
        val hourStart = effectiveHourStart(firstZdt, zone)
        groups += TimelineHourGroup(groupKey, dayStart, hourStart, entries.subList(index, end), ambiguous)
        index = end
    }
    return groups
}

/**
 * Start instant of the local hour for [zdt] that carries [zdt]'s exact offset.
 * For sub-hour DST transitions (e.g. Australia/Lord_Howe 01:30 +10:30), uses
 * the transition instant instead of an impossible 01:00 +10:30 timestamp.
 */
private fun effectiveHourStart(zdt: ZonedDateTime, zone: ZoneId): Long {
    val hourFloor = zdt.truncatedTo(ChronoUnit.HOURS)
    if (hourFloor.offset == zdt.offset) return hourFloor.toEpochSecond()
    val transition = zone.rules.previousTransition(zdt.toInstant())
    if (transition != null) {
        val transitionZdt = transition.instant.atZone(zone)
        if (transitionZdt.toLocalDate() == zdt.toLocalDate() && transitionZdt.hour == zdt.hour) {
            return transition.instant.epochSecond
        }
    }
    return zdt.toEpochSecond()
}

/**
 * Arranges [entries] (already ordered newest first by the daemon) under local
 * day and hour headers, one row per kind of data in each hour.
 */
internal fun buildAppTimelineItems(entries: List<AppTimelineEntry>, zone: ZoneId): List<AppTimelineItem> = IncrementalTimelineGrouper(zone).append(entries)

internal fun isAmbiguousLocalHour(zdt: ZonedDateTime, zone: ZoneId): Boolean {
    if (zone.rules.getValidOffsets(zdt.toLocalDateTime()).size > 1) return true
    // Detect sub-hour DST transitions (e.g. Australia/Lord_Howe 01:30–02:00) inside the same local hour.
    val hourFloor = zdt.truncatedTo(ChronoUnit.HOURS)
    return zdt.offset != hourFloor.offset
}

/** The folder that holds every file of [entry], as its full path, or null when not one does or it is not certain. */
internal fun coveringFolder(entry: AppTimelineEntry): String? {
    if (entry.folderCount > 1 || entry.folders.size > 1 || entry.subjectsTruncated) return null
    if (entry.subjects.isEmpty() && entry.filesRead > 0L && entry.paths > entry.filesRead) return null
    val folder = entry.folders.singleOrNull() ?: entry.folder ?: return null
    val knownPaths = buildList {
        entry.subjects.forEach { add(it.path) }
        entry.samplePath?.let(::add)
    }
    val volume = knownPaths.firstNotNullOfOrNull { VOLUME_ROOT.find(it)?.value } ?: return null
    val folderRoot = "$volume/$folder"
    val folderPrefix = "$folderRoot/"
    if (knownPaths.any { it != folderRoot && !it.startsWith(folderPrefix) }) return null
    return folderRoot
}

/** Whether the file browser shows all of [entry] only with every access listed, rather than the files read. */
internal fun prefersAllFiles(entry: AppTimelineEntry): Boolean = entry.filesRead == 0L ||
    entry.paths > entry.filesRead ||
    entry.denied > 0L ||
    Action.hasNonReadStorageBits(entry.modes)

/** From when to when, with the dates if they differ, and the offsets where the clock reads the same twice. */
internal fun formatSpan(context: Context, firstSeen: Long, lastSeen: Long, zone: ZoneId, today: LocalDate): String {
    val first = Instant.ofEpochSecond(firstSeen).atZone(zone)
    val last = Instant.ofEpochSecond(lastSeen).atZone(zone)
    val includeDate = first.toLocalDate() != last.toLocalDate()
    val includeOffset = needsOffsetDisambiguation(first, last, zone)
    fun format(time: ZonedDateTime): String {
        val base = if (includeDate) {
            formatDateAndClockTime(context, time.toInstant(), zone, today.year)
        } else {
            formatClockTime(context, time.toInstant(), zone = zone)
        }
        return if (includeOffset) "$base ${formatShortZoneOffset(time.offset)}" else base
    }
    val firstText = format(first)
    val lastText = format(last)
    return if (firstText == lastText) firstText else context.getString(R.string.session_span, firstText, lastText)
}
