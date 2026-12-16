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
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.model.TimelineActivityBucket
import li.mercury.bigbrother.core.ui.VOLUME_ROOT
import li.mercury.bigbrother.core.ui.formatClockTime
import li.mercury.bigbrother.core.ui.formatDateAndClockTime
import li.mercury.bigbrother.core.ui.formatShortDate
import li.mercury.bigbrother.core.ui.formatShortZoneOffset
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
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

/** Grouping granularity of the bars shown in the per-app activity distribution chart. */
internal enum class ActivityBucketKind {
    HOUR,
    DAY,
    MULTI_DAY,
}

/** One interactive bar in the per-app activity chart, representing a half-open [window]. */
@Immutable
internal data class AppTimelineChartBar(
    val window: TimeWindow,
    val allowed: Long,
    val denied: Long,
    val dayStart: Long,
    val dayEndInclusive: Long,
) {
    val total: Long get() = addSaturating(allowed, denied)
}

/** Dense bars built from sparse hourly daemon counts for the chosen [TimeRange]. */
@Immutable
internal data class AppTimelineChart(
    val kind: ActivityBucketKind,
    val bars: List<AppTimelineChartBar>,
    /** Identifies the timeline load that produced this chart so stale callbacks are rejected. */
    val generation: Long = 0L,
)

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

/**
 * Builds the activity chart for [range] from sparse hourly [buckets] across
 * `[since, until)`. Returns null when the chart is hidden ([TimeRange.HOUR])
 * or when there is no recorded activity to chart.
 *
 * Every bar's [AppTimelineChartBar.window] is the exact half-open union of
 * the authoritative daemon hour buckets aggregated into that bar, clipped to
 * `[since, until)`. This guarantees zero dropped counts, zero overlaps and
 * exact agreement between bar counts and focused queries even in fractional-offset
 * zones (e.g. Asia/Kolkata) and 30-minute DST transitions (Australia/Lord_Howe).
 */
internal fun buildActivityChart(
    range: TimeRange,
    since: Long,
    until: Long,
    buckets: List<TimelineActivityBucket>?,
    zone: ZoneId,
    generation: Long = 0L,
): AppTimelineChart? {
    if (range == TimeRange.HOUR || buckets.isNullOrEmpty() || until <= since) return null
    if (since < 0L || until > MAX_SUPPORTED_TS) return null
    val anchorMod = hourAlignment(buckets)
    return when (range) {
        TimeRange.HOUR -> null
        TimeRange.DAY -> buildHourlyChart(since, until, buckets, zone, anchorMod, generation)
        TimeRange.WEEK -> buildDailyOrMultiDayChart(since, until, buckets, zone, anchorMod, anchorToBuckets = false, generation)
        TimeRange.ALL -> buildDailyOrMultiDayChart(since, until, buckets, zone, anchorMod, anchorToBuckets = true, generation)
    }
}

private fun buildHourlyChart(
    since: Long,
    until: Long,
    buckets: List<TimelineActivityBucket>,
    zone: ZoneId,
    anchorMod: Long,
    generation: Long,
): AppTimelineChart? {
    val firstHour = alignDown(since, anchorMod)
    val lastHour = alignDown(until - 1L, anchorMod)
    val count = ((lastHour - firstHour) / HOUR_SECONDS + 1L).coerceIn(1L, MAX_HOURLY_BARS.toLong()).toInt()
    val startHour = lastHour - (count - 1).toLong() * HOUR_SECONDS
    val byHour = HashMap<Long, Pair<Long, Long>>(buckets.size)
    for (bucket in buckets) {
        val h = alignDown(bucket.hourStart, anchorMod)
        val prev = byHour[h]
        byHour[h] = if (prev == null) {
            bucket.allowed to bucket.denied
        } else {
            addSaturating(prev.first, bucket.allowed) to addSaturating(prev.second, bucket.denied)
        }
    }

    val bars = buildList(count) {
        for (i in 0 until count) {
            val h = startHour + i * HOUR_SECONDS
            val winStart = maxOf(h, since)
            val winEnd = minOf(h + HOUR_SECONDS, until)
            if (winEnd <= winStart) continue
            val counts = byHour[h]
            val dayStart = localDayStart(winStart, zone)
            add(
                AppTimelineChartBar(
                    window = TimeWindow(winStart, winEnd),
                    allowed = counts?.first ?: 0L,
                    denied = counts?.second ?: 0L,
                    dayStart = dayStart,
                    dayEndInclusive = dayStart,
                ),
            )
        }
    }
    return bars.takeIf { it.isNotEmpty() }?.let { AppTimelineChart(ActivityBucketKind.HOUR, it, generation) }
}

