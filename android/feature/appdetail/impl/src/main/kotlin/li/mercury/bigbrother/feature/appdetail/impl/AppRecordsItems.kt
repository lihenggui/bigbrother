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
import li.mercury.bigbrother.core.model.Category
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

/** Position of an entry within its contiguous hour group, determining segmented corner shapes. */
internal enum class SegmentPosition {
    SINGLE,
    FIRST,
    MIDDLE,
    LAST,
    ;

    companion object {
        fun of(index: Int, count: Int): SegmentPosition = when {
            count <= 1 -> SINGLE
            index == 0 -> FIRST
            index == count - 1 -> LAST
            else -> MIDDLE
        }
    }
}

/** One row in the per-app chronological timeline, newest first. */
@Immutable
internal sealed interface AppTimelineItem {
    val key: String

    data class Day(val dayStart: Long, val runIndex: Int = 0) : AppTimelineItem {
        override val key: String get() = "timeline:day:$dayStart:$runIndex"
    }

    data class Hour(
        val hourStart: Long,
        val entryCount: Int,
        val offset: ZoneOffset = ZoneOffset.UTC,
        /** True when another hour on the same day shares the same local clock hour (DST fall-back). */
        val showOffset: Boolean = false,
        val runIndex: Int = 0,
    ) : AppTimelineItem {
        override val key: String get() = "timeline:hour:$hourStart:${offset.totalSeconds}:$runIndex"
    }

    data class Entry(val entry: AppTimelineEntry, val position: SegmentPosition) : AppTimelineItem {
        override val key: String get() = "timeline:entry:${entry.id}"
    }
}

