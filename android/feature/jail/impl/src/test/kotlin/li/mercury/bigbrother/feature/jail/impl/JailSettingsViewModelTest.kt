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
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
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
import li.mercury.bigbrother.core.data.repository.SandboxRepository
import li.mercury.bigbrother.core.domain.GetAppVisibilityUseCase
import li.mercury.bigbrother.core.model.AppIconSource
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.Chip
import li.mercury.bigbrother.core.model.ClipboardDecision
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxFile
import li.mercury.bigbrother.core.model.SandboxFileKind
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.model.SandboxStorageSummary
import li.mercury.bigbrother.core.model.UserData
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.repository.TestAppInfoRepository
import li.mercury.bigbrother.core.testing.repository.TestHookStatusRepository
import li.mercury.bigbrother.core.testing.repository.TestSandboxRepository
import li.mercury.bigbrother.core.testing.repository.TestSandboxStorageRepository
import li.mercury.bigbrother.core.testing.repository.TestUserDataRepository
import li.mercury.bigbrother.core.ui.GlobalPreset
import li.mercury.bigbrother.core.ui.ITEM_ORDER
import li.mercury.bigbrother.core.ui.matchingGlobalPreset
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
    private val userDataRepository = TestUserDataRepository(UserData(showSystemApps = false))

    private fun TestScope.mutations(repo: SandboxRepository = sandboxRepository): JailGlobalMutations {
        val appScope = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + UnconfinedTestDispatcher(testScheduler))
        return JailGlobalMutations(repo, appScope)
    }

    private val hookStatusRepository = TestHookStatusRepository()

    private fun TestScope.viewModel(
        repo: SandboxRepository = sandboxRepository,
        globalMutations: JailGlobalMutations = mutations(repo),
    ): JailSettingsViewModel {
        val viewModel = JailSettingsViewModel(
            repo,
            storageRepository,
            appInfoRepository,
            GetAppVisibilityUseCase(userDataRepository, ownPackage = "li.mercury.bigbrother"),
            globalMutations,
            hookStatusRepository,
            UnconfinedTestDispatcher(testScheduler),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        viewModel.refresh()
        return viewModel
    }

    @Test
    fun givenProcessorMode_whenPresetApplied_thenKeepsAChosenChipAndTurnsAnOffItemOn() {
        val item = SandboxItem.CPU_INFO
        val chosen = SandboxMode.showing(Chip.entries.first { it != Chip.DEFAULT })
        for (preset in GlobalPreset.entries) {
            assertEquals(preset.modes() + (item to chosen), preset.changes(mapOf(item to chosen)))
            assertEquals(preset.modes(), preset.changes(mapOf(item to SandboxMode.OFF)))
            assertEquals(preset.modes(), preset.changes(emptyMap()))
        }
    }

    @Test
    fun givenNothingSet_whenLoaded_thenEveryItemOnAndIsolatedAppsCounted() = runTest {
        val viewModel = viewModel()

        assertEquals(SandboxItem.entries.associateWith { it.default }, viewModel.uiState.value.global)
        assertEquals(2, viewModel.uiState.value.isolated)
    }

    @Test
    fun givenFailedVisibilitySave_whenRetrying_thenReportsToPickerAndWritesOnlyTheSelection() = runTest {
        val viewModel = viewModel()
        val selection = SandboxMode.Allow(setOf("com.example.notes"))
        val results = mutableListOf<LoadFailure?>()
        sandboxRepository.failure = RecordsException.NoRoot()
        viewModel.saveSelection(SandboxItem.INSTALLED_APPS, selection) { results += it }
        assertNull(viewModel.uiState.value.error)
        sandboxRepository.failure = null
        viewModel.saveSelection(SandboxItem.INSTALLED_APPS, selection) { results += it }
        assertEquals(listOf<LoadFailure?>(LoadFailure.NoRoot, null), results)
        assertEquals(listOf(mapOf<SandboxItem, SandboxMode>(SandboxItem.INSTALLED_APPS to selection)), sandboxRepository.setGlobalCalls)
    }

    @Test
    fun givenGlobalContactSelection_whenSaved_thenOnlyContactsChangeUntilPresetReset() = runTest {
        val viewModel = viewModel()
        val mode = requireNotNull(SandboxMode.SelectedContacts.parse("selected:1." + "a".repeat(32)))
        viewModel.saveSelection(SandboxItem.CONTACTS, mode) { assertNull(it) }
        assertEquals(listOf(mapOf<SandboxItem, SandboxMode>(SandboxItem.CONTACTS to mode)), sandboxRepository.setGlobalCalls)
        assertEquals(mode, viewModel.uiState.value.global?.get(SandboxItem.CONTACTS))
        viewModel.applyPreset(GlobalPreset.BALANCED)
        assertEquals(SandboxMode.ON, viewModel.uiState.value.global?.get(SandboxItem.CONTACTS))
    }

    @Test
    fun givenGlobalVisibleApps_whenAnUnrelatedItemChanges_thenTheSelectionIsKeptUntilPresetReset() = runTest {
        val viewModel = viewModel()
        val item = SandboxItem.INSTALLED_APPS
        val selection = SandboxMode.Allow(setOf("com.example.notes"))
        viewModel.choose(item, selection)
        viewModel.setOn(SandboxItem.CAMERA, false)
        assertEquals(selection, viewModel.uiState.value.global?.get(item))
        viewModel.applyPreset(GlobalPreset.STRICT)
        assertEquals(SandboxMode.ON, viewModel.uiState.value.global?.get(item))
    }

    @Test
    fun givenProcessorOff_whenChipsAreChosen_thenEachTurnsItOnInOneWrite() = runTest {
        val item = SandboxItem.CPU_INFO
        val viewModel = viewModel()
        viewModel.setOn(item, on = false)
        sandboxRepository.setGlobalCalls.clear()

        viewModel.choose(SandboxItem.CPU_INFO, SandboxMode.showing(OTHER_CHIP))
        viewModel.choose(SandboxItem.CPU_INFO, SandboxMode.showing(Chip.DEFAULT))

        assertEquals(listOf(mapOf(item to SandboxMode.showing(OTHER_CHIP)), mapOf(item to SandboxMode.ON)), sandboxRepository.setGlobalCalls)
    }

    @Test
    fun givenChosenChip_whenPresetApplied_thenTheChipStays() = runTest {
        val item = SandboxItem.CPU_INFO
        val viewModel = viewModel()
        viewModel.choose(SandboxItem.CPU_INFO, SandboxMode.showing(OTHER_CHIP))

        viewModel.applyPreset(GlobalPreset.BALANCED)

        assertEquals(SandboxMode.showing(OTHER_CHIP), viewModel.uiState.value.global?.get(item))
        assertEquals(GlobalPreset.BALANCED, matchingGlobalPreset(checkNotNull(viewModel.uiState.value.global)))
    }

    @Test
    fun givenPresetInFlight_whenProcessorEdited_thenOnlyTurningItOffUnchecksThePreset() = runTest {
        val gate = CompletableDeferred<Unit>()
        val gatedRepo = object : SandboxRepository by sandboxRepository {
            override suspend fun setGlobal(changes: Map<SandboxItem, SandboxMode>) {
                gate.await()
                sandboxRepository.setGlobal(changes)
            }
        }
        val viewModel = viewModel(gatedRepo)
        viewModel.applyPreset(GlobalPreset.BALANCED)

        viewModel.choose(SandboxItem.CPU_INFO, SandboxMode.showing(OTHER_CHIP))
        assertEquals(PendingPreset.Selected(GlobalPreset.BALANCED), viewModel.uiState.value.pendingPreset)
        viewModel.setOn(SandboxItem.CPU_INFO, on = false)
        assertEquals(PendingPreset.Custom, viewModel.uiState.value.pendingPreset)

        gate.complete(Unit)
        assertEquals(SandboxMode.OFF, viewModel.uiState.value.global?.get(SandboxItem.CPU_INFO))
    }

    @Test
    fun givenItemOn_whenTurnedOffAndChosenAgain_thenGlobalModeFollows() = runTest {
        val viewModel = viewModel()

        viewModel.setOn(SandboxItem.CLIPBOARD, on = false)
        assertEquals(SandboxMode.OFF, viewModel.uiState.value.global?.get(SandboxItem.CLIPBOARD))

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
    fun givenStorageOn_whenPhotosChosen_thenGlobalModeFollows() = runTest {
        val viewModel = viewModel()

        viewModel.choose(SandboxItem.STORAGE, SandboxMode.PHOTOS)
        assertEquals(SandboxMode.PHOTOS, viewModel.uiState.value.global?.get(SandboxItem.STORAGE))
    }

    @Test
    fun givenNetworkAllowed_whenBlockNetworkSwitchedOn_thenGlobalNetworkIsBlocked() = runTest {
        val viewModel = viewModel()

        viewModel.setOn(SandboxItem.NETWORK, on = true)
        assertEquals(SandboxMode.ON, viewModel.uiState.value.global?.get(SandboxItem.NETWORK))

        viewModel.setOn(SandboxItem.NETWORK, on = false)
        assertEquals(SandboxMode.OFF, viewModel.uiState.value.global?.get(SandboxItem.NETWORK))
    }

    @Test
    fun givenStrictDefaults_whenBalancedPresetApplied_thenSendsFullPresetMapAndLeavesNetworkAlone() = runTest {
        sandboxRepository.setGlobal(mapOf(SandboxItem.NETWORK to SandboxMode.ON))
        sandboxRepository.setGlobalCalls.clear()
        val viewModel = viewModel()

        viewModel.applyPreset(GlobalPreset.BALANCED, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)

        assertEquals(
            listOf(GlobalPreset.BALANCED.modes(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)),
            sandboxRepository.setGlobalCalls,
        )
        assertEquals(SandboxMode.ON, viewModel.uiState.value.global?.get(SandboxItem.NETWORK))
        assertFalse(viewModel.uiState.value.applyingPreset)

        // Applying Strict sends all ITEM_ORDER items (without network) so stale caches cannot miss overrides.
        viewModel.applyPreset(GlobalPreset.STRICT, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        assertEquals(
            GlobalPreset.STRICT.modes(Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
            sandboxRepository.setGlobalCalls.last(),
        )
        assertEquals(SandboxMode.ON, viewModel.uiState.value.global?.get(SandboxItem.STORAGE))
        assertEquals(SandboxMode.ON, viewModel.uiState.value.global?.get(SandboxItem.CAMERA))
        assertEquals(SandboxMode.ON, viewModel.uiState.value.global?.get(SandboxItem.NETWORK))
    }

    @Test
    fun givenPresetWriteFailure_whenBalancedApplied_thenShowsPendingPresetOnlyAndRollsBackOnFailure() = runTest {
        val gate = CompletableDeferred<Unit>()
        val gatedRepo = object : SandboxRepository by sandboxRepository {
            override suspend fun setGlobal(changes: Map<SandboxItem, SandboxMode>) {
                gate.await()
                throw RecordsException.CommandFailed()
            }
        }
        val viewModel = viewModel(gatedRepo)

        viewModel.applyPreset(GlobalPreset.BALANCED, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)

        // Pending preset updates the preset selector immediately while item rows remain driven by readback.
        assertTrue(viewModel.uiState.value.applyingPreset)
        assertEquals(PendingPreset.Selected(GlobalPreset.BALANCED), viewModel.uiState.value.pendingPreset)
        assertEquals(
            GlobalPreset.STRICT,
            matchingGlobalPreset(checkNotNull(viewModel.uiState.value.global), Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
        )

        gate.complete(Unit)

        assertFalse(viewModel.uiState.value.applyingPreset)
        assertEquals(PendingPreset.None, viewModel.uiState.value.pendingPreset)
        assertEquals(
            GlobalPreset.STRICT,
            matchingGlobalPreset(checkNotNull(viewModel.uiState.value.global), Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
        )
        assertEquals(LoadFailure.Operation.COMMAND_FAILED, viewModel.uiState.value.error)
    }

    @Test
    fun givenPresetInFlight_whenAnotherPresetAndManualEditQueued_thenExecutesInUserOrder() = runTest {
        val firstGate = CompletableDeferred<Unit>()
        var callCount = 0
        val gatedRepo = object : SandboxRepository by sandboxRepository {
            override suspend fun setGlobal(changes: Map<SandboxItem, SandboxMode>) {
                if (++callCount == 1) firstGate.await()
                sandboxRepository.setGlobal(changes)
            }
        }
        val viewModel = viewModel(gatedRepo)

        viewModel.applyPreset(GlobalPreset.BALANCED, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        assertEquals(PendingPreset.Selected(GlobalPreset.BALANCED), viewModel.uiState.value.pendingPreset)

        viewModel.applyPreset(GlobalPreset.STRICT, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        assertEquals(PendingPreset.Selected(GlobalPreset.STRICT), viewModel.uiState.value.pendingPreset)

        // Unrelated network edits keep the pending preset selected.
        viewModel.setOn(SandboxItem.NETWORK, on = true)
        assertEquals(PendingPreset.Selected(GlobalPreset.STRICT), viewModel.uiState.value.pendingPreset)

        // Queuing a manual edit to a preset item switches the pending card state to Custom so the saved preset stays re-selectable.
        viewModel.setOn(SandboxItem.CAMERA, on = false)
        assertEquals(PendingPreset.Custom, viewModel.uiState.value.pendingPreset)

        firstGate.complete(Unit)

        assertFalse(viewModel.uiState.value.applyingPreset)
        assertEquals(PendingPreset.None, viewModel.uiState.value.pendingPreset)
        assertEquals(
            listOf(
                GlobalPreset.BALANCED.modes(Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
                GlobalPreset.STRICT.modes(Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
                mapOf(SandboxItem.NETWORK to SandboxMode.ON),
                mapOf(SandboxItem.CAMERA to SandboxMode.OFF),
            ),
            sandboxRepository.setGlobalCalls,
        )
        assertEquals(SandboxMode.ON, viewModel.uiState.value.global?.get(SandboxItem.NETWORK))
        assertEquals(SandboxMode.OFF, viewModel.uiState.value.global?.get(SandboxItem.CAMERA))
        assertNull(matchingGlobalPreset(checkNotNull(viewModel.uiState.value.global), Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
    }

    @Test
    fun givenQueuedPreset_whenSettingsReopened_thenSharedQueuePreservesWriteOrder() = runTest {
        val autoGate = CompletableDeferred<Unit>()
        val gatedRepo = object : SandboxRepository by sandboxRepository {
            override suspend fun setAutoIsolate(on: Boolean) {
                autoGate.await()
                sandboxRepository.setAutoIsolate(on)
            }
        }
        val sharedMutations = mutations(gatedRepo)
        val firstStore = ViewModelStore()
        val firstViewModel = viewModel(gatedRepo, sharedMutations)
        firstStore.put("jail-settings", firstViewModel)

        firstViewModel.setAutoIsolate(on = true)
        firstViewModel.applyPreset(GlobalPreset.BALANCED, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)

        // Leaving and reopening Jail settings shares the queue so Strict cannot be overtaken by Balanced.
        firstStore.clear()
        val reopenedViewModel = viewModel(gatedRepo, sharedMutations)
        assertEquals(PendingPreset.Selected(GlobalPreset.BALANCED), reopenedViewModel.uiState.value.pendingPreset)

        reopenedViewModel.applyPreset(GlobalPreset.STRICT, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        assertEquals(PendingPreset.Selected(GlobalPreset.STRICT), reopenedViewModel.uiState.value.pendingPreset)

        autoGate.complete(Unit)

        assertEquals(
            listOf(GlobalPreset.STRICT.modes(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)),
            sandboxRepository.setGlobalCalls,
        )
        assertEquals(
            GlobalPreset.STRICT,
            matchingGlobalPreset(checkNotNull(sandboxRepository.global.value), Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
        )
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
        val viewModel = viewModel(gatedRepo)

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
    fun givenStatusUnreadable_whenAnotherPageReadsIt_thenTheFailureIsGone() = runTest {
        var failing = true
        val repository = object : SandboxRepository by sandboxRepository {
            override suspend fun refreshStatus() {
                if (failing) throw RecordsException.CommandFailed()
                sandboxRepository.refreshStatus()
            }
        }
        val viewModel = viewModel(repository)
        assertNotNull(viewModel.uiState.value.failure)

        failing = false
        repository.refreshStatus()

        assertNull(viewModel.uiState.value.failure)
        assertNotNull(viewModel.uiState.value.status)
    }

    @Test
    fun givenNewAppsNotIsolatedYet_whenLoaded_thenStatusSaysHowMany() = runTest {
        sandboxRepository.deviceStatus = sandboxRepository.deviceStatus.copy(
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
        sandboxRepository.deviceStatus = sandboxRepository.deviceStatus.copy(appOps = false)
        val viewModel = viewModel()
        assertEquals(setOf(SandboxPart.APP_OPS), viewModel.uiState.value.status?.unmet(SandboxItem.CONTACTS))

        sandboxRepository.deviceStatus = sandboxRepository.deviceStatus.copy(appOps = true)
        viewModel.setOn(SandboxItem.CAMERA, on = true)

        assertEquals(emptySet(), viewModel.uiState.value.status?.unmet(SandboxItem.CONTACTS))
    }

    @Test
    fun givenAppOpsNotHeld_whenAllReleased_thenNoLongerTold() = runTest {
        sandboxRepository.deviceStatus = sandboxRepository.deviceStatus.copy(appOps = false)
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

    @Test
    fun givenRememberedClipboardChoices_whenClearingSingleOrAll_thenPreservesCustomAndGlobalInheritance() = runTest {
        val repo = TestSandboxRepository(
            apps = listOf(
                sandboxed(10156, "com.example.notes", enabled = true).copy(
                    settings = emptyMap(),
                    items = mapOf(SandboxItem.CLIPBOARD to SandboxMode.ASK),
                    clipboardDecision = ClipboardDecision(allowed = true, untilElapsedMillis = 0L),
                    clipboardWriteDecision = ClipboardDecision(allowed = false, untilElapsedMillis = 0L),
                ),
                sandboxed(10187, "com.example.weather", enabled = true).copy(
                    settings = mapOf(SandboxItem.CLIPBOARD to SandboxMode.ASK),
                    items = mapOf(SandboxItem.CLIPBOARD to SandboxMode.ASK),
                    clipboardWriteDecision = ClipboardDecision(allowed = false, untilElapsedMillis = 60_000L),
                ),
                sandboxed(10204, "com.example.shopping", enabled = false).copy(
                    items = mapOf(SandboxItem.CLIPBOARD to SandboxMode.ASK),
                    clipboardDecision = ClipboardDecision(allowed = true, untilElapsedMillis = 0L),
                ),
            ),
            global = SandboxItem.entries.associateWith { it.default } + (SandboxItem.CLIPBOARD to SandboxMode.ASK),
        )
        appInfoRepository.apps += "com.example.notes" to AppInfo("Notes", AppIconSource("com.example.notes", 10156, 0L), isSystem = false)
        appInfoRepository.apps += "com.example.weather" to AppInfo("Weather", AppIconSource("com.example.weather", 10187, 0L), isSystem = false)

        val viewModel = viewModel(repo)
        val remembered = viewModel.uiState.value.rememberedClipboard
        assertEquals(listOf("Notes", "Weather"), remembered.map { it.label })
        assertNull(remembered[0].customMode)
        assertEquals(ClipboardDecision(allowed = true, untilElapsedMillis = 0L), remembered[0].decisions.read)
        assertEquals(ClipboardDecision(allowed = false, untilElapsedMillis = 0L), remembered[0].decisions.write)
        assertEquals(SandboxMode.ASK, remembered[1].customMode)
        assertNull(remembered[1].decisions.read)
        assertEquals(ClipboardDecision(allowed = false, untilElapsedMillis = 60_000L), remembered[1].decisions.write)

        viewModel.clearClipboardChoice(remembered[0])
        assertEquals(
            listOf(mapOf<SandboxItem, SandboxMode?>(SandboxItem.CLIPBOARD to null)),
            repo.setItemsCalls,
        )

        repo.setItemsCalls.clear()
        viewModel.clearAllClipboardChoices()
        assertEquals(
            listOf(
                mapOf<SandboxItem, SandboxMode?>(SandboxItem.CLIPBOARD to null),
                mapOf<SandboxItem, SandboxMode?>(SandboxItem.CLIPBOARD to SandboxMode.ASK),
            ),
            repo.setItemsCalls,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun givenRefreshBeforeSubscriptionAndAfterTimeout_whenSubscribed_thenLoadsReleasedStorageSummary() = runTest {
        storageRepository.setAppFiles(
            uid = 10181,
            packageName = "com.example.early",
            enabled = false,
            files = listOf(SandboxFile("Download/a.txt", 128, 1_763_390_000L, SandboxFileKind.DOCUMENT)),
        )
        var summaryCalls = 0
        storageRepository.onGetSummary = { summaryCalls++ }
        val viewModel = JailSettingsViewModel(
            sandboxRepository,
            storageRepository,
            appInfoRepository,
            GetAppVisibilityUseCase(userDataRepository, ownPackage = "li.mercury.bigbrother"),
            mutations(),
            hookStatusRepository,
            UnconfinedTestDispatcher(testScheduler),
        )
        viewModel.refresh()
        assertEquals(0, summaryCalls)
        val firstJob = launch(StandardTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        advanceUntilIdle()
        assertEquals(1, summaryCalls)
        assertEquals(1, viewModel.uiState.value.releasedStorageApps)

        firstJob.cancel()
        advanceTimeBy(6_000)
        runCurrent()
        storageRepository.clearFiles(10181, "com.example.early", paths = null)
        sandboxRepository.refreshFailure = RecordsException.CommandFailed()
        assertEquals(1, summaryCalls)
        val secondJob = launch(StandardTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        runCurrent()
        assertEquals(1, summaryCalls)
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(2, summaryCalls)
        assertEquals(0, viewModel.uiState.value.releasedStorageApps)
        secondJob.cancel()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun givenSlowRefreshStatusAndLaterMutationStatus_whenCompletingOutOfOrder_thenNewerStatusWins() = runTest {
        val firstStatusGate = CompletableDeferred<SandboxStatus>()
        val newerStatus = SandboxStatus(
            gate = true,
            appOps = true,
            androidIdHook = true,
            appListHook = true,
            uriGrantsHook = true,
            adIdHook = true,
            permissionsHook = true,
        )
        val staleStatus = newerStatus.copy(appOps = false)
        var statusCall = 0
        val base = TestSandboxRepository(apps = listOf(sandboxed(10156, "com.example.notes", enabled = true)))
        val repo = object : SandboxRepository by base {
            override val status = MutableStateFlow<SandboxStatus?>(null)

            override suspend fun refreshStatus() {
                status.value = if (++statusCall == 1) firstStatusGate.await() else newerStatus
            }
        }
        val backgroundMutations = JailGlobalMutations(
            repo,
            CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) + StandardTestDispatcher(testScheduler)),
        )
        val viewModel = JailSettingsViewModel(
            repo,
            storageRepository,
            appInfoRepository,
            GetAppVisibilityUseCase(userDataRepository, ownPackage = "li.mercury.bigbrother"),
            backgroundMutations,
            hookStatusRepository,
            UnconfinedTestDispatcher(testScheduler),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.refresh()
        viewModel.setOn(SandboxItem.CAMERA, on = false)
        runCurrent()
        assertEquals(newerStatus, viewModel.uiState.value.status)

        // Complete the older read after the mutation has refreshed the status.
        firstStatusGate.complete(staleStatus)
        advanceUntilIdle()
        assertEquals(newerStatus, viewModel.uiState.value.status)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun givenSubscribedBeforeRefresh_whenRefreshed_thenLoadsReleasedStorageOnce() = runTest {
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
        val viewModel = JailSettingsViewModel(
            sandboxRepository,
            storageRepository,
            appInfoRepository,
            GetAppVisibilityUseCase(userDataRepository, ownPackage = "li.mercury.bigbrother"),
            mutations(),
            hookStatusRepository,
            UnconfinedTestDispatcher(testScheduler),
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
        assertEquals(1, viewModel.uiState.value.releasedStorageApps)
        job.cancel()
    }

    @Test
    fun givenAppInfoFailureForClipboardAndStorage_whenRefreshedAgain_thenKeepsStateAliveAndRecovers() = runTest {
        val repo = TestSandboxRepository(
            apps = listOf(
                sandboxed(10156, "com.example.notes", enabled = true).copy(
                    settings = mapOf(SandboxItem.CLIPBOARD to SandboxMode.ASK),
                    items = mapOf(SandboxItem.CLIPBOARD to SandboxMode.ASK),
                    clipboardDecision = ClipboardDecision(allowed = true, untilElapsedMillis = 0L),
                ),
            ),
        )
        storageRepository.setAppFiles(
            uid = 10181,
            packageName = "com.example.released",
            enabled = false,
            files = listOf(SandboxFile("Download/a.txt", 128, 1_763_390_000L, SandboxFileKind.DOCUMENT)),
        )
        appInfoRepository.apps += "com.example.notes" to AppInfo("Notes", AppIconSource("com.example.notes", 10156, 0L), isSystem = false)
        var failInfo = true
        val flakyInfo = object : AppInfoRepository by appInfoRepository {
            override suspend fun getAppInfo(packageNames: Collection<String>): Map<String, AppInfo> {
                if (failInfo) throw RecordsException.CommandFailed(LoadFailure.Operation.INSTALLED_APPS_UNAVAILABLE)
                return appInfoRepository.getAppInfo(packageNames)
            }
        }
        val viewModel = JailSettingsViewModel(
            repo,
            storageRepository,
            flakyInfo,
            GetAppVisibilityUseCase(userDataRepository, ownPackage = "li.mercury.bigbrother"),
            mutations(repo),
            hookStatusRepository,
            UnconfinedTestDispatcher(testScheduler),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.refresh()
        assertEquals(listOf("com.example.notes"), viewModel.uiState.value.rememberedClipboard.map { it.label })
        assertEquals(LoadFailure.Operation.INSTALLED_APPS_UNAVAILABLE, viewModel.uiState.value.releasedStorageFailure)

        failInfo = false
        viewModel.refresh()
        assertEquals(listOf("Notes"), viewModel.uiState.value.rememberedClipboard.map { it.label })
        assertNull(viewModel.uiState.value.releasedStorageFailure)
        assertEquals(1, viewModel.uiState.value.releasedStorageApps)
    }

    @Test
    fun givenIsolatedAppWithNetworkRules_whenLoaded_thenMarksNetworkBlockingUsed() = runTest {
        val repo = TestSandboxRepository(
            apps = listOf(
                sandboxed(10156, "com.example.notes", enabled = true).copy(networkRules = 2),
                sandboxed(10204, "com.example.shopping", enabled = false).copy(networkRules = 3),
            ),
        )
        val viewModel = viewModel(repo)
        assertTrue(viewModel.uiState.value.appBlocksNetwork)

        val disabledOnly = TestSandboxRepository(
            apps = listOf(
                sandboxed(10156, "com.example.notes", enabled = true),
                sandboxed(10204, "com.example.shopping", enabled = false).copy(networkRules = 3),
            ),
        )
        assertFalse(viewModel(disabledOnly).uiState.value.appBlocksNetwork)
    }
}
