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

import io.github.libxposed.service.HookedTarget
import li.mercury.bigbrother.core.model.HookManager
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.HookTarget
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
        assertEquals(1, history.snapshot(targets, listOf(selected.copy(running = others))).pending)
        val loaded = history.snapshot(targets, listOf(selected.copy(running = listOf(current))))
        assertEquals(HookScope.LOADED, loaded.contacts)
        assertEquals(0, loaded.pending)
        assertEquals(0, history.snapshot(targets, listOf(selected)).pending)
    }

    @Test
    fun givenStaleProcess_whenItsVersionHasTheSameHook_thenTreatItAsCurrent() {
        val stale = HookedTarget.State.STALE
        assertEquals(ModuleState.CURRENT, moduleState(stale, loadedVersion = 25, sameHook = setOf(24, 25)))
        assertEquals(ModuleState.OUTDATED, moduleState(stale, loadedVersion = 23, sameHook = setOf(24, 25)))
        assertEquals(ModuleState.OUTDATED, moduleState(stale, loadedVersion = 0, sameHook = emptySet()))
        assertEquals(ModuleState.UNKNOWN, moduleState(HookedTarget.State.FAILED, loadedVersion = 25, sameHook = setOf(25)))
    }

    @Test
    fun givenNoSelectionChange_whenOldCodeIsRunning_thenRecommendRestart() {
        val uncertain = selected.copy(running = listOf(current.copy(state = ModuleState.UNKNOWN)))
        assertEquals(0, history.snapshot(targets, listOf(uncertain)).pending)
        val old = selected.copy(running = listOf(current.copy(state = ModuleState.OUTDATED)))
        assertEquals(1, history.snapshot(targets, listOf(old)).pending)
        val cleared = history.snapshot(targets, listOf(selected.copy(packages = emptySet())))
        assertEquals(0, cleared.pending)
        val switched = history.snapshot(targets, listOf(systemOnly))
        assertEquals(HookTarget.SYSTEM, switched.entries.single { it.needsRestart }.target)
    }
}
