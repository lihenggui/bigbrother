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

package li.mercury.bigbrother.core.data.bbd

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.root.CommandResult
import li.mercury.bigbrother.core.data.root.ModulePaths.BBD
import li.mercury.bigbrother.core.data.root.ModulePaths.LOCATE
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.Occasions
import li.mercury.bigbrother.core.model.RecordingPause
import li.mercury.bigbrother.core.model.ScreenSessionKind
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.model.TimelineGranularity
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BbdAccessTest {
    @Test
    fun givenFiles_whenRead_thenRunsAndDecodesOnIoDispatcher() = runTest {
        val shell = TestBbdRootShell(bbdFixture("files"))
        val source = RootShellBbdDataSource(shell, StandardTestDispatcher(testScheduler))
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            source.getAccesses(10234, setOf(Category.STORAGE, Category.PROVIDER), "/proc/it's", TimeRange.HOUR, limit = 100, offset = 5)
        }

        // The shell fake can answer immediately, so the dispatch comes from the data source.
        assertFalse(read.isCompleted)
        assertEquals(emptyList(), shell.lines)
        val access = read.await().single()
        assertEquals("/storage/emulated/0/Download/file.txt", access.path)
        assertEquals(Occasions(days = 5, hours = 1), access.allowedOn)
        assertEquals(Occasions.NONE, access.deniedOn)
        assertTrue(access.withheld)
        assertEquals(1L, access.lastObtained)
        assertEquals(2L, access.lastWithheld)
        assertContains(shell.lines.single(), "bbd files --uid 10234 --limit 100 --offset 5 --cat storage --cat provider --topic='/proc/it'\\''s' --hours 1;")
        assertEquals("bbd files", shell.labels.single())
    }

    @Test
    fun givenApps_whenRead_thenDecodesCountsAndOptionalFields() = runTest {
        val shell = TestBbdRootShell(bbdFixture("apps"))

        val app = RootShellBbdDataSource(shell, Dispatchers.Unconfined).getApps(TimeRange.ALL).single()

        assertEquals("com.example.notes", app.packageName)
        assertEquals(3, app.counts[Category.STORAGE])
        assertEquals(2, app.filesRead)
        assertEquals(listOf("Download"), app.folders)
        assertEquals(listOf("camera", "contacts", "device_serial"), app.topics)
        assertEquals(listOf("camera"), app.obtained)
        assertEquals(listOf("contacts"), app.withheld)
        assertEquals(4, app.filesWithheld)
        assertEquals(1, app.collectionsRead)
        assertEquals(2, app.collectionsWithheld)
        assertEquals(1, app.filesFound)
        assertContains(shell.lines.single(), "bbd apps;")
    }

    @Test
    fun givenAppsFromAnOlderModule_whenRead_thenCountsEverythingAskedForAsObtained() = runTest {
        val shell = TestBbdRootShell("""[{"uid":10234,"pkg":"com.example.notes","last_ts":1,"files_read":0,"topics":["camera"]}]""")

        val app = RootShellBbdDataSource(shell, Dispatchers.Unconfined).getApps(TimeRange.ALL).single()

        assertEquals(listOf("camera"), app.obtained)
        assertEquals(emptyList(), app.withheld)
        assertEquals(0, app.filesFound)
    }

    @Test
    fun givenMalformedApps_whenRead_thenReportsBadResponse() = runTest {
        val source = RootShellBbdDataSource(TestBbdRootShell(bbdFixture("apps-malformed")), Dispatchers.Unconfined)

        assertFailsWith<RecordsException.BadResponse> { source.getApps(TimeRange.ALL) }
    }

    @Test
    fun givenPathQuery_whenSearched_thenQuotesTextAndPassesFiltersAndRange() = runTest {
        val shell = TestBbdRootShell(bbdFixture("files"))
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        val match = source.searchPaths("-it's a file", listOf(Category.STORAGE, Category.PROVIDER), listOf(1, 10234), TimeRange.DAY, 20).single()

        assertEquals(10234, match.uid)
        assertEquals("com.example.notes", match.packageName)
        assertContains(shell.lines.single(), """files --contains='-it'\''s a file' --cat storage --cat provider --uid 1 --uid 10234 --limit 20 --hours 24;""")
        assertEquals("bbd files", shell.labels.single())
    }

    @Test
    fun givenHistorySource_whenLoadingPeriods_thenPassesTheFilterToTheDaemon() = runTest {
        for (isolated in listOf(false, true)) {
            val shell = TestBbdRootShell(bbdFixture("history"))
            val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)
            source.getHistory(10234, listOf("/proc/cpuinfo"), TimeRange.DAY, isolated)
            assertContains(shell.lines.single(), " --isolated $isolated --hours 24")
        }
    }

    @Test
    fun givenNoUids_whenSearchingPaths_thenSkipsDaemonCall() = runTest {
        val shell = TestBbdRootShell("")
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        assertEquals(emptyList(), source.searchPaths("file", emptyList(), emptyList(), TimeRange.ALL, 20))
        assertEquals(emptyList(), shell.lines)
    }

    @Test
    fun givenHistoryAndQuotedPath_whenRead_thenKeepsExplicitAndImplicitSubjects() = runTest {
        val shell = TestBbdRootShell(bbdFixture("history"))
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        val periods = source.getHistory(10234, listOf("/sdcard/it's here.txt"), TimeRange.DAY)

        assertEquals(listOf(null, "/sdcard/specified.txt"), periods.map { it.subject })
        assertEquals(listOf("/sdcard/it's here.txt", "/sdcard/specified.txt"), periods.map { it.asExternalModel("/sdcard/it's here.txt").subject })
        assertContains(shell.lines.single(), """history --uid 10234 --path='/sdcard/it'\''s here.txt' --hours 24;""")
    }

    @Test
    fun givenSensorSessions_whenRead_thenPreservesOpenEndAndUnreportedRate() = runTest {
        val shell = TestBbdRootShell(bbdFixture("sensors"))
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        val sessions = source.getSensorSessions(10234, TimeRange.WEEK)

        assertEquals(BbdSensorSession("android.sensor.accelerometer", true, 1_000_000, 1000.0, 10, null), sessions.first())
        assertEquals(BbdSensorSession("android.sensor.light", false, null, null, 5, 9), sessions.last())
        assertContains(shell.lines.single(), "sensors --uid 10234 --hours 168;")
    }

    @Test
    fun givenScreenSessions_whenRead_thenKeepsKnownKindsAndOpenEnds() = runTest {
        val shell = TestBbdRootShell(bbdFixture("screen"))
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        val sessions = source.getScreenSessions(10234, TimeRange.WEEK)

        assertEquals(
            listOf(
                BbdScreenSession(ScreenSessionKind.CAPTURE, 30, null),
                BbdScreenSession(ScreenSessionKind.GRANT, 20, null),
                BbdScreenSession(ScreenSessionKind.READING, 10, 12),
                BbdScreenSession(ScreenSessionKind.DISPLAY, 5, 9),
            ),
            sessions,
        )
        assertContains(shell.lines.single(), "screen --uid 10234 --hours 168;")
    }

    @Test
    fun givenClipboardProbes_whenRead_thenDecodesCountsAndTimestamp() = runTest {
        val shell = TestBbdRootShell("""{"has_clip":5,"has_text":2,"description":3,"last_ts":1700000000}""")
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        val probes = source.getClipboardProbes(10234, TimeRange.DAY)

        assertEquals(BbdClipboardProbes(hasClip = 5, hasText = 2, description = 3, lastSeen = 1_700_000_000), probes)
        assertContains(shell.lines.single(), "clipboard-probes --uid 10234 --hours 24;")
    }

    @Test
    fun givenPagedTimeline_whenRead_thenPreservesCursorAndSubjects() = runTest {
        val shell = TestBbdRootShell(bbdFixture("timeline"))
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        val page = source.getTimeline(TimeRange.DAY, before = 7200, limit = 40)

        assertEquals(3600L, page.nextBefore)
        assertEquals(listOf(BbdSubjectCount("example", 1L, 0L)), page.entries.single().subjects)
        assertTrue(page.entries.single().withheld)
        assertContains(shell.lines.single(), "timeline --limit 40 --before 7200 --hours 24;")
    }

    @Test
    fun givenAppTimelineFixture_whenRead_thenDecodesEntriesIdsAndConsistentActivity() = runTest {
        val shell = TestBbdRootShell(bbdFixture("app-timeline"))
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        val page = source.getAppTimeline(10234, TimeRange.DAY, cursor = null, limit = 100, includeActivity = true)

        assertEquals(0L, page.since)
        assertEquals(7250L, page.until)
        assertEquals("v1:10234:0:7250:0:h", page.nextCursor)
        assertFalse(page.staleCursor)
        assertEquals(3, page.entries.size)
        assertEquals(3, page.entries.map { it.id }.toSet().size)
        assertEquals(TimelineGranularity.BURST, page.entries[0].granularity)
        assertNull(page.entries[0].hourStart)
        assertNull(page.entries[0].items)
        assertEquals("DCIM", page.entries[0].folder)
        assertEquals(listOf("DCIM"), page.entries[0].folders)
        assertEquals(1, page.entries[0].folderCount)
        assertEquals(
            listOf(
                BbdSubjectCount("/storage/emulated/0/DCIM/a.jpg", 1L, 0L),
                BbdSubjectCount("/storage/emulated/0/DCIM/b.jpg", 1L, 0L),
            ),
            page.entries[0].subjects,
        )
        assertEquals(TimelineGranularity.HOUR, page.entries[1].granularity)
        assertEquals(3600L, page.entries[1].hourStart)
        assertEquals(true, page.entries[1].asExternalModel().fromIsolated)
        assertEquals(listOf(BbdSubjectCount("binder:android.content.IClipboard/getPrimaryClip", 2L, 0L)), page.entries[1].subjects)
        assertEquals(42L, page.entries[2].items)
        assertEquals(
            listOf(
                BbdTimelineActivityBucket(0L, 1L, 0L),
                BbdTimelineActivityBucket(3600L, 3L, 0L),
                BbdTimelineActivityBucket(7200L, 2L, 0L),
            ),
            page.activity,
        )
        assertContains(shell.lines.single(), "app-timeline --uid 10234 --limit 100 --hours 24 --activity;")
    }

    @Test
    fun givenUnknownCategoryOverflowIdsLargeCountersAndTruncation_whenRead_thenPreservesAll() = runTest {
        val overInt = Int.MAX_VALUE.toLong() + 1L
        val subjectsJson = (0 until 64).joinToString(",") { i ->
            """{"path":"binder:android.gui.SensorEventConnection/enableDisable@sensor_$i","ok":${if (i == 0) overInt else 1L},"fail":0}"""
        }
        val parentOk = overInt + 64L
        val payload = """
            {
              "since": 3600,
              "until": 7200,
              "entries": [
                {"id":"b:1:3620:3620:01","granularity":"burst","first_ts":3620,"last_ts":3620,"cat":"future_cat","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1},
                {"id":"b:1:3615:3615:aa","granularity":"burst","first_ts":3615,"last_ts":3615,"cat":"service","topic":"sensors","paths":65,"files_read":0,"ok":$parentOk,"fail":0,"modes":512,"subjects":[$subjectsJson],"subjects_truncated":true},
                {"id":"k:1:10:512","granularity":"hour","hour_ts":3600,"first_ts":3610,"last_ts":3610,"cat":"service","topic":"clipboard","paths":1,"files_read":0,"ok":$overInt,"fail":0,"modes":512,"subjects":[{"path":"binder:android.content.IClipboard/getPrimaryClip","ok":$overInt,"fail":0}]},
                {"id":"k:1:11:512","granularity":"hour","hour_ts":3600,"first_ts":3610,"last_ts":3610,"cat":"service","topic":"clipboard","paths":1,"files_read":0,"ok":1,"fail":0,"modes":512,"subjects":[{"path":"binder:android.content.IClipboard/setPrimaryClip","ok":1,"fail":0}]}
              ]
            }
        """.trimIndent() + "\n"
        val source = RootShellBbdDataSource(TestBbdRootShell(payload), Dispatchers.Unconfined)

        val page = source.getAppTimeline(10234, TimeRange.DAY, cursor = null, limit = 10, includeActivity = false)

        assertEquals(3, page.entries.size)
        assertEquals(true, page.entries[0].subjectsTruncated)
        assertEquals(64, page.entries[0].subjects.size)
        assertEquals(overInt, page.entries[0].subjects.first().allowed)
        assertEquals("k:1:10:512", page.entries[1].id)
        assertEquals("k:1:11:512", page.entries[2].id)
        assertFalse(page.entries[1].subjectsTruncated)
        assertEquals(overInt, page.entries[1].allowed)
        assertEquals(overInt, page.entries[1].subjects.single().allowed)
    }

    @Test
    fun givenAllUnknownCategoryPageWithNextCursor_whenRead_thenAllowsForwardCompatibleContinuation() = runTest {
        val payload = """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"future_cat","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1}],"next_cursor":"v1:10234:0:7250:0:h"}"""
        val source = RootShellBbdDataSource(TestBbdRootShell(payload), Dispatchers.Unconfined)

        val page = source.getAppTimeline(10234, TimeRange.DAY, cursor = null, limit = 10, includeActivity = false)

        assertEquals(emptyList(), page.entries)
        assertEquals("v1:10234:0:7250:0:h", page.nextCursor)
    }

    @Test
    fun givenAppTimelineCursor_whenContinuing_thenQuotesCursorAndOmitsHours() = runTest {
        val shell = TestBbdRootShell("""{"since":0,"until":7250,"entries":[],"stale_cursor":true}""")
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        val page = source.getAppTimeline(10234, TimeRange.DAY, cursor = "v1:10234:0:7250:1:o:2:abcd", limit = 50, includeActivity = false)

        assertEquals(true, page.staleCursor)
        assertNull(page.nextCursor)
        assertContains(shell.lines.single(), "app-timeline --uid 10234 --limit 50 --cursor='v1:10234:0:7250:1:o:2:abcd';")
    }

    @Test
    fun givenNonStrictJsonSyntaxInAppTimeline_whenRead_thenReportsBadResponse() = runTest {
        val badSyntax = listOf(
            """{since:0,until:7250,entries:[]}""",
            """{'since':0,'until':7250,'entries':[]}""",
            """{"since":0,"until":7250,"entries":[]} /* comment */""",
            "{\"since\":0,\"until\":7250,\"entries\":[]}\u0000trailing",
            """{"since":0,"until":7250,"entries":[]} trailing""",
            """{"since":"not_a_number","until":7250,"entries":[]}""",
            """{"since":0,"until":7250.5,"entries":[]}""",
            """{"since":0,"until":7250,"entries":[{"id":"b:\q","granularity":"burst","first_ts":10,"last_ts":10,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1}]}""",
            """{"since":0,"until":7250,"entries":[{"id":"b:\uZZZZ","granularity":"burst","first_ts":10,"last_ts":10,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1}]}""",
        )
        for (payload in badSyntax) {
            val source = RootShellBbdDataSource(TestBbdRootShell(payload), Dispatchers.Unconfined)
            assertFailsWith<RecordsException.BadResponse>(message = "Expected BadResponse for: ${payload.replace("\u0000", "\\0").replace("\n", "\\n")}") {
                source.getAppTimeline(10234, TimeRange.DAY, cursor = null, limit = 10, includeActivity = false)
            }
        }
    }

    @Test
    fun givenInconsistentEntriesOrCursorInAppTimeline_whenRead_thenReportsBadResponse() = runTest {
        val cursor = "v1:10234:0:7250:0:h"
        val badPayloads = listOf(
            // Non-progressing cursor & empty raw entries with continuation.
            """{"since":0,"until":7250,"entries":[],"next_cursor":"$cursor"}""",
            """{"since":0,"until":7250,"entries":[],"next_cursor":"v1:10234:0:7250:1:h"}""",
            // Entry outside [since, until), inconsistent hour_ts, burst with hour_ts.
            """{"since":3600,"until":7200,"entries":[{"id":"b:1","granularity":"burst","first_ts":3500,"last_ts":3500,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1}]}""",
            """{"since":0,"until":7250,"entries":[{"id":"h:1","granularity":"hour","hour_ts":3600,"first_ts":10,"last_ts":10,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1}]}""",
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","hour_ts":0,"first_ts":10,"last_ts":10,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1}]}""",
            // Count inconsistencies: files_read > paths, files_read > ok, paths > ok + fail, modes > u16.
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"storage","paths":1,"files_read":2,"ok":2,"fail":0,"modes":1}]}""",
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"storage","paths":1,"files_read":1,"ok":0,"fail":1,"modes":1}]}""",
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"storage","paths":2,"files_read":0,"ok":1,"fail":0,"modes":1}]}""",
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":65536}]}""",
            // Subject inconsistencies: subject > parent, bogus subjects_truncated.
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"service","topic":"clipboard","paths":1,"files_read":0,"ok":1,"fail":0,"modes":512,"subjects":[{"path":"p","ok":3,"fail":0}]}]}""",
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"service","topic":"clipboard","paths":1,"files_read":0,"ok":1,"fail":0,"modes":512,"subjects":[{"path":"p","ok":1,"fail":0}],"subjects_truncated":true}]}""",
            // Stale cursor with entries or continuation.
            """{"since":0,"until":7250,"entries":[],"next_cursor":"v1:10234:0:7250:1:h","stale_cursor":true}""",
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1}],"stale_cursor":true}""",
            // Duplicate entry ids and reversed entry ordering (tested with limit=10 so limit passes).
            """{"since":0,"until":7250,"entries":[{"id":"dup","granularity":"burst","first_ts":20,"last_ts":20,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1},{"id":"dup","granularity":"burst","first_ts":10,"last_ts":10,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1}]}""",
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1},{"id":"b:2","granularity":"burst","first_ts":20,"last_ts":20,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1}]}""",
        )
        for (payload in badPayloads) {
            val source = RootShellBbdDataSource(TestBbdRootShell(payload), Dispatchers.Unconfined)
            assertFailsWith<RecordsException.BadResponse> {
                source.getAppTimeline(10234, TimeRange.DAY, cursor = cursor, limit = 10, includeActivity = false)
            }
        }
        // Truncated subjects (64 listed for 65 paths, parent ok=65 passes paths<=ok) consuming
        // all 65 observations leaves 0 for the omitted 65th path -> must reject; ok=66 passes.
        val exhaustedSubjects = (0 until 64).joinToString(",") { i -> """{"path":"s_$i","ok":${if (i == 0) 2 else 1},"fail":0}""" }
        val truncatedZeroLeft = """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"service","topic":"sensors","paths":65,"files_read":0,"ok":65,"fail":0,"modes":512,"subjects":[$exhaustedSubjects],"subjects_truncated":true}]}"""
        assertFailsWith<RecordsException.BadResponse> {
            RootShellBbdDataSource(TestBbdRootShell(truncatedZeroLeft), Dispatchers.Unconfined)
                .getAppTimeline(10234, TimeRange.DAY, cursor = null, limit = 10, includeActivity = false)
        }
        val truncatedOneLeft = """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"service","topic":"sensors","paths":65,"files_read":0,"ok":66,"fail":0,"modes":512,"subjects":[$exhaustedSubjects],"subjects_truncated":true}]}"""
        val accepted = RootShellBbdDataSource(TestBbdRootShell(truncatedOneLeft), Dispatchers.Unconfined)
            .getAppTimeline(10234, TimeRange.DAY, cursor = null, limit = 10, includeActivity = false)
        assertEquals(true, accepted.entries.single().subjectsTruncated)
        // Preview-capped subjects (12 listed for 20 paths) and multi-folder storage entries.
        val previewSubjects = (0 until 12).joinToString(",") { i -> """{"path":"/storage/emulated/0/DCIM/f_$i.jpg","ok":1,"fail":0}""" }
        val storagePreview = """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"storage","paths":20,"files_read":15,"ok":20,"fail":0,"modes":1,"folder":"DCIM","folders":["DCIM","Download","Pictures"],"folder_count":4,"subjects":[$previewSubjects],"subjects_truncated":true}]}"""
        val previewEntry = RootShellBbdDataSource(TestBbdRootShell(storagePreview), Dispatchers.Unconfined)
            .getAppTimeline(10234, TimeRange.DAY, cursor = null, limit = 10, includeActivity = false)
            .entries.single()
        assertEquals(listOf("DCIM", "Download", "Pictures"), previewEntry.folders)
        assertEquals(4, previewEntry.folderCount)
        assertEquals(12, previewEntry.subjects.size)
        assertEquals(true, previewEntry.subjectsTruncated)
        // Invalid folder metadata: non-storage folders, folder_count < folders.size, empty folder name.
        val badFolderPayloads = listOf(
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"service","topic":"clipboard","paths":1,"files_read":0,"ok":1,"fail":0,"modes":512,"folders":["DCIM"],"folder_count":1}]}""",
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"storage","paths":2,"files_read":0,"ok":2,"fail":0,"modes":1,"folders":["DCIM","Download"],"folder_count":1}]}""",
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1,"folders":[""],"folder_count":1}]}""",
        )
        for (payload in badFolderPayloads) {
            assertFailsWith<RecordsException.BadResponse> {
                RootShellBbdDataSource(TestBbdRootShell(payload), Dispatchers.Unconfined)
                    .getAppTimeline(10234, TimeRange.DAY, cursor = null, limit = 10, includeActivity = false)
            }
        }
        // Entries exceeding requested limit (2 > 1).
        val overLimit = """{"since":0,"until":7250,"entries":[{"id":"b:2","granularity":"burst","first_ts":20,"last_ts":20,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1},{"id":"b:1","granularity":"burst","first_ts":10,"last_ts":10,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1}]}"""
        assertFailsWith<RecordsException.BadResponse> {
            RootShellBbdDataSource(TestBbdRootShell(overLimit), Dispatchers.Unconfined)
                .getAppTimeline(10234, TimeRange.DAY, cursor = null, limit = 1, includeActivity = false)
        }
    }

    @Test
    fun givenInvalidOrReconciliationFailingActivityInAppTimeline_whenRead_thenReportsBadResponse() = runTest {
        val badActivityPayloads = listOf(
            """{"since":0,"until":7250,"entries":[]}""",
            """{"since":0,"until":7250,"entries":[],"activity":[{"hour_ts":3600,"ok":1,"fail":0},{"hour_ts":3600,"ok":2,"fail":0}]}""",
            """{"since":3600,"until":7200,"entries":[],"activity":[{"hour_ts":0,"ok":1,"fail":0}]}""",
            """{"since":0,"until":7250,"entries":[],"activity":[{"hour_ts":123,"ok":1,"fail":0}]}""",
            // Nonempty entries with empty activity array.
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":3610,"last_ts":3610,"cat":"storage","paths":1,"files_read":0,"ok":1,"fail":0,"modes":1}],"activity":[]}""",
            // Activity total smaller than the corresponding page total.
            """{"since":0,"until":7250,"entries":[{"id":"b:1","granularity":"burst","first_ts":3610,"last_ts":3610,"cat":"storage","paths":1,"files_read":0,"ok":3,"fail":0,"modes":1}],"activity":[{"hour_ts":3600,"ok":2,"fail":0}]}""",
        )
        for (payload in badActivityPayloads) {
            val source = RootShellBbdDataSource(TestBbdRootShell(payload), Dispatchers.Unconfined)
            assertFailsWith<RecordsException.BadResponse> {
                source.getAppTimeline(10234, TimeRange.DAY, cursor = null, limit = 10, includeActivity = true)
            }
        }
    }

    @Test
    fun givenAppTimelineWindow_whenRead_thenPassesSinceAndUntilAndValidatesBounds() = runTest {
        val shell = TestBbdRootShell("""{"since":3600,"until":7200,"entries":[]}""")
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        val page = source.getAppTimeline(
            uid = 10234,
            range = TimeRange.DAY,
            cursor = null,
            limit = 50,
            includeActivity = false,
            window = TimeWindow(3_600, 7_200),
        )

        assertEquals(3_600L, page.since)
        assertEquals(7_200L, page.until)
        assertContains(shell.lines.single(), "bbd app-timeline --uid 10234 --limit 50 --since 3600 --until 7200;")

        val mismatched = RootShellBbdDataSource(
            TestBbdRootShell("""{"since":3600,"until":10800,"entries":[]}"""),
            Dispatchers.Unconfined,
        )
        assertFailsWith<RecordsException.BadResponse> {
            mismatched.getAppTimeline(10234, TimeRange.DAY, cursor = null, limit = 50, includeActivity = false, window = TimeWindow(3_600, 7_200))
        }

        val staleFirstPage = RootShellBbdDataSource(
            TestBbdRootShell("""{"since":3600,"until":7200,"entries":[],"stale_cursor":true}"""),
            Dispatchers.Unconfined,
        )
        assertFailsWith<RecordsException.BadResponse> {
            staleFirstPage.getAppTimeline(10234, TimeRange.DAY, cursor = null, limit = 50, includeActivity = false)
        }
    }

    @Test
    fun givenRecorderCoverage_whenStatsRead_thenOnlyUnsupportedKindsAreShown() = runTest {
        val shell = TestBbdRootShell(bbdFixture("stats"))
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        val status = source.getRecorderStatus().asExternalModel()

        assertEquals(true, status.recording)
        assertEquals(listOf("binder", "sensors"), status.unavailable)
        assertNull(status.pause)
        assertContains(shell.lines.single(), "bbd stats --status-only;")
    }

    @Test
    fun givenOlderDaemonStatsWithoutPauseFields_whenStatsRead_thenPauseIsNull() = runTest {
        val shell = TestBbdRootShell("""{"daemon_running":true,"meta":{}}""")
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        val status = source.getRecorderStatus().asExternalModel()

        assertEquals(true, status.recording)
        assertNull(status.pause)
    }

    @Test
    fun givenPauseReasonInStats_whenStatsRead_thenMapsEachReason() = runTest {
        val low = RootShellBbdDataSource(
            TestBbdRootShell(
                """{"rows":1,"apps":1,"meta":{"storage_paused":1},"daemon_running":true,"recording_pause":"low_storage"}""",
            ),
            Dispatchers.Unconfined,
        ).getRecorderStatus().asExternalModel()
        val busy = RootShellBbdDataSource(
            TestBbdRootShell(
                """{"rows":1,"apps":1,"meta":{"storage_paused":2},"daemon_running":true,"recording_pause":"storage_busy"}""",
            ),
            Dispatchers.Unconfined,
        ).getRecorderStatus().asExternalModel()

        assertEquals(RecordingPause.LOW_STORAGE, low.pause)
        assertEquals(RecordingPause.STORAGE_BUSY, busy.pause)
    }

    @Test
    fun givenDropCounters_whenGatheringDiagnostics_thenPreservesTheBreakdown() = runTest {
        val stats = bbdFixture("stats")
        val source = RootShellBbdDataSource(TestBbdRootShell(stats), Dispatchers.Unconfined)

        assertEquals(stats, source.getDiagnostics().stats)
        assertContains(stats, "events_dropped_kernel")
        assertContains(stats, "events_dropped_buffer")
        assertContains(stats, "events_dropped_storage")
    }

    @Test
    fun givenStatsCommandFailed_whenGatheringDiagnostics_thenKeepsRawOutput() = runTest {
        val shell = TestBbdRootShell { label ->
            when (label) {
                "daemon log" -> throw RecordsException.NoRoot()
                "module state" -> CommandResult(isSuccess = false, code = 1, output = "supervisor.pid:  \\0  \\0", error = "")
                else -> CommandResult(isSuccess = false, code = 1, output = "cannot read stats", error = "")
            }
        }

        val diagnostics = RootShellBbdDataSource(shell, Dispatchers.Unconfined).getDiagnostics()

        assertNull(diagnostics.log)
        assertEquals("cannot read stats", diagnostics.stats)
        assertEquals("supervisor.pid:  \\0  \\0", diagnostics.state)
        assertEquals(listOf("daemon log", "bbd stats", "module state"), shell.labels)
        assertEquals(listOf("tail -n 5000 /data/adb/big_brother/bbd.log 2>&1", "$LOCATE; $BBD stats 2>&1"), shell.lines.take(2))
    }
}
