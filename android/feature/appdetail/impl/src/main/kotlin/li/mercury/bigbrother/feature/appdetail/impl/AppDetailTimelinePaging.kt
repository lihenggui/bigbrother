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
import java.time.Instant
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

    fun append(extra: List<AppTimelineEntry>): TimelineEntryList = if (extra.isEmpty()) this else TimelineEntryList(rootId, items.addAll(extra))

    companion object {
        fun empty(): TimelineEntryList = TimelineEntryList(Any(), persistentListOf())

        fun of(entries: List<AppTimelineEntry>): TimelineEntryList = if (entries.isEmpty()) empty() else TimelineEntryList(Any(), entries.toPersistentList())
    }
}

/**
 * Incrementally groups appended timeline entry pages into day/hour headers and
 * segmented entry rows backed by [PersistentList] so dense-hour header and tail
 * updates share prior structure in O(page_size + log N).
 */
internal class IncrementalTimelineGrouper(private val zone: ZoneId) {
    private var grouped: PersistentList<AppTimelineItem> = persistentListOf()
    private var lastDayStart: Long? = null
    private var lastHourKey: TimelineHourKey? = null
    private var lastHourHeaderIndex: Int = -1
    private var lastHourTailIndex: Int = -1
    private var lastHourTailEntry: AppTimelineItem.Entry? = null
    private var lastHourCount: Int = 0
    private var lastHourStart: Long = 0L
    private var lastHourRun: Int = 0
    private var lastHourAmbiguous: Boolean = false
    private val dayRunCounts = HashMap<Long, Int>()
    private val hourRunCounts = HashMap<Pair<Long, Int>, Int>()
    private val offsetsPerClockHour = HashMap<Pair<LocalDate, Int>, MutableSet<ZoneOffset>>()

    fun append(entries: List<AppTimelineEntry>): PersistentList<AppTimelineItem> {
        if (entries.isEmpty()) return grouped
        grouped = grouped.mutate { list ->
            val index = extendTrailingHourIfMatching(entries, list)
            if (index < entries.size) {
                val newGroups = groupConsecutiveHours(entries.subList(index, entries.size), zone)
                for (g in newGroups) {
                    offsetsPerClockHour.getOrPut(g.key.date to g.key.hour) { HashSet(2) }.add(g.key.offset)
                }
                for (g in newGroups) appendNewHourGroup(g, list)
            }
        }
        return grouped
    }

    private fun extendTrailingHourIfMatching(
        entries: List<AppTimelineEntry>,
        list: MutableList<AppTimelineItem>,
    ): Int {
        val currentKey = lastHourKey ?: return 0
        val firstZdt = Instant.ofEpochSecond(entries[0].lastSeen).atZone(zone)
        if (firstZdt.toLocalDate() != currentKey.date || firstZdt.hour != currentKey.hour || firstZdt.offset != currentKey.offset) {
            return 0
        }
        var end = 0
        while (end < entries.size) {
            val zdt = Instant.ofEpochSecond(entries[end].lastSeen).atZone(zone)
            if (zdt.toLocalDate() != currentKey.date || zdt.hour != currentKey.hour || zdt.offset != currentKey.offset) break
            if (!lastHourAmbiguous && isAmbiguousLocalHour(zdt, zone)) lastHourAmbiguous = true
            end++
        }
        val prevTail = lastHourTailEntry
        if (prevTail != null && lastHourTailIndex >= 0) {
            val promoted = if (prevTail.position == SegmentPosition.SINGLE) SegmentPosition.FIRST else SegmentPosition.MIDDLE
            list[lastHourTailIndex] = prevTail.copy(position = promoted)
        }
        lastHourCount += end
        val showOffset = (offsetsPerClockHour[currentKey.date to currentKey.hour]?.size ?: 1) > 1 || lastHourAmbiguous
        list[lastHourHeaderIndex] = AppTimelineItem.Hour(lastHourStart, lastHourCount, currentKey.offset, showOffset, lastHourRun)
        for (k in 0 until end - 1) {
            list.add(AppTimelineItem.Entry(entries[k], SegmentPosition.MIDDLE))
        }
        val newTail = AppTimelineItem.Entry(entries[end - 1], SegmentPosition.LAST)
        list.add(newTail)
        lastHourTailIndex = list.lastIndex
        lastHourTailEntry = newTail
        return end
    }

    private fun appendNewHourGroup(
        g: TimelineHourGroup,
        list: MutableList<AppTimelineItem>,
    ) {
        if (g.dayStart != lastDayStart) {
            val dayRun = dayRunCounts[g.dayStart] ?: 0
            dayRunCounts[g.dayStart] = dayRun + 1
            list.add(AppTimelineItem.Day(g.dayStart, dayRun))
            lastDayStart = g.dayStart
        }
        val hKey = g.hourStart to g.key.offset.totalSeconds
        val hourRun = hourRunCounts[hKey] ?: 0
        hourRunCounts[hKey] = hourRun + 1
        val showOffset = (offsetsPerClockHour[g.key.date to g.key.hour]?.size ?: 1) > 1 || g.ambiguousInZone
        lastHourHeaderIndex = list.size
        list.add(AppTimelineItem.Hour(g.hourStart, g.entries.size, g.key.offset, showOffset, hourRun))
        var tailEntry: AppTimelineItem.Entry? = null
        for (j in g.entries.indices) {
            val item = AppTimelineItem.Entry(g.entries[j], SegmentPosition.of(j, g.entries.size))
            list.add(item)
            tailEntry = item
        }
        lastHourTailIndex = list.lastIndex
        lastHourTailEntry = tailEntry
        lastHourKey = g.key
        lastHourCount = g.entries.size
        lastHourStart = g.hourStart
        lastHourRun = hourRun
        lastHourAmbiguous = g.ambiguousInZone
    }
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
 * Off-main-thread presentation cache shared by [AppDetailViewModel.present]:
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

    fun present(state: AppDetailUiState, zone: ZoneId): AppDetailPresentation {
        if (state.mode != AppDetailMode.TIMELINE) return AppDetailPresentation(state, zone)
        return AppDetailPresentation(state, zone, presentItems(state.timeline.entries, zone), presentChart(state, zone))
    }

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

    private fun presentChart(state: AppDetailUiState, zone: ZoneId): AppTimelineChart? {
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
