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

package li.mercury.bigbrother.feature.settings.impl

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.data.sampleScopes
import li.mercury.bigbrother.core.testing.repository.TestHookStatusRepository
import li.mercury.bigbrother.core.testing.repository.TestUserDataRepository
import org.junit.Rule
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class ModuleScopesViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val hooks = TestHookStatusRepository()
    private val settings = TestUserDataRepository()

    @Test
    fun givenManagerChangesWhilePaused_whenResumed_thenReadScopeAndLauncherAgain() = runTest {
        val model = ModuleScopesViewModel(hooks, settings)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        assertEquals(0, hooks.reads)
        hooks.framework.value = sampleScopes()
        hooks.launcher = "com.example.manager.Launcher"
        model.refresh()
        runCurrent()
        assertEquals(3, model.uiState.value.scopes?.missing)
        assertEquals(hooks.launcher, model.uiState.value.launcher)
        model.pause()
        runCurrent()
        hooks.framework.value = HookScopes()
        runCurrent()
        assertEquals(1, hooks.reads)
        model.refresh()
        runCurrent()
        assertEquals(2, hooks.reads)
        assertEquals(false, model.uiState.value.scopes?.connected)
        assertNull(model.uiState.value.launcher)
        assertEquals(0, hooks.checks)
    }

    @Test
    fun givenLongManagerVisit_whenScreenStartsAgain_thenRetainListUntilNewRead() = runTest {
        val model = ModuleScopesViewModel(hooks, settings)
        hooks.framework.value = sampleScopes()
        val first = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.refresh()
        runCurrent()
        model.pause()
        first.cancel()
        advanceTimeBy(6_000)
        hooks.framework.value = HookScopes()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        runCurrent()
        assertEquals(3, model.uiState.value.scopes?.missing)
        model.refresh()
        runCurrent()
        assertEquals(false, model.uiState.value.scopes?.connected)
        assertEquals(2, hooks.reads)
    }

    @Test
    fun givenReminderWriteFails_whenRetried_thenKeepScopeVisibleAndUpdatePreference() = runTest {
        val model = ModuleScopesViewModel(hooks, settings)
        hooks.framework.value = sampleScopes()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        model.refresh()
        settings.writeFailure = IOException()
        model.setShowReminder(false)
        runCurrent()
        assertEquals(true, model.uiState.value.showReminder)
        val failure = assertNotNull(model.uiState.value.message)
        settings.writeFailure = null
        model.onMessageShown(failure, retry = true)
        runCurrent()
        assertEquals(false, model.uiState.value.showReminder)
        assertEquals(3, model.uiState.value.scopes?.missing)
        assertNull(model.uiState.value.message)
    }
}
