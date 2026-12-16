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
import kotlin.test.assertNotNull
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
        source: RecordSource = RecordSource.APP,
        targetTimestamp: Long? = null,
    ) = RecordViewModel(
        defaultDispatcher = mainDispatcherRule.testDispatcher,
        accessRepository = accessRepository,
        appInfoRepository = TestAppInfoRepository(),
        uid = 10100,
        packageName = "com.example.steps",
        range = TimeRange.DAY,
        topic = topic,
        source = source.name,
        targetTimestamp = targetTimestamp,
    )

    @Test
    fun givenSensorRecords_whenLoaded_thenSessionsAndHistoryShown() = runTest {
        val viewModel = viewModel("sensors")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(session), viewModel.uiState.value.sensorSessions)
        assertEquals(accessRuns(listOf(period), fromPermissions = false), viewModel.uiState.value.runs)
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
        assertEquals(accessRuns(listOf(period), fromPermissions = false), viewModel.uiState.value.runs)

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
        assertEquals(accessRuns(listOf(period), fromPermissions = false), viewModel.uiState.value.runs)
        assertEquals(0, accessRepository.sensorSessionReads)
        assertEquals(0, accessRepository.screenSessionReads)
    }

    @Test
    fun givenScreenCaptureRecords_whenLoaded_thenScreenSessionsAndHistoryShown() = runTest {
        val viewModel = viewModel("screen_capture")
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(screenSession), viewModel.uiState.value.screenSessions)
        assertNull(viewModel.uiState.value.sensorSessions)
        assertEquals(accessRuns(listOf(period), fromPermissions = false), viewModel.uiState.value.runs)
        assertEquals(1, accessRepository.screenSessionReads)
    }

    @Test
    fun givenHistoricalRecordPastFiveThousandAccessesWithNewerSameTopic_whenLoaded_thenPaginatesToTargetTimestamp() = runTest {
        val newerSameTopic = Access(
            category = Category.PERSONAL,
            path = "content://com.android.contacts/contacts",
            action = Action.QUERY,
            viaProvider = false,
            items = 10,
            allowed = 2,
            denied = 0,
            lastSeen = 20_000L,
            topic = "contacts",
        )
        val filler = List(MAX_ACCESSES - 2) { i ->
            Access(
                category = Category.STORAGE,
                path = "/storage/emulated/0/Cache/file_$i.tmp",
                action = Action.READ,
                viaProvider = false,
                items = 0,
                allowed = 1,
                denied = 0,
                lastSeen = 10_000L - i,
                topic = null,
            )
        }
        // Position 5,000 ties timestamp 500L with the historical contacts write at position 5,001.
        val tiedAtBoundary = Access(
            category = Category.STORAGE,
            path = "/storage/emulated/0/Cache/tied.tmp",
            action = Action.READ,
            viaProvider = false,
            items = 0,
            allowed = 1,
            denied = 0,
            lastSeen = 500L,
            topic = null,
        )
        val historicalWrite = Access(
            category = Category.PERSONAL,
            path = "content://com.android.contacts/raw_contacts",
            action = Action.WRITE,
            viaProvider = false,
            items = 0,
            allowed = 1,
            denied = 0,
            lastSeen = 500L,
            topic = "contacts",
        )
        val history = listOf(
            AccessPeriod(Action.QUERY, viaProvider = false, allowed = 2, denied = 0, time = 20_000L),
            AccessPeriod(Action.WRITE, viaProvider = false, allowed = 1, denied = 0, time = 500L),
        )
        val repo = TestAccessRepository(accesses = listOf(newerSameTopic) + filler + tiedAtBoundary + historicalWrite, history = history)
        val vmLater = RecordViewModel(
            defaultDispatcher = mainDispatcherRule.testDispatcher,
            accessRepository = repo,
            appInfoRepository = TestAppInfoRepository(),
            uid = 10100,
            packageName = "com.example.steps",
            range = TimeRange.DAY,
            topic = "contacts",
            source = RecordSource.APP.name,
            fromFocusedPeriod = true,
            targetTimestamp = 20_000L,
        )
        val vmEarlier = RecordViewModel(
            defaultDispatcher = mainDispatcherRule.testDispatcher,
            accessRepository = repo,
            appInfoRepository = TestAppInfoRepository(),
            uid = 10100,
            packageName = "com.example.steps",
            range = TimeRange.DAY,
            topic = "contacts",
            source = RecordSource.APP.name,
            fromFocusedPeriod = true,
            targetTimestamp = 500L,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vmLater.uiState.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vmEarlier.uiState.collect {} }
        advanceUntilIdle()

        val group = assertNotNull(vmEarlier.uiState.value.group)
        assertEquals("contacts", group.topic)
        assertEquals(setOf(Action.QUERY, Action.WRITE), group.accesses.mapTo(HashSet()) { it.action })
        assertEquals(true, vmEarlier.uiState.value.fromFocusedPeriod)
        assertEquals(0, vmLater.uiState.value.highlightedRunIndex)
        assertEquals(1, vmEarlier.uiState.value.highlightedRunIndex)
    }

    @Test
    fun givenScreenReadingFromPermissionRecords_whenLoaded_thenScreenSessionsRead() = runTest {
        val viewModel = viewModel("screen_reading", RecordSource.PERMISSIONS)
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
        assertEquals(accessRuns(listOf(period), fromPermissions = false), viewModel.uiState.value.runs)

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
    fun givenSharedPath_whenOpeningEachSource_thenOnlyItsOwnHistoryAppears() = runTest {
        val app = Access(Category.SYSTEM, "/proc/cpuinfo", Action.READ, false, 0, 1, 0, 100, "cpu_model")
        accessRepository.accesses = listOf(app, app.copy(lastSeen = 200, fromIsolated = true))
        accessRepository.history = listOf(period.copy(action = Action.READ, time = 100, subject = app.path))
        accessRepository.isolatedHistory = listOf(period.copy(action = Action.READ, time = 200, subject = app.path))
        val main = viewModel("cpu_model")
        val isolated = viewModel("cpu_model", RecordSource.ISOLATED)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { main.uiState.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { isolated.uiState.collect {} }
        advanceUntilIdle()
        assertEquals(listOf(1, 1), listOf(main, isolated).map { it.uiState.value.group?.allowed })
        assertEquals(accessRuns(accessRepository.history, fromPermissions = false), main.uiState.value.runs)
        assertEquals(accessRuns(accessRepository.isolatedHistory, fromPermissions = false), isolated.uiState.value.runs)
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
