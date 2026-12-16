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

import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.model.TimelineActivityBucket
import li.mercury.bigbrother.core.model.TimelineGranularity
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppDetailTimelineItemsTest {
    @Test
    fun givenNewestFirstEntriesAcrossDaysAndHours_whenBuilt_thenGroupsWithSegmentedIndices() {
        val zone = ZoneId.of("UTC")
        val day2Hour14 = ZonedDateTime.of(LocalDateTime.of(2026, 12, 15, 14, 20), zone).toEpochSecond()
        val day2Hour14Older = ZonedDateTime.of(LocalDateTime.of(2026, 12, 15, 14, 5), zone).toEpochSecond()
        val day2Hour11 = ZonedDateTime.of(LocalDateTime.of(2026, 12, 15, 11, 30), zone).toEpochSecond()
        val day1Hour22 = ZonedDateTime.of(LocalDateTime.of(2026, 12, 14, 22, 10), zone).toEpochSecond()

        val items = buildAppTimelineItems(
            listOf(
                entry("e1", day2Hour14),
                entry("e2", day2Hour14Older),
                entry("e3", day2Hour11),
                entry("e4", day1Hour22),
            ),
            zone,
        )

        assertEquals(
            listOf(
                "timeline:day:${ZonedDateTime.of(2026, 12, 15, 0, 0, 0, 0, zone).toEpochSecond()}:0",
                "timeline:hour:${ZonedDateTime.of(2026, 12, 15, 14, 0, 0, 0, zone).toEpochSecond()}:0:0",
                "timeline:entry:e1",
                "timeline:entry:e2",
                "timeline:hour:${ZonedDateTime.of(2026, 12, 15, 11, 0, 0, 0, zone).toEpochSecond()}:0:0",
                "timeline:entry:e3",
                "timeline:day:${ZonedDateTime.of(2026, 12, 14, 0, 0, 0, 0, zone).toEpochSecond()}:0",
                "timeline:hour:${ZonedDateTime.of(2026, 12, 14, 22, 0, 0, 0, zone).toEpochSecond()}:0:0",
                "timeline:entry:e4",
            ),
            items.map { it.key },
        )
        val rows = items.filterIsInstance<AppTimelineItem.Entry>()
        assertEquals(
            listOf(SegmentPosition.FIRST, SegmentPosition.LAST, SegmentPosition.SINGLE, SegmentPosition.SINGLE),
            rows.map { it.position },
        )
        val hours = items.filterIsInstance<AppTimelineItem.Hour>()
        assertEquals(listOf(2, 1, 1), hours.map { it.entryCount })
    }

    @Test
    fun givenDstFallbackRepeatedHour_whenBuilt_thenProducesDistinctHourKeys() {
        val zone = ZoneId.of("America/Los_Angeles")
        // 2026-11-01 01:30 PDT (-07:00) and 01:30 PST (-08:00), one hour apart.
        val earlier = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, zone).withEarlierOffsetAtOverlap().toEpochSecond()
        val later = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, zone).withLaterOffsetAtOverlap().toEpochSecond()

        val items = buildAppTimelineItems(listOf(entry("later", later), entry("earlier", earlier)), zone)
        val keys = items.map { it.key }

        assertEquals(keys.size, keys.toSet().size)
        val hours = items.filterIsInstance<AppTimelineItem.Hour>()
        assertEquals(2, hours.size)
        assertTrue(hours.all { it.showOffset })
    }

    @Test
    fun givenHourRangeOrEmptyActivity_whenChartBuilt_thenChartIsHidden() {
        val zone = ZoneId.of("UTC")
        val bucket = TimelineActivityBucket(3_600L, allowed = 4L, denied = 1L)

        assertNull(buildActivityChart(TimeRange.HOUR, 3_600L, 7_200L, listOf(bucket), zone))
        assertNull(buildActivityChart(TimeRange.DAY, 0L, 86_400L, emptyList(), zone))
        assertNull(buildActivityChart(TimeRange.DAY, 0L, 86_400L, null, zone))
    }

    @Test
    fun givenDayRangeWithPartialBoundaryHours_whenChartBuilt_thenClipsWindowsToFrozenRange() {
        val zone = ZoneId.of("UTC")
        val since = 10_000L // mid-hour (hour 2 starts at 7200)
        val until = since + 24 * 3_600L
        val activeHour = (since / 3_600L + 5) * 3_600L
        val chart = buildActivityChart(
            range = TimeRange.DAY,
            since = since,
            until = until,
            buckets = listOf(TimelineActivityBucket(activeHour, allowed = 7L, denied = 2L)),
            zone = zone,
        )

        assertNotNull(chart)
        assertEquals(ActivityBucketKind.HOUR, chart.kind)
        assertEquals(25, chart.bars.size)
        assertEquals(since, chart.bars.first().window.since)
        assertEquals(until, chart.bars.last().window.until)
        val activeBar = chart.bars.single { it.total > 0L }
        assertEquals(TimeWindow(activeHour, activeHour + 3_600L), activeBar.window)
        assertEquals(7L, activeBar.allowed)
        assertEquals(2L, activeBar.denied)
    }

    @Test
    fun givenKolkataObservationAfterLocalMidnight_whenChartBuiltForDayWeekAndAll_thenCountedBarContainsObservation() {
        val zone = ZoneId.of("Asia/Kolkata") // UTC+05:30
        val eventTs = ZonedDateTime.of(2026, 12, 14, 18, 45, 0, 0, ZoneId.of("UTC")).toEpochSecond()
        val bucketHour = (eventTs / 3_600L) * 3_600L // 18:00Z = Dec 14 23:30 IST
        val buckets = listOf(TimelineActivityBucket(bucketHour, allowed = 4L, denied = 1L))

        val daySince = bucketHour - 12 * 3_600L
        val dayUntil = bucketHour + 12 * 3_600L
        val weekSince = bucketHour - 3 * 86_400L
        val weekUntil = bucketHour + 4 * 86_400L

        val charts = listOf(
            buildActivityChart(TimeRange.DAY, daySince, dayUntil, buckets, zone),
            buildActivityChart(TimeRange.WEEK, weekSince, weekUntil, buckets, zone),
            buildActivityChart(TimeRange.ALL, 0L, weekUntil, buckets, zone),
        )
        for (chart in charts) {
            assertNotNull(chart)
            assertEquals(4L, chart.bars.sumOf { it.allowed })
            assertEquals(1L, chart.bars.sumOf { it.denied })
            // Adjacent bars are contiguous and disjoint.
            for (i in 1 until chart.bars.size) {
                assertEquals(chart.bars[i - 1].window.until, chart.bars[i].window.since)
            }
            val active = chart.bars.single { it.total > 0L }
            assertTrue(eventTs in active.window.since until active.window.until)
        }
    }

    @Test
    fun givenLordHoweHalfHourDstTransitions_whenChartBuilt_thenConservesCountsWithDisjointWindows() {
        val zone = ZoneId.of("Australia/Lord_Howe")
        val transitions = listOf(
            // Autumn fall-back (Apr 2026) and spring forward (Oct 2026)
            ZonedDateTime.of(2026, 4, 5, 1, 45, 0, 0, zone).withEarlierOffsetAtOverlap().toEpochSecond(),
            ZonedDateTime.of(2026, 10, 4, 3, 15, 0, 0, zone).toEpochSecond(),
        )
        for (eventTs in transitions) {
            val bucketHour = (eventTs / 3_600L) * 3_600L
            val buckets = listOf(TimelineActivityBucket(bucketHour, allowed = 20L, denied = 0L))
            for (range in listOf(TimeRange.DAY, TimeRange.WEEK)) {
                val span = if (range == TimeRange.DAY) 24 * 3_600L else 7 * 86_400L
                val chart = buildActivityChart(range, bucketHour - span / 2, bucketHour + span / 2, buckets, zone)
                assertNotNull(chart)
                assertEquals(20L, chart.bars.sumOf { it.allowed })
                for (i in 1 until chart.bars.size) {
                    assertEquals(chart.bars[i - 1].window.until, chart.bars[i].window.since)
                }
                val active = chart.bars.single { it.total > 0L }
                assertTrue(eventTs in active.window.since until active.window.until)
            }
        }
    }

    @Test
    fun givenExtremeTimestampOrHugeAllSpan_whenChartBuilt_thenDoesNotCrashOrExceedBarLimit() {
        val zone = ZoneId.of("UTC")
        assertNull(
            buildActivityChart(
                TimeRange.ALL,
                since = 0L,
                until = Long.MAX_VALUE,
                buckets = listOf(TimelineActivityBucket(3_600L, 1L, 0L)),
                zone = zone,
            ),
        )
        val year2000 = ZonedDateTime.of(2000, 1, 1, 0, 0, 0, 0, zone).toEpochSecond()
        val year2500 = ZonedDateTime.of(2500, 1, 1, 0, 0, 0, 0, zone).toEpochSecond()
        val chart = buildActivityChart(
            TimeRange.ALL,
            since = 0L,
            until = year2500 + 3_600L,
            buckets = listOf(
                TimelineActivityBucket(year2000, allowed = 3L, denied = 0L),
                TimelineActivityBucket(year2500, allowed = 5L, denied = 1L),
            ),
            zone = zone,
        )
        assertNotNull(chart)
        assertTrue(chart.bars.size <= 30)
        assertEquals(8L, chart.bars.sumOf { it.allowed })
        assertEquals(1L, chart.bars.sumOf { it.denied })
    }

    @Test
    fun givenAllRangeSpanningManyDays_whenChartBuilt_thenAnchorsToActivityAndBoundsBarCount() {
        val zone = ZoneId.of("UTC")
        val day1 = ZonedDateTime.of(2026, 10, 1, 12, 0, 0, 0, zone).toEpochSecond()
        val day90 = ZonedDateTime.of(2026, 12, 29, 12, 0, 0, 0, zone).toEpochSecond()
        val chart = buildActivityChart(
            range = TimeRange.ALL,
            since = 0L,
            until = day90 + 3_600L,
            buckets = listOf(
                TimelineActivityBucket(day1, allowed = Long.MAX_VALUE - 5L, denied = 10L),
                TimelineActivityBucket(day90, allowed = 5L, denied = 2L),
            ),
            zone = zone,
        )

        assertNotNull(chart)
        assertEquals(ActivityBucketKind.MULTI_DAY, chart.kind)
        assertTrue(chart.bars.size in 2..30)
        assertEquals(Long.MAX_VALUE, chart.bars.first().total)
        assertEquals(7L, chart.bars.last().total)
    }

    @Test
    fun givenDifferentEntryKinds_whenResolvingNavigationTargets_thenMapsFilesAndRecordsAccurately() {
        val storage = entry("s", 100L, category = Category.STORAGE, folder = "DCIM", samplePath = "/storage/emulated/0/DCIM/a.jpg")
        val storageRoot = entry("r", 100L, category = Category.STORAGE, folder = null, samplePath = "/storage/emulated/0/root.txt")
        val provider = entry("p", 100L, category = Category.PROVIDER, samplePath = "content://media/external/images/media")
        val isolatedTopic = entry("i", 100L, category = Category.SERVICE, topic = "clipboard", modes = 512 or 1024)
        val permissionTopic = entry("m", 100L, category = Category.PERMISSION, topic = "location", modes = 1)
        val topicless = entry("t", 100L, category = Category.SYSTEM, topic = null, samplePath = "/proc/stat")
        val unnavigable = entry("u", 100L, category = Category.SYSTEM, topic = null, samplePath = null)

        assertEquals("/storage/emulated/0/DCIM", entryFileLocation(storage))
        assertNull(entryFileLocation(storageRoot))
        assertEquals(Location.MEDIA, entryFileLocation(provider))
        // Mixed-folder burst (opened in DCIM, probed in Download) must open at root so nothing is hidden.
        val mixedBurst = storage.copy(
            paths = 2L,
            filesRead = 1L,
            allowed = 2L,
            folders = listOf("DCIM"),
            folderCount = 1,
            subjects = listOf(
                li.mercury.bigbrother.core.model.SubjectCount("/storage/emulated/0/DCIM/a.jpg", 1L, 0L),
                li.mercury.bigbrother.core.model.SubjectCount("/storage/emulated/0/Download/b.txt", 1L, 0L),
            ),
        )
        assertNull(entryFileLocation(mixedBurst))
        val rootPlusFolder = storage.copy(
            paths = 2L,
            filesRead = 1L,
            allowed = 2L,
            folders = listOf("DCIM"),
            folderCount = 1,
            subjects = listOf(
                li.mercury.bigbrother.core.model.SubjectCount("/storage/emulated/0/DCIM/a.jpg", 1L, 0L),
                li.mercury.bigbrother.core.model.SubjectCount("/storage/emulated/0/notes.txt", 1L, 0L),
            ),
        )
        assertNull(entryFileLocation(rootPlusFolder))
        val truncatedBurst = storage.copy(subjectsTruncated = true)
        assertNull(entryFileLocation(truncatedBurst))
        assertNull(entryRecordTarget(storage))
        assertNull(entryRecordTarget(provider))
        assertEquals(TimelineRecordTarget("clipboard", RecordSource.ISOLATED), entryRecordTarget(isolatedTopic))
        assertEquals(TimelineRecordTarget("location", RecordSource.PERMISSIONS), entryRecordTarget(permissionTopic))
        assertEquals(TimelineRecordTarget("/proc/stat", RecordSource.APP), entryRecordTarget(topicless))
        assertNull(entryRecordTarget(unnavigable))
    }

    @Test
    fun givenLordHoweThirtyMinuteFallBack_whenGrouped_thenRepeatedHoursStaySeparateWithOffsets() {
        val zone = ZoneId.of("Australia/Lord_Howe")
        val first0145 = ZonedDateTime.of(2026, 4, 5, 1, 45, 0, 0, zone).withEarlierOffsetAtOverlap()
        val second0145 = ZonedDateTime.of(2026, 4, 5, 1, 45, 0, 0, zone).withLaterOffsetAtOverlap()
        assertEquals(first0145.toLocalTime(), second0145.toLocalTime())
        assertTrue(first0145.offset != second0145.offset)

        val items = buildAppTimelineItems(
            listOf(
                entry("later", second0145.toEpochSecond()),
                entry("earlier", first0145.toEpochSecond()),
            ),
            zone,
        )
        val hours = items.filterIsInstance<AppTimelineItem.Hour>()
        assertEquals(2, hours.size)
        assertTrue(hours.all { it.showOffset })
        assertEquals(second0145.offset, hours[0].offset)
        assertEquals(first0145.offset, hours[1].offset)
        // Second group starts at the actual 01:30 +10:30 transition instant, not impossible 01:00 +10:30.
        val secondHeaderZdt = java.time.Instant.ofEpochSecond(hours[0].hourStart).atZone(zone)
        assertEquals(1, secondHeaderZdt.hour)
        assertEquals(30, secondHeaderZdt.minute)
        assertEquals(second0145.offset, secondHeaderZdt.offset)
        assertEquals(items.size, items.map { it.key }.distinct().size)
    }

    @Test
    fun givenAntarcticaCaseyClockRollbackAcrossMidnight_whenGroupedAndCharted_thenKeysUniqueAndBarContainsObservation() {
        val zone = ZoneId.of("Antarctica/Casey")
        // March 2010 rollback moved Casey from +11:00 back to +08:00, revisiting March 4 after March 5.
        val mar4Second23 = ZonedDateTime.of(2010, 3, 4, 23, 0, 0, 0, java.time.ZoneOffset.ofHours(8)).toEpochSecond()
        val mar5Early = ZonedDateTime.of(2010, 3, 5, 0, 30, 0, 0, java.time.ZoneOffset.ofHours(11)).toEpochSecond()
        val mar4First22 = ZonedDateTime.of(2010, 3, 4, 22, 0, 0, 0, java.time.ZoneOffset.ofHours(11)).toEpochSecond()
        assertTrue(mar4Second23 > mar5Early && mar5Early > mar4First22)

        val items = buildAppTimelineItems(
            listOf(
                entry("e1", mar4Second23),
                entry("e2", mar5Early),
                entry("e3", mar4First22),
            ),
            zone,
        )
        assertEquals(3, items.filterIsInstance<AppTimelineItem.Day>().size)
        assertEquals(items.size, items.map { it.key }.distinct().size)

        val bucketStart = mar4Second23 - Math.floorMod(mar4Second23, 3_600L)
        val chart = buildActivityChart(
            range = TimeRange.WEEK,
            since = bucketStart - 3_600L * 24 * 6,
            until = bucketStart + 3_600L,
            buckets = listOf(TimelineActivityBucket(bucketStart, allowed = 5L, denied = 0L)),
            zone = zone,
        )
        assertNotNull(chart)
        val active = chart.bars.single { it.total > 0L }
        assertTrue(mar4Second23 in active.window.since until active.window.until)
    }

    @Test
    fun givenMixedStorageBurstWithReadAndProbe_whenCheckingFilterPreference_thenPrefersAllFiles() {
        val mixedBurst = AppTimelineEntry(
            id = "b:mixed-storage",
            granularity = TimelineGranularity.BURST,
            hourStart = null,
            firstSeen = 100L,
            lastSeen = 100L,
            category = Category.STORAGE,
            topic = null,
            paths = 2L,
            filesRead = 1L,
            allowed = 2L,
            denied = 0L,
            modes = 1 or 8,
            items = null,
            folder = "DCIM",
            samplePath = "/storage/emulated/0/DCIM/a.jpg",
        )
        assertTrue(entryPrefersAllFiles(mixedBurst))
    }

    @Test
    fun givenDenseSingleHourAcrossManyPages_whenGroupedIncrementally_thenMatchesFullGroupingAndReusesPriorRows() {
        val zone = ZoneId.of("UTC")
        val baseTs = ZonedDateTime.of(2026, 12, 15, 14, 59, 0, 0, zone).toEpochSecond()
        val grouper = IncrementalTimelineGrouper(zone)
        val allEntries = ArrayList<AppTimelineEntry>(3_000)
        var previous: List<AppTimelineItem>? = null
        var firstMiddleRef: AppTimelineItem? = null
        for (page in 0 until 30) {
            val batch = List(100) { i -> entry("e:${page * 100 + i}", baseTs - (page * 100 + i) % 3_000) }
            allEntries.addAll(batch)
            val updated = grouper.append(batch)
            if (page == 0) {
                firstMiddleRef = updated[3]
            } else {
                // Completed middle rows are reused by identity across every subsequent append.
                assertTrue(updated[3] === firstMiddleRef)
                assertTrue(updated.size == previous!!.size + 100)
            }
            previous = updated
        }
        val expected = buildAppTimelineItems(allEntries, zone)
        assertEquals(expected, previous!!.toList())
    }

    @Test
    fun givenDenseHourAcross500Pages_whenAppendingIncrementally_thenScalingAndRandomAccessStayBounded() {
        val zone = ZoneId.of("UTC")
        val baseTs = ZonedDateTime.of(2026, 12, 15, 14, 59, 0, 0, zone).toEpochSecond()
        val grouper = IncrementalTimelineGrouper(zone)
        var entriesList: TimelineEntryList = TimelineEntryList.empty()
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        val tid = Thread.currentThread().threadId()
        fun allocatedBytes(): Long = if (bean != null && bean.isThreadAllocatedMemorySupported) {
            bean.getThreadAllocatedBytes(tid)
        } else {
            -1L
        }

        // Warm up JIT and allocator before sampling early vs late batches.
        val warmup = IncrementalTimelineGrouper(zone)
        repeat(60) { p -> warmup.append(List(100) { i -> entry("w:$p:$i", baseTs - i) }) }

        var earlyBatchBytes = 0L
        var lateBatchBytes = 0L
        var grouped: List<AppTimelineItem> = emptyList()
        for (page in 0 until 500) {
            val batch = List(100) { i -> entry("e:${page * 100 + i}", baseTs - (page * 100 + i) % 3_000) }
            val before = if (page in 50..99 || page in 450..499) allocatedBytes() else -1L
            entriesList = entriesList.append(batch)
            grouped = grouper.append(batch)
            if (before >= 0L) {
                val delta = allocatedBytes() - before
                if (page in 50..99) earlyBatchBytes += delta else lateBatchBytes += delta
            }
        }

        assertEquals(50_000, entriesList.size)
        assertEquals("e:0", entriesList[0].id)
        assertEquals("e:25000", entriesList[25_000].id)
        assertEquals("e:49999", entriesList[49_999].id)
        // Day header + hour header + 50,000 entries.
        assertEquals(50_002, grouped.size)
        assertEquals(50_000, (grouped[1] as AppTimelineItem.Hour).entryCount)
        assertEquals(SegmentPosition.FIRST, (grouped[2] as AppTimelineItem.Entry).position)
        assertEquals(SegmentPosition.MIDDLE, (grouped[25_001] as AppTimelineItem.Entry).position)
        assertEquals(SegmentPosition.LAST, (grouped[50_001] as AppTimelineItem.Entry).position)
        if (earlyBatchBytes > 0L && lateBatchBytes > 0L) {
            // PersistentList structural sharing grows only logarithmically, never quadratically.
            assertTrue(
                lateBatchBytes <= earlyBatchBytes * 1.35,
                "Expected bounded per-50-page allocation, got early=$earlyBatchBytes late=$lateBatchBytes",
            )
        }
    }

    @Test
    fun givenKolkataMidnightObservation_whenWeekAndAllChartBuilt_thenBarReportsCrossDateSpan() {
        val zone = ZoneId.of("Asia/Kolkata")
        val eventUtc = ZonedDateTime.of(2026, 12, 14, 18, 45, 0, 0, ZoneId.of("UTC")).toEpochSecond()
        val bucketStart = eventUtc - Math.floorMod(eventUtc, 3_600L) // 18:00 UTC = Dec 14 23:30 IST .. Dec 15 00:30 IST
        val since = bucketStart - 3_600L * 24 * 6
        val until = bucketStart + 3_600L

        for (range in listOf(TimeRange.WEEK, TimeRange.ALL)) {
            val chart = buildActivityChart(
                range = range,
                since = since,
                until = until,
                buckets = listOf(TimelineActivityBucket(bucketStart, allowed = 4L, denied = 0L)),
                zone = zone,
            )
            assertNotNull(chart)
            val active = chart.bars.single { it.total > 0L }
            assertTrue(eventUtc in active.window.since until active.window.until)
            // The bar ends at Dec 15 00:30 IST, so its inclusive end date must reflect Dec 15, not solely Dec 14.
            assertTrue(active.dayEndInclusive > active.dayStart)
        }
    }

    private fun entry(
        id: String,
        ts: Long,
        category: Category = Category.SERVICE,
        topic: String? = "clipboard",
        modes: Int = 512,
        folder: String? = null,
        samplePath: String? = null,
    ) = AppTimelineEntry(
        id = id,
        granularity = TimelineGranularity.BURST,
        hourStart = null,
        firstSeen = ts,
        lastSeen = ts,
        category = category,
        topic = topic,
        paths = 1L,
        filesRead = 0L,
        allowed = 1L,
        denied = 0L,
        modes = modes,
        items = null,
        folder = folder,
        samplePath = samplePath,
    )

    @Test
    fun givenMultiFolderStorageEntry_whenResolvingFileLocation_thenOpensRoot() {
        val multiFolder = AppTimelineEntry(
            id = "b:1",
            granularity = TimelineGranularity.BURST,
            hourStart = null,
            firstSeen = 100L,
            lastSeen = 280L,
            category = Category.STORAGE,
            topic = null,
            paths = 4L,
            filesRead = 4L,
            allowed = 4L,
            denied = 0L,
            modes = 1,
            items = null,
            folder = "DCIM",
            folders = listOf("DCIM", "Pictures"),
            folderCount = 2,
            samplePath = "/storage/emulated/0/DCIM/a.jpg",
        )
        assertEquals(null, entryFileLocation(multiFolder))
        assertEquals(3, entryBurstDurationMinutes(multiFolder))

        val singleFolder = multiFolder.copy(folders = listOf("DCIM"), folderCount = 1, lastSeen = 150L)
        assertEquals("/storage/emulated/0/DCIM", entryFileLocation(singleFolder))
        assertEquals(null, entryBurstDurationMinutes(singleFolder))
    }
}
