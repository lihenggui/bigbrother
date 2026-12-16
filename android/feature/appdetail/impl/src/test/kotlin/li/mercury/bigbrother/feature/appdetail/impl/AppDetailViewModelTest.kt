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

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.model.AppIconSource
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.AppTimelinePage
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.InstalledApp
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.model.TimelineActivityBucket
import li.mercury.bigbrother.core.model.TimelineGranularity
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.repository.TestAccessRepository
import li.mercury.bigbrother.core.testing.repository.TestAppInfoRepository
import li.mercury.bigbrother.core.testing.repository.TestFileAccessRepository
import li.mercury.bigbrother.core.testing.repository.TestInstalledAppRepository
import li.mercury.bigbrother.core.testing.repository.TestSandboxRepository
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AppDetailViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val info = AppInfo(
        label = "Notes",
        iconSource = AppIconSource(PACKAGE, APP_UID, lastUpdateTime = 0),
        isSystem = false,
    )
    private val installed = TestInstalledAppRepository(apps = listOf(InstalledApp(PACKAGE, APP_UID, info)))
    private val sandbox = TestSandboxRepository()
    private val access = TestAccessRepository()

    @Test
    fun givenUnisolatedApp_whenConfirmed_thenIsolatesAndOpensItsSettings() = runTest {
        val model = viewModel()
        model.requestJail()
        runCurrent()
        assertEquals(JailAction.Confirm, model.uiState.value.jailAction)
        assertTrue(sandbox.isolated.isEmpty())

        model.dismissJailAction()
        model.confirmIsolation()
        assertTrue(sandbox.isolated.isEmpty())

        model.requestJail()
        model.confirmIsolation()
        model.confirmIsolation()
        runCurrent()

        assertEquals(listOf(PACKAGE), sandbox.isolated)
        assertEquals(listOf(PACKAGE), installed.uidLookups)
        assertEquals(0, installed.installedListReads)
        assertEquals(JailAction.Open(PACKAGE), model.uiState.value.jailAction)
    }

    @Test
    fun givenAppAlreadyIsolated_whenOpened_thenGoesStraightToItsSettings() = runTest {
        val entry = SandboxedApp(APP_UID, PACKAGE, true, 0, emptyMap(), emptyMap())
        val repository = TestSandboxRepository(apps = listOf(entry))
        val model = viewModel(repository)

        model.requestJail()
        runCurrent()

        assertTrue(repository.isolated.isEmpty())
        assertEquals(JailAction.Open(PACKAGE), model.uiState.value.jailAction)
    }

    @Test
    fun givenPackageChangedSinceRecording_whenConfirmed_thenLeavesItAlone() = runTest {
        val model = viewModel()
        model.requestJail()
        installed.apps = listOf(InstalledApp(PACKAGE, APP_UID + 1, info))

        model.confirmIsolation()
        runCurrent()

        assertTrue(sandbox.isolated.isEmpty())
        assertFalse(model.uiState.value.canOpenJail)
        assertEquals(JailAction.Failed(LoadFailure.Operation.APP_MISSING), model.uiState.value.jailAction)
    }

    @Test
    fun givenIsolationFails_whenConfirmed_thenReportsFailureWithoutOpeningSettings() = runTest {
        sandbox.failsToIsolate = mapOf(PACKAGE to RecordsException.NoRoot())
        val model = viewModel()
        model.requestJail()

        model.confirmIsolation()
        runCurrent()

        assertEquals(JailAction.Failed(LoadFailure.NoRoot), model.uiState.value.jailAction)
    }

    @Test
    fun givenLoadedApp_whenRetried_thenBypassesTheRecordCache() = runTest {
        val model = viewModel(initialMode = AppDetailMode.CATEGORIES)
        assertEquals(listOf(false), access.accessRefreshes)

        model.retry()
        runCurrent()

        assertEquals(listOf(false, true), access.accessRefreshes)
    }

    @Test
    fun givenWeekStillLoading_whenDayChosenAgain_thenShowsDayAndNoWeekRecords() = runTest {
        val week = CompletableDeferred<Unit>()
        access.beforeAccesses = { if (it == TimeRange.WEEK) week.await() }
        val model = viewModel(initialMode = AppDetailMode.CATEGORIES)

        model.setRange(TimeRange.WEEK)
        runCurrent()
        // The Day records stay in memory but are not offered as the Week's.
        assertTrue(model.uiState.value.loadingRecords)

        model.setRange(TimeRange.DAY)
        runCurrent()

        assertEquals(listOf(TimeRange.DAY, TimeRange.WEEK, TimeRange.DAY), access.accessRanges)
        assertEquals(TimeRange.DAY, model.uiState.value.recordsRange)
        assertFalse(model.uiState.value.loadingRecords)
    }

    @Test
    fun givenWeekFailed_whenShown_thenKeepsTheRangeToChooseAnother() = runTest {
        val model = viewModel(initialMode = AppDetailMode.CATEGORIES)
        access.failure = RecordsException.NoRoot()

        model.setRange(TimeRange.WEEK)
        runCurrent()

        assertEquals(TimeRange.WEEK, model.uiState.value.recordsRange)
        assertEquals(LoadFailure.NoRoot, model.uiState.value.failure)
        access.failure = null
        model.setRange(TimeRange.DAY)
        runCurrent()
        assertEquals(null, model.uiState.value.failure)
        assertEquals(TimeRange.DAY, model.uiState.value.recordsRange)
    }

    @Test
    fun givenWiderRangeNamesAnotherPackage_whenChosen_thenKeepsTheOpenedApp() = runTest {
        access.apps = listOf(AppSummary(APP_UID, "com.example.older", counts = emptyMap(), lastSeen = 0))
        val model = viewModel(initialMode = AppDetailMode.CATEGORIES)

        model.setRange(TimeRange.ALL)
        runCurrent()

        assertEquals(PACKAGE, model.uiState.value.app.packageName)
        assertTrue(model.uiState.value.canOpenJail)
    }

    @Test
    fun givenPageOpenedForDay_whenRangeChosen_thenReloadsThatRangeWithoutBypassingCaches() = runTest {
        val model = viewModel(initialMode = AppDetailMode.CATEGORIES)

        model.setRange(TimeRange.WEEK)
        model.setRange(TimeRange.WEEK)
        runCurrent()

        assertEquals(TimeRange.WEEK, model.uiState.value.range)
        assertEquals(listOf(TimeRange.DAY, TimeRange.WEEK), access.accessRanges)
        assertEquals(listOf(false, false), access.accessRefreshes)
    }

    @Test
    fun givenRangeChosen_whenRecreatedFromSavedState_thenKeepsThatRange() = runTest {
        val saved = SavedStateHandle()
        val first = viewModel(savedStateHandle = saved, initialMode = AppDetailMode.CATEGORIES)
        first.setRange(TimeRange.ALL)

        val restored = viewModel(
            savedStateHandle = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) }),
            initialMode = AppDetailMode.CATEGORIES,
        )

        assertEquals(TimeRange.ALL, restored.uiState.value.range)
        assertEquals(TimeRange.ALL, access.accessRanges.last())
    }

    @Test
    fun givenRangeChosen_whenRetried_thenReloadsChosenRange() = runTest {
        val model = viewModel(initialMode = AppDetailMode.CATEGORIES)
        model.setRange(TimeRange.HOUR)
        runCurrent()

        model.retry()
        runCurrent()

        assertEquals(listOf(TimeRange.DAY, TimeRange.HOUR, TimeRange.HOUR), access.accessRanges)
        assertEquals(listOf(false, false, true), access.accessRefreshes)
    }

    @Test
    fun givenAppNotInJail_whenLoaded_thenSaysNotIsolated() = runTest {
        val model = viewModel()

        assertEquals(Isolation.NotIsolated, model.uiState.value.isolation)
    }

    @Test
    fun givenAppInJail_whenLoaded_thenSaysIsolatedWithWhatApplies() = runTest {
        val items = mapOf(SandboxItem.NETWORK to SandboxMode.ON)
        val repository = TestSandboxRepository(apps = listOf(SandboxedApp(APP_UID, PACKAGE, true, 0, items, emptyMap())))

        val model = viewModel(repository)

        val isolation = assertIs<Isolation.Isolated>(model.uiState.value.isolation)
        assertEquals(PACKAGE, isolation.app.packageName)
        assertEquals(SandboxMode.ON, isolation.app.items[SandboxItem.NETWORK])
    }

    @Test
    fun givenJailListUnreadable_whenLoaded_thenIsolationStaysUnknownAndRecordsShow() = runTest {
        sandbox.refreshFailure = RecordsException.NoRoot()

        val model = viewModel(initialMode = AppDetailMode.CATEGORIES)

        assertNull(model.uiState.value.isolation)
        assertNull(model.uiState.value.failure)
        assertNotNull(model.uiState.value.records)
        assertFalse(model.uiState.value.loadingRecords)
    }

    @Test
    fun givenJailListStillReading_whenRangeChosen_thenRecordsShowAndTheReadIsNotRepeated() = runTest {
        val jail = CompletableDeferred<Unit>()
        sandbox.beforeRefresh = { jail.await() }
        val model = viewModel(initialMode = AppDetailMode.CATEGORIES)
        assertNotNull(model.uiState.value.records)

        model.setRange(TimeRange.WEEK)
        runCurrent()
        assertEquals(TimeRange.WEEK, model.uiState.value.recordsRange)
        jail.complete(Unit)
        runCurrent()

        assertEquals(1, sandbox.refreshCalls)
        assertEquals(Isolation.NotIsolated, model.uiState.value.isolation)
    }

    @Test
    fun givenJailListUnreadable_whenReadLaterElsewhere_thenSaysWhatItHolds() = runTest {
        sandbox.refreshFailure = RecordsException.NoRoot()
        val model = viewModel()

        sandbox.refreshFailure = null
        sandbox.refresh()
        runCurrent()

        assertEquals(Isolation.NotIsolated, model.uiState.value.isolation)
    }

    @Test
    fun givenAppOfAnotherUserInJail_whenLoaded_thenSaysIsolatedThoughItCannotBeIsolatedHere() = runTest {
        val otherUid = 10 * 100_000 + APP_UID
        val repository = TestSandboxRepository(apps = listOf(SandboxedApp(otherUid, PACKAGE, true, 0, emptyMap(), emptyMap())))

        val model = viewModel(repository, uid = otherUid)

        assertIs<Isolation.Isolated>(model.uiState.value.isolation)
        assertFalse(model.uiState.value.canOpenJail)
        assertEquals(10, model.uiState.value.otherUser)
    }

    @Test
    fun givenNotIsolated_whenIsolatedFromPage_thenSaysIsolated() = runTest {
        val model = viewModel()

        model.requestJail()
        model.confirmIsolation()
        runCurrent()

        assertIs<Isolation.Isolated>(model.uiState.value.isolation)
    }

    @Test
    fun givenLoadedPage_whenRangeChosen_thenJailListIsNotReadAgain() = runTest {
        val model = viewModel()
        val reads = sandbox.refreshCalls

        model.setRange(TimeRange.WEEK)
        runCurrent()

        assertEquals(reads, sandbox.refreshCalls)
        assertEquals(Isolation.NotIsolated, model.uiState.value.isolation)
    }

    @Test
    fun givenDefaultTimelineMode_whenOpened_thenLoadsTimelineWithActivityAndDefersCategories() = runTest {
        val bucket = TimelineActivityBucket(3_600L, allowed = 2L, denied = 1L)
        access.appTimelinePages = mapOf(
            null to AppTimelinePage(
                since = 0L,
                until = 86_400L,
                entries = listOf(timelineEntry("e1", 3_620L)),
                nextCursor = null,
                activity = listOf(bucket),
            ),
        )

        val model = viewModel()

        assertEquals(AppDetailMode.TIMELINE, model.uiState.value.mode)
        assertEquals(0, access.accessRanges.size)
        assertEquals(1, access.appTimelineRequests.size)
        assertTrue(access.appTimelineRequests.single().includeActivity)
        assertEquals(listOf("e1"), model.uiState.value.timeline.entries?.map { it.id })
        assertEquals(listOf(bucket), model.uiState.value.timeline.activity)

        // Switching to Categories loads accesses once; toggling back reuses both caches.
        model.setMode(AppDetailMode.CATEGORIES)
        runCurrent()
        assertEquals(1, access.accessRanges.size)

        model.setMode(AppDetailMode.TIMELINE)
        runCurrent()
        model.setMode(AppDetailMode.CATEGORIES)
        runCurrent()
        assertEquals(1, access.appTimelineRequests.size)
        assertEquals(1, access.accessRanges.size)
    }

    @Test
    fun givenHourRange_whenTimelineLoaded_thenOmitsActivityChart() = runTest {
        val model = viewModel()

        model.setRange(TimeRange.HOUR)
        runCurrent()

        assertEquals(false, access.appTimelineRequests.last().includeActivity)
        assertNull(model.uiState.value.timeline.activity)
    }

    @Test
    fun givenMoreTimelinePages_whenLoadMoreRequested_thenAppendsDeduplicatedEntries() = runTest {
        access.appTimelinePages = mapOf(
            null to AppTimelinePage(
                since = 0L,
                until = 86_400L,
                entries = listOf(timelineEntry("e1", 7_200L)),
                nextCursor = "cursor-1",
                activity = listOf(TimelineActivityBucket(7_200L, 1L, 0L)),
            ),
            "cursor-1" to AppTimelinePage(
                since = 0L,
                until = 86_400L,
                entries = listOf(timelineEntry("e1", 7_200L), timelineEntry("e2", 3_600L)),
                nextCursor = null,
            ),
        )
        val model = viewModel()

        model.loadMoreTimeline()
        runCurrent()

        assertEquals(listOf("e1", "e2"), model.uiState.value.timeline.entries?.map { it.id })
        assertNull(model.uiState.value.timeline.nextCursor)
        assertEquals(listOf(null, "cursor-1"), access.appTimelineCursors)
    }

    @Test
    fun givenStaleCursorDuringPagination_whenLoadMoreRuns_thenReloadsFreshFirstPage() = runTest {
        var firstPageCalls = 0
        access.appTimelineHandler = { req ->
            when (req.cursor) {
                null -> {
                    firstPageCalls++
                    AppTimelinePage(
                        since = 0L,
                        until = 86_400L,
                        entries = listOf(timelineEntry("fresh-$firstPageCalls", 7_200L)),
                        nextCursor = if (firstPageCalls == 1) "stale-c1" else null,
                        activity = listOf(TimelineActivityBucket(7_200L, firstPageCalls.toLong(), 0L)),
                    )
                }

                "stale-c1" -> AppTimelinePage(
                    since = 0L,
                    until = 86_400L,
                    entries = emptyList(),
                    nextCursor = null,
                    staleCursor = true,
                )

                else -> error("Unexpected cursor ${req.cursor}")
            }
        }
        val model = viewModel()

        model.loadMoreTimeline()
        runCurrent()

        assertEquals(2, firstPageCalls)
        assertEquals(listOf("fresh-2"), model.uiState.value.timeline.entries?.map { it.id })
        assertEquals(2L, model.uiState.value.timeline.activity?.single()?.allowed)
    }

    @Test
    fun givenChartBarSelected_whenFocusedAndCleared_thenQueriesWindowAndRestoresFullListWithoutRequery() = runTest {
        val barWindow = TimeWindow(3_600L, 7_200L)
        val bucket = TimelineActivityBucket(3_600L, allowed = 5L, denied = 1L)
        access.appTimelineHandler = { req ->
            if (req.window == barWindow) {
                AppTimelinePage(
                    since = barWindow.since,
                    until = barWindow.until,
                    entries = listOf(timelineEntry("focused-1", 4_000L)),
                    nextCursor = null,
                )
            } else {
                AppTimelinePage(
                    since = 0L,
                    until = 86_400L,
                    entries = listOf(timelineEntry("full-1", 10_000L), timelineEntry("full-2", 4_000L)),
                    nextCursor = null,
                    activity = listOf(bucket),
                )
            }
        }
        val model = viewModel()

        model.selectTimelineWindow(barWindow)
        runCurrent()

        assertEquals(barWindow, model.uiState.value.timeline.focusedWindow)
        assertEquals(listOf("focused-1"), model.uiState.value.timeline.entries?.map { it.id })
        // Full-range chart stays visible while a single bar is focused.
        assertEquals(listOf(bucket), model.uiState.value.timeline.activity)
        assertEquals(false, access.appTimelineRequests.last().includeActivity)
        assertEquals(2, access.appTimelineRequests.size)

        // Clearing focus restores the cached full list immediately with no extra query.
        model.selectTimelineWindow(null)
        runCurrent()

        assertNull(model.uiState.value.timeline.focusedWindow)
        assertEquals(listOf("full-1", "full-2"), model.uiState.value.timeline.entries?.map { it.id })
        assertEquals(2, access.appTimelineRequests.size)
    }

    @Test
    fun givenModeChosen_whenRecreatedFromSavedState_thenRestoresMode() = runTest {
        val saved = SavedStateHandle()
        viewModel(savedStateHandle = saved).setMode(AppDetailMode.CATEGORIES)

        val restored = viewModel(
            savedStateHandle = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) }),
        )

        assertEquals(AppDetailMode.CATEGORIES, restored.uiState.value.mode)
    }

    @Test
    fun givenDelayedFocusedLoad_whenModeRangeAndRetryChange_thenCancelsOldRequestAndNeverRestoresStaleWindow() = runTest {
        val focusGate = CompletableDeferred<Unit>()
        val staleWindow = TimeWindow(0L, 3_600L)
        access.appTimelineHandler = { req ->
            if (req.window == staleWindow) {
                focusGate.await()
                AppTimelinePage(staleWindow.since, staleWindow.until, listOf(timelineEntry("stale", 100L)), nextCursor = null)
            } else {
                AppTimelinePage(
                    since = 0L,
                    until = 86_400L,
                    entries = listOf(timelineEntry("full", 7_200L)),
                    nextCursor = null,
                    activity = if (req.includeActivity) listOf(TimelineActivityBucket(0L, 1L, 0L)) else null,
                )
            }
        }
        val model = viewModel()

        model.selectTimelineWindow(staleWindow)
        runCurrent()
        model.setMode(AppDetailMode.CATEGORIES)
        runCurrent()
        model.setRange(TimeRange.HOUR)
        runCurrent()
        focusGate.complete(Unit)
        runCurrent()
        model.retry()
        runCurrent()
        model.setMode(AppDetailMode.TIMELINE)
        runCurrent()

        assertNull(model.uiState.value.timeline.focusedWindow)
        assertNull(access.appTimelineRequests.last().window)
        assertEquals(TimeRange.HOUR, access.appTimelineRequests.last().range)
    }

    @Test
    fun givenFailedFocusRetried_whenCleared_thenRestoresFullSnapshotWithoutRequery() = runTest {
        val focusWindow = TimeWindow(3_600L, 7_200L)
        var focusAttempts = 0
        access.appTimelineHandler = { req ->
            if (req.window == focusWindow) {
                focusAttempts++
                if (focusAttempts == 1) throw RecordsException.NoRoot()
                AppTimelinePage(focusWindow.since, focusWindow.until, listOf(timelineEntry("focused", 4_000L)), nextCursor = null)
            } else {
                AppTimelinePage(
                    since = 0L,
                    until = 86_400L,
                    entries = listOf(timelineEntry("full-1", 10_000L), timelineEntry("full-2", 4_000L)),
                    nextCursor = "c-full",
                    activity = listOf(TimelineActivityBucket(3_600L, 2L, 0L)),
                )
            }
        }
        val model = viewModel()

        model.selectTimelineWindow(focusWindow)
        runCurrent()
        assertEquals(LoadFailure.NoRoot, model.uiState.value.timeline.failure)

        model.retry()
        runCurrent()
        assertEquals(listOf("focused"), model.uiState.value.timeline.entries?.map { it.id })

        val callsBeforeClear = access.appTimelineRequests.size
        model.selectTimelineWindow(null)
        runCurrent()
        assertEquals(callsBeforeClear, access.appTimelineRequests.size)
        assertEquals(listOf("full-1", "full-2"), model.uiState.value.timeline.entries?.map { it.id })
        assertEquals("c-full", model.uiState.value.timeline.nextCursor)
    }

    @Test
    fun givenFocusedStaleCursorWhoseReplacementFails_whenRetried_thenPreservesScopeAndReplacesOnce() = runTest {
        val focusWindow = TimeWindow(3_600L, 7_200L)
        val chartBucket = TimelineActivityBucket(3_600L, 5L, 1L)
        var replacementAttempt = 0
        access.appTimelineHandler = { req ->
            when {
                req.window == null -> AppTimelinePage(
                    since = 0L,
                    until = 86_400L,
                    entries = listOf(timelineEntry("full", 8_000L)),
                    nextCursor = null,
                    activity = listOf(chartBucket),
                )

                req.cursor == null && replacementAttempt == 0 -> {
                    replacementAttempt = 1
                    AppTimelinePage(focusWindow.since, focusWindow.until, listOf(timelineEntry("f1", 4_000L)), nextCursor = "fc1")
                }

                req.cursor == "fc1" -> AppTimelinePage(focusWindow.since, focusWindow.until, emptyList(), nextCursor = null, staleCursor = true)

                req.cursor == null && replacementAttempt == 1 -> {
                    replacementAttempt = 2
                    throw RecordsException.NoRoot()
                }

                else -> AppTimelinePage(focusWindow.since, focusWindow.until, listOf(timelineEntry("f-fresh", 4_200L)), nextCursor = null)
            }
        }
        val model = viewModel()

        model.selectTimelineWindow(focusWindow)
        runCurrent()
        model.loadMoreTimeline()
        runCurrent()
        assertEquals(LoadFailure.NoRoot, model.uiState.value.timeline.loadMoreFailure)
        assertEquals(listOf("f1"), model.uiState.value.timeline.entries?.map { it.id })
        assertEquals(listOf(chartBucket), model.uiState.value.timeline.activity)

        model.loadMoreTimeline()
        runCurrent()
        assertNull(model.uiState.value.timeline.loadMoreFailure)
        assertEquals(focusWindow, model.uiState.value.timeline.focusedWindow)
        assertEquals(listOf("f-fresh"), model.uiState.value.timeline.entries?.map { it.id })
        assertEquals(listOf(chartBucket), model.uiState.value.timeline.activity)
    }

    @Test
    fun givenCursorCycleOrChangedBoundsOrOutOfOrderPage_whenPaginating_thenFailsInlineWithBadResponse() = runTest {
        access.appTimelinePages = mapOf(
            null to AppTimelinePage(0L, 86_400L, listOf(timelineEntry("e1", 5_000L)), nextCursor = "A", activity = listOf(TimelineActivityBucket(3_600L, 1L, 0L))),
            "A" to AppTimelinePage(0L, 86_400L, listOf(timelineEntry("e2", 4_000L)), nextCursor = "B"),
            "B" to AppTimelinePage(0L, 86_400L, listOf(timelineEntry("e3", 3_000L)), nextCursor = "A"),
        )
        val model = viewModel()

        model.loadMoreTimeline()
        runCurrent()
        assertEquals(listOf("e1", "e2"), model.uiState.value.timeline.entries?.map { it.id })
        assertNull(model.uiState.value.timeline.loadMoreFailure)

        // Cycle B -> A is rejected inline.
        model.loadMoreTimeline()
        runCurrent()
        assertEquals(LoadFailure.Operation.BAD_RESPONSE, model.uiState.value.timeline.loadMoreFailure)
        assertEquals(listOf("e1", "e2"), model.uiState.value.timeline.entries?.map { it.id })

        // Changed continuation bounds are rejected inline.
        access.appTimelinePages = mapOf(
            null to AppTimelinePage(0L, 86_400L, listOf(timelineEntry("e1", 5_000L)), nextCursor = "C", activity = listOf(TimelineActivityBucket(3_600L, 1L, 0L))),
            "C" to AppTimelinePage(100L, 86_400L, listOf(timelineEntry("e2", 4_000L)), nextCursor = null),
        )
        model.retry()
        runCurrent()
        model.loadMoreTimeline()
        runCurrent()
        assertEquals(LoadFailure.Operation.BAD_RESPONSE, model.uiState.value.timeline.loadMoreFailure)

        // Out-of-order entry across pages is rejected inline.
        access.appTimelinePages = mapOf(
            null to AppTimelinePage(0L, 86_400L, listOf(timelineEntry("e1", 5_000L)), nextCursor = "D", activity = listOf(TimelineActivityBucket(3_600L, 1L, 0L))),
            "D" to AppTimelinePage(0L, 86_400L, listOf(timelineEntry("e2", 6_000L)), nextCursor = null),
        )
        model.retry()
        runCurrent()
        model.loadMoreTimeline()
        runCurrent()
        assertEquals(LoadFailure.Operation.BAD_RESPONSE, model.uiState.value.timeline.loadMoreFailure)
    }

    @Test
    fun givenFocusedDaySwitchedToSuspendedWeekAndBack_whenReturnedToDay_thenNeverShowsFilteredSubsetAsCompleteRange() = runTest {
        val focusWindow = TimeWindow(3_600L, 7_200L)
        val weekGate = CompletableDeferred<Unit>()
        val dayReturnGate = CompletableDeferred<Unit>()
        var dayFullCalls = 0
        access.appTimelineHandler = { req ->
            when {
                req.range == TimeRange.DAY && req.window == null -> {
                    dayFullCalls++
                    if (dayFullCalls >= 2) dayReturnGate.await()
                    AppTimelinePage(
                        since = 0L,
                        until = 86_400L,
                        entries = listOf(timelineEntry("d1", 8_000L), timelineEntry("d2", 4_000L)),
                        nextCursor = "day-p2",
                        activity = listOf(TimelineActivityBucket(3_600L, 2L, 0L)),
                    )
                }

                req.range == TimeRange.DAY && req.window == focusWindow -> AppTimelinePage(
                    since = focusWindow.since,
                    until = focusWindow.until,
                    entries = listOf(timelineEntry("d2", 4_000L)),
                    nextCursor = null,
                )

                req.range == TimeRange.WEEK -> {
                    weekGate.await()
                    AppTimelinePage(0L, 604_800L, listOf(timelineEntry("w1", 9_000L)), nextCursor = null)
                }

                else -> AppTimelinePage(0L, 3_600L, emptyList(), nextCursor = null)
            }
        }
        val model = viewModel()

        model.selectTimelineWindow(focusWindow)
        runCurrent()
        assertEquals(listOf("d2"), model.uiState.value.timeline.entries?.map { it.id })
        assertEquals(focusWindow, model.uiState.value.timeline.focusedWindow)

        // Switching range sends exactly one WEEK request with no intermediate DAY full request.
        val countBeforeWeek = access.appTimelineRequests.size
        model.setRange(TimeRange.WEEK)
        runCurrent()
        assertEquals(countBeforeWeek + 1, access.appTimelineRequests.size)
        assertEquals(TimeRange.WEEK, access.appTimelineRequests.last().range)
        assertTrue(model.uiState.value.loadingTimeline)

        // Returning to DAY before WEEK completes stays loading and never shows the 1-entry focused subset.
        val countBeforeReturn = access.appTimelineRequests.size
        model.setRange(TimeRange.DAY)
        runCurrent()
        assertEquals(countBeforeReturn + 1, access.appTimelineRequests.size)
        assertEquals(TimeRange.DAY, access.appTimelineRequests.last().range)
        assertNull(access.appTimelineRequests.last().window)
        assertTrue(model.uiState.value.loadingTimeline)
        assertNull(model.uiState.value.timeline.entries)

        dayReturnGate.complete(Unit)
        runCurrent()
        assertFalse(model.uiState.value.loadingTimeline)
        assertEquals(listOf("d1", "d2"), model.uiState.value.timeline.entries?.map { it.id })
        assertEquals("day-p2", model.uiState.value.timeline.nextCursor)
    }

    @Test
    fun givenLateOrInvalidChartCallback_whenRangeIsHourOrGenerationChanged_thenSelectionIsRejected() = runTest {
        val focusWindow = TimeWindow(3_600L, 7_200L)
        access.appTimelineHandler = { req ->
            when (req.range) {
                TimeRange.DAY -> AppTimelinePage(
                    since = 0L,
                    until = 86_400L,
                    entries = listOf(timelineEntry("d1", 4_000L)),
                    nextCursor = null,
                    activity = listOf(TimelineActivityBucket(3_600L, 1L, 0L)),
                )

                TimeRange.HOUR -> AppTimelinePage(
                    since = 0L,
                    until = 3_600L,
                    entries = listOf(timelineEntry("h1", 3_000L)),
                    nextCursor = null,
                    activity = null,
                )

                else -> AppTimelinePage(0L, 604_800L, emptyList(), nextCursor = null)
            }
        }
        val model = viewModel()
        val initialGeneration = model.uiState.value.timeline.chartGeneration
        assertTrue(initialGeneration > 0L)

        // Wrong generation is ignored.
        model.selectTimelineWindow(focusWindow, chartGeneration = initialGeneration + 99L)
        runCurrent()
        assertNull(model.uiState.value.timeline.focusedWindow)

        // Inactive mode ignores non-null selection.
        model.setMode(AppDetailMode.CATEGORIES)
        runCurrent()
        model.selectTimelineWindow(focusWindow, chartGeneration = initialGeneration)
        runCurrent()
        assertNull(model.uiState.value.timeline.focusedWindow)

        // Switching to HOUR rejects any chart window (HOUR has no chart).
        model.setMode(AppDetailMode.TIMELINE)
        model.setRange(TimeRange.HOUR)
        runCurrent()
        val requestsAfterHour = access.appTimelineRequests.size
        model.selectTimelineWindow(focusWindow)
        runCurrent()
        assertNull(model.uiState.value.timeline.focusedWindow)
        assertEquals(requestsAfterHour, access.appTimelineRequests.size)
        assertEquals(listOf("h1"), model.uiState.value.timeline.entries?.map { it.id })
    }

    @Test
    fun givenFocusClearedOrInterruptedAcrossModeSwitch_whenObservingPresentations_thenNeverEmitsInconsistentRows() = runTest {
        val focusWindow = TimeWindow(3_600L, 7_200L)
        val focusGate = CompletableDeferred<Unit>()
        var blockNextFocus = false
        access.appTimelineHandler = { req ->
            when {
                req.window == null -> AppTimelinePage(
                    since = 0L,
                    until = 86_400L,
                    entries = listOf(timelineEntry("a", 8_000L), timelineEntry("b", 4_000L)),
                    nextCursor = null,
                    activity = listOf(TimelineActivityBucket(3_600L, 2L, 0L)),
                )

                else -> {
                    if (blockNextFocus) focusGate.await()
                    AppTimelinePage(
                        since = focusWindow.since,
                        until = focusWindow.until,
                        entries = listOf(timelineEntry("b", 4_000L)),
                        nextCursor = null,
                    )
                }
            }
        }
        val model = viewModel()
        val zoneFlow = kotlinx.coroutines.flow.MutableStateFlow(java.time.ZoneId.of("UTC"))
        val emissions = mutableListOf<AppDetailPresentation>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            model.present(zoneFlow).collect { emissions += it }
        }
        runCurrent()
        val token = emissions.last().timelineChart!!.generation

        // 1. Focus then clear: no emission may ever have focusedWindow == null with only [b].
        model.selectTimelineWindow(focusWindow, chartGeneration = token)
        runCurrent()
        emissions.clear()
        model.selectTimelineWindow(null)
        runCurrent()
        assertFalse(
            emissions.any { it.state.timeline.focusedWindow == null && it.state.timeline.entries?.map { e -> e.id } == listOf("b") },
            "Clearing focus must restore snapshot atomically without emitting focused rows as full range",
        )
        assertEquals(listOf("a", "b"), model.uiState.value.timeline.entries?.map { it.id })

        // 2. Suspend focus load, switch to Categories, return to Timeline: never show full-range rows as non-loading focus.
        blockNextFocus = true
        emissions.clear()
        model.selectTimelineWindow(focusWindow, chartGeneration = token)
        runCurrent()
        model.setMode(AppDetailMode.CATEGORIES)
        runCurrent()
        model.setMode(AppDetailMode.TIMELINE)
        runCurrent()
        assertFalse(
            emissions.any {
                it.state.mode == AppDetailMode.TIMELINE &&
                    it.state.timeline.focusedWindow == focusWindow &&
                    !it.state.timeline.loadingFocus &&
                    it.state.timeline.entries?.map { e -> e.id } == listOf("a", "b")
            },
            "Returning from Categories while focus load is incomplete must stay loadingFocus = true",
        )
        focusGate.complete(Unit)
        runCurrent()
        assertEquals(listOf("b"), model.uiState.value.timeline.entries?.map { it.id })
        job.cancel()
    }

    @Test
    fun givenChartRebuiltForNewTimeZone_whenStaleWindowOrObsoleteClearDelivered_thenBothAreRejected() = runTest {
        val start = 0L
        val end = 86_400L * 7
        access.appTimelineHandler = {
            AppTimelinePage(
                since = start,
                until = end,
                entries = listOf(timelineEntry("e1", 300_000L)),
                nextCursor = null,
                activity = listOf(TimelineActivityBucket(259_200L, 3L, 0L)),
            )
        }
        val model = viewModel()
        model.setRange(TimeRange.WEEK)
        runCurrent()

        val zoneFlow = kotlinx.coroutines.flow.MutableStateFlow(java.time.ZoneId.of("UTC"))
        val emissions = mutableListOf<AppDetailPresentation>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            model.present(zoneFlow).collect { emissions += it }
        }
        runCurrent()
        val utcChart = emissions.last().timelineChart!!
        val utcBar = utcChart.bars.first { it.total > 0L }

        // Rebuild chart in Asia/Kolkata: bar windows and token both change.
        zoneFlow.value = java.time.ZoneId.of("Asia/Kolkata")
        runCurrent()
        val kolkataChart = emissions.last().timelineChart!!
        assertTrue(kolkataChart.generation != utcChart.generation)

        // Old UTC window is rejected even without passing a token (fails active bar-set membership).
        model.selectTimelineWindow(utcBar.window)
        runCurrent()
        assertNull(model.uiState.value.timeline.focusedWindow)

        // Valid Kolkata window is accepted, then obsolete UTC token cannot clear it.
        val kolkataBar = kolkataChart.bars.first { it.total > 0L }
        model.selectTimelineWindow(kolkataBar.window, chartGeneration = kolkataChart.generation)
        runCurrent()
        assertEquals(kolkataBar.window, model.uiState.value.timeline.focusedWindow)

        model.selectTimelineWindow(null, chartGeneration = utcChart.generation)
        runCurrent()
        assertEquals(kolkataBar.window, model.uiState.value.timeline.focusedWindow)
        job.cancel()
    }

    @Test
    fun givenMultiPageTimeline_whenPaginatingThroughPresent_thenIncrementallyMatchesFullGrouping() = runTest {
        val zone = java.time.ZoneId.of("UTC")
        val p1 = listOf(timelineEntry("e1", 7_500L), timelineEntry("e2", 7_300L))
        val p2 = listOf(timelineEntry("e3", 7_250L), timelineEntry("e4", 3_700L))
        access.appTimelinePages = mapOf(
            null to AppTimelinePage(0L, 86_400L, p1, nextCursor = "p2", activity = listOf(TimelineActivityBucket(7_200L, 3L, 0L))),
            "p2" to AppTimelinePage(0L, 86_400L, p2, nextCursor = null),
        )
        val model = viewModel()
        val emissions = mutableListOf<AppDetailPresentation>()
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            model.present(kotlinx.coroutines.flow.MutableStateFlow(zone)).collect { emissions += it }
        }
        runCurrent()
        model.loadMoreTimeline()
        runCurrent()

        val finalItems = emissions.last().timelineItems
        assertEquals(buildAppTimelineItems(p1 + p2, zone), finalItems)
        job.cancel()
    }

    @Test
    fun givenPageTwoCancelledBeforePublication_whenFocusClearedAndPageTwoRetried_thenNoEntriesAreDropped() = runTest {
        val standardMain = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(standardMain)
        try {
            val focusWindow = TimeWindow(3_600L, 7_200L)
            val page1 = List(100) { i -> timelineEntry("p1:$i", 20_000L - i) }
            val page2 = List(100) { i -> timelineEntry("p2:$i", 10_000L - i) }
            val focusPage = listOf(timelineEntry("f:1", 4_000L))
            var page2Calls = 0
            val workerQueue = ArrayDeque<Runnable>()
            val manualWorker = object : kotlinx.coroutines.CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    workerQueue.addLast(block)
                }
            }
            access.appTimelineHandler = { req ->
                when {
                    req.window == focusWindow -> AppTimelinePage(focusWindow.since, focusWindow.until, focusPage, nextCursor = null)

                    req.cursor == "p2" -> {
                        page2Calls++
                        AppTimelinePage(0L, 86_400L, page2, nextCursor = null)
                    }

                    else -> AppTimelinePage(
                        since = 0L,
                        until = 86_400L,
                        entries = page1,
                        nextCursor = "p2",
                        activity = listOf(TimelineActivityBucket(3_600L, 10L, 0L)),
                    )
                }
            }
            val model = AppDetailViewModel(
                accessRepository = access,
                appInfoRepository = TestAppInfoRepository(mapOf(PACKAGE to info)),
                installedAppRepository = installed,
                sandboxRepository = sandbox,
                fileAccessRepository = TestFileAccessRepository(),
                ownPackage = "li.mercury.bigbrother",
                currentUserId = 0,
                defaultDispatcher = manualWorker,
                savedStateHandle = SavedStateHandle(),
                uid = APP_UID,
                packageName = PACKAGE,
                initialRange = TimeRange.DAY,
                initialMode = AppDetailMode.TIMELINE,
            )
            val collectJob = backgroundScope.launch(standardMain) { model.uiState.collect {} }
            fun drainWorker() {
                while (workerQueue.isNotEmpty()) {
                    workerQueue.removeFirst().run()
                    runCurrent()
                }
            }
            runCurrent()
            drainWorker()
            assertEquals(100, model.uiState.value.timeline.entries?.size)

            // Start page 2 and let prepareTimelinePage complete on the worker, then cancel via focus before Main publishes.
            model.loadMoreTimeline()
            runCurrent()
            assertTrue(workerQueue.isNotEmpty())
            workerQueue.removeFirst().run()
            model.selectTimelineWindow(focusWindow)
            runCurrent()
            drainWorker()
            assertEquals(listOf("f:1"), model.uiState.value.timeline.entries?.map { it.id })

            // Clearing focus restores page 1 + cursor p2, and retrying p2 must still yield all 200 entries.
            model.selectTimelineWindow(null)
            runCurrent()
            assertEquals(100, model.uiState.value.timeline.entries?.size)
            assertEquals("p2", model.uiState.value.timeline.nextCursor)

            model.loadMoreTimeline()
            runCurrent()
            drainWorker()
            assertEquals(2, page2Calls)
            assertEquals(200, model.uiState.value.timeline.entries?.size)
            assertNull(model.uiState.value.timeline.nextCursor)
            collectJob.cancel()
        } finally {
            Dispatchers.setMain(mainDispatcherRule.testDispatcher)
        }
    }

    @Test
    fun givenFocusedAppendInterruptedByModeSwitch_whenAppendFailsAndRetried_thenKeepsLoadedRowsAndRecovers() = runTest {
        val focusWindow = TimeWindow(3_600L, 7_200L)
        val appendGate = CompletableDeferred<Unit>()
        var failAppend = true
        access.appTimelineHandler = { req ->
            when {
                req.window == null -> AppTimelinePage(
                    since = 0L,
                    until = 86_400L,
                    entries = listOf(timelineEntry("a", 8_000L)),
                    nextCursor = null,
                    activity = listOf(TimelineActivityBucket(3_600L, 5L, 0L)),
                )

                req.cursor == null -> AppTimelinePage(
                    since = focusWindow.since,
                    until = focusWindow.until,
                    entries = listOf(timelineEntry("f1", 5_000L)),
                    nextCursor = "f2",
                )

                else -> {
                    appendGate.await()
                    if (failAppend) throw RecordsException.BadResponse()
                    AppTimelinePage(
                        since = focusWindow.since,
                        until = focusWindow.until,
                        entries = listOf(timelineEntry("f2", 4_000L)),
                        nextCursor = null,
                    )
                }
            }
        }
        val model = viewModel()
        model.selectTimelineWindow(focusWindow)
        runCurrent()
        assertEquals(listOf("f1"), model.uiState.value.timeline.entries?.map { it.id })

        // Start focused append, interrupt via Categories, then return to Timeline and fail the resumed append.
        model.loadMoreTimeline()
        runCurrent()
        model.setMode(AppDetailMode.CATEGORIES)
        runCurrent()
        assertFalse(model.uiState.value.timeline.loadingFocus)
        model.setMode(AppDetailMode.TIMELINE)
        runCurrent()
        assertFalse(model.uiState.value.timeline.loadingFocus)

        appendGate.complete(Unit)
        runCurrent()
        assertFalse(model.uiState.value.timeline.loadingFocus)
        assertFalse(model.uiState.value.timeline.loadingMore)
        assertEquals(LoadFailure.Operation.BAD_RESPONSE, model.uiState.value.timeline.loadMoreFailure)
        assertEquals(listOf("f1"), model.uiState.value.timeline.entries?.map { it.id })

        // Inline retry must proceed and append f2 cleanly.
        failAppend = false
        model.loadMoreTimeline()
        runCurrent()
        assertNull(model.uiState.value.timeline.loadMoreFailure)
        assertEquals(listOf("f1", "f2"), model.uiState.value.timeline.entries?.map { it.id })
    }

    private fun timelineEntry(id: String, ts: Long) = AppTimelineEntry(
        id = id,
        granularity = TimelineGranularity.BURST,
        hourStart = null,
        firstSeen = ts,
        lastSeen = ts,
        category = Category.SERVICE,
        topic = "clipboard",
        paths = 1L,
        filesRead = 0L,
        allowed = 1L,
        denied = 0L,
        modes = 512,
        items = null,
        folder = null,
        samplePath = null,
    )

    private fun TestScope.viewModel(
        repository: TestSandboxRepository = sandbox,
        fileAccessRepository: TestFileAccessRepository = TestFileAccessRepository(),
        uid: Int = APP_UID,
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
        initialMode: AppDetailMode = AppDetailMode.TIMELINE,
    ): AppDetailViewModel {
        val model = AppDetailViewModel(
            accessRepository = access,
            appInfoRepository = TestAppInfoRepository(mapOf(PACKAGE to info)),
            installedAppRepository = installed,
            sandboxRepository = repository,
            fileAccessRepository = fileAccessRepository,
            ownPackage = "li.mercury.bigbrother",
            currentUserId = 0,
            defaultDispatcher = mainDispatcherRule.testDispatcher,
            savedStateHandle = savedStateHandle,
            uid = uid,
            packageName = PACKAGE,
            initialRange = TimeRange.DAY,
            initialMode = initialMode,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        return model
    }

    @Test
    fun givenStorageFile_whenEnsureFileAccessSucceeds_thenResultGrantedAndCleared() = runTest {
        val model = viewModel()

        model.ensureFileAccess("/storage/emulated/0/DCIM/a.jpg")
        runCurrent()

        val result = model.uiState.value.fileAccessResult
        assertEquals(FileAccessResult.Granted("/storage/emulated/0/DCIM/a.jpg"), result)
        model.onFileAccessHandled(result!!)
        assertEquals(null, model.uiState.value.fileAccessResult)
    }

    @Test
    fun givenFileAccessFailure_whenEnsureFileAccess_thenResultFailed() = runTest {
        val fileAccess = TestFileAccessRepository {
            throw li.mercury.bigbrother.core.data.RecordsException.NoRoot()
        }
        val model = viewModel(fileAccessRepository = fileAccess)

        model.ensureFileAccess("/storage/emulated/0/DCIM/a.jpg")
        runCurrent()

        assertEquals(FileAccessResult.Failed(LoadFailure.NoRoot), model.uiState.value.fileAccessResult)
    }

    private companion object {
        const val PACKAGE = "com.example.notes"
        const val APP_UID = 10_000
    }
}
