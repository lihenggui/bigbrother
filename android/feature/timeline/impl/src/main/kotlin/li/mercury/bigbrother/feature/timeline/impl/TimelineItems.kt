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

package li.mercury.bigbrother.feature.timeline.impl

import androidx.compose.runtime.Immutable
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimelineEntry
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.core.ui.dataCategoryOf
import java.time.Instant
import java.time.ZoneId

/** The data category of a timeline entry. */
val TimelineEntry.dataCategory: DataCategory get() = dataCategoryOf(topic, category)

/** The app of a row, as the list rows show it. */
fun TimelineItem.Row.toAppSummary(): AppSummary = AppSummary(uid = first.uid, packageName = first.packageName, counts = emptyMap(), lastSeen = lastSeen)

/** Whose entry it is: the uid of an app that was removed can belong to another since. */
internal val TimelineEntry.app: Pair<Int, String> get() = uid to packageName

/** One row of the timeline, in order: a day, or a run of accesses within it. */
@Immutable
sealed interface TimelineItem {
    val key: String

    data class Day(val dayStart: Long) : TimelineItem {
        override val key: String get() = "day:$dayStart"
    }

    /**
     * What came of one app's accesses in hours that follow each other: those
     * [entries] that ended in [outcome], files first, then by kind of data.
     *
     * @param runStart the latest hour of the run. Older pages extend a run
     *   into the past, which must not make it another row.
     */
    data class Row(
        val runStart: Long,
        val outcome: EntryOutcome,
        val entries: List<TimelineEntry>,
        val index: Int = 0,
        val count: Int = 1,
    ) : TimelineItem {
        val first: TimelineEntry get() = entries.first()
        val firstSeen: Long = entries.minOf { it.firstSeen }
        val lastSeen: Long = entries.maxOf { it.lastSeen }

        /** The start of the earliest hour in it. */
        val since: Long get() = entries.minOf { it.hourStart }

        override val key: String get() = "app:$runStart:${first.uid}:${first.packageName}:$outcome"
    }
}

/**
 * The visible [entries] that [filter] lets through, most recent first, under
 * a header per day. An app's entries of the same or adjacent hours of a day
 * make a run, with a row for each way they ended. [dayStartOf] gives the
 * start of the local day of a time.
 */
fun timelineItems(
    entries: List<TimelineEntry>,
    filter: TimelineFilter,
    dayStartOf: (Long) -> Long,
): List<TimelineItem> {
    val dayOf = HashMap<Long, Long>()
    val shown = entries.withOutcomes().filter { (entry, outcome) -> filter.shows(entry, outcome) }
    return buildList {
        for ((day, ofDay) in shown.groupBy { (entry, _) -> dayOf.getOrPut(entry.hourStart) { dayStartOf(entry.hourStart) } }.toSortedMap(reverseOrder())) {
            add(TimelineItem.Day(day))
            val rows = ofDay.groupBy { (entry, _) -> entry.app }.values
                .flatMap { mine -> runsOf(mine).flatMap(::rowsOf) }
                .sortedWith(LATEST_FIRST)
            rows.forEachIndexed { index, row -> add(row.copy(index = index, count = rows.size)) }
        }
    }
}

private val LATEST_FIRST = compareByDescending<TimelineItem.Row> { it.lastSeen }.thenBy { it.first.uid }.thenBy { it.first.packageName }.thenBy { it.outcome }

private val FILES_FIRST = compareBy<TimelineEntry>({ it.dataCategory }, { it.category }, { it.topic }).thenByDescending { it.hourStart }

/** Splits one app's entries of a day where an hour or more lies between them. */
private fun runsOf(entries: List<OutcomeEntry>): List<List<OutcomeEntry>> {
    val runs = mutableListOf<MutableList<OutcomeEntry>>()
    var previous: Long? = null
    for (entry in entries.sortedByDescending { it.entry.hourStart }) {
        val hour = entry.entry.hourStart
        if (previous == null || previous - hour > SECONDS_PER_HOUR) runs += mutableListOf<OutcomeEntry>()
        runs.last() += entry
        previous = hour
    }
    return runs
}

private fun rowsOf(run: List<OutcomeEntry>): List<TimelineItem.Row> = run.groupBy({ it.outcome }, { it.entry })
    .map { (outcome, entries) -> TimelineItem.Row(run.first().entry.hourStart, outcome, entries.sortedWith(FILES_FIRST)) }

/** The shortest time range that still covers the hours from [since], for opening the app. */
fun rangeCovering(since: Long, now: Long): TimeRange {
    val age = now - since
    return TimeRange.entries
        .filter { it != TimeRange.ALL }
        .firstOrNull { age <= it.hours * SECONDS_PER_HOUR }
        ?: TimeRange.ALL
}

private const val SECONDS_PER_HOUR = 3600L

internal data class TimelinePresentation(
    val state: TimelineUiState = TimelineUiState(),
    val filter: TimelineFilter = TimelineFilter(),
    val items: List<TimelineItem>? = null,
)

internal fun TimelineUiState.present(filter: TimelineFilter, zone: ZoneId): TimelinePresentation = TimelinePresentation(
    state = this,
    filter = filter,
    items = entries?.let { records ->
        timelineItems(records, filter) { ts ->
            Instant.ofEpochSecond(ts).atZone(zone).toLocalDate().atStartOfDay(zone).toEpochSecond()
        }
    },
)
