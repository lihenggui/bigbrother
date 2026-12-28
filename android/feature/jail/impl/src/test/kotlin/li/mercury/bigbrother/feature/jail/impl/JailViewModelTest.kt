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

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AppInfoRepository
import li.mercury.bigbrother.core.model.AppIconSource
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.InstalledApp
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.repository.TestAppInfoRepository
import li.mercury.bigbrother.core.testing.repository.TestSandboxRepository
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class JailViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val sandboxRepository = TestSandboxRepository(
        apps = listOf(
            sandboxed(10156, "com.example.notes", enabled = true),
            sandboxed(10187, "com.example.weather", enabled = true),
            sandboxed(10204, "com.example.shopping", enabled = false),
        ),
    )
    private val appInfoRepository = TestAppInfoRepository(
        apps = mapOf(
            "com.example.notes" to AppInfo("Notes", AppIconSource("com.example.notes", 10156, 0), isSystem = false),
            "com.example.weather" to AppInfo("Arctic Weather", AppIconSource("com.example.weather", 10187, 0), isSystem = false),
        ),
    )

    private fun viewModel(sandboxRepository: TestSandboxRepository = this.sandboxRepository) = JailViewModel(sandboxRepository, appInfoRepository, currentUserId = 0)

    @Test
    fun givenIsolatedAndReleasedApps_whenRefreshed_thenOnlyIsolatedAppsListedByName() = runTest {
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.refresh()

        assertEquals(listOf("Arctic Weather", "Notes"), viewModel.uiState.value.apps?.map { it.name })
        assertNotNull(viewModel.uiState.value.status)
        assertEquals(false, viewModel.uiState.value.autoIsolate)
    }

    @Test
    fun givenRequests_whenRefreshed_thenReadForEveryApp() = runTest {
        val requests = mapOf(10156 to mapOf(SandboxItem.CLIPBOARD to 1_700_000_100L))
        sandboxRepository.recentActivities = requests
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.refresh()

        assertEquals(requests, viewModel.uiState.value.requests)
    }

    @Test
    fun givenRequestsReadBefore_whenNoLongerReadable_thenNotKept() = runTest {
        sandboxRepository.recentActivities = mapOf(10156 to mapOf(SandboxItem.CLIPBOARD to 1_700_000_100L))
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        viewModel.refresh()
        sandboxRepository.recentActivityFailure = RecordsException.CommandFailed()

        viewModel.refresh()

        assertEquals(emptyMap(), viewModel.uiState.value.requests)
    }

    @Test
    fun givenRequestsNotReadable_whenRefreshed_thenAppsListedWithoutThem() = runTest {
        sandboxRepository.recentActivityFailure = RecordsException.CommandFailed()
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.refresh()

        assertEquals(2, viewModel.uiState.value.apps?.size)
        assertEquals(emptyMap(), viewModel.uiState.value.requests)
        assertNull(viewModel.uiState.value.failure)
    }

    @Test
    fun givenAutoIsolateEnabled_whenRefreshed_thenExposesAutoIsolateState() = runTest {
        val repository = TestSandboxRepository(autoIsolate = true)
        val viewModel = viewModel(repository)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.refresh()

        assertEquals(true, viewModel.uiState.value.autoIsolate)
    }

    @Test
    fun givenAutoIsolatedTimestamp_whenCheckedAgainstWindow_thenRespects24hAndClockSkew() {
        val now = 1_700_100_000L
        fun appWith(at: Long?) = IsolatedApp(sandboxed(10156, "com.example.notes", enabled = true).copy(autoIsolatedAt = at), info = null)

        assertEquals(false, appWith(null).isNewlyAutoIsolated(now))
        assertEquals(true, appWith(now - 60L).isNewlyAutoIsolated(now))
        assertEquals(true, appWith(now + NEWLY_ISOLATED_FUTURE_SKEW_SECONDS).isNewlyAutoIsolated(now))
        assertEquals(false, appWith(now + NEWLY_ISOLATED_FUTURE_SKEW_SECONDS + 1L).isNewlyAutoIsolated(now))
        assertEquals(true, appWith(now - NEWLY_ISOLATED_WINDOW_SECONDS + 1L).isNewlyAutoIsolated(now))
        assertEquals(false, appWith(now - NEWLY_ISOLATED_WINDOW_SECONDS).isNewlyAutoIsolated(now))
    }

    @Test
    fun givenSamePackageInTwoUsers_whenListed_thenOtherUsersCopyMarked() = runTest {
        val repository = TestSandboxRepository(
            apps = listOf(sandboxed(10156, "com.example.notes", enabled = true), sandboxed(1_010_156, "com.example.notes", enabled = true)),
        )
        val viewModel = viewModel(repository)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.refresh()

        assertEquals(listOf(null, 10), viewModel.uiState.value.apps?.map { it.otherUser })
        assertEquals(listOf("Notes", "Notes"), viewModel.uiState.value.apps?.map { it.name })
    }

    @Test
    fun givenAppOpsNotHeld_whenAppsIsolated_thenToldNotHeld() = runTest {
        sandboxRepository.status = sandboxRepository.status.copy(appOps = false)
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.refresh()

        assertEquals(false, viewModel.uiState.value.status?.appOps)
    }

    @Test
    fun givenAppOpsNotHeld_whenNoAppIsolated_thenNotTold() = runTest {
        // The daemon holds app ops only for an app in the sandbox.
        val repository = TestSandboxRepository(apps = listOf(sandboxed(10204, "com.example.shopping", enabled = false)))
        repository.status = repository.status.copy(appOps = false)
        val viewModel = viewModel(repository)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.refresh()

        assertEquals(true, viewModel.uiState.value.status?.appOps)
    }

    @Test
    fun givenStatusReadWithNoAppIsolated_whenAppIsolated_thenAppOpsNotTold() = runTest {
        val repository = TestSandboxRepository()
        repository.status = repository.status.copy(appOps = false)
        val viewModel = viewModel(repository)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        viewModel.refresh()

        viewModel.isolate(listOf(installed(10204, "com.example.shopping", "Shopping")))

        assertEquals(listOf("com.example.shopping"), viewModel.uiState.value.apps?.map { it.app.packageName })
        assertEquals(true, viewModel.uiState.value.status?.appOps)
    }

    @Test
    fun givenDaemonFailing_whenRefreshed_thenFailureShown() = runTest {
        sandboxRepository.failure = RecordsException.CommandFailed()
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.refresh()

        assertNotNull(viewModel.uiState.value.failure)
        assertNull(viewModel.uiState.value.apps)
    }

    @Test
    fun givenAppsChosen_whenIsolated_thenToldOnceAndUndoReleasesThem() = runTest {
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        val chosen = listOf(installed(10204, "com.example.shopping", "Shopping"), installed(10231, "com.example.flashlight", "Flashlight"))

        viewModel.isolate(chosen)

        val message = assertIs<JailMessage.Isolated>(viewModel.uiState.value.message)
        assertEquals(listOf("Shopping", "Flashlight"), message.apps.map { it.info.label })
        assertEquals(listOf("com.example.shopping", "com.example.flashlight"), sandboxRepository.isolated)
        assertEquals(1, sandboxRepository.refreshCalls)

        viewModel.onMessageShown(message)
        viewModel.undoIsolate(message.apps)

        assertNull(viewModel.uiState.value.message)
        assertEquals(listOf("com.example.shopping", "com.example.flashlight"), sandboxRepository.released)
        assertEquals(2, sandboxRepository.refreshCalls)
    }

    @Test
    fun givenOneAppFailing_whenSeveralIsolated_thenOthersIsolatedWithUndoAndFailedOneNamed() = runTest {
        sandboxRepository.failsToIsolate = mapOf("com.example.shopping" to RecordsException.CommandFailed(LoadFailure.Operation.APP_MISSING))
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        viewModel.refresh()

        viewModel.isolate(threeApps)

        assertEquals(listOf("com.example.flashlight", "com.example.keyboard"), sandboxRepository.isolated)
        val message = assertIs<JailMessage.Isolated>(viewModel.uiState.value.message)
        assertEquals(listOf("Flashlight", "Keyboard"), message.apps.map { it.info.label })
        assertEquals(listOf("Shopping"), message.notIsolated.map { it.info.label })

        viewModel.onMessageShown(message)
        viewModel.undoIsolate(message.apps)

        assertEquals(listOf("com.example.flashlight", "com.example.keyboard"), sandboxRepository.released)
    }

    @Test
    fun givenModuleOutdated_whenSeveralIsolated_thenStopsAndLeftOnesNotIsolated() = runTest {
        sandboxRepository.failsToIsolate = mapOf("com.example.shopping" to RecordsException.ModuleOutdated())
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.isolate(threeApps)

        // Keyboard would have been isolated, had it been tried.
        assertEquals(listOf("com.example.flashlight"), sandboxRepository.isolated)
        val message = assertIs<JailMessage.Isolated>(viewModel.uiState.value.message)
        assertEquals(listOf("Flashlight"), message.apps.map { it.info.label })
        assertEquals(listOf("Shopping", "Keyboard"), message.notIsolated.map { it.info.label })
    }

    @Test
    fun givenNoRoot_whenSeveralIsolated_thenEveryAppNamedWithReason() = runTest {
        sandboxRepository.failure = RecordsException.NoRoot()
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.isolate(threeApps)

        assertEquals(JailMessage.NotIsolated(threeApps, LoadFailure.NoRoot), viewModel.uiState.value.message)
    }

    @Test
    fun givenPackageNameFallback_whenIsolationFails_thenMessageKeepsRawAppAndReason() = runTest {
        sandboxRepository.failure = RecordsException.CommandFailed()
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        val chosen = listOf(installed(10204, "com.example.shopping", "com.example.shopping"))
        viewModel.isolate(chosen)

        assertEquals(JailMessage.NotIsolated(chosen, LoadFailure.Operation.COMMAND_FAILED), viewModel.uiState.value.message)
    }

    @Test
    fun givenListUnreadableAfterwards_whenIsolated_thenToldIsolatedWithUndo() = runTest {
        sandboxRepository.refreshFailure = RecordsException.CommandFailed()
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.isolate(listOf(installed(10204, "com.example.shopping", "Shopping")))

        val message = assertIs<JailMessage.Isolated>(viewModel.uiState.value.message)
        assertEquals(listOf("Shopping"), message.apps.map { it.info.label })
        assertEquals(emptyList(), message.notIsolated)
    }

    @Test
    fun givenOneAppFailingToRelease_whenUndone_thenOthersReleasedAndFailedOneNamed() = runTest {
        sandboxRepository.failsToRelease = mapOf("com.example.flashlight" to RecordsException.CommandFailed(LoadFailure.Operation.DATABASE_BUSY))
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        viewModel.isolate(threeApps)
        val message = assertIs<JailMessage.Isolated>(viewModel.uiState.value.message)
        viewModel.onMessageShown(message)

        viewModel.undoIsolate(message.apps)

        assertEquals(listOf("com.example.shopping", "com.example.keyboard"), sandboxRepository.released)
        assertEquals(JailMessage.NotReleased(threeApps.take(1), LoadFailure.Operation.DATABASE_BUSY), viewModel.uiState.value.message)
    }

    @Test
    fun givenAppInfoFailure_whenRefreshedAgain_thenKeepsAppsAliveAndRecoversLabels() = runTest {
        var failInfo = true
        val flakyInfo = object : AppInfoRepository by appInfoRepository {
            override suspend fun getAppInfo(packageNames: Collection<String>): Map<String, AppInfo> {
                if (failInfo) throw RecordsException.CommandFailed(LoadFailure.Operation.INSTALLED_APPS_UNAVAILABLE)
                return appInfoRepository.getAppInfo(packageNames)
            }
        }
        val viewModel = JailViewModel(sandboxRepository, flakyInfo, currentUserId = 0)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.refresh()
        assertEquals(listOf("com.example.notes", "com.example.weather"), viewModel.uiState.value.apps?.map { it.name })

        failInfo = false
        viewModel.refresh()
        assertEquals(listOf("Arctic Weather", "Notes"), viewModel.uiState.value.apps?.map { it.name })
    }

    private val threeApps = listOf(
        installed(10231, "com.example.flashlight", "Flashlight"),
        installed(10204, "com.example.shopping", "Shopping"),
        installed(10120, "com.example.keyboard", "Keyboard"),
    )
}

internal fun sandboxed(uid: Int, packageName: String, enabled: Boolean) = SandboxedApp(uid, packageName, enabled, created = 0, settings = emptyMap(), items = emptyMap())

internal fun installed(uid: Int, packageName: String, label: String, isSystem: Boolean = false) = InstalledApp(
    packageName,
    uid,
    AppInfo(label, AppIconSource(packageName, uid, 0), isSystem),
)
