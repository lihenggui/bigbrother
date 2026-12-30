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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.model.AppIconSource
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppReport
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.model.HookTarget
import li.mercury.bigbrother.core.model.InstalledApp
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxEffect
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.model.ScopeEntry
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.repository.TestAccessRepository
import li.mercury.bigbrother.core.testing.repository.TestAppInfoRepository
import li.mercury.bigbrother.core.testing.repository.TestHookStatusRepository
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
    private val hooks = TestHookStatusRepository()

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
        val model = viewModel()
        assertEquals(listOf(false), access.accessRefreshes)

        model.retry()
        runCurrent()

        assertEquals(listOf(false, true), access.accessRefreshes)
    }

    @Test
    fun givenWeekStillLoading_whenDayChosenAgain_thenShowsDayAndNoWeekRecords() = runTest {
        val week = CompletableDeferred<Unit>()
        access.beforeAccesses = { if (it == TimeRange.WEEK) week.await() }
        val model = viewModel()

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
        val model = viewModel()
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
        val model = viewModel()

        model.setRange(TimeRange.ALL)
        runCurrent()

        assertEquals(PACKAGE, model.uiState.value.app.packageName)
        assertTrue(model.uiState.value.canOpenJail)
    }

    @Test
    fun givenPageOpenedForDay_whenRangeChosen_thenReloadsThatRangeWithoutBypassingCaches() = runTest {
        val model = viewModel()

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
        val first = viewModel(savedStateHandle = saved)
        first.setRange(TimeRange.ALL)

        val restored = viewModel(
            savedStateHandle = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) }),
        )

        assertEquals(TimeRange.ALL, restored.uiState.value.range)
        assertEquals(TimeRange.ALL, access.accessRanges.last())
    }

    @Test
    fun givenRangeChosen_whenRetried_thenReloadsChosenRange() = runTest {
        val model = viewModel()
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
    fun givenAHookNotLoaded_whenTheScopeChangesWhileAway_thenTheReportFollowsOnReturn() = runTest {
        val hook = SandboxPart.USB_STATE_HOOK
        val app = SandboxedApp(
            uid = APP_UID,
            packageName = PACKAGE,
            enabled = true,
            created = 0,
            settings = emptyMap(),
            items = mapOf(SandboxItem.DEBUG_STATE to SandboxMode.ON),
            unmet = mapOf(SandboxItem.DEBUG_STATE to setOf(hook)),
            hookHealth = mapOf(hook to SandboxHookState.NOT_LOADED),
        )
        val model = viewModel(TestSandboxRepository(apps = listOf(app)))
        fun report() = assertIs<Isolation.Isolated>(model.uiState.value.isolation).report
        val notSelected = AppReport.NotInEffect(setOf(SandboxItem.DEBUG_STATE))
        model.onScreenResumed()
        runCurrent()
        assertEquals(notSelected, report())

        model.onScreenPaused()
        runCurrent()
        hooks.framework.value = HookScopes(listOf(ScopeEntry(HookTarget.SYSTEM, "system", HookScope.SELECTED)))
        runCurrent()
        assertEquals(notSelected, report())

        model.onScreenResumed()
        runCurrent()
        assertEquals(AppReport.Restart(SandboxEffect.AFTER_DEVICE_RESTART), report())
        assertEquals(2, hooks.reads)
    }

    @Test
    fun givenJailListUnreadable_whenLoaded_thenIsolationStaysUnknownAndRecordsShow() = runTest {
        sandbox.refreshFailure = RecordsException.NoRoot()

        val model = viewModel()

        assertNull(model.uiState.value.isolation)
        assertNull(model.uiState.value.failure)
        assertNotNull(model.uiState.value.records)
        assertFalse(model.uiState.value.loadingRecords)
    }

    @Test
    fun givenJailListStillReading_whenRangeChosen_thenRecordsShowAndTheReadIsNotRepeated() = runTest {
        val jail = CompletableDeferred<Unit>()
        sandbox.beforeRefresh = { jail.await() }
        val model = viewModel()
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

    private fun TestScope.viewModel(
        repository: TestSandboxRepository = sandbox,
        uid: Int = APP_UID,
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
    ): AppDetailViewModel {
        val model = AppDetailViewModel(
            accessRepository = access,
            appInfoRepository = TestAppInfoRepository(mapOf(PACKAGE to info)),
            installedAppRepository = installed,
            sandboxRepository = repository,
            hookStatusRepository = hooks,
            ownPackage = "li.mercury.bigbrother",
            currentUserId = 0,
            defaultDispatcher = mainDispatcherRule.testDispatcher,
            savedStateHandle = savedStateHandle,
            uid = uid,
            packageName = PACKAGE,
            initialRange = TimeRange.DAY,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        return model
    }

    private companion object {
        const val PACKAGE = "com.example.notes"
        const val APP_UID = 10_000
    }
}
