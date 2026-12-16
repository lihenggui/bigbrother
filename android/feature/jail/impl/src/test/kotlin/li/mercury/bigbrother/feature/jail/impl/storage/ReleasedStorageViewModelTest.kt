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

package li.mercury.bigbrother.feature.jail.impl.storage

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AppInfoRepository
import li.mercury.bigbrother.core.domain.GetAppVisibilityUseCase
import li.mercury.bigbrother.core.model.AppIconSource
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxFile
import li.mercury.bigbrother.core.model.SandboxFileKind
import li.mercury.bigbrother.core.model.SandboxStorageSummary
import li.mercury.bigbrother.core.model.UserData
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.repository.TestAppInfoRepository
import li.mercury.bigbrother.core.testing.repository.TestSandboxStorageRepository
import li.mercury.bigbrother.core.testing.repository.TestUserDataRepository
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ReleasedStorageViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val storageRepository = TestSandboxStorageRepository()
    private val appInfoRepository = TestAppInfoRepository()
    private val userDataRepository = TestUserDataRepository(UserData(showSystemApps = false))

    private fun TestScope.viewModel(): ReleasedStorageViewModel {
        val viewModel = ReleasedStorageViewModel(
            storageRepository = storageRepository,
            appInfoRepository = appInfoRepository,
            getAppVisibility = GetAppVisibilityUseCase(userDataRepository, ownPackage = "li.mercury.bigbrother"),
            currentUserId = 0,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        viewModel.refresh()
        return viewModel
    }

    @Test
    fun givenMixedApps_whenLoaded_thenShowsOnlyReleasedAppsWithFilesSortedBySize() = runTest {
        storageRepository.setAppFiles(
            uid = 10156,
            packageName = "com.example.isolated",
            enabled = true,
            files = listOf(SandboxFile("Pictures/a.jpg", 9_999, 1_763_390_000L, SandboxFileKind.IMAGE)),
        )
        storageRepository.setAppFiles(
            uid = 10180,
            packageName = "com.example.empty",
            enabled = false,
            files = emptyList(),
        )
        storageRepository.setAppFiles(
            uid = 10181,
            packageName = "com.example.small",
            enabled = false,
            files = listOf(SandboxFile("Download/a.txt", 128, 1_763_390_000L, SandboxFileKind.DOCUMENT)),
        )
        storageRepository.setAppFiles(
            uid = 1_010_182,
            packageName = "com.example.large",
            enabled = false,
            files = listOf(SandboxFile("Movies/clip.mp4", 50_000, 1_763_390_000L, SandboxFileKind.VIDEO)),
        )

        val viewModel = viewModel()

        val state = viewModel.uiState.value
        assertFalse(state.loading)
        assertNull(state.failure)
        assertEquals(listOf("com.example.large", "com.example.small"), state.apps.map { it.storage.packageName })
        assertEquals(10, state.apps[0].otherUser)
        assertNull(state.apps[1].otherUser)
    }

    @Test
    fun givenLockedUsers_whenLoaded_thenSurfacesLockedUsers() = runTest {
        storageRepository.summary = SandboxStorageSummary(lockedUsers = setOf(10))

        val viewModel = viewModel()

        assertEquals(setOf(10), viewModel.uiState.value.lockedUsers)
    }

    @Test
    fun givenSummaryFailure_whenLoaded_thenSurfacesFailure() = runTest {
        storageRepository.summaryFailure = RecordsException.NoRoot()

        val viewModel = viewModel()

        assertEquals(LoadFailure.NoRoot, viewModel.uiState.value.failure)
    }

    @Test
    fun givenReleasedSystemApp_whenShowSystemAppsOff_thenHiddenUntilEnabled() = runTest {
        val sysPkg = "com.example.sys"
        appInfoRepository.apps += sysPkg to AppInfo("System", AppIconSource(sysPkg, 10250, 0L), isSystem = true)
        storageRepository.setAppFiles(
            uid = 10250,
            packageName = sysPkg,
            enabled = false,
            files = listOf(SandboxFile("Download/a.txt", 100, 1_763_390_000L, SandboxFileKind.DOCUMENT)),
        )

        val viewModel = viewModel()
        assertEquals(emptyList(), viewModel.uiState.value.apps)

        userDataRepository.setShowSystemApps(true)
        assertEquals(listOf(sysPkg), viewModel.uiState.value.apps.map { it.storage.packageName })
    }

    @Test
    fun givenCrossUserReleasedSystemApp_whenShowSystemAppsOff_thenHiddenUntilEnabled() = runTest {
        val workSysPkg = "com.example.worksys"
        // Not installed in user 0 (`apps` lacks it), but known to be a system package across users.
        appInfoRepository.systemPackages += workSysPkg
        storageRepository.setAppFiles(
            uid = 1_010_250,
            packageName = workSysPkg,
            enabled = false,
            files = listOf(SandboxFile("Download/a.txt", 256, 1_763_390_000L, SandboxFileKind.DOCUMENT)),
        )

        val viewModel = viewModel()
        assertEquals(emptyList(), viewModel.uiState.value.apps)

        userDataRepository.setShowSystemApps(true)
        assertEquals(listOf(workSysPkg), viewModel.uiState.value.apps.map { it.storage.packageName })
    }

    @Test
    fun givenBackgroundClearCompletes_whenRevisionIncrements_thenRefreshesReleasedListAutomatically() = runTest {
        storageRepository.setAppFiles(
            uid = 10181,
            packageName = "com.example.cleared",
            enabled = false,
            files = listOf(SandboxFile("Download/a.txt", 128, 1_763_390_000L, SandboxFileKind.DOCUMENT)),
        )
        val viewModel = viewModel()
        assertEquals(listOf("com.example.cleared"), viewModel.uiState.value.apps.map { it.storage.packageName })

        storageRepository.clearFiles(10181, "com.example.cleared", paths = null)

        assertEquals(emptyList(), viewModel.uiState.value.apps)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun givenRefreshBeforeSubscriptionAndAfterTimeout_whenSubscribed_thenLoadsFreshReleasedStorage() = runTest {
        storageRepository.setAppFiles(
            uid = 10181,
            packageName = "com.example.early",
            enabled = false,
            files = listOf(SandboxFile("Download/a.txt", 128, 1_763_390_000L, SandboxFileKind.DOCUMENT)),
        )
        var summaryCalls = 0
        storageRepository.onGetSummary = { summaryCalls++ }
        val viewModel = ReleasedStorageViewModel(
            storageRepository = storageRepository,
            appInfoRepository = appInfoRepository,
            getAppVisibility = GetAppVisibilityUseCase(userDataRepository, ownPackage = "li.mercury.bigbrother"),
            currentUserId = 0,
        )
        viewModel.refresh()
        assertEquals(0, summaryCalls)
        val firstJob = launch(StandardTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()
        assertEquals(1, summaryCalls)
        assertFalse(viewModel.uiState.value.loading)
        assertEquals(listOf("com.example.early"), viewModel.uiState.value.apps.map { it.storage.packageName })

        firstJob.cancel()
        advanceTimeBy(6_000)
        runCurrent()
        storageRepository.clearFiles(10181, "com.example.early", paths = null)
        assertEquals(1, summaryCalls)
        val secondJob = launch(StandardTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        runCurrent()
        assertEquals(1, summaryCalls)
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(2, summaryCalls)
        assertFalse(viewModel.uiState.value.loading)
        assertEquals(emptyList(), viewModel.uiState.value.apps)
        secondJob.cancel()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun givenSubscribedBeforeRefresh_whenSummarySuspends_thenLoadsOnce() = runTest {
        val summaryGate = CompletableDeferred<Unit>()
        var summaryCalls = 0
        storageRepository.onGetSummary = {
            summaryCalls++
            summaryGate.await()
        }
        storageRepository.setAppFiles(
            uid = 10181,
            packageName = "com.example.once",
            enabled = false,
            files = listOf(SandboxFile("Download/a.txt", 128, 1_763_390_000L, SandboxFileKind.DOCUMENT)),
        )
        val viewModel = ReleasedStorageViewModel(
            storageRepository = storageRepository,
            appInfoRepository = appInfoRepository,
            getAppVisibility = GetAppVisibilityUseCase(userDataRepository, ownPackage = "li.mercury.bigbrother"),
            currentUserId = 0,
        )
        val job = launch(StandardTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        runCurrent()
        assertEquals(0, summaryCalls)

        viewModel.refresh()
        runCurrent()
        assertEquals(1, summaryCalls)

        summaryGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, summaryCalls)
        assertEquals(listOf("com.example.once"), viewModel.uiState.value.apps.map { it.storage.packageName })
        job.cancel()
    }

    @Test
    fun givenAppInfoFailure_whenRefreshedAgain_thenRecoversAndShowsReleasedStorage() = runTest {
        storageRepository.setAppFiles(
            uid = 10181,
            packageName = "com.example.meta",
            enabled = false,
            files = listOf(SandboxFile("Download/a.txt", 128, 1_763_390_000L, SandboxFileKind.DOCUMENT)),
        )
        var failInfo = true
        val flakyInfo = object : AppInfoRepository by appInfoRepository {
            override suspend fun getAppInfo(packageNames: Collection<String>): Map<String, AppInfo> {
                if (failInfo) throw RecordsException.CommandFailed(LoadFailure.Operation.INSTALLED_APPS_UNAVAILABLE)
                return appInfoRepository.getAppInfo(packageNames)
            }
        }
        val viewModel = ReleasedStorageViewModel(
            storageRepository = storageRepository,
            appInfoRepository = flakyInfo,
            getAppVisibility = GetAppVisibilityUseCase(userDataRepository, ownPackage = "li.mercury.bigbrother"),
            currentUserId = 0,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.refresh()
        assertEquals(LoadFailure.Operation.INSTALLED_APPS_UNAVAILABLE, viewModel.uiState.value.failure)

        failInfo = false
        viewModel.refresh()
        assertNull(viewModel.uiState.value.failure)
        assertEquals(listOf("com.example.meta"), viewModel.uiState.value.apps.map { it.storage.packageName })
    }
}
