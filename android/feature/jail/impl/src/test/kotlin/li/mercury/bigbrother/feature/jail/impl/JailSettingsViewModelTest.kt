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

package li.mercury.bigbrother.feature.jail.impl

import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.SandboxRepository
import li.mercury.bigbrother.core.domain.GetAppVisibilityUseCase
import li.mercury.bigbrother.core.model.AppIconSource
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxFile
import li.mercury.bigbrother.core.model.SandboxFileKind
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxStorageSummary
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.repository.TestAppInfoRepository
import li.mercury.bigbrother.core.testing.repository.TestSandboxRepository
import li.mercury.bigbrother.core.testing.repository.TestSandboxStorageRepository
import li.mercury.bigbrother.core.testing.repository.TestUserDataRepository
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JailSettingsViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val sandboxRepository = TestSandboxRepository(
        apps = listOf(
            sandboxed(10156, "com.example.notes", enabled = true),
            sandboxed(10187, "com.example.weather", enabled = true),
            sandboxed(10204, "com.example.shopping", enabled = false),
        ),
    )

    private val storageRepository = TestSandboxStorageRepository()
    private val appInfoRepository = TestAppInfoRepository()
    private val userDataRepository = TestUserDataRepository()

    private fun TestScope.viewModel(): JailSettingsViewModel {
        val viewModel = JailSettingsViewModel(
            sandboxRepository,
            storageRepository,
            appInfoRepository,
            GetAppVisibilityUseCase(userDataRepository, ownPackage = "li.mercury.bigbrother"),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        viewModel.refresh()
        return viewModel
    }

    @Test
    fun givenNothingSet_whenLoaded_thenEveryItemOnAndIsolatedAppsCounted() = runTest {
        val viewModel = viewModel()

        assertEquals(SandboxItem.entries.associateWith { it.default }, viewModel.uiState.value.global)
        assertEquals(2, viewModel.uiState.value.isolated)
    }

    @Test
    fun givenItemOn_whenTurnedOffAndChosenAgain_thenGlobalModeFollows() = runTest {
        val viewModel = viewModel()

        viewModel.setOn(SandboxItem.CLIPBOARD_ACCOUNTS, on = false)
        assertEquals(SandboxMode.OFF, viewModel.uiState.value.global?.get(SandboxItem.CLIPBOARD_ACCOUNTS))

        viewModel.choose(SandboxItem.LOCATION, SandboxMode.COARSE)
        assertEquals(SandboxMode.COARSE, viewModel.uiState.value.global?.get(SandboxItem.LOCATION))
    }

    @Test
    fun givenMicrophoneOn_whenOnlyWhileInUseChosenThenTurnedOff_thenGlobalModeFollows() = runTest {
        val viewModel = viewModel()

        viewModel.choose(SandboxItem.MICROPHONE, SandboxMode.FOREGROUND)
        assertEquals(SandboxMode.FOREGROUND, viewModel.uiState.value.global?.get(SandboxItem.MICROPHONE))

        viewModel.setOn(SandboxItem.MICROPHONE, on = false)
        assertEquals(SandboxMode.OFF, viewModel.uiState.value.global?.get(SandboxItem.MICROPHONE))
    }

    @Test
    fun givenStorageOn_whenSelectedPhotosChosen_thenGlobalModeFollows() = runTest {
        val viewModel = viewModel()

        viewModel.choose(SandboxItem.STORAGE, SandboxMode.SELECTED_PHOTOS)
        assertEquals(SandboxMode.SELECTED_PHOTOS, viewModel.uiState.value.global?.get(SandboxItem.STORAGE))
    }

    @Test
    fun givenStrictDefaults_whenBalancedPresetApplied_thenUpdatesChangedItemsAtomicallyAndLeavesNetworkAlone() = runTest {
        sandboxRepository.setGlobal(mapOf(SandboxItem.NETWORK to SandboxMode.ON))
        sandboxRepository.setGlobalCalls.clear()
        val viewModel = viewModel()

        viewModel.applyPreset(GlobalPreset.BALANCED, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)

        assertEquals(
            listOf(
                mapOf(
                    SandboxItem.STORAGE to SandboxMode.SELECTED_PHOTOS,
                    SandboxItem.LOCATION to SandboxMode.FOREGROUND,
                    SandboxItem.CAMERA to SandboxMode.FOREGROUND,
                    SandboxItem.MICROPHONE to SandboxMode.FOREGROUND,
                ),
            ),
            sandboxRepository.setGlobalCalls,
        )
        assertEquals(SandboxMode.ON, viewModel.uiState.value.global?.get(SandboxItem.NETWORK))
        assertFalse(viewModel.uiState.value.applyingPreset)

        // Re-applying the active preset performs no additional root call.
        viewModel.applyPreset(GlobalPreset.BALANCED, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        assertEquals(1, sandboxRepository.setGlobalCalls.size)

        viewModel.applyPreset(GlobalPreset.STRICT, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        assertEquals(2, sandboxRepository.setGlobalCalls.size)
        assertEquals(SandboxMode.ON, viewModel.uiState.value.global?.get(SandboxItem.STORAGE))
        assertEquals(SandboxMode.ON, viewModel.uiState.value.global?.get(SandboxItem.CAMERA))
        assertEquals(SandboxMode.ON, viewModel.uiState.value.global?.get(SandboxItem.NETWORK))
    }

    @Test
    fun givenPresetWriteFailure_whenBalancedApplied_thenSurfacesErrorAndClearsApplyingFlag() = runTest {
        val viewModel = viewModel()
        sandboxRepository.failure = RecordsException.CommandFailed()

        viewModel.applyPreset(GlobalPreset.BALANCED, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)

        assertFalse(viewModel.uiState.value.applyingPreset)
        assertEquals(LoadFailure.Operation.COMMAND_FAILED, viewModel.uiState.value.error)
    }

    @Test
    fun givenInFlightGlobalWrite_whenPresetApplied_thenComputesDiffAfterPreviousWriteCompletes() = runTest {
        val gate = CompletableDeferred<Unit>()
        val gatedRepo = object : SandboxRepository by sandboxRepository {
            var blockNext = false
            override suspend fun setGlobal(changes: Map<SandboxItem, SandboxMode>) {
                if (blockNext) {
                    blockNext = false
                    gate.await()
                }
                sandboxRepository.setGlobal(changes)
            }
        }
        val viewModel = JailSettingsViewModel(
            gatedRepo,
            storageRepository,
            appInfoRepository,
            GetAppVisibilityUseCase(userDataRepository, ownPackage = "li.mercury.bigbrother"),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        viewModel.refresh()

        gatedRepo.blockNext = true
        viewModel.setOn(SandboxItem.CONTACTS, on = false)
        viewModel.applyPreset(GlobalPreset.STRICT, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)

        gate.complete(Unit)

        assertEquals(SandboxMode.ON, viewModel.uiState.value.global?.get(SandboxItem.CONTACTS))
        assertFalse(viewModel.uiState.value.applyingPreset)
    }

    @Test
    fun givenAutoIsolateOff_whenTurnedOnAndOff_thenStateFollows() = runTest {
        val viewModel = viewModel()
        assertFalse(viewModel.uiState.value.autoIsolate)

        viewModel.setAutoIsolate(on = true)
        assertTrue(viewModel.uiState.value.autoIsolate)

        viewModel.setAutoIsolate(on = false)
        assertFalse(viewModel.uiState.value.autoIsolate)
    }

    @Test
    fun givenOutdatedModule_whenAutoIsolateTurnedOn_thenToldAndStillOff() = runTest {
        val viewModel = viewModel()
        sandboxRepository.failure = RecordsException.ModuleOutdated()

        viewModel.setAutoIsolate(on = true)

        assertFalse(viewModel.uiState.value.autoIsolate)
        assertEquals(LoadFailure.ModuleOutdated, viewModel.uiState.value.error)
    }

    @Test
    fun givenNewAppsNotIsolatedYet_whenLoaded_thenStatusSaysHowMany() = runTest {
        sandboxRepository.status = sandboxRepository.status.copy(
            newAppsPending = 2,
            newAppsHeld = true,
        )

        val viewModel = viewModel()

        assertEquals(2, viewModel.uiState.value.status?.newAppsPending)
        assertEquals(true, viewModel.uiState.value.status?.newAppsHeld)
    }

    @Test
    fun givenIsolatedApps_whenAllReleased_thenNoneIsolated() = runTest {
        val viewModel = viewModel()

        viewModel.releaseAll()

        assertEquals(0, viewModel.uiState.value.isolated)
        assertEquals(0, viewModel.uiState.value.notReleased)
    }

    @Test
    fun givenAppDaemonCannotRelease_whenAllReleased_thenToldHowManyAreLeft() = runTest {
        sandboxRepository.releaseAllLeaves = 1
        val viewModel = viewModel()

        viewModel.releaseAll()

        assertEquals(1, viewModel.uiState.value.isolated)
        assertEquals(1, viewModel.uiState.value.notReleased)
        viewModel.dismissError()
        assertEquals(0, viewModel.uiState.value.notReleased)
    }

    @Test
    fun givenListUnreadableAfterwards_whenAllReleased_thenToldHowManyAreLeftWithoutError() = runTest {
        sandboxRepository.releaseAllLeaves = 1
        val viewModel = viewModel()
        sandboxRepository.refreshFailure = RecordsException.CommandFailed()

        viewModel.releaseAll()

        assertEquals(1, viewModel.uiState.value.notReleased)
        assertNull(viewModel.uiState.value.error)
    }

    @Test
    fun givenAppOpsUnavailable_whenAChangeRestartsTheHelper_thenShowsTheCurrentStatus() = runTest {
        sandboxRepository.status = sandboxRepository.status.copy(appOps = false)
        val viewModel = viewModel()
        assertEquals(setOf(SandboxPart.APP_OPS), viewModel.uiState.value.status?.unmet(SandboxItem.CONTACTS))

        sandboxRepository.status = sandboxRepository.status.copy(appOps = true)
        viewModel.setOn(SandboxItem.CAMERA, on = true)

        assertEquals(emptySet(), viewModel.uiState.value.status?.unmet(SandboxItem.CONTACTS))
    }

    @Test
    fun givenAppOpsNotHeld_whenAllReleased_thenNoLongerTold() = runTest {
        sandboxRepository.status = sandboxRepository.status.copy(appOps = false)
        val viewModel = viewModel()
        assertEquals(setOf(SandboxPart.APP_OPS), viewModel.uiState.value.status?.unmet(SandboxItem.CONTACTS))

        viewModel.releaseAll()

        assertEquals(true, viewModel.uiState.value.status?.appOps)
        assertEquals(emptySet(), viewModel.uiState.value.status?.unmet(SandboxItem.CONTACTS))
    }

    @Test
    fun givenReleasedAppsWithSavedFiles_whenLoaded_thenAggregatesReleasedStorageOnly() = runTest {
        storageRepository.setAppFiles(
            uid = 10156,
            packageName = "com.example.notes",
            enabled = true,
            files = listOf(SandboxFile("Pictures/isolated.jpg", 999, 1_700_000_000L, SandboxFileKind.IMAGE)),
        )
        storageRepository.setAppFiles(
            uid = 10204,
            packageName = "com.example.shopping",
            enabled = false,
            files = listOf(
                SandboxFile("Download/receipt.pdf", 4000, 1_700_000_000L, SandboxFileKind.DOCUMENT),
                SandboxFile("Pictures/item.jpg", 1000, 1_700_000_100L, SandboxFileKind.IMAGE),
            ),
        )

        val viewModel = viewModel()

        assertEquals(1, viewModel.uiState.value.releasedStorageApps)
        assertEquals(2, viewModel.uiState.value.releasedStorageFiles)
        assertEquals(5000L, viewModel.uiState.value.releasedStorageBytes)
        assertFalse(viewModel.uiState.value.storageLocked)
    }

    @Test
    fun givenLockedUsersInSummary_whenLoaded_thenReportsStorageLocked() = runTest {
        storageRepository.summary = SandboxStorageSummary(lockedUsers = setOf(10))

        val viewModel = viewModel()

        assertTrue(viewModel.uiState.value.storageLocked)
        assertEquals(0, viewModel.uiState.value.releasedStorageApps)
    }

    @Test
    fun givenReleasedSystemApp_whenShowSystemAppsToggled_thenTotalsFollowVisibility() = runTest {
        val sysPkg = "com.example.sysapp"
        appInfoRepository.apps += sysPkg to AppInfo("System App", AppIconSource(sysPkg, 10299, 0L), isSystem = true)
        storageRepository.setAppFiles(
            uid = 10299,
            packageName = sysPkg,
            enabled = false,
            files = listOf(SandboxFile("Download/a.bin", 512, 1_700_000_000L, SandboxFileKind.OTHER)),
        )

        val viewModel = viewModel()
        assertEquals(0, viewModel.uiState.value.releasedStorageApps)

        userDataRepository.setShowSystemApps(true)
        assertEquals(1, viewModel.uiState.value.releasedStorageApps)
        assertEquals(512L, viewModel.uiState.value.releasedStorageBytes)
    }

    @Test
    fun givenCrossUserReleasedSystemApp_whenShowSystemAppsToggled_thenTotalsFollowVisibility() = runTest {
        val workSysPkg = "com.example.worksys"
        appInfoRepository.systemPackages += workSysPkg
        storageRepository.setAppFiles(
            uid = 1_010_299,
            packageName = workSysPkg,
            enabled = false,
            files = listOf(SandboxFile("Download/a.bin", 1024, 1_700_000_000L, SandboxFileKind.OTHER)),
        )

        val viewModel = viewModel()
        assertEquals(0, viewModel.uiState.value.releasedStorageApps)

        userDataRepository.setShowSystemApps(true)
        assertEquals(1, viewModel.uiState.value.releasedStorageApps)
        assertEquals(1024L, viewModel.uiState.value.releasedStorageBytes)
    }

    @Test
    fun givenStorageReadFailure_whenRefreshed_thenClearsStaleTotalsAndSurfacesFailure() = runTest {
        storageRepository.setAppFiles(
            uid = 10204,
            packageName = "com.example.shopping",
            enabled = false,
            files = listOf(SandboxFile("Download/receipt.pdf", 4000, 1_700_000_000L, SandboxFileKind.DOCUMENT)),
        )
        val viewModel = viewModel()
        assertEquals(1, viewModel.uiState.value.releasedStorageApps)

        storageRepository.summaryFailure = RecordsException.CommandFailed(LoadFailure.Operation.DATABASE_BUSY)
        viewModel.refresh()

        assertEquals(0, viewModel.uiState.value.releasedStorageApps)
        assertEquals(LoadFailure.Operation.DATABASE_BUSY, viewModel.uiState.value.releasedStorageFailure)
    }
}
