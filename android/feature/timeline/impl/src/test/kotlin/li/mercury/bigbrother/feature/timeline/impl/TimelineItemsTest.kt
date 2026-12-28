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

import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.SubjectCount
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimelineEntry
import li.mercury.bigbrother.core.testing.data.testTimelineEntry
import li.mercury.bigbrother.core.ui.DataCategory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TimelineItemsTest {
    private val day = 86_400L
    private val hour = 3_600L
    private val all = TimelineFilter(TimelineData.All)

    private fun items(entries: List<TimelineEntry>, filter: TimelineFilter = TimelineFilter()) = timelineItems(entries, filter) { it - it % day }

    private fun rows(entries: List<TimelineEntry>, filter: TimelineFilter = TimelineFilter()) = items(entries, filter).filterIsInstance<TimelineItem.Row>()

    private fun topic(
        hourStart: Long,
        topic: String,
        uid: Int = 10100,
        allowed: Int = 1,
        denied: Int = 0,
        modes: Int = 1,
        withheld: Boolean = false,
        subjects: List<SubjectCount> = emptyList(),
    ) = testTimelineEntry(hourStart, uid = uid, category = Category.DEVICE, topic = topic, filesRead = 0)
        .copy(allowed = allowed, denied = denied, modes = modes, withheld = withheld, subjects = subjects)

    @Test
    fun givenEntriesOverSeveralDays_whenListed_thenEachDayHasARowPerAppMostRecentFirst() {
        val listed = items(
            listOf(
                testTimelineEntry(day + 2 * hour),
                testTimelineEntry(day + 3 * hour, uid = 10200),
                testTimelineEntry(day + hour),
                testTimelineEntry(hour),
            ),
        )

        assertEquals(
            listOf("Day", 10200, 10100, "Day", 10100),
            listed.map { if (it is TimelineItem.Row) it.first.uid else it::class.simpleName },
        )
        assertEquals(listOf(0 to 2, 1 to 2, 0 to 1), listed.filterIsInstance<TimelineItem.Row>().map { it.index to it.count })
    }

    @Test
    fun givenAdjacentHours_whenListed_thenOneRowSpansThem() {
        val row = rows(listOf(testTimelineEntry(5 * hour), testTimelineEntry(4 * hour), testTimelineEntry(3 * hour))).single()

        assertEquals(3 * hour, row.firstSeen)
        assertEquals(5 * hour + 10, row.lastSeen)
        assertEquals(3 * hour, row.since)
    }

    @Test
    fun givenAnHourBetweenEntriesOrAnotherDay_whenListed_thenSeparateRows() {
        assertEquals(2, rows(listOf(testTimelineEntry(5 * hour), testTimelineEntry(3 * hour))).size)
        assertEquals(2, rows(listOf(testTimelineEntry(day), testTimelineEntry(day - hour))).size)
    }

    @Test
    fun givenOlderPages_whenAppended_thenRowsKeepTheirKeysAndOrder() {
        val newest = listOf(
            testTimelineEntry(6 * hour),
            topic(6 * hour, "location", uid = 10200),
            topic(6 * hour, "clipboard", withheld = true),
            testTimelineEntry(5 * hour, uid = 10200),
        )
        val older = listOf(
            topic(4 * hour, "contacts", uid = 10200),
            testTimelineEntry(5 * hour),
            testTimelineEntry(3 * hour),
            topic(4 * hour, "clipboard", uid = 10200, allowed = 0, denied = 1),
        )
        val before = items(newest).map { it.key }
        val after = items(newest + older).map { it.key }

        assertEquals(before, after.take(before.size))
        assertEquals(after.toSet().size, after.size)
        assertTrue(after.size > before.size)
    }

    @Test
    fun givenEachOutcomeInOneRun_whenListed_thenARowForEach() {
        val rows = rows(
            listOf(
                testTimelineEntry(3 * hour),
                topic(3 * hour, "clipboard", withheld = true),
                topic(2 * hour, "location", allowed = 0, denied = 2),
                topic(2 * hour, "contacts"),
            ),
            all,
        )

        assertEquals(
            mapOf(
                EntryOutcome.OBTAINED to listOf(null, "contacts"),
                EntryOutcome.WITHHELD to listOf("clipboard"),
                EntryOutcome.REFUSED to listOf("location"),
            ),
            rows.associate { row -> row.outcome to row.entries.map { it.topic } },
        )
    }

    @Test
    fun givenRequestAndItsRefusalInOneHour_whenListed_thenRefused() {
        val asked = topic(3 * hour, "contacts", modes = MODE_CALL)
        val refused = topic(3 * hour, "contacts", allowed = 0, denied = 1)

        assertEquals(listOf(EntryOutcome.REFUSED), rows(listOf(asked, refused), all).map { it.outcome })
        assertEquals(listOf(EntryOutcome.OBTAINED), rows(listOf(asked)).map { it.outcome })
        // The refusal of another hour says nothing about this one.
        assertEquals(
            setOf(EntryOutcome.OBTAINED, EntryOutcome.REFUSED),
            rows(listOf(asked, refused.copy(hourStart = 2 * hour)), all).map { it.outcome }.toSet(),
        )
    }

    @Test
    fun givenClipboardOnlyWritten_whenListed_thenNotAmongPersonalData() {
        val written = topic(hour, "clipboard", subjects = listOf(SubjectCount("binder:android.content.IClipboard/setPrimaryClip", 1, 0)))

        assertTrue(items(listOf(written)).isEmpty())
        assertEquals(listOf(EntryOutcome.NO_DATA), rows(listOf(written), all).map { it.outcome })
    }

    @Test
    fun givenClipboardWrittenBesideAWithheldRead_whenListed_thenWritingHasItsOwnOutcome() {
        val read = topic(hour, "clipboard", withheld = true)
        val written = topic(hour, "clipboard", subjects = listOf(SubjectCount("appop:android:write_clipboard", 1, 0))).copy(lastSeen = hour + 3_000)
        val rows = rows(listOf(read, written), all).associateBy { it.outcome }

        assertEquals(setOf(EntryOutcome.WITHHELD, EntryOutcome.NO_DATA), rows.keys)
        assertEquals(read.lastSeen, rows.getValue(EntryOutcome.WITHHELD).lastSeen)
    }

    @Test
    fun givenUidOfAnAppRemovedSince_whenListed_thenEachAppHasItsOwnRow() {
        val now = topic(2 * hour, "contacts")
        val removed = testTimelineEntry(hour).copy(packageName = "com.example.removed")
        val before = rows(listOf(now)).single()
        val rows = rows(listOf(now, removed))

        assertEquals(listOf(now.packageName, "com.example.removed"), rows.map { it.first.packageName })
        assertEquals(before.key, rows.first().key)
    }

    @Test
    fun givenRefusedRequests_whenListed_thenNotAmongPersonalData() {
        val entries = listOf(topic(hour, "usage_stats", allowed = 0, denied = 87), topic(hour, "location"), topic(hour, "clipboard", withheld = true))

        assertEquals(setOf(EntryOutcome.OBTAINED, EntryOutcome.WITHHELD), rows(entries).map { it.outcome }.toSet())
        assertEquals(EntryOutcome.entries.toSet() - EntryOutcome.NO_DATA, rows(entries, all).map { it.outcome }.toSet())
    }

    @Test
    fun givenLookups_whenListed_thenShownOnlyOnRequest() {
        val entries = listOf(testTimelineEntry(hour, filesRead = 0), topic(hour, "android_id", uid = 10300))

        assertTrue(items(entries).isEmpty())
        assertEquals(1, rows(entries, all).size)
        assertEquals(2, rows(entries, all.copy(includeLookups = true)).size)
    }

    @Test
    fun givenCategoryFilter_whenListed_thenOnlyEntriesOfThatCategory() {
        val entries = listOf(testTimelineEntry(hour), topic(hour, "android_id", uid = 10300))

        assertEquals(listOf(10100), rows(entries).map { it.first.uid })
        assertEquals(listOf(10300), rows(entries, TimelineFilter(TimelineData.Only(DataCategory.DEVICE_IDS))).map { it.first.uid })
    }

    @Test
    fun givenRunOfHours_whenOpened_thenSmallestRangeCoversItsStart() {
        val now = 100 * day
        assertEquals(TimeRange.HOUR, rangeCovering(now - 1800, now))
        assertEquals(TimeRange.DAY, rangeCovering(now - 5 * hour, now))
        assertEquals(TimeRange.WEEK, rangeCovering(now - 3 * day, now))
        assertEquals(TimeRange.ALL, rangeCovering(now - 20 * day, now))
    }

    private companion object {
        /** Asked a system service, without a record of the answer (`bb-common`). */
        const val MODE_CALL = 512
    }
}