private fun buildDailyOrMultiDayChart(
    since: Long,
    until: Long,
    buckets: List<TimelineActivityBucket>,
    zone: ZoneId,
    anchorMod: Long,
    anchorToBuckets: Boolean,
    generation: Long,
): AppTimelineChart? {
    val firstHour = if (anchorToBuckets) {
        alignDown(buckets.minOf { it.hourStart }, anchorMod)
    } else {
        alignDown(since, anchorMod)
    }
    val lastHour = maxOf(
        alignDown(until - 1L, anchorMod),
        alignDown(buckets.maxOf { it.hourStart }, anchorMod),
    )
    if (lastHour < firstHour) return null

    val firstDay = localDateOf(firstHour, zone)
    val lastDay = localDateOf(lastHour, zone)
    val totalDays = ChronoUnit.DAYS.between(firstDay, lastDay) + 1L
    if (totalDays <= 0L) return null

    val spanDays = if (totalDays <= MAX_DAILY_BARS) {
        1L
    } else {
        ((totalDays + MAX_MULTI_DAY_BARS - 1L) / MAX_MULTI_DAY_BARS).coerceAtLeast(2L)
    }
    val binCount = ((totalDays + spanDays - 1L) / spanDays).toInt()
    val rangeStart = maxOf(firstHour, since)
    val rangeEnd = minOf(lastHour + HOUR_SECONDS, until)
    val boundaries = LongArray(binCount + 1)
    boundaries[0] = rangeStart
    for (bin in 1 until binCount) {
        val nextDayStart = firstDay.plusDays(bin * spanDays).atStartOfDay(zone).toEpochSecond()
        val firstHourInBin = alignUp(nextDayStart, anchorMod)
        boundaries[bin] = firstHourInBin.coerceIn(boundaries[bin - 1], rangeEnd)
    }
    boundaries[binCount] = rangeEnd

    // Aggregate directly against the monotonic partition boundaries so every counted
    // observation is guaranteed to lie inside its bar's window even across clock rollbacks.
    val allowedPerBin = LongArray(binCount)
    val deniedPerBin = LongArray(binCount)
    for (bucket in buckets) {
        val h = alignDown(bucket.hourStart, anchorMod)
        val probe = maxOf(h, rangeStart)
        val bin = findPartitionBin(boundaries, probe)
        allowedPerBin[bin] = addSaturating(allowedPerBin[bin], bucket.allowed)
        deniedPerBin[bin] = addSaturating(deniedPerBin[bin], bucket.denied)
    }

    val bars = buildList(binCount) {
        for (bin in 0 until binCount) {
            val winStart = boundaries[bin]
            val winEnd = boundaries[bin + 1]
            if (winEnd <= winStart) continue
            val startDate = localDateOf(winStart, zone)
            val endDateInclusive = localDateOf(winEnd - 1L, zone)
            add(
                AppTimelineChartBar(
                    window = TimeWindow(winStart, winEnd),
                    allowed = allowedPerBin[bin],
                    denied = deniedPerBin[bin],
                    dayStart = startDate.atStartOfDay(zone).toEpochSecond(),
                    dayEndInclusive = endDateInclusive.atStartOfDay(zone).toEpochSecond(),
                ),
            )
        }
    }
    val kind = if (spanDays == 1L) ActivityBucketKind.DAY else ActivityBucketKind.MULTI_DAY
    return bars.takeIf { it.isNotEmpty() }?.let { AppTimelineChart(kind, it, generation) }
}

private fun findPartitionBin(boundaries: LongArray, ts: Long): Int {
    val lastBin = boundaries.size - 2
    var lo = 0
    var hi = lastBin
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        when {
            ts < boundaries[mid] -> hi = mid - 1
            ts >= boundaries[mid + 1] -> lo = mid + 1
            else -> return mid
        }
    }
    return lo.coerceIn(0, lastBin)
}

/**
 * Production daemon buckets are always UTC-hour aligned (`mod == 0`). Demo
 * screenshot fixtures run under `DemoClockRule`'s minute-offset zones so a
 * single shared constant alignment keeps golden screenshots deterministic.
 */
