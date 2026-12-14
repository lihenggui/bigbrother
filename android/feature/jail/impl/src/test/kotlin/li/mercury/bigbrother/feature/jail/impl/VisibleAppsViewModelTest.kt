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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AppInfoRepository
import li.mercury.bigbrother.core.data.repository.InstalledAppRepository
import li.mercury.bigbrother.core.domain.GetAppVisibilityUseCase
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.repository.TestAppInfoRepository
import li.mercury.bigbrother.core.testing.repository.TestInstalledAppRepository
import li.mercury.bigbrother.core.testing.repository.TestUserDataRepository
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class VisibleAppsViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val installed = TestInstalledAppRepository(
        apps = listOf(
            installed(10110, "com.example.caller", "Caller"),
            installed(10110, "com.example.sibling", "Sibling"),
            installed(10120, "com.example.chat", "Chat"),
            installed(10120, "com.example.notes", "Notes"),
            installed(10130, "com.example.system", "System", isSystem = true),
            installed(10140, "com.example.manager", "Manager"),
        ),
    )
    private val visibility = GetAppVisibilityUseCase(TestUserDataRepository(), "com.example.manager")

    @Test
    fun givenCallerAndMissingExceptions_whenSearching_thenSelectByPackageAndKeepRemovableExceptions() = runTest {
        val vm = VisibleAppsViewModel(installed, visibility, main.testDispatcher, TestAppInfoRepository())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.open(1_010_110, SandboxMode.Allow(setOf("com.example.chat", "com.example.manager", "com.example.gone")))
        runCurrent()
        assertEquals(listOf("Chat", "Notes"), vm.uiState.value.apps?.map { it.info.label })
        assertEquals(listOf("com.example.gone", "com.example.manager"), vm.uiState.value.unavailable)
        vm.setQuery("NOTES")
        runCurrent()
        assertEquals(listOf("Notes"), vm.uiState.value.apps?.map { it.info.label })
        assertTrue(vm.uiState.value.unavailable.isEmpty())
        assertEquals(1, installed.installedListReads)
    }

    @Test
    fun givenPreviousCatalog_whenReopenedBeforeReadCompletes_thenTheOldListCannotBeSaved() = runTest {
        val wait = CompletableDeferred<Unit>()
        val delayed = object : InstalledAppRepository by installed {
            override suspend fun getInstalledApps() = installed.getInstalledApps().also {
                if (installed.installedListReads == 2) wait.await()
            }
        }
        val vm = VisibleAppsViewModel(delayed, visibility, main.testDispatcher, TestAppInfoRepository())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.open(null, SandboxMode.ON)
        runCurrent()
        vm.toggle("com.example.chat")
        runCurrent()
        assertTrue(vm.uiState.value.canConfirm)
        vm.open(10120, SandboxMode.ON)
        runCurrent()
        assertFalse(vm.uiState.value.canConfirm)
        wait.complete(Unit)
        runCurrent()
        assertEquals(listOf("Caller", "Sibling"), vm.uiState.value.apps?.map { it.info.label })
        vm.close()
        runCurrent()
        assertFalse(vm.uiState.value.canConfirm)
    }

    @Test
    fun givenInheritedSelection_whenSavingUnchanged_thenPinsAnIndependentCopy() = runTest {
        val vm = VisibleAppsViewModel(installed, visibility, main.testDispatcher, TestAppInfoRepository())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        for (mode in listOf(SandboxMode.ON, SandboxMode.Allow(setOf("com.example.chat")))) {
            vm.open(10110, mode, "Caller", inherited = true)
            runCurrent()
            assertTrue(vm.uiState.value.canConfirm)
            val writes = mutableListOf<SandboxMode>()
            vm.save { selected, done ->
                writes += selected
                done(null)
            }
            runCurrent()
            assertEquals(listOf(mode), writes)
            assertFalse(vm.uiState.value.forVisibility)
        }
    }

    @Test
    fun givenSearchAndHiddenSelection_whenRemovingTheLastThenSavingTwice_thenWritesStrictOnceAndRetainsDraftOnError() = runTest {
        val vm = VisibleAppsViewModel(installed, visibility, main.testDispatcher, TestAppInfoRepository())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.open(null, SandboxMode.Allow(setOf("com.example.chat", "com.example.gone")))
        runCurrent()
        assertFalse(vm.uiState.value.canConfirm)
        vm.showSelected(true)
        vm.setQuery("CHAT")
        runCurrent()
        assertEquals(listOf("Chat"), vm.uiState.value.apps?.map { it.info.label })
        vm.toggle("com.example.chat")
        vm.setQuery("")
        runCurrent()
        assertTrue(vm.uiState.value.apps!!.isEmpty())
        assertEquals(listOf("com.example.gone"), vm.uiState.value.unavailable)
        vm.toggle("com.example.gone")
        var finish: ((LoadFailure?) -> Unit)? = null
        vm.save { selected, done ->
            assertEquals(SandboxMode.ON, selected)
            finish = done
        }
        vm.toggle("com.example.notes")
        vm.requestClose()
        vm.retry()
        vm.save { _, _ -> error("Duplicate write") }
        runCurrent()
        assertFalse(vm.uiState.value.canConfirm)
        checkNotNull(finish)(LoadFailure.NoRoot)
        runCurrent()
        assertEquals(LoadFailure.NoRoot, vm.uiState.value.visibility?.error)
        assertTrue(vm.uiState.value.canConfirm)
        assertTrue(vm.uiState.value.selected.isEmpty())
        vm.save { selected, done ->
            assertEquals(SandboxMode.ON, selected)
            done(null)
        }
        runCurrent()
        assertFalse(vm.uiState.value.forVisibility)
        assertEquals(1, installed.installedListReads)
    }

    @Test
    fun givenCatalogFailure_whenRetryingAndImmediatelyClosingAfterATap_thenCanKeepEditingOrDiscard() = runTest {
        installed.failure = RecordsException.NoRoot()
        val vm = VisibleAppsViewModel(installed, visibility, main.testDispatcher, TestAppInfoRepository())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.open(null, SandboxMode.ON)
        runCurrent()
        assertEquals(LoadFailure.NoRoot, vm.uiState.value.failure)
        installed.failure = null
        vm.retry()
        runCurrent()
        vm.toggle("com.example.notes")
        vm.requestClose()
        runCurrent()
        assertTrue(vm.uiState.value.visibility!!.confirmDiscard)
        vm.keepEditing()
        runCurrent()
        assertEquals(setOf("com.example.notes"), vm.uiState.value.selected)
        vm.requestClose()
        vm.close()
        runCurrent()
        assertFalse(vm.uiState.value.forVisibility)
        vm.open(null, SandboxMode.ON)
        runCurrent()
        assertTrue(vm.uiState.value.selected.isEmpty())
    }

    @Test
    fun givenPreviewFailure_whenOpeningSettings_thenFallsBackToPackageNamesAndRespectsCancellation() = runTest {
        var failure: Exception = RecordsException.CommandFailed()
        val info = object : AppInfoRepository by TestAppInfoRepository() {
            override suspend fun getAppInfo(packageNames: Collection<String>): Nothing = throw failure
        }
        val vm = VisibleAppsViewModel(installed, visibility, main.testDispatcher, info)
        val names = listOf("com.example.chat")
        assertTrue(vm.preview(names).isEmpty())
        failure = CancellationException()
        assertFailsWith<CancellationException> { vm.preview(names) }
    }

    @Test
    fun givenOversizedSelection_whenSaving_thenNoWrite() = runTest {
        val vm = VisibleAppsViewModel(installed, visibility, main.testDispatcher, TestAppInfoRepository())
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.open(null, SandboxMode.ON)
        runCurrent()
        repeat(100) { vm.toggle("com.example." + "a".repeat(170) + it) }
        runCurrent()
        assertTrue(vm.uiState.value.invalidSelection)
        assertFalse(vm.uiState.value.canConfirm)
        vm.save { _, _ -> error("Invalid selection written") }
    }
}