/** Navigation target for a non-file timeline entry that opens [RecordScreen]. */
internal data class TimelineRecordTarget(val topic: String, val source: RecordSource) {
    val key: String get() = "$topic:$source"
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
 * day and hour headers. Uses offset-aware hour keys so 60-minute and 30-minute
 * DST fall-back repeats stay distinct, and assigns sequential run indices so
 * historical midnight-crossing clock rollbacks never emit duplicate list keys.
 */
internal fun buildAppTimelineItems(
    entries: List<AppTimelineEntry>,
    zone: ZoneId,
): List<AppTimelineItem> {
    if (entries.isEmpty()) return emptyList()
    val groups = groupConsecutiveHours(entries, zone)
    val offsetsPerClockHour = HashMap<Pair<LocalDate, Int>, MutableSet<ZoneOffset>>()
    for (group in groups) {
        offsetsPerClockHour.getOrPut(group.key.date to group.key.hour) { HashSet(2) }.add(group.key.offset)
    }

    val result = ArrayList<AppTimelineItem>(entries.size + groups.size * 2)
    var currentDay: Long? = null
    val dayRunCounts = HashMap<Long, Int>()
    val hourRunCounts = HashMap<Pair<Long, Int>, Int>()
    for (group in groups) {
        if (group.dayStart != currentDay) {
            val dayRun = dayRunCounts[group.dayStart] ?: 0
            dayRunCounts[group.dayStart] = dayRun + 1
            result += AppTimelineItem.Day(group.dayStart, dayRun)
            currentDay = group.dayStart
        }
        val distinctOffsets = offsetsPerClockHour[group.key.date to group.key.hour]?.size ?: 1
        val showOffset = distinctOffsets > 1 || group.ambiguousInZone
        val hourKey = group.hourStart to group.key.offset.totalSeconds
        val hourRun = hourRunCounts[hourKey] ?: 0
        hourRunCounts[hourKey] = hourRun + 1
        result += AppTimelineItem.Hour(
            hourStart = group.hourStart,
            entryCount = group.entries.size,
            offset = group.key.offset,
            showOffset = showOffset,
            runIndex = hourRun,
        )
        for (offset in group.entries.indices) {
            result += AppTimelineItem.Entry(group.entries[offset], SegmentPosition.of(offset, group.entries.size))
        }
    }
    return result
}

internal fun isAmbiguousLocalHour(zdt: ZonedDateTime, zone: ZoneId): Boolean {
    if (zone.rules.getValidOffsets(zdt.toLocalDateTime()).size > 1) return true
    // Detect sub-hour DST transitions (e.g. Australia/Lord_Howe 01:30–02:00) inside the same local hour.
    val hourFloor = zdt.truncatedTo(ChronoUnit.HOURS)
    return zdt.offset != hourFloor.offset
}

/** Where tapping a storage or media timeline row opens the file browser. */
internal fun entryFileLocation(entry: AppTimelineEntry): String? = when (entry.category) {
    Category.PROVIDER -> Location.MEDIA
    Category.STORAGE -> singleCoveringStorageFolder(entry)
    else -> null
}

private fun singleCoveringStorageFolder(entry: AppTimelineEntry): String? {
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
    // Only focus a specific folder when every recorded path in the burst lives inside it.
    if (knownPaths.any { it != folderRoot && !it.startsWith(folderPrefix) }) return null
    return folderRoot
}

/** Whether tapping a storage timeline row should open the file browser with all access visible. */
internal fun entryPrefersAllFiles(entry: AppTimelineEntry): Boolean = entry.category == Category.STORAGE &&
    (
        entry.filesRead == 0L ||
            entry.paths > entry.filesRead ||
            entry.denied > 0L ||
            Action.hasNonReadStorageBits(entry.modes)
        )

/** Where tapping a non-file timeline row opens the record detail sheet/pane. */
internal fun entryRecordTarget(entry: AppTimelineEntry): TimelineRecordTarget? {
    if (entry.category == Category.STORAGE || entry.category == Category.PROVIDER) return null
    val topic = entry.topic ?: entry.samplePath ?: return null
    return TimelineRecordTarget(topic, recordSourceOf(entry.category, entry.fromIsolated))
}

internal fun formatEntryTimestamp(
    context: Context,
    entry: AppTimelineEntry,
    zone: ZoneId,
    today: LocalDate,
): String {
    val firstZdt = Instant.ofEpochSecond(entry.firstSeen).atZone(zone)
    val lastZdt = Instant.ofEpochSecond(entry.lastSeen).atZone(zone)
    val includeDate = firstZdt.toLocalDate() != lastZdt.toLocalDate()
    val includeOffset = needsOffsetDisambiguation(firstZdt, lastZdt, zone)
    val firstBase = if (includeDate) {
        formatDateAndClockTime(context, firstZdt.toInstant(), zone, today.year)
    } else {
        formatClockTime(context, firstZdt.toInstant(), zone = zone)
    }
    val lastBase = if (includeDate) {
        formatDateAndClockTime(context, lastZdt.toInstant(), zone, today.year)
    } else {
        formatClockTime(context, lastZdt.toInstant(), zone = zone)
    }
    val firstText = if (includeOffset) "$firstBase ${formatShortZoneOffset(firstZdt.offset)}" else firstBase
    val lastText = if (includeOffset) "$lastBase ${formatShortZoneOffset(lastZdt.offset)}" else lastBase
    return if (firstText == lastText) firstText else context.getString(R.string.session_span, firstText, lastText)
}

/** Single compact clock time for the timeline row's top-right slot so long spans never crowd the title. */
internal fun formatEntryCompactTime(
    context: Context,
    entry: AppTimelineEntry,
    zone: ZoneId,
): String = formatClockTime(context, Instant.ofEpochSecond(entry.lastSeen), zone = zone)

/** Whole minutes spanned by a multi-minute burst, or null for shorter bursts and hourly summaries. */
internal fun entryBurstDurationMinutes(entry: AppTimelineEntry): Int? {
    if (entry.granularity != li.mercury.bigbrother.core.model.TimelineGranularity.BURST) return null
    val seconds = entry.lastSeen - entry.firstSeen
    return if (seconds >= MIN_DISPLAY_BURST_SECONDS) (seconds / 60L).toInt() else null
}

private const val MIN_DISPLAY_BURST_SECONDS = 120L
