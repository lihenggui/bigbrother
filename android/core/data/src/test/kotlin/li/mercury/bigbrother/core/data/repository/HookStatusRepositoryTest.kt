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

package li.mercury.bigbrother.core.data.repository

import android.os.Bundle
import io.github.libxposed.service.HookedProcess
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.IHotReloadCallback
import io.github.libxposed.service.IXposedService
import io.github.libxposed.service.XposedService
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.model.HookManager
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.HookTarget
import li.mercury.bigbrother.core.model.RestartReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HookStatusRepositoryTest {
    private val history = ScopeHistory()
    private val contacts = Provider("com.samsung.android.providers.contacts", 10003, "android.process.acore")
    private val targets = scopeTargets { if (it == "com.android.contacts") contacts else null }
    private val systemOnly = FrameworkScope(HookManager.VECTOR, setOf("system"))
    private val selected = FrameworkScope(HookManager.VECTOR, setOf(contacts.packageName))
    private val current = RunningModule(contacts.uid, contacts.process, ModuleState.CURRENT)

    @Test
    fun givenVendorProvider_whenReadingScope_thenMatchTheResolvedPackageSeparatelyFromSystem() {
        val snapshot = history.snapshot(targets, listOf(selected))
        assertEquals(HookScope.SELECTED, snapshot.contacts)
        assertEquals(HookScope.EXCLUDED, snapshot.system)
        assertEquals(1, snapshot.missing)
        assertEquals(0, snapshot.pending)
        assertEquals(contacts.packageName, snapshot.entries.last().packageName)
        assertEquals(HookScope.EXCLUDED, history.snapshot(targets, listOf(systemOnly)).contacts)
    }

    @Test
    fun givenMissingAndUnsupportedProviders_whenReadingScope_thenOnlyCountSupportedTargets() {
        val actual = scopeTargets {
            when (it) {
                "media" -> Provider("com.google.android.providers.media.module", 10005, "media")
                "com.android.contacts" -> contacts.copy(packageName = "com.example.other")
                else -> null
            }
        }
        assertEquals(setOf(HookTarget.SYSTEM, HookTarget.MEDIA), actual.keys)
        val snapshot = history.snapshot(actual, listOf(systemOnly), complete = false)
        assertEquals(1, snapshot.missing)
        assertEquals(HookScope.UNKNOWN, snapshot.contacts)
        assertTrue(snapshot.unknown)
    }

    @Test
    fun givenMissingScopes_whenFrameworkCannotAddThem_thenDoNotOfferToRequestThem() {
        fun requestable(vararg frameworks: FrameworkScope) = history.snapshot(targets, frameworks.toList()).entries.filter { it.canRequest }.map { it.target }
        val empty = FrameworkScope(HookManager.VECTOR, emptySet())
        assertEquals(listOf(HookTarget.SYSTEM, HookTarget.CONTACTS), requestable(empty))
        assertEquals(listOf(HookTarget.CONTACTS), requestable(empty.copy(canRequestSystem = false)))
        assertEquals(listOf(HookTarget.SYSTEM), requestable(selected))
        assertEquals(emptyList(), requestable(empty, empty.copy(manager = HookManager.LSPOSED)))
        assertEquals(emptyList(), requestable(empty.copy(packages = null)))
    }

    @Test
    fun givenVectorBuild_whenItRefusesSystem_thenDoNotRequestIt() {
        assertFalse(canRequestSystem(HookManager.VECTOR, build = 3084))
        assertTrue(canRequestSystem(HookManager.VECTOR, build = 3085))
        assertFalse(canRequestSystem(HookManager.VECTOR, build = null))
        assertTrue(canRequestSystem(HookManager.LSPOSED, build = null))
    }

    @Test
    fun givenServiceFailure_whenOtherFrameworkIsConnected_thenOnlyTrustConfirmedSelections() {
        val failed = FrameworkScope(null, null)
        val snapshot = history.snapshot(targets, listOf(failed, selected))
        assertEquals(HookScope.SELECTED, snapshot.contacts)
        assertEquals(HookScope.UNKNOWN, snapshot.system)
        assertEquals(0, snapshot.missing)
        assertTrue(snapshot.unknown)
        val disconnected = history.snapshot(targets, emptyList())
        assertFalse(disconnected.connected)
        assertEquals(0, disconnected.missing)
        assertTrue(disconnected.unknown)
    }

    @Test
    fun givenSelectionChange_whenMatchingProcessLoads_thenClearRestartAdvice() {
        history.snapshot(targets, listOf(systemOnly))
        val others = listOf(current.copy(uid = 10004), current.copy(process = "other"))
        assertEquals(RestartReason.SETUP, history.snapshot(targets, listOf(selected.copy(running = others))).restart)
        val loaded = history.snapshot(targets, listOf(selected.copy(running = listOf(current))))
        assertEquals(HookScope.LOADED, loaded.contacts)
        assertEquals(0, loaded.pending)
        assertEquals(0, history.snapshot(targets, listOf(selected)).pending)
    }

    @Test
    fun givenStaleProcess_whenItsVersionHasTheSameHook_thenTreatItAsCurrent() {
        val stale = HookedTarget.State.STALE
        assertEquals(ModuleState.CURRENT, moduleState(stale, loadedVersion = 25, sameHook = setOf(24, 25), replaced = false))
        assertEquals(ModuleState.OUTDATED, moduleState(stale, loadedVersion = 23, sameHook = setOf(24, 25), replaced = true))
        assertEquals(ModuleState.OUTDATED, moduleState(stale, loadedVersion = 0, sameHook = emptySet(), replaced = true))
    }

    @Test
    fun givenOldHook_whenItIsYetToBeReplaced_thenOnlyAFailureAsksForARestart() {
        fun state(state: HookedTarget.State) = moduleState(state, loadedVersion = 23, sameHook = emptySet(), replaced = false)
        assertEquals(ModuleState.UNKNOWN, state(HookedTarget.State.STALE))
        assertEquals(ModuleState.UNKNOWN, state(HookedTarget.State.RELOADING))
        assertEquals(ModuleState.OUTDATED, state(HookedTarget.State.FAILED))
    }

    /**
     * The framework as the app finds it behind its binder, where version 25 is installed. The library's own class is
     * built from it.
     */
    private class Framework(private val api: Int = 102) : IXposedService.Default() {
        val processes = mutableListOf<HookedProcess>()
        val asked = mutableListOf<Long>()
        var answer: (HookedProcess, IHotReloadCallback) -> Unit = { process, callback ->
            process.state = HookedProcess.TARGET_STATE_UP_TO_DATE
            process.loadedVersionCode = 25
            callback.onHotReloadResult(IXposedService.HOT_RELOAD_SUCCEEDED, null)
        }

        fun process(id: Long, state: Int, version: Long) {
            processes += HookedProcess().apply {
                targetId = id
                pid = id.toInt()
                processName = "process$id"
                this.state = state
                loadedVersionCode = version
            }
        }

        override fun getApiVersion() = api
        override fun getRunningTargets(): List<HookedProcess> = processes
        override fun hotReloadModule(targetId: Long, data: Bundle?, callback: IHotReloadCallback) {
            asked += targetId
            answer(processes.single { it.targetId == targetId }, callback)
        }

        val service: XposedService = XposedService::class.java.getDeclaredConstructor(IXposedService::class.java)
            .apply { isAccessible = true }.newInstance(this)

        fun states(sameHook: Set<Long>) = service.runningTargets.map { moduleState(it.state, it.loadedVersionCode, sameHook, replaced = true) }
    }

    @Test
    fun givenOldHooks_whenReplaced_thenOnlyProcessesWithAnotherHookAreAsked() = runTest {
        val framework = Framework().apply {
            process(1, HookedProcess.TARGET_STATE_STALE, version = 23)
            process(2, HookedProcess.TARGET_STATE_STALE, version = 24)
            process(3, HookedProcess.TARGET_STATE_UP_TO_DATE, version = 25)
            process(4, HookedProcess.TARGET_STATE_RELOADING, version = 23)
            process(5, HookedProcess.TARGET_STATE_STALE, version = 23)
        }
        assertTrue(framework.service.replaceHooks(sameHook = setOf(24)))
        assertFalse(framework.service.replaceHooks(sameHook = setOf(24)))
        assertEquals(listOf(1L, 5L), framework.asked)
        val current = ModuleState.CURRENT
        assertEquals(listOf(current, current, current, ModuleState.UNKNOWN, current), framework.states(setOf(24)))
    }

    @Test
    fun givenProcessThatRefuses_whenHooksAreReplacedAgain_thenItIsLeftForARestart() = runTest {
        val framework = Framework().apply {
            process(1, HookedProcess.TARGET_STATE_STALE, version = 23)
            answer = { process, callback ->
                process.state = HookedProcess.TARGET_STATE_FAILED
                callback.onHotReloadResult(IXposedService.HOT_RELOAD_FAILED, null)
            }
        }
        framework.service.replaceHooks(sameHook = emptySet())
        framework.service.replaceHooks(sameHook = emptySet())
        assertEquals(listOf(1L), framework.asked)
        assertEquals(listOf(ModuleState.OUTDATED), framework.states(emptySet()))
    }

    @Test
    fun givenProcessThatNeverAnswers_whenReplacingHooks_thenGoOnWithTheOthers() = runTest {
        val framework = Framework().apply {
            process(1, HookedProcess.TARGET_STATE_STALE, version = 23)
            process(2, HookedProcess.TARGET_STATE_STALE, version = 23)
            process(3, HookedProcess.TARGET_STATE_STALE, version = 23)
            answer = { process, _ -> check(process.targetId != 2L) }
        }
        framework.service.replaceHooks(sameHook = emptySet())
        assertEquals(listOf(1L, 2L, 3L), framework.asked)
    }

    @Test
    fun givenFrameworkWithoutReloads_whenReplacingHooks_thenAskNothing() = runTest {
        val framework = Framework(api = 101).apply { process(1, HookedProcess.TARGET_STATE_STALE, version = 23) }
        framework.service.replaceHooks(sameHook = emptySet())
        assertEquals(emptyList(), framework.asked)
    }

    @Test
    fun givenNoSelectionChange_whenOldCodeIsRunning_thenRecommendRestart() {
        val uncertain = selected.copy(running = listOf(current.copy(state = ModuleState.UNKNOWN)))
        assertEquals(0, history.snapshot(targets, listOf(uncertain)).pending)
        val old = selected.copy(running = listOf(current.copy(state = ModuleState.OUTDATED)))
        assertEquals(RestartReason.UPDATE, history.snapshot(targets, listOf(old)).restart)
        val cleared = history.snapshot(targets, listOf(selected.copy(packages = emptySet())))
        assertEquals(0, cleared.pending)
        val switched = history.snapshot(targets, listOf(systemOnly))
        assertEquals(HookTarget.SYSTEM, switched.entries.single { it.needsRestart }.target)
    }
}
