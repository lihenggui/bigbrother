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

import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.model.TimelineActivityBucket
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicLong

/**
 * Persistent structurally-shared timeline entry list with an O(1) lineage token
 * so [TimelinePresentationCache] detects incremental appends without scanning.
 */
@Immutable
internal class TimelineEntryList private constructor(
    private val rootId: Any,
    private val items: PersistentList<AppTimelineEntry>,
) : List<AppTimelineEntry> by items {
    fun sharesPrefixWith(other: TimelineEntryList): Boolean = other.isNotEmpty() && rootId === other.rootId && size >= other.size

    fun append(extra: List<AppTimelineEntry>): TimelineEntryList = if (extra.isEmpty()) this else TimelineEntryList(rootId, items.addingAll(extra))

    companion object {
        fun empty(): TimelineEntryList = TimelineEntryList(Any(), persistentListOf())

        fun of(entries: List<AppTimelineEntry>): TimelineEntryList = if (entries.isEmpty()) empty() else TimelineEntryList(Any(), entries.toPersistentList())
    }
}

/**
 * Arranges entries under day and hour headers as their pages load. A page
 * can end within an hour, so the last hour stays open: the next page adds to
 * its rows, whose keys stay the same, and replaces only them in a
 * [PersistentList] that shares the rest.
 */
internal class IncrementalTimelineGrouper(private val zone: ZoneId) {
    private var grouped: PersistentList<AppTimelineItem> = persistentListOf()
    private var openHour: OpenHour? = null
    private var lastDayStart: Long? = null
    private val dayRunCounts = HashMap<Long, Int>()
    private val hourRunCounts = HashMap<Pair<Long, Int>, Int>()
    private val offsetsPerClockHour = HashMap<Pair<LocalDate, Int>, MutableSet<ZoneOffset>>()

    private class OpenHour(
        val key: TimelineHourKey,
        val header: AppTimelineItem.Hour,
        val headerIndex: Int,
        val rows: HourRows,
        var ambiguous: Boolean = false,
    )

    fun append(entries: List<AppTimelineEntry>): PersistentList<AppTimelineItem> {
        if (entries.isEmpty()) return grouped
        val groups = groupConsecutiveHours(entries, zone)
        for (group in groups) {
            offsetsPerClockHour.getOrPut(group.key.date to group.key.hour) { HashSet(2) }.add(group.key.offset)
        }
        grouped = grouped.mutate { list ->
            for (group in groups) {
                val hour = openHour?.takeIf { it.key == group.key } ?: startHour(group, list)
                hour.rows.add(group.entries)
                hour.ambiguous = hour.ambiguous || group.ambiguousInZone
                show(hour, list)
            }
        }
        return grouped
    }

    /** Clocks set back can bring a day or an hour round again, so repeats are numbered to keep keys unique. */
    private fun startHour(group: TimelineHourGroup, list: MutableList<AppTimelineItem>): OpenHour {
        if (group.dayStart != lastDayStart) {
            list += AppTimelineItem.Day(group.dayStart, dayRunCounts.next(group.dayStart))
            lastDayStart = group.dayStart
        }
        val offset = group.key.offset
        val header = AppTimelineItem.Hour(
            hourStart = group.hourStart,
            offset = offset,
            runIndex = hourRunCounts.next(group.hourStart to offset.totalSeconds),
        )
        return OpenHour(group.key, header, headerIndex = list.size, HourRows(header.key)).also { openHour = it }
    }

    private fun show(hour: OpenHour, list: MutableList<AppTimelineItem>) {
        while (list.size > hour.headerIndex) list.removeAt(list.lastIndex)
        val repeated = offsetsPerClockHour.getValue(hour.key.date to hour.key.hour).size > 1
        list += hour.header.copy(showOffset = repeated || hour.ambiguous)
        list += hour.rows.items()
    }

    /** How often [key] came before. */
    private fun <K> HashMap<K, Int>.next(key: K): Int = (this[key] ?: 0).also { this[key] = it + 1 }
}

internal data class ActiveChartSnapshot(
    val token: Long,
    val barWindows: Set<TimeWindow>,
)

private data class ChartCacheMeta(
    val range: TimeRange,
    val since: Long?,
    val until: Long?,
    val generation: Long,
    val zone: ZoneId,
)

/**
 * Off-main-thread presentation cache of [AppRecordsViewModel.present]:
 * incrementally appends paginated timeline pages and rebuilds the activity
 * chart only when its inputs or time zone change.
 */
internal class TimelinePresentationCache(
    private val chartTokenSeq: AtomicLong,
    private val onActiveChart: (ActiveChartSnapshot?) -> Unit,
) {
    private var cachedEntries: List<AppTimelineEntry>? = null
    private var cachedItemsZone: ZoneId? = null
    private var grouper: IncrementalTimelineGrouper? = null
    private var cachedItems: List<AppTimelineItem> = emptyList()
    private var cachedActivity: List<TimelineActivityBucket>? = null
    private var cachedChartMeta: ChartCacheMeta? = null
    private var cachedChart: AppTimelineChart? = null

    fun present(state: AppRecordsUiState, zone: ZoneId): AppRecordsPresentation = AppRecordsPresentation(state, zone, presentItems(state.timeline.entries, zone), presentChart(state, zone))

    private fun presentItems(entries: List<AppTimelineEntry>?, zone: ZoneId): List<AppTimelineItem> {
        if (entries === cachedEntries && zone == cachedItemsZone) return cachedItems
        val existingGrouper = grouper
        val prev = cachedEntries
        if (entries is TimelineEntryList && prev is TimelineEntryList &&
            zone == cachedItemsZone && existingGrouper != null && entries.sharesPrefixWith(prev)
        ) {
            val updated = existingGrouper.append(entries.subList(prev.size, entries.size))
            cachedEntries = entries
            cachedItems = updated
            return updated
        }
        val freshGrouper = IncrementalTimelineGrouper(zone)
        val built = if (entries != null) freshGrouper.append(entries) else emptyList()
        cachedEntries = entries
        cachedItemsZone = zone
        grouper = freshGrouper
        cachedItems = built
        return built
    }

    private fun presentChart(state: AppRecordsUiState, zone: ZoneId): AppTimelineChart? {
        val timeline = state.timeline
        val meta = ChartCacheMeta(
            range = timeline.loadedRange ?: state.range,
            since = timeline.rangeSince,
            until = timeline.rangeUntil,
            generation = timeline.chartGeneration,
            zone = zone,
        )
        val activity = timeline.activity
        if (activity === cachedActivity && meta == cachedChartMeta) return cachedChart
        val built = if (meta.since != null && meta.until != null) {
            val token = chartTokenSeq.incrementAndGet()
            buildActivityChart(
                range = meta.range,
                since = meta.since,
                until = meta.until,
                buckets = activity,
                zone = zone,
                generation = token,
            )?.also { onActiveChart(ActiveChartSnapshot(token, it.bars.mapTo(HashSet(it.bars.size)) { b -> b.window })) }
        } else {
            null
        }
        if (built == null) onActiveChart(null)
        cachedActivity = activity
        cachedChartMeta = meta
        cachedChart = built
        return built
    }
}