private fun hourAlignment(buckets: List<TimelineActivityBucket>): Long {
    val firstMod = Math.floorMod(buckets.first().hourStart, HOUR_SECONDS)
    return if (buckets.all { Math.floorMod(it.hourStart, HOUR_SECONDS) == firstMod }) firstMod else 0L
}

private fun alignDown(epochSeconds: Long, anchorMod: Long): Long = epochSeconds - Math.floorMod(epochSeconds - anchorMod, HOUR_SECONDS)

private fun alignUp(epochSeconds: Long, anchorMod: Long): Long {
    val rem = Math.floorMod(epochSeconds - anchorMod, HOUR_SECONDS)
    return if (rem == 0L) epochSeconds else epochSeconds + (HOUR_SECONDS - rem)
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

private fun localDateOf(epochSeconds: Long, zone: ZoneId): LocalDate = Instant.ofEpochSecond(epochSeconds).atZone(zone).toLocalDate()

private fun localDayStart(epochSeconds: Long, zone: ZoneId): Long = localDateOf(epochSeconds, zone).atStartOfDay(zone).toEpochSecond()

internal fun formatBarAxisTick(
    context: Context,
    bar: AppTimelineChartBar,
    kind: ActivityBucketKind,
    zone: ZoneId,
): String = when (kind) {
    ActivityBucketKind.HOUR -> {
        val start = Instant.ofEpochSecond(bar.window.since).atZone(zone)
        formatClockTime(context, start.toInstant(), zone = zone, hourOnlyIn12HourCycle = start.minute == 0)
    }

    ActivityBucketKind.DAY -> {
        val start = formatShortDate(context, Instant.ofEpochSecond(bar.dayStart), zone, numeric = true)
        if (bar.dayStart == bar.dayEndInclusive) {
            start
        } else {
            val end = formatShortDate(context, Instant.ofEpochSecond(bar.dayEndInclusive), zone, numeric = true)
            "$start–$end"
        }
    }

    ActivityBucketKind.MULTI_DAY -> formatShortDate(context, Instant.ofEpochSecond(bar.dayStart), zone, numeric = true)
}

internal fun formatBarHeaderLabel(
    context: Context,
    bar: AppTimelineChartBar,
    kind: ActivityBucketKind,
    zone: ZoneId,
    today: LocalDate,
): String = when (kind) {
    ActivityBucketKind.HOUR -> {
        val start = Instant.ofEpochSecond(bar.window.since).atZone(zone)
        val end = Instant.ofEpochSecond(bar.window.until).atZone(zone)
        val isWholeSingleHour = start.minute == 0 && end.minute == 0 && bar.window.until - bar.window.since == HOUR_SECONDS
        if (isWholeSingleHour && !needsOffsetDisambiguation(start, end, zone)) {
            formatClockTime(context, start.toInstant(), zone = zone, hourOnlyIn12HourCycle = true)
        } else {
            formatWindowRange(context, bar.window, zone, today)
        }
    }

    ActivityBucketKind.DAY -> {
        if (isExactLocalCalendarDay(bar.window, zone)) {
            formatDayName(context, bar.dayStart, zone, today)
        } else {
            formatWindowRange(context, bar.window, zone, today, alwaysIncludeDate = true)
        }
    }

    ActivityBucketKind.MULTI_DAY -> formatBarPeriod(context, bar, kind, zone, today)
}

internal fun formatBarPeriod(
    context: Context,
    bar: AppTimelineChartBar,
    kind: ActivityBucketKind,
    zone: ZoneId,
    today: LocalDate,
): String = when (kind) {
    ActivityBucketKind.HOUR -> {
        val start = Instant.ofEpochSecond(bar.window.since).atZone(zone)
        val end = Instant.ofEpochSecond(bar.window.until).atZone(zone)
        if (crossesLocalCalendarDay(start, end)) {
            formatWindowRange(context, bar.window, zone, today, alwaysIncludeDate = true)
        } else {
            val dayPrefix = formatDayName(context, bar.dayStart, zone, today)
            "$dayPrefix ${formatWindowRange(context, bar.window, zone, today)}"
        }
    }

    ActivityBucketKind.DAY -> {
        if (isExactLocalCalendarDay(bar.window, zone)) {
            formatDayName(context, bar.dayStart, zone, today)
        } else {
            formatWindowRange(context, bar.window, zone, today, alwaysIncludeDate = true)
        }
    }

    ActivityBucketKind.MULTI_DAY -> {
        val start = Instant.ofEpochSecond(bar.window.since).atZone(zone)
        val end = Instant.ofEpochSecond(bar.window.until).atZone(zone)
        if (start.toLocalTime() == LocalTime.MIDNIGHT && end.toLocalTime() == LocalTime.MIDNIGHT) {
            val startLabel = formatShortDate(context, Instant.ofEpochSecond(bar.dayStart), zone, numeric = true)
            if (bar.dayStart == bar.dayEndInclusive) {
                startLabel
            } else {
                val endLabel = formatShortDate(context, Instant.ofEpochSecond(bar.dayEndInclusive), zone, numeric = true)
                context.getString(R.string.session_span, startLabel, endLabel)
            }
        } else {
            formatWindowRange(context, bar.window, zone, today, alwaysIncludeDate = true)
        }
    }
}

/**
 * Formats a half-open [window] in explicit [zone], adding dates whenever the
 * span crosses local dates, [alwaysIncludeDate] is requested (clipped daily windows),
 * or it starts off [today], and UTC offsets whenever either endpoint lies inside a
 * DST fall-back overlap or crosses an offset change.
 */
internal fun formatWindowRange(
    context: Context,
    window: TimeWindow,
    zone: ZoneId,
    today: LocalDate = LocalDate.now(zone),
    alwaysIncludeDate: Boolean = false,
): String {
    val startZdt = Instant.ofEpochSecond(window.since).atZone(zone)
    val endZdt = Instant.ofEpochSecond(window.until).atZone(zone)
    val includeDates = alwaysIncludeDate ||
        crossesLocalCalendarDay(startZdt, endZdt) ||
        startZdt.toLocalDate() != today
    val includeOffset = needsOffsetDisambiguation(startZdt, endZdt, zone)
    val startBase = if (includeDates) {
        formatDateAndClockTime(context, startZdt.toInstant(), zone, today.year)
    } else {
        formatClockTime(context, startZdt.toInstant(), zone = zone)
    }
    val endBase = if (includeDates) {
        formatDateAndClockTime(context, endZdt.toInstant(), zone, today.year)
    } else {
        formatClockTime(context, endZdt.toInstant(), zone = zone)
    }
    val start = if (includeOffset) "$startBase ${formatShortZoneOffset(startZdt.offset)}" else startBase
    val end = if (includeOffset) "$endBase ${formatShortZoneOffset(endZdt.offset)}" else endBase
    return context.getString(R.string.session_span, start, end)
}

private fun isExactLocalCalendarDay(window: TimeWindow, zone: ZoneId): Boolean {
    val start = Instant.ofEpochSecond(window.since).atZone(zone)
    val end = Instant.ofEpochSecond(window.until).atZone(zone)
    return start.toLocalTime() == LocalTime.MIDNIGHT &&
        end.toLocalTime() == LocalTime.MIDNIGHT &&
        start.toLocalDate().plusDays(1) == end.toLocalDate()
}

private fun crossesLocalCalendarDay(start: ZonedDateTime, end: ZonedDateTime): Boolean {
    if (start.toLocalDate() == end.toLocalDate()) return false
    // Ending right at 00:00 of the next day still belongs to start's calendar day.
    return !(end.toLocalTime() == LocalTime.MIDNIGHT && start.toLocalDate().plusDays(1) == end.toLocalDate())
}

private fun needsOffsetDisambiguation(start: ZonedDateTime, end: ZonedDateTime, zone: ZoneId): Boolean = start.offset != end.offset ||
    zone.rules.getValidOffsets(start.toLocalDateTime()).size > 1 ||
    zone.rules.getValidOffsets(end.toLocalDateTime()).size > 1

private fun formatDayName(context: Context, dayStart: Long, zone: ZoneId, today: LocalDate): String {
    val instant = Instant.ofEpochSecond(dayStart)
    val date = instant.atZone(zone).toLocalDate()
    return when (date) {
        today -> context.getString(R.string.timeline_today)
        today.minusDays(1) -> context.getString(R.string.timeline_yesterday)
        else -> formatShortDate(context, instant, zone, numeric = true)
    }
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

internal fun addSaturating(a: Long, b: Long): Long = if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b

private const val HOUR_SECONDS = 3_600L
private const val MAX_HOURLY_BARS = 25
private const val MAX_DAILY_BARS = 31L
private const val MAX_MULTI_DAY_BARS = 30L
private const val MAX_SUPPORTED_TS = 253_402_300_799L
