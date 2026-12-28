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

package li.mercury.bigbrother.feature.overview.impl

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.domain.GetAppRecordsUseCase
import li.mercury.bigbrother.core.domain.GetAppVisibilityUseCase
import li.mercury.bigbrother.core.model.AppIconSource
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.UserData
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.data.testAppSummary
import li.mercury.bigbrother.core.testing.repository.TestAccessRepository
import li.mercury.bigbrother.core.testing.repository.TestAppInfoRepository
import li.mercury.bigbrother.core.testing.repository.TestUserDataRepository
import li.mercury.bigbrother.core.ui.DataKind
import li.mercury.bigbrother.core.ui.KindOutcome
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CategoryViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val olderRead = testAppSummary(10001, "com.example.notes", mapOf(Category.STORAGE to 1), lastSeen = 100, filesRead = 1)
    private val newerRead = testAppSummary(10002, "com.example.photos", mapOf(Category.STORAGE to 1), lastSeen = 200, filesRead = 1)
    private val lookup = testAppSummary(10003, "com.example.browser", mapOf(Category.STORAGE to 1), lastSeen = 300)
    private val system = testAppSummary(10004, "com.example.system", mapOf(Category.STORAGE to 1), lastSeen = 400, filesRead = 1)
    private val camera = testAppSummary(10005, "com.example.camera", mapOf(Category.PERMISSION to 1), lastSeen = 500, topics = listOf("camera"))
    private val access = TestAccessRepository(apps = listOf(olderRead, lookup, system, camera, newerRead))
    private val systemInfo = AppInfo("System", AppIconSource(system.packageName, system.uid, lastUpdateTime = 0), isSystem = true)
    private val appInfo = TestAppInfoRepository(mapOf(system.packageName to systemInfo))
    private val settings = TestUserDataRepository(UserData(timeRange = TimeRange.WEEK, showSystemApps = false))

    @Test
    fun givenMixedRecords_whenFilesAreLoaded_thenVisibleReadersPrecedeNewerLookups() = runTest {
        val viewModel = collectState()
        runCurrent()

        assertEquals(DataKind.Files, viewModel.uiState.value.kind)
        assertEquals(TimeRange.WEEK, viewModel.uiState.value.range)
        assertEquals(readAndLooked(newerRead, olderRead), viewModel.uiState.value.apps)

        settings.setShowSystemApps(true)
        runCurrent()

        assertEquals(readAndLooked(newerRead, olderRead, system), viewModel.uiState.value.apps)
        assertEquals(1, access.appReads)
    }

    @Test
    fun givenProcessOfAnUnknownApp_whenLoaded_thenListedApartUnlessItObtainedPersonalData() = runTest {
        settings.setShowSystemApps(true)
        val looked = testAppSummary(99001, "", mapOf(Category.STORAGE to 1), lastSeen = 600)
        val read = testAppSummary(99002, "", mapOf(Category.STORAGE to 1), lastSeen = 700, filesRead = 1)
        access.apps = listOf(olderRead, looked, read)
        val viewModel = collectState()
        runCurrent()

        assertEquals(listOf(looked), viewModel.uiState.value.processes)
        assertEquals(mapOf(KindOutcome.OBTAINED to listOf(read, olderRead)), viewModel.uiState.value.apps)
    }

    @Test
    fun givenNoRoot_whenRefreshedAfterGrant_thenFailureClearsAndRecordsAppear() = runTest {
        access.failure = RecordsException.NoRoot()
        val viewModel = collectState()
        runCurrent()

        assertEquals(LoadFailure.NoRoot, viewModel.uiState.value.failure)
        assertEquals(emptyMap(), viewModel.uiState.value.apps)

        access.failure = null
        viewModel.refresh()
        runCurrent()

        assertEquals(readAndLooked(newerRead, olderRead), viewModel.uiState.value.apps)
        assertNull(viewModel.uiState.value.failure)
    }

    @Test
    fun givenLoadedCategory_whenTimeRangeChangesAndRefreshIsRequested_thenOnlyRefreshForcesRead() = runTest {
        val viewModel = collectState()
        runCurrent()

        settings.setTimeRange(TimeRange.HOUR)
        runCurrent()
        assertEquals(TimeRange.HOUR, viewModel.uiState.value.range)
        viewModel.refresh()
        runCurrent()

        assertEquals(listOf(false, false, true), access.appRefreshes)
    }

    @Test
    fun givenLoadedCategory_whenShownAgain_thenReloadsOnlyOnceStale() = runTest {
        val viewModel = collectState()
        // The screen is resumed for the first time while its records load.
        viewModel.refreshIfStale()
        runCurrent()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(9))
        viewModel.refreshIfStale()
        runCurrent()
        assertEquals(listOf(false), access.appRefreshes)

        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        viewModel.refreshIfStale()
        runCurrent()
        assertEquals(listOf(false, true), access.appRefreshes)
    }

    @Test
    fun givenFailedLoad_whenShownAgain_thenReloadsAtOnce() = runTest {
        access.failure = RecordsException.NoRoot()
        val viewModel = collectState()
        runCurrent()

        access.failure = null
        viewModel.refreshIfStale()
        runCurrent()

        assertNull(viewModel.uiState.value.failure)
        assertEquals(readAndLooked(newerRead, olderRead), viewModel.uiState.value.apps)
    }

    @Test
    fun givenLoadedCategory_whenCollectedAgain_thenReadsOnlyOnceStale() = runTest {
        val viewModel = viewModel()
        suspend fun collectBriefly() {
            val collector = launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
            runCurrent()
            collector.cancel()
            // Past the time the flow outlives its last collector.
            advanceTimeBy(6_000)
        }
        collectBriefly()
        collectBriefly()
        assertEquals(1, access.appReads)

        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        collectBriefly()
        assertEquals(2, access.appReads)
        assertEquals(readAndLooked(newerRead, olderRead), viewModel.uiState.value.apps)
    }

    private fun readAndLooked(vararg read: AppSummary) = mapOf(KindOutcome.OBTAINED to read.toList(), KindOutcome.NOT_OBTAINED to listOf(lookup))

    private fun viewModel() = CategoryViewModel(
        GetAppRecordsUseCase(access, appInfo),
        GetAppVisibilityUseCase(settings, "com.example.recorder"),
        settings,
        DataKind.Files,
    )

    private fun TestScope.collectState(): CategoryViewModel {
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        return viewModel
    }
}
