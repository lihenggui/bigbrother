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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.model.Access
import li.mercury.bigbrother.core.model.AccessPeriod
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.ScreenSession
import li.mercury.bigbrother.core.model.ScreenSessionKind
import li.mercury.bigbrother.core.model.SensorSession
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.repository.TestAccessRepository
import li.mercury.bigbrother.core.testing.repository.TestAppInfoRepository
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RecordViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val session = SensorSession(
        sensor = "android.sensor.accelerometer",
        highRate = false,
        periodNs = 20_000_000,
        rateHz = 50.0,
        start = 100,
        end = 200,
    )
    private val screenSession = ScreenSession(ScreenSessionKind.CAPTURE, start = 100, end = null)
    private val period = AccessPeriod(Action.CALL, viaProvider = false, allowed = 1, denied = 0, time = 100)
    private val accessRepository = TestAccessRepository(
        accesses = listOf(
            call("binder:android.gui.SensorEventConnection/enableDisable@android.sensor.accelerometer", "sensors"),
            call("binder:android.content.IClipboard/getPrimaryClip", "clipboard"),
            call("binder:android.media.projection.IMediaProjection/start", "screen_capture"),
            Access(Category.PERMISSION, "appop:android:access_accessibility", Action.CALL, false, 0, 1, 0, 100, "screen_reading"),
        ),
        history = listOf(period),
        sensorSessions = listOf(session),
        screenSessions = listOf(screenSession),
    )

    private fun call(path: String, topic: String) = Access(
        category = Category.SERVICE,
        path = path,
        action = Action.CALL,
        viaProvider = false,
        items = 0,
        allowed = 1,
        denied = 0,
        lastSeen = 100,
        topic = topic,
    )

    private fun viewModel(
        topic: String,
        targetTimestamp: Long? = null,
        fromFocusedPeriod: Boolean = false,
    ) = RecordViewModel(
        defaultDispatcher = mainDispatcherRule.testDispatcher,
        accessRepository = accessRepository,
        appInfoRepository = TestAppInfoRepository(),
        uid = 10100,
        packageName = "com.example.steps",
        range = TimeRange.DAY,
        topic = topic,
        fromFocusedPeriod = fromFocusedPeriod,
        targetTimestamp = targetTimestamp,
    )

    @Test
    fun givenSensorRecords_whenLoaded_thenSessionsAndHistoryShown() = runTest {
        val viewModel = viewModel("sensors")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(session), viewModel.uiState.value.sensorSessions)
        assertEquals(accessRuns(listOf(period)), viewModel.uiState.value.runs)
    }

    @Test
    fun givenSessionReadFailure_whenSensorRecordLoaded_thenStateShowsFailureAndHistory() = runTest {
        accessRepository.sensorSessionsFailure = RecordsException.CommandFailed(LoadFailure.Operation.DAEMON_UNAVAILABLE)
        val viewModel = viewModel("sensors")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        assertNull(viewModel.uiState.value.sensorSessions)
        assertEquals(LoadFailure.Operation.DAEMON_UNAVAILABLE, viewModel.uiState.value.sensorSessionsFailure)
        assertNull(viewModel.uiState.value.failure)
        assertEquals(accessRuns(listOf(period)), viewModel.uiState.value.runs)

        accessRepository.sensorSessionsFailure = null
        viewModel.retry()
        advanceUntilIdle()

        assertNull(viewModel.uiState.value.sensorSessionsFailure)
        assertEquals(listOf(session), viewModel.uiState.value.sensorSessions)
    }

    @Test
    fun givenClipboardRecords_whenLoaded_thenHistoryShownWithoutSessions() = runTest {
        val viewModel = viewModel("clipboard")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        assertNull(viewModel.uiState.value.sensorSessions)
        assertEquals(accessRuns(listOf(period)), viewModel.uiState.value.runs)
        assertEquals(0, accessRepository.sensorSessionReads)
        assertEquals(0, accessRepository.screenSessionReads)
    }

    @Test
    fun givenBusyIsolatedProcess_whenLoaded_thenTheAppsOwnAccessesAreStillListed() = runTest {
        val own = accessRepository.accesses.first { it.topic == "clipboard" }
        accessRepository.accesses = listOf(own, own.copy(fromIsolated = true))
        accessRepository.isolatedHistory = List(2_000) { period.copy(time = period.time + 1_000 + it) }
        val viewModel = viewModel("clipboard")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(period.time, viewModel.uiState.value.runs?.last()?.start)
        assertTrue(viewModel.uiState.value.partialHistory)
    }

    @Test
    fun givenScreenCaptureRecords_whenLoaded_thenScreenSessionsAndHistoryShown() = runTest {
        val viewModel = viewModel("screen_capture")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(screenSession), viewModel.uiState.value.screenSessions)
        assertNull(viewModel.uiState.value.sensorSessions)
        assertEquals(accessRuns(listOf(period)), viewModel.uiState.value.runs)
        assertEquals(1, accessRepository.screenSessionReads)
    }

    @Test
    fun givenTopicWithMorePathsThanABatch_whenOpenedAtATime_thenReadsUntilThatTimeIsReached() = runTest {
        fun lookup(app: String, lastSeen: Long) = call("binder:android.content.pm.IPackageManager/getPackageInfo#$app", "installed_apps").copy(lastSeen = lastSeen)
        accessRepository.accesses = List(MAX_ACCESSES - 1) { lookup("com.example.app$it", lastSeen = 10_000L - it) } +
            // The batch ends between two records of the same second.
            lookup("com.example.tied", lastSeen = 500) +
            lookup("com.example.oldest", lastSeen = 500)
        accessRepository.history = emptyList()
        val later = viewModel("installed_apps", targetTimestamp = 10_000)
        val earlier = viewModel("installed_apps", targetTimestamp = 500)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { later.uiState.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { earlier.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(MAX_ACCESSES, later.uiState.value.group?.accesses?.size)
        assertTrue(later.uiState.value.truncated)
        assertEquals(MAX_ACCESSES + 1, earlier.uiState.value.group?.accesses?.size)
        assertFalse(earlier.uiState.value.truncated)
    }

    @Test
    fun givenRecordsOfATopicAtTwoTimes_whenOpenedAtEither_thenHighlightsThatRun() = runTest {
        val query = call("content://com.android.contacts/contacts", "contacts").copy(category = Category.PERSONAL, action = Action.QUERY, lastSeen = 20_000)
        val write = query.copy(path = "content://com.android.contacts/raw_contacts", action = Action.WRITE, viaProvider = true, lastSeen = 500)
        accessRepository.accesses = listOf(query, write)
        accessRepository.history = listOf(query, write).map { period.copy(action = it.action, viaProvider = it.viaProvider, time = it.lastSeen, subject = it.path) }
        val later = viewModel("contacts", targetTimestamp = 20_000)
        val earlier = viewModel("contacts", targetTimestamp = 500, fromFocusedPeriod = true)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { later.uiState.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { earlier.uiState.collect {} }
        advanceUntilIdle()

        assertTrue(earlier.uiState.value.fromFocusedPeriod)
        assertEquals(0, later.uiState.value.highlightedRunIndex)
        assertEquals(1, earlier.uiState.value.highlightedRunIndex)
    }

    @Test
    fun givenRecordOlderThanABatchOfOthers_whenLoaded_thenOneReadFindsAllOfIt() = runTest {
        val untitled = call("/proc/unnamed", "").copy(category = Category.SYSTEM, topic = null)
        val others = List(MAX_ACCESSES) { call("binder:android.app.IActivityManager/call$it", "other").copy(lastSeen = 200) }
        accessRepository.accesses = others + accessRepository.accesses + untitled
        val clipboard = viewModel("clipboard")
        val byPath = viewModel(untitled.path)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { clipboard.uiState.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { byPath.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(1, clipboard.uiState.value.group?.accesses?.size)
        assertFalse(clipboard.uiState.value.truncated)
        assertEquals(listOf(untitled), byPath.uiState.value.group?.accesses)
        assertEquals(2, accessRepository.accessRanges.size)
    }

    @Test
    fun givenScreenReadingFromPermissionRecords_whenLoaded_thenScreenSessionsRead() = runTest {
        val viewModel = viewModel("screen_reading")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(screenSession), viewModel.uiState.value.screenSessions)
        assertEquals(1, accessRepository.screenSessionReads)
    }

    @Test
    fun givenScreenSessionReadFailure_whenRetried_thenFailureClearsAndSessionsShown() = runTest {
        accessRepository.screenSessionsFailure = RecordsException.ModuleOutdated()
        val viewModel = viewModel("screen_capture")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        assertNull(viewModel.uiState.value.screenSessions)
        assertEquals(LoadFailure.ModuleOutdated, viewModel.uiState.value.screenSessionsFailure)
        assertNull(viewModel.uiState.value.failure)
        assertEquals(accessRuns(listOf(period)), viewModel.uiState.value.runs)

        accessRepository.screenSessionsFailure = null
        viewModel.retry()
        advanceUntilIdle()

        assertNull(viewModel.uiState.value.screenSessionsFailure)
        assertEquals(listOf(screenSession), viewModel.uiState.value.screenSessions)
    }

    @Test
    fun givenMoreAccessesThanShown_whenLoaded_thenMostRecentInRunsAndHistoryMarkedPartial() = runTest {
        accessRepository.history = List(301) { period.copy(time = 100_000L - it) }
        val viewModel = viewModel("clipboard")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        val run = viewModel.uiState.value.runs.orEmpty().single()
        assertEquals(300, run.times.size)
        assertEquals(100_000L - 299, run.start)
        assertTrue(viewModel.uiState.value.partialHistory)
    }

    @Test
    fun givenAllAccessesShown_whenLoaded_thenHistoryNotPartial() = runTest {
        accessRepository.history = List(300) { period.copy(time = 100_000L - it) }
        val viewModel = viewModel("clipboard")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        assertFalse(viewModel.uiState.value.partialHistory)
    }

    @Test
    fun givenPropertiesRead_whenLoaded_thenStateHoldsTheirDetails() = runTest {
        accessRepository.accesses = listOf("exec:getprop ro.product.model", "exec:sh -c getprop ro.product.model", "exec:getprop").map {
            Access(Category.COMMAND, it, Action.EXEC, viaProvider = false, items = 0, allowed = 1, denied = 0, lastSeen = 100, topic = "system_properties")
        }
        val viewModel = viewModel("system_properties")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(RecordDetail.Property("ro.product.model"), RecordDetail.Plain("getprop")), viewModel.uiState.value.details)
    }

    @Test
    fun givenKindRecordedByEachSource_whenOpened_thenAllShownAndPermissionRecordsToldApart() = runTest {
        val app = call("binder:android.location.ILocationManager/getLastLocation", "location")
        val isolated = app.copy(lastSeen = 200, fromIsolated = true)
        val permission = app.copy(category = Category.PERMISSION, path = "appop:android:fine_location", lastSeen = 1_000)
        accessRepository.accesses = listOf(permission, isolated, app)
        accessRepository.history = listOf(period.copy(time = 1_000, subject = permission.path), period.copy(time = 100, subject = app.path))
        accessRepository.isolatedHistory = listOf(period.copy(time = 200, subject = app.path))
        val viewModel = viewModel("location")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(permission, isolated, app), viewModel.uiState.value.group?.accesses)
        val runs = viewModel.uiState.value.runs.orEmpty()
        assertEquals(listOf(AccessKind.Permission()), runs[0].counts.map { it.kind })
        assertEquals(listOf(AccessCount(AccessKind.Performed(Action.CALL, viaProvider = false), allowed = 2, denied = 0)), runs[1].counts)
    }

    @Test
    fun givenTwoTimelineBurstsWithinSameRun_whenOpenedForEachTimestamp_thenDistinguishesHighlightedTimestamp() = runTest {
        accessRepository.history = listOf(
            period.copy(time = 4_120L, action = Action.CALL),
            period.copy(time = 4_000L, action = Action.CALL),
        )
        val newer = viewModel("clipboard", targetTimestamp = 4_120L)
        val older = viewModel("clipboard", targetTimestamp = 4_000L)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { newer.uiState.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { older.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(1, newer.uiState.value.runs?.size)
        assertEquals(0, newer.uiState.value.highlightedRunIndex)
        assertEquals(4_120L, newer.uiState.value.highlightedTimestamp)
        assertEquals(0, older.uiState.value.highlightedRunIndex)
        assertEquals(4_000L, older.uiState.value.highlightedTimestamp)
    }
}
