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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.SandboxRepository
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.Chip
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxExportResult
import li.mercury.bigbrother.core.model.SandboxFile
import li.mercury.bigbrother.core.model.SandboxFileKind
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.repository.TestAccessRepository
import li.mercury.bigbrother.core.testing.repository.TestAppInfoRepository
import li.mercury.bigbrother.core.testing.repository.TestHookStatusRepository
import li.mercury.bigbrother.core.testing.repository.TestInstalledAppRepository
import li.mercury.bigbrother.core.testing.repository.TestNetworkRepository
import li.mercury.bigbrother.core.testing.repository.TestSandboxRepository
import li.mercury.bigbrother.core.testing.repository.TestSandboxStorageRepository
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.core.ui.dataCategories
import li.mercury.bigbrother.feature.jail.impl.network.emptyActivity
import li.mercury.bigbrother.feature.jail.impl.storage.AppStorageSummaryState
import li.mercury.bigbrother.feature.jail.impl.storage.ReleasePrompt
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JailAppViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val sandboxRepository = TestSandboxRepository(
        apps = listOf(sandboxed(UID, PACKAGE, enabled = true)),
        global = mapOf(SandboxItem.LOCATION to SandboxMode.COARSE, SandboxItem.CAMERA to SandboxMode.OFF),
    )
    private val installedAppRepository = TestInstalledAppRepository(
        permissions = mapOf(PACKAGE to setOf("android.permission.CAMERA")),
    )

    private val networkRepository = TestNetworkRepository(emptyActivity())
    private val storageRepository = TestSandboxStorageRepository()
    private val accessRepository = TestAccessRepository()

    private fun TestScope.viewModel(
        uid: Int = UID,
        packageName: String = PACKAGE,
        sandboxRepository: SandboxRepository = this@JailAppViewModelTest.sandboxRepository,
        applicationScope: CoroutineScope = backgroundScope + UnconfinedTestDispatcher(testScheduler),
    ): JailAppViewModel {
        val viewModel = JailAppViewModel(
            uid,
            packageName,
            sandboxRepository,
            storageRepository,
            TestAppInfoRepository(),
            installedAppRepository,
            networkRepository,
            accessRepository,
            TestHookStatusRepository(),
            applicationScope,
            currentUserId = 0,
            defaultDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        viewModel.refresh()
        return viewModel
    }

    private fun JailAppViewModel.app() = uiState.value.app!!

    @Test
    fun givenRecordsInLastDay_whenLoaded_thenLinkToRecordsKnowsWhatTheAppAccessed() = runTest {
        val summary = AppSummary(UID, PACKAGE, counts = mapOf(Category.PERSONAL to 3), lastSeen = 1, topics = listOf("contacts"))
        accessRepository.apps = listOf(AppSummary(UID + 1, "com.example.other", emptyMap(), 0), summary)

        val viewModel = viewModel()
        runCurrent()

        assertEquals(listOf(TimeRange.DAY), accessRepository.appRanges)
        assertEquals(listOf(DataCategory.CONTACTS), viewModel.uiState.value.records?.dataCategories())
    }

    @Test
    fun givenRecordsUnreadable_whenLoaded_thenPageStillLoadsWithoutThem() = runTest {
        accessRepository.failure = RecordsException.NoRoot()

        val viewModel = viewModel()
        runCurrent()

        assertNull(viewModel.uiState.value.records)
        assertNull(viewModel.uiState.value.failure)
        assertFalse(viewModel.uiState.value.loading)
    }

    @Test
    fun givenIsolatedApp_whenLoaded_thenGlobalModesApplyAndPermissionsKnown() = runTest {
        val viewModel = viewModel()

        assertEquals(SandboxMode.COARSE, viewModel.app().modeOf(SandboxItem.LOCATION))
        assertEquals(SandboxMode.ON, viewModel.app().modeOf(SandboxItem.CONTACTS))
        assertEquals(setOf("android.permission.CAMERA"), viewModel.uiState.value.requested)
        assertNull(viewModel.uiState.value.otherUser)
    }

    @Test
    fun givenAppOfOtherUserNotInstalledHere_whenLoaded_thenUserShownAndPermissionsUnknown() = runTest {
        val uid = 1_010_231
        val repository = TestSandboxRepository(apps = listOf(sandboxed(uid, "com.example.flashlight", enabled = true)))

        val viewModel = viewModel(uid, "com.example.flashlight", repository)

        assertEquals(10, viewModel.uiState.value.otherUser)
        assertNull(viewModel.uiState.value.requested)
    }

    @Test
    fun givenPickedFolder_whenSharedAndNoLonger_thenTheAppListsItInBetween() = runTest {
        val viewModel = viewModel()

        viewModel.shareFolder("Documents/Notes")
        runCurrent()
        assertEquals(listOf("Documents/Notes"), viewModel.app().sharedFolders)

        viewModel.unshareFolder("Documents/Notes")
        runCurrent()
        assertEquals(emptyList(), viewModel.app().sharedFolders)
        assertNull(viewModel.uiState.value.error)
    }

    @Test
    fun givenPageStillLoading_whenFolderArrivesFromThePicker_thenSharedOnceLoaded() = runTest {
        val read = CompletableDeferred<Unit>()
        sandboxRepository.beforeRefresh = { read.await() }
        val viewModel = viewModel()

        viewModel.shareFolder("Documents/Notes")
        runCurrent()
        assertTrue(viewModel.uiState.value.loading)
        read.complete(Unit)
        runCurrent()

        assertEquals(listOf("Documents/Notes"), viewModel.app().sharedFolders)
    }

    @Test
    fun givenFolderThatCannotBeShared_whenPickedOrRefused_thenSaysSoAndSharesNothing() = runTest {
        val viewModel = viewModel()

        viewModel.shareFolder(null)
        assertEquals(LoadFailure.Operation.FOLDER_NOT_SHAREABLE, viewModel.uiState.value.error)

        viewModel.showPickerOff()
        assertEquals(LoadFailure.Operation.FILE_PICKER_OFF, viewModel.uiState.value.error)

        viewModel.dismissError()
        sandboxRepository.failure = RecordsException.CommandFailed(LoadFailure.Operation.FOLDER_NOT_SHAREABLE)
        viewModel.shareFolder("Android/media")
        runCurrent()
        assertEquals(LoadFailure.Operation.FOLDER_NOT_SHAREABLE, viewModel.uiState.value.error)
        assertEquals(emptyList(), viewModel.app().sharedFolders)
    }

    @Test
    fun givenMatchingContactSelection_whenGlobalSelectionChanges_thenOnlyFollowersSeeIt() = runTest {
        val item = SandboxItem.CONTACTS
        val own = SandboxMode.SelectedContacts(emptySet())
        val wider = requireNotNull(SandboxMode.SelectedContacts.parse("selected:1." + "a".repeat(32)))
        sandboxRepository.setGlobal(mapOf(item to own))
        val viewModel = viewModel()
        viewModel.saveSelection(item, own) { assertNull(it) }
        sandboxRepository.setGlobal(mapOf(item to wider))
        assertEquals(own, viewModel.app().modeOf(item))
        assertEquals(wider, viewModel.uiState.value.resetTo(item))
        viewModel.choose(item, null)
        assertEquals(wider, viewModel.app().modeOf(item))
        viewModel.setOn(item, false)
        viewModel.setOn(item, true)
        assertEquals(wider, viewModel.app().modeOf(item))
        assertFalse(viewModel.uiState.value.isCustom(item))
        assertEquals(4, sandboxRepository.setItemsCalls.size)
    }

    @Test
    fun givenEmptyGlobalList_whenClearingAnAppSelection_thenLaterGlobalChangesStayPrivate() = runTest {
        val item = SandboxItem.CONTACTS
        val mode = requireNotNull(SandboxMode.SelectedContacts.parse("selected:1." + "a".repeat(32)))
        val viewModel = viewModel()
        viewModel.saveSelection(item, mode) { assertNull(it) }
        viewModel.choose(item, SandboxMode.ON)
        sandboxRepository.setGlobal(mapOf(item to mode))
        assertEquals(SandboxMode.ON, viewModel.app().modeOf(item))
        assertEquals(2, sandboxRepository.setItemsCalls.size)
        viewModel.choose(item, null)
        assertEquals(mode, viewModel.app().modeOf(item))
    }

    @Test
    fun givenSameSelectionAsGlobal_whenGlobalListWidens_thenExplicitSelectionStaysPinnedUntilReset() = runTest {
        val item = SandboxItem.INSTALLED_APPS
        val own = SandboxMode.Allow(setOf("com.example.one"))
        sandboxRepository.setGlobal(mapOf(item to own))
        val viewModel = viewModel()
        viewModel.choose(item, own)
        sandboxRepository.setGlobal(mapOf(item to SandboxMode.OFF))
        assertEquals(own, viewModel.app().modeOf(item))
        viewModel.reset()
        assertEquals(SandboxMode.OFF, viewModel.app().modeOf(item))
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
        assertEquals(listOf(mapOf<SandboxItem, SandboxMode?>(SandboxItem.INSTALLED_APPS to selection)), sandboxRepository.setItemsCalls)
    }

    @Test
    fun givenGlobalVisibleApps_whenOverriddenAndReset_thenOnlyTheChosenSetApplies() = runTest {
        val item = SandboxItem.INSTALLED_APPS
        val global = SandboxMode.Allow(setOf("com.example.one"))
        val own = SandboxMode.Allow(setOf("com.example.two"))
        sandboxRepository.setGlobal(mapOf(item to global))
        val viewModel = viewModel()
        assertEquals(global, viewModel.app().modeOf(item))
        viewModel.choose(item, own)
        assertEquals(own, viewModel.app().modeOf(item))
        assertEquals(global, viewModel.uiState.value.resetTo(item))
        viewModel.choose(item, SandboxMode.ON)
        assertEquals(SandboxMode.ON, viewModel.app().modeOf(item))
        assertTrue(viewModel.uiState.value.isCustom(item))
        viewModel.choose(item, null)
        assertEquals(global, viewModel.app().modeOf(item))
        assertFalse(viewModel.uiState.value.isCustom(item))
        assertEquals(3, sandboxRepository.setItemsCalls.size)
    }

    @Test
    fun givenGlobalDefaultChip_whenChipsAreChosen_thenOwnOneIsKeptUntilTheGlobalOneIsChosen() = runTest {
        val item = SandboxItem.CPU_INFO
        val viewModel = viewModel()

        viewModel.choose(SandboxItem.CPU_INFO, SandboxMode.showing(OTHER_CHIP))
        assertEquals(mapOf(item to SandboxMode.showing(OTHER_CHIP)), viewModel.app().settings)
        viewModel.choose(SandboxItem.CPU_INFO, SandboxMode.showing(Chip.DEFAULT))
        assertFalse(viewModel.uiState.value.isCustom(item))

        assertEquals(listOf<Map<SandboxItem, SandboxMode?>>(mapOf(item to SandboxMode.showing(OTHER_CHIP)), mapOf(item to null)), sandboxRepository.setItemsCalls)
    }

    @Test
    fun givenOtherGlobalChip_whenChipsAreChosen_thenTheDefaultOneIsItsOwnAndTheGlobalOneClearsIt() = runTest {
        val item = SandboxItem.CPU_INFO
        sandboxRepository.setGlobal(mapOf(item to SandboxMode.showing(OTHER_CHIP)))
        val viewModel = viewModel()

        viewModel.choose(SandboxItem.CPU_INFO, SandboxMode.showing(Chip.DEFAULT))
        assertEquals(mapOf(item to SandboxMode.ON), viewModel.app().settings)
        viewModel.choose(SandboxItem.CPU_INFO, SandboxMode.showing(OTHER_CHIP))

        assertFalse(viewModel.uiState.value.isCustom(item))
        assertEquals(OTHER_CHIP, viewModel.app().modeOf(item).shownChip)
    }

    @Test
    fun givenProcessorOff_whenChipChosen_thenTurnsOnInOneWrite() = runTest {
        val item = SandboxItem.CPU_INFO
        val viewModel = viewModel()
        viewModel.setOn(item, on = false)
        sandboxRepository.setItemsCalls.clear()

        viewModel.choose(SandboxItem.CPU_INFO, SandboxMode.showing(OTHER_CHIP))

        assertEquals(listOf(mapOf<SandboxItem, SandboxMode?>(item to SandboxMode.showing(OTHER_CHIP))), sandboxRepository.setItemsCalls)
    }

    @Test
    fun givenProcessorOffGlobally_whenDefaultChipChosen_thenAppHasItsOwnOn() = runTest {
        sandboxRepository.setGlobal(mapOf(SandboxItem.CPU_INFO to SandboxMode.OFF))
        val viewModel = viewModel()

        viewModel.choose(SandboxItem.CPU_INFO, SandboxMode.showing(Chip.DEFAULT))

        assertEquals(mapOf(SandboxItem.CPU_INFO to SandboxMode.ON), viewModel.app().settings)
    }

    @Test
    fun givenOwnChip_whenTurnedOffAndOnAgain_thenFollowsGlobalSettings() = runTest {
        val item = SandboxItem.CPU_INFO
        sandboxRepository.setGlobal(mapOf(item to SandboxMode.showing(OTHER_CHIP)))
        val viewModel = viewModel()
        viewModel.choose(SandboxItem.CPU_INFO, SandboxMode.showing(NEWER_CHIP))

        viewModel.setOn(item, on = false)
        viewModel.setOn(item, on = true)

        assertTrue(viewModel.app().settings.isEmpty())
        assertEquals(OTHER_CHIP, viewModel.app().modeOf(item).shownChip)
    }

    @Test
    fun givenExceedingChips_whenLoaded_thenThePageKnowsThem() = runTest {
        sandboxRepository.deviceStatus = sandboxRepository.deviceStatus.copy(exceedingChips = setOf(NEWER_CHIP))

        assertEquals(setOf(NEWER_CHIP), viewModel().uiState.value.exceedingChips)
    }

    @Test
    fun givenStatusUnreadable_whenLoaded_thenThePageIsShownWithoutWarnings() = runTest {
        val repository = object : SandboxRepository by sandboxRepository {
            override suspend fun refreshStatus(): Unit = throw RecordsException.CommandFailed()
        }

        val state = viewModel(sandboxRepository = repository).uiState.value

        assertTrue(state.exceedingChips.isEmpty())
        assertNull(state.failure)
        assertFalse(state.loading)
    }

    @Test
    fun givenItemOnGlobally_whenTurnedOff_thenAppHasItsOwnOff() = runTest {
        val viewModel = viewModel()

        viewModel.setOn(SandboxItem.CONTACTS, on = false)

        assertEquals(mapOf(SandboxItem.CONTACTS to SandboxMode.OFF), viewModel.app().settings)
    }

    @Test
    fun givenOwnOff_whenTurnedOnAgain_thenFollowsGlobalSettingsAgain() = runTest {
        val viewModel = viewModel()
        viewModel.setOn(SandboxItem.LOCATION, on = false)

        viewModel.setOn(SandboxItem.LOCATION, on = true)

        assertTrue(viewModel.app().settings.isEmpty())
        assertEquals(SandboxMode.COARSE, viewModel.app().modeOf(SandboxItem.LOCATION))
    }

    @Test
    fun givenItemOffGlobally_whenTurnedOn_thenAppHasItsOwnOn() = runTest {
        val viewModel = viewModel()

        viewModel.setOn(SandboxItem.CAMERA, on = true)

        assertEquals(mapOf(SandboxItem.CAMERA to SandboxMode.ON), viewModel.app().settings)
    }

    @Test
    fun givenCameraOffGlobally_whenOnlyWhileInUseChosen_thenAppHasItsOwnForegroundAndItIsOn() = runTest {
        val viewModel = viewModel()

        viewModel.choose(SandboxItem.CAMERA, SandboxMode.FOREGROUND)

        assertEquals(mapOf(SandboxItem.CAMERA to SandboxMode.FOREGROUND), viewModel.app().settings)
        assertTrue(viewModel.app().modeOf(SandboxItem.CAMERA).isOn)
    }

    @Test
    fun givenForegroundGlobally_whenTurnedOffAndOnAgain_thenFollowsGlobalForegroundAgain() = runTest {
        sandboxRepository.setGlobal(mapOf(SandboxItem.MICROPHONE to SandboxMode.FOREGROUND))
        val viewModel = viewModel()
        viewModel.setOn(SandboxItem.MICROPHONE, on = false)

        viewModel.setOn(SandboxItem.MICROPHONE, on = true)

        assertTrue(viewModel.app().settings.isEmpty())
        assertEquals(SandboxMode.FOREGROUND, viewModel.app().modeOf(SandboxItem.MICROPHONE))
    }

    @Test
    fun givenOwnLocation_whenGlobalModeChosen_thenOwnSettingClearedAndFollowsGlobal() = runTest {
        val viewModel = viewModel()
        viewModel.choose(SandboxItem.LOCATION, SandboxMode.ON)
        assertEquals(mapOf(SandboxItem.LOCATION to SandboxMode.ON), viewModel.app().settings)

        viewModel.choose(SandboxItem.LOCATION, SandboxMode.COARSE)

        assertTrue(viewModel.app().settings.isEmpty())
        assertEquals(SandboxMode.COARSE, viewModel.app().modeOf(SandboxItem.LOCATION))
        assertFalse(viewModel.uiState.value.isCustom(SandboxItem.LOCATION))
    }

    @Test
    fun givenCameraOffGlobally_whenSwitchedOnThenOffAgain_thenOwnSettingCleared() = runTest {
        val viewModel = viewModel()
        viewModel.setOn(SandboxItem.CAMERA, on = true)
        assertTrue(viewModel.uiState.value.isCustom(SandboxItem.CAMERA))

        viewModel.setOn(SandboxItem.CAMERA, on = false)

        assertTrue(viewModel.app().settings.isEmpty())
        assertFalse(viewModel.uiState.value.isCustom(SandboxItem.CAMERA))
    }

    @Test
    fun givenLegacyOwnSettingEqualToGlobal_whenLoaded_thenCustomWithReset() = runTest {
        val repository = TestSandboxRepository(
            apps = listOf(sandboxed(UID, PACKAGE, enabled = true).copy(settings = mapOf(SandboxItem.LOCATION to SandboxMode.COARSE))),
            global = mapOf(SandboxItem.LOCATION to SandboxMode.COARSE),
        )

        val state = viewModel(sandboxRepository = repository).uiState.value

        assertTrue(state.isCustom(SandboxItem.LOCATION))
        assertEquals(SandboxMode.COARSE, state.resetTo(SandboxItem.LOCATION))
        assertTrue(state.hasCustomItems)
    }

    @Test
    fun givenOwnNetworkSetting_whenGlobalChangesTwice_thenStillCustomAndStillApplies() = runTest {
        sandboxRepository.setGlobal(mapOf(SandboxItem.NETWORK to SandboxMode.ON))
        val viewModel = viewModel()
        viewModel.setOn(SandboxItem.NETWORK, on = false)

        sandboxRepository.setGlobal(mapOf(SandboxItem.NETWORK to SandboxMode.OFF))
        assertTrue(viewModel.uiState.value.isCustom(SandboxItem.NETWORK))
        assertEquals(SandboxMode.OFF, viewModel.uiState.value.resetTo(SandboxItem.NETWORK))

        sandboxRepository.setGlobal(mapOf(SandboxItem.NETWORK to SandboxMode.ON))
        assertTrue(viewModel.uiState.value.isCustom(SandboxItem.NETWORK))
        assertEquals(SandboxMode.OFF, viewModel.app().modeOf(SandboxItem.NETWORK))
    }

    @Test
    fun givenLocationOff_whenOnlyWhileInUseChosen_thenTurnedOnInThatModeInOneChange() = runTest {
        val viewModel = viewModel()
        viewModel.setOn(SandboxItem.LOCATION, on = false)
        val before = sandboxRepository.setItemsCalls.size

        viewModel.choose(SandboxItem.LOCATION, SandboxMode.FOREGROUND)

        assertEquals(1, sandboxRepository.setItemsCalls.size - before)
        assertEquals(SandboxMode.FOREGROUND, viewModel.app().modeOf(SandboxItem.LOCATION))
    }

    @Test
    fun givenOwnSettingDifferentFromGlobal_whenLoaded_thenCustomWithGlobalModeToResetTo() = runTest {
        val viewModel = viewModel()
        viewModel.setOn(SandboxItem.CONTACTS, on = false)

        val state = viewModel.uiState.value

        assertTrue(state.isCustom(SandboxItem.CONTACTS))
        assertEquals(SandboxMode.ON, state.resetTo(SandboxItem.CONTACTS))
        assertTrue(state.hasCustomItems)
    }

    @Test
    fun givenCustomItem_whenResetToGlobal_thenFollowsGlobalSettings() = runTest {
        val viewModel = viewModel()
        viewModel.choose(SandboxItem.LOCATION, SandboxMode.FOREGROUND)

        viewModel.choose(SandboxItem.LOCATION, null)

        assertTrue(viewModel.app().settings.isEmpty())
        assertEquals(SandboxMode.COARSE, viewModel.app().modeOf(SandboxItem.LOCATION))
    }

    @Test
    fun givenStorageOnGlobally_whenSelectedPhotosChosen_thenAppHasSelectedPhotosAndRemainsOn() = runTest {
        val viewModel = viewModel()

        viewModel.choose(SandboxItem.STORAGE, SandboxMode.SELECTED_PHOTOS)

        assertEquals(mapOf(SandboxItem.STORAGE to SandboxMode.SELECTED_PHOTOS), viewModel.app().settings)
        assertTrue(viewModel.app().modeOf(SandboxItem.STORAGE).isOn)
    }

    @Test
    fun givenSelectedPhotosGlobally_whenStorageToggledOffAndOn_thenFollowsGlobalSelectedPhotos() = runTest {
        sandboxRepository.setGlobal(mapOf(SandboxItem.STORAGE to SandboxMode.SELECTED_PHOTOS))
        val viewModel = viewModel()
        viewModel.setOn(SandboxItem.STORAGE, on = false)

        viewModel.setOn(SandboxItem.STORAGE, on = true)

        assertTrue(viewModel.app().settings.isEmpty())
        assertEquals(SandboxMode.SELECTED_PHOTOS, viewModel.app().modeOf(SandboxItem.STORAGE))
    }

    @Test
    fun givenStorageOnGlobally_whenPhotosChosen_thenAppHasPhotosAndRemainsOn() = runTest {
        val viewModel = viewModel()

        viewModel.choose(SandboxItem.STORAGE, SandboxMode.PHOTOS)

        assertEquals(mapOf(SandboxItem.STORAGE to SandboxMode.PHOTOS), viewModel.app().settings)
        assertTrue(viewModel.app().modeOf(SandboxItem.STORAGE).isOn)
    }

    @Test
    fun givenOwnSettings_whenReset_thenEveryItemFollowsGlobalSettings() = runTest {
        val viewModel = viewModel()
        viewModel.choose(SandboxItem.LOCATION, SandboxMode.FOREGROUND)
        viewModel.setOn(SandboxItem.CONTACTS, on = false)

        viewModel.reset()

        assertTrue(viewModel.app().settings.isEmpty())
    }

    @Test
    fun givenGlobalAllowed_whenBlockNetworkSwitchedOn_thenNetworkIsBlocked() = runTest {
        val viewModel = viewModel()

        viewModel.setOn(SandboxItem.NETWORK, on = true)

        assertEquals(mapOf(SandboxItem.NETWORK to SandboxMode.ON), viewModel.app().settings)
        assertEquals(SandboxMode.ON, viewModel.app().modeOf(SandboxItem.NETWORK))
    }

    @Test
    fun givenNetworkBlocked_whenBlockNetworkSwitchedOff_thenFollowsGlobalAllowed() = runTest {
        val viewModel = viewModel()
        viewModel.setOn(SandboxItem.NETWORK, on = true)

        viewModel.setOn(SandboxItem.NETWORK, on = false)

        assertTrue(viewModel.app().settings.isEmpty())
        assertEquals(SandboxMode.OFF, viewModel.app().modeOf(SandboxItem.NETWORK))
    }

    @Test
    fun givenOwnNetworkAndRecording_whenReset_thenItemsAndNetworkFollowGlobalSettingsAndRecordingStays() = runTest {
        val viewModel = viewModel()
        viewModel.setOn(SandboxItem.NETWORK, on = true)
        viewModel.setRecording(true)
        viewModel.setOn(SandboxItem.CONTACTS, on = false)

        viewModel.reset()

        assertEquals(mapOf(SandboxItem.NETWORK_RECORD to SandboxMode.ON), viewModel.app().settings)
        assertFalse(viewModel.uiState.value.hasCustomItems)
    }

    @Test
    fun givenOnlyNetworkCustom_whenLoaded_thenResetAllShown() = runTest {
        val viewModel = viewModel()

        viewModel.setOn(SandboxItem.NETWORK, on = true)

        assertTrue(viewModel.uiState.value.hasCustomItems)
    }

    @Test
    fun givenIsolatedApp_whenReleased_thenPageLeavesStraightFromTheApp() = runTest {
        val viewModel = viewModel()
        val shown = mutableListOf<JailAppUiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect { shown += it } }

        viewModel.release()

        assertEquals(listOf(PACKAGE), sandboxRepository.released)
        assertTrue(viewModel.uiState.value.left)
        // Never a page without the app on the way out.
        assertTrue(shown.all { it.app?.packageName == PACKAGE })
    }

    @Test
    fun givenAppTakenOutElsewhere_whenShown_thenPageLeaves() = runTest {
        val viewModel = viewModel()

        // As Undo in the list does, beside this page.
        sandboxRepository.release(PACKAGE, userId = 0)

        assertTrue(viewModel.uiState.value.left)
        assertEquals(PACKAGE, viewModel.uiState.value.app?.packageName)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun givenAppOpsBeingChecked_whenTheyRecover_thenUpdatesWithoutReopeningThePage() = runTest {
        val recovered = sandboxed(UID, PACKAGE, enabled = true)
        val checking = recovered.copy(
            unmet = mapOf(SandboxItem.CAMERA to setOf(SandboxPart.APP_OPS)),
            appOpsChecking = true,
        )
        val observedApps = MutableStateFlow<List<SandboxedApp>?>(listOf(checking))
        var refreshes = 0
        val repository = object : SandboxRepository by sandboxRepository {
            override val apps = observedApps

            override suspend fun refresh() {
                refreshes++
                sandboxRepository.refresh()
                if (refreshes == 2) apps.value = listOf(recovered)
            }
        }
        val model = viewModel(sandboxRepository = repository)
        assertTrue(model.app().appOpsChecking)
        val watch = model.watchAppOps()
        advanceTimeBy(1_000)
        runCurrent()

        assertFalse(model.app().appOpsChecking)
        assertNull(model.app().unmet[SandboxItem.CAMERA])
        advanceTimeBy(60_000)
        assertEquals(2, refreshes)
        watch.cancel()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun givenAudioserverNotYetGivenTheHooksAnswers_whenItTakesThem_thenUpdatesWithoutReopeningThePage() = runTest {
        val taken = sandboxed(UID, PACKAGE, enabled = true).copy(hookHealth = mapOf(SandboxPart.PERMISSIONS_HOOK to SandboxHookState.WORKING))
        verifyRecovery(taken, SandboxItem.MICROPHONE, SandboxPart.AUDIO_ANSWERS)
    }

    @Test
    fun givenInactiveOrUnknownContactSelection_whenProviderRecovers_thenRefreshStops() = runTest {
        val taken = sandboxed(UID, PACKAGE, enabled = true)
        verifyRecovery(taken, SandboxItem.CONTACTS, SandboxPart.CONTACTS_HOOK)
        verifyRecovery(taken, SandboxItem.CONTACTS, SandboxPart.CONTACTS_UNKNOWN)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.verifyRecovery(taken: SandboxedApp, item: SandboxItem, part: SandboxPart) {
        val pending = taken.copy(unmet = mapOf(item to setOf(part)))
        val observedApps = MutableStateFlow<List<SandboxedApp>?>(listOf(pending))
        var refreshes = 0
        val repository = object : SandboxRepository by sandboxRepository {
            override val apps = observedApps

            override suspend fun refresh() {
                refreshes++
                sandboxRepository.refresh()
                if (refreshes == 2) apps.value = listOf(taken)
            }
        }
        val model = viewModel(sandboxRepository = repository)
        val watch = model.watchAppOps()
        advanceTimeBy(30_000)
        runCurrent()

        assertNull(model.app().unmet[item])
        advanceTimeBy(60_000)
        assertEquals(2, refreshes)
        watch.cancel()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun givenAHookThatNeedsARestart_whenPageOpen_thenNotReadAgain() = runTest {
        val notLoaded = sandboxed(UID, PACKAGE, enabled = true).copy(
            unmet = mapOf(SandboxItem.MICROPHONE to setOf(SandboxPart.PERMISSIONS_HOOK)),
            hookHealth = mapOf(SandboxPart.PERMISSIONS_HOOK to SandboxHookState.NOT_LOADED),
        )
        // The permission hook works, and the projection hook is not loaded yet.
        val noProjectionHook = notLoaded.copy(
            unmet = mapOf(SandboxItem.SCREEN_CONTENT to setOf(SandboxPart.PROJECTION_HOOK)),
            hookHealth = mapOf(
                SandboxPart.PERMISSIONS_HOOK to SandboxHookState.WORKING,
                SandboxPart.PROJECTION_HOOK to SandboxHookState.NOT_LOADED,
            ),
        )
        for (app in listOf(notLoaded, noProjectionHook)) {
            var refreshes = 0
            val repository = object : SandboxRepository by sandboxRepository {
                override val apps = MutableStateFlow<List<SandboxedApp>?>(listOf(app))

                override suspend fun refresh() {
                    refreshes++
                }
            }
            val model = viewModel(sandboxRepository = repository)
            val watch = model.watchAppOps()
            advanceTimeBy(120_000)
            runCurrent()

            assertEquals(1, refreshes)
            watch.cancel()
        }
    }

    @Test
    fun givenStaleCachedList_whenSettingsOpenAndRefreshFails_thenShowsFailureWithoutLeaving() = runTest {
        val repository = TestSandboxRepository()
        repository.refresh()
        repository.refreshFailure = RecordsException.NoRoot()

        val model = viewModel(sandboxRepository = repository)

        assertEquals(LoadFailure.NoRoot, model.uiState.value.failure)
        assertFalse(model.uiState.value.left)
    }

    @Test
    fun givenAppNotIsolated_whenOpened_thenPageLeaves() = runTest {
        val viewModel = viewModel(uid = 10_231, packageName = "com.example.flashlight")

        assertTrue(viewModel.uiState.value.left)
        assertNull(viewModel.uiState.value.app)
    }

    @Test
    fun givenListUnreadableAfterwards_whenReleased_thenPageLeftWithoutError() = runTest {
        val viewModel = viewModel()
        sandboxRepository.refreshFailure = RecordsException.CommandFailed()

        viewModel.release()

        assertEquals(listOf(PACKAGE), sandboxRepository.released)
        assertTrue(viewModel.uiState.value.left)
        assertNull(viewModel.uiState.value.error)
    }

    @Test
    fun givenListUnreadableAfterwards_whenChanged_thenNoError() = runTest {
        val viewModel = viewModel()
        sandboxRepository.refreshFailure = RecordsException.CommandFailed()

        viewModel.setOn(SandboxItem.CONTACTS, on = false)

        assertNull(viewModel.uiState.value.error)
    }

    @Test
    fun givenPageLeaving_whenChanged_thenNothingAskedOfDaemon() = runTest {
        val viewModel = viewModel()
        viewModel.release()

        viewModel.setOn(SandboxItem.CONTACTS, on = false)
        viewModel.release()

        assertEquals(listOf(PACKAGE), sandboxRepository.released)
        assertTrue(sandboxRepository.apps.value.orEmpty().single().settings.isEmpty())
    }

    @Test
    fun givenDestinationReadFailure_whenRefreshingApp_thenStateShowsFailureAndKeepsApp() = runTest {
        val viewModel = viewModel()
        networkRepository.failure = RecordsException.ModuleOutdated()

        viewModel.setRecording(true)
        viewModel.refresh()

        assertEquals(LoadFailure.ModuleOutdated, viewModel.uiState.value.destinationsFailure)
        assertNull(viewModel.uiState.value.destinations)
        assertNull(viewModel.uiState.value.failure)
        assertTrue(viewModel.app().enabled)

        networkRepository.failure = null
        viewModel.refresh()

        assertNull(viewModel.uiState.value.destinationsFailure)
        assertEquals(0, viewModel.uiState.value.destinations)
    }

    @Test
    fun givenDaemonFailing_whenChanged_thenErrorToldOnce() = runTest {
        val viewModel = viewModel()
        sandboxRepository.failure = RecordsException.ModuleOutdated()

        viewModel.setOn(SandboxItem.CONTACTS, on = false)

        assertEquals(LoadFailure.ModuleOutdated, viewModel.uiState.value.error)
        viewModel.dismissError()
        assertNull(viewModel.uiState.value.error)
    }

    @Test
    fun givenRecentAccessRecords_whenLoaded_thenRecentActivityPopulated() = runTest {
        sandboxRepository.recentActivity = mapOf(
            PACKAGE to mapOf(SandboxItem.STORAGE to 1_700_000_123L, SandboxItem.CAMERA to 1_700_000_456L),
        )

        val viewModel = viewModel()

        assertEquals(
            mapOf(SandboxItem.STORAGE to 1_700_000_123L, SandboxItem.CAMERA to 1_700_000_456L),
            viewModel.uiState.value.recentActivity,
        )
    }

    @Test
    fun givenRecordsReadFailure_whenLoaded_thenAppStillUsableWithoutRecentActivity() = runTest {
        sandboxRepository.recentActivityFailure = RecordsException.CommandFailed()

        val viewModel = viewModel()

        assertNull(viewModel.uiState.value.failure)
        assertNull(viewModel.uiState.value.error)
        assertTrue(viewModel.app().enabled)
        assertTrue(viewModel.uiState.value.recentActivity.isEmpty())
    }

    @Test
    fun givenOutdatedModuleOnRecentActivity_whenLoaded_thenSurfacesUpdateErrorAndKeepsAppUsable() = runTest {
        sandboxRepository.recentActivityFailure = RecordsException.ModuleOutdated()

        val viewModel = viewModel()

        assertNull(viewModel.uiState.value.failure)
        assertEquals(LoadFailure.ModuleOutdated, viewModel.uiState.value.error)
        assertTrue(viewModel.app().enabled)
        assertTrue(viewModel.uiState.value.recentActivity.isEmpty())
    }

    @Test
    fun givenSavedFilesInIsolatedStorage_whenLoaded_thenShowsStorageSummary() = runTest {
        storageRepository.setAppFiles(
            uid = UID,
            packageName = PACKAGE,
            enabled = true,
            files = listOf(
                SandboxFile("Pictures/a.jpg", 2048, 1_700_000_000L, SandboxFileKind.IMAGE),
                SandboxFile("Download/b.pdf", 4096, 1_700_000_100L, SandboxFileKind.DOCUMENT),
            ),
        )

        val viewModel = viewModel()

        assertEquals(
            AppStorageSummaryState.Ready(fileCount = 2, totalBytes = 6144L),
            viewModel.uiState.value.storage,
        )
    }

    @Test
    fun givenLockedUserStorage_whenLoaded_thenShowsLockedStorageState() = runTest {
        storageRepository.listFailure = RecordsException.CommandFailed(LoadFailure.Operation.STORAGE_LOCKED)

        val viewModel = viewModel()

        assertEquals(AppStorageSummaryState.Locked, viewModel.uiState.value.storage)
    }

    @Test
    fun givenSavedFiles_whenExportAndReleaseSucceeds_thenMovesFilesAndReleasesApp() = runTest {
        storageRepository.setAppFiles(
            uid = UID,
            packageName = PACKAGE,
            enabled = true,
            files = listOf(SandboxFile("Pictures/a.jpg", 2048, 1_700_000_000L, SandboxFileKind.IMAGE)),
        )
        val viewModel = viewModel()

        viewModel.exportAndRelease()

        assertEquals(1, storageRepository.exportCalls.size)
        assertNull(storageRepository.exportCalls.single().paths)
        assertTrue(storageRepository.exportCalls.single().move)
        assertTrue(viewModel.uiState.value.left)
        assertFalse(viewModel.uiState.value.releaseIncomplete)
    }

    @Test
    fun givenFileKeptDuringMove_whenExportAndReleaseRuns_thenKeepsAppIsolatedAndWarns() = runTest {
        storageRepository.setAppFiles(
            uid = UID,
            packageName = PACKAGE,
            enabled = true,
            files = listOf(SandboxFile("Download/open.txt", 128, 1_700_000_000L, SandboxFileKind.DOCUMENT)),
        )
        storageRepository.exportOverride = { _, _, _, _ ->
            SandboxExportResult(exported = 1, removed = 0, kept = 1, skipped = 0, totalBytes = 128)
        }
        val viewModel = viewModel()

        viewModel.exportAndRelease()

        assertFalse(viewModel.uiState.value.left)
        assertTrue(viewModel.app().enabled)
        assertTrue(viewModel.uiState.value.releaseIncomplete)
        assertFalse(viewModel.uiState.value.releasing)
        viewModel.dismissError()
        assertFalse(viewModel.uiState.value.releaseIncomplete)
    }

    @Test
    fun givenExportFailure_whenExportAndReleaseRuns_thenDoesNotReleaseApp() = runTest {
        storageRepository.setAppFiles(
            uid = UID,
            packageName = PACKAGE,
            enabled = true,
            files = listOf(SandboxFile("Download/a.txt", 128, 1_700_000_000L, SandboxFileKind.DOCUMENT)),
        )
        storageRepository.exportFailure = RecordsException.CommandFailed()
        val viewModel = viewModel()

        viewModel.exportAndRelease()

        assertFalse(viewModel.uiState.value.left)
        assertTrue(viewModel.app().enabled)
        assertEquals(LoadFailure.Operation.COMMAND_FAILED, viewModel.uiState.value.error)
        assertFalse(viewModel.uiState.value.releasing)
    }

    @Test
    fun givenPendingStorageCheck_whenReleaseRequested_thenWaitsAndPromptsWhenFilesExist() = runTest {
        val gate = CompletableDeferred<Unit>()
        storageRepository.setAppFiles(
            uid = UID,
            packageName = PACKAGE,
            enabled = true,
            files = listOf(SandboxFile("Pictures/a.jpg", 2048, 1_700_000_000L, SandboxFileKind.IMAGE)),
        )
        storageRepository.onListFiles = { gate.await() }
        val viewModel = viewModel()
        assertEquals(AppStorageSummaryState.Loading, viewModel.uiState.value.storage)

        viewModel.requestRelease()
        assertFalse(viewModel.uiState.value.left)
        assertNull(viewModel.uiState.value.releasePrompt)

        gate.complete(Unit)
        runCurrent()

        assertFalse(viewModel.uiState.value.left)
        assertEquals(ReleasePrompt.WithFiles(1, 2048L), viewModel.uiState.value.releasePrompt)
        viewModel.dismissReleasePrompt()
        assertNull(viewModel.uiState.value.releasePrompt)
    }

    @Test
    fun givenEmptyStorage_whenReleaseRequested_thenReleasesImmediately() = runTest {
        val viewModel = viewModel()

        viewModel.requestRelease()

        assertTrue(viewModel.uiState.value.left)
        assertNull(viewModel.uiState.value.releasePrompt)
    }

    @Test
    fun givenFileSavedAfterInitialEmptyLoad_whenReleaseRequested_thenRechecksAndPrompts() = runTest {
        val viewModel = viewModel()
        assertEquals(AppStorageSummaryState.Ready(fileCount = 0, totalBytes = 0L), viewModel.uiState.value.storage)

        // The app writes a file while its Jail page stays open.
        storageRepository.setAppFiles(
            uid = UID,
            packageName = PACKAGE,
            enabled = true,
            files = listOf(SandboxFile("Pictures/fresh.jpg", 4096, 1_700_000_200L, SandboxFileKind.IMAGE)),
            installId = "install-fresh",
        )

        viewModel.requestRelease()

        assertFalse(viewModel.uiState.value.left)
        assertEquals(
            ReleasePrompt.WithFiles(fileCount = 1, totalBytes = 4096L, installId = "install-fresh"),
            viewModel.uiState.value.releasePrompt,
        )

        viewModel.exportAndRelease()

        assertEquals("install-fresh", storageRepository.exportCalls.single().installId)
        assertEquals(listOf<Pair<Int?, String?>>(UID to "install-fresh"), sandboxRepository.releaseGuards)
        assertTrue(viewModel.uiState.value.left)
    }

    @Test
    fun givenFileSavedDuringExport_whenExportAndReleaseRuns_thenDetectsNewFileAndStaysIsolated() = runTest {
        storageRepository.setAppFiles(
            uid = UID,
            packageName = PACKAGE,
            enabled = true,
            files = listOf(SandboxFile("Pictures/first.jpg", 1024, 1_700_000_000L, SandboxFileKind.IMAGE)),
            installId = "install-1",
        )
        storageRepository.exportOverride = { _, _, _, _ ->
            // Simulate the app writing a new file while the export runs.
            storageRepository.setAppFiles(
                uid = UID,
                packageName = PACKAGE,
                enabled = true,
                files = listOf(SandboxFile("Pictures/new_during_export.jpg", 2048, 1_700_000_500L, SandboxFileKind.IMAGE)),
                installId = "install-1",
            )
            SandboxExportResult(exported = 1, removed = 1, kept = 0, skipped = 0, totalBytes = 1024)
        }
        val viewModel = viewModel()

        viewModel.exportAndRelease()

        assertFalse(viewModel.uiState.value.left)
        assertTrue(viewModel.app().enabled)
        assertTrue(viewModel.uiState.value.releaseIncomplete)
        assertTrue(sandboxRepository.released.isEmpty())
    }

    @Test
    fun givenLockedStorage_whenReleaseRequested_thenPromptsReleaseOnly() = runTest {
        storageRepository.listFailure = RecordsException.CommandFailed(LoadFailure.Operation.STORAGE_LOCKED)
        val viewModel = viewModel()

        viewModel.requestRelease()

        assertFalse(viewModel.uiState.value.left)
        assertEquals(
            ReleasePrompt.StorageUnavailable(LoadFailure.Operation.STORAGE_LOCKED),
            viewModel.uiState.value.releasePrompt,
        )
    }

    @Test
    fun givenLockedStorageAndSameUidReplacement_whenReleaseConfirmed_thenMakesNoReleaseCall() = runTest {
        val original = sandboxed(UID, PACKAGE, enabled = true).copy(installId = "install-old")
        val replacement = original.copy(installId = "install-new")
        val repository = TestSandboxRepository(apps = listOf(original))
        storageRepository.listFailure = RecordsException.CommandFailed(LoadFailure.Operation.STORAGE_LOCKED)
        val viewModel = viewModel(sandboxRepository = repository)

        viewModel.requestRelease()
        assertEquals(
            ReleasePrompt.StorageUnavailable(LoadFailure.Operation.STORAGE_LOCKED, installId = "install-old"),
            viewModel.uiState.value.releasePrompt,
        )

        // Package reinstalled and re-jailed under the same UID while the dialog was open.
        repository.replaceEntry(replacement)

        viewModel.release()

        assertTrue(repository.released.isEmpty())
        assertFalse(viewModel.uiState.value.left)
        assertEquals(LoadFailure.Operation.COMMAND_FAILED, viewModel.uiState.value.error)
    }

    @Test
    fun givenSlowExport_whenAppScopeSurvivesScreenClose_thenReleaseStillCompletes() = runTest {
        val appScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        storageRepository.setAppFiles(
            uid = UID,
            packageName = PACKAGE,
            enabled = true,
            files = listOf(SandboxFile("Pictures/a.jpg", 2048, 1_700_000_000L, SandboxFileKind.IMAGE)),
        )
        val viewModel = viewModel(applicationScope = appScope)

        viewModel.exportAndRelease()

        assertTrue(sandboxRepository.apps.value.orEmpty().none { it.uid == UID && it.enabled })
        appScope.cancel()
    }

    @Test
    fun givenRememberedClipboardChoice_whenCleared_thenPreservesInheritanceMode() = runTest {
        sandboxRepository.setGlobal(mapOf(SandboxItem.CLIPBOARD to SandboxMode.ASK))
        val viewModel = viewModel()

        viewModel.clearClipboardChoice()
        assertEquals(
            listOf(mapOf<SandboxItem, SandboxMode?>(SandboxItem.CLIPBOARD to null)),
            sandboxRepository.setItemsCalls,
        )

        sandboxRepository.setItemsCalls.clear()
        sandboxRepository.setGlobal(mapOf(SandboxItem.CLIPBOARD to SandboxMode.ON))
        viewModel.choose(SandboxItem.CLIPBOARD, SandboxMode.ASK)
        sandboxRepository.setItemsCalls.clear()

        viewModel.clearClipboardChoice()
        assertEquals(
            listOf(mapOf<SandboxItem, SandboxMode?>(SandboxItem.CLIPBOARD to SandboxMode.ASK)),
            sandboxRepository.setItemsCalls,
        )
    }

    private companion object {
        const val UID = 10156
        const val PACKAGE = "com.example.notes"
    }
}
