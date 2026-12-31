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

package li.mercury.bigbrother.core.testing.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.SandboxRepository
import li.mercury.bigbrother.core.model.FIRST_APPLICATION_UID
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.model.SandboxedApp

/**
 * A sandbox kept in memory, worked out the way the daemon does it: an app's
 * own settings over the global ones, every item on unless set otherwise. As
 * in the app, a change that was made does not fail when the lists cannot be
 * read again; they stay as they were.
 */
class TestSandboxRepository(
    apps: List<SandboxedApp> = emptyList(),
    global: Map<SandboxItem, SandboxMode> = emptyMap(),
    var deviceStatus: SandboxStatus = SandboxStatus(gate = true, appOps = true, androidIdHook = true, appListHook = true, uriGrantsHook = true, adIdHook = true, permissionsHook = true),
    autoIsolate: Boolean = false,
) : SandboxRepository {
    /** Thrown by every call while set. */
    var failure: RecordsException? = null

    /** Thrown by [refresh] while set. */
    var refreshFailure: RecordsException? = null

    /** Runs inside each [refresh], after it is counted: a test can hold the read here. */
    var beforeRefresh: suspend () -> Unit = {}

    /** Recent access timestamps per package for [getRecentActivity]. */
    var recentActivity: Map<String, Map<SandboxItem, Long>> = emptyMap()

    /** Recent access timestamps per uid for [getRecentActivities]. */
    var recentActivities: Map<Int, Map<SandboxItem, Long>> = emptyMap()

    /** Thrown by [getRecentActivity] and [getRecentActivities] while set. */
    var recentActivityFailure: RecordsException? = null

    /** Packages that cannot be put in the sandbox, with what trying throws. */
    var failsToIsolate: Map<String, RecordsException> = emptyMap()

    /** Packages that cannot be taken out of the sandbox, with what trying throws. */
    var failsToRelease: Map<String, RecordsException> = emptyMap()

    /** How many apps releasing every app leaves in the sandbox. */
    var releaseAllLeaves: Int = 0

    /** The packages put in and taken out, in order. */
    val isolated = mutableListOf<String>()
    val released = mutableListOf<String>()
    val releaseGuards = mutableListOf<Pair<Int?, String?>>()
    val setGlobalCalls = mutableListOf<Map<SandboxItem, SandboxMode>>()
    val setItemsCalls = mutableListOf<Map<SandboxItem, SandboxMode?>>()

    private val globalModes = global.toMutableMap()
    private val stored = apps.toMutableList()

    /** What the next [refresh] finds. */
    fun replaceApps(apps: List<SandboxedApp>) {
        stored.clear()
        stored += apps
    }

    private var autoIsolateOn = autoIsolate

    private val _apps = MutableStateFlow<List<SandboxedApp>?>(null)
    override val apps: StateFlow<List<SandboxedApp>?> = _apps

    private val _global = MutableStateFlow<Map<SandboxItem, SandboxMode>?>(null)
    override val global: StateFlow<Map<SandboxItem, SandboxMode>?> = _global

    private val _autoIsolate = MutableStateFlow<Boolean?>(null)
    override val autoIsolate: StateFlow<Boolean?> = _autoIsolate

    var refreshCalls = 0
        private set

    override suspend fun refresh() {
        refreshCalls++
        beforeRefresh()
        check()
        refreshFailure?.let { throw it }
        _apps.value = stored.map { it.copy(items = applies(it.settings)) }
        _global.value = applies(emptyMap())
        _autoIsolate.value = autoIsolateOn
    }

    private val _status = MutableStateFlow<SandboxStatus?>(null)
    override val status: StateFlow<SandboxStatus?> = _status

    override suspend fun refreshStatus() {
        check()
        _status.value = deviceStatus.relevantTo(_apps.value.orEmpty())
    }

    override suspend fun getRecentActivity(packageName: String, userId: Int, hours: Int): Map<SandboxItem, Long> {
        check()
        recentActivityFailure?.let { throw it }
        return recentActivity[packageName].orEmpty()
    }

    override suspend fun getRecentActivities(hours: Int): Map<Int, Map<SandboxItem, Long>> {
        check()
        recentActivityFailure?.let { throw it }
        return recentActivities
    }

    override suspend fun isolate(packageName: String, userId: Int, refresh: Boolean) {
        check()
        failsToIsolate[packageName]?.let { throw it }
        isolated += packageName
        val index = stored.indexOfFirst { it.packageName == packageName }
        if (index >= 0) {
            stored[index] = stored[index].copy(enabled = true, autoIsolatedAt = null)
        } else {
            stored += SandboxedApp(FIRST_APPLICATION_UID + stored.size, packageName, true, 0, emptyMap(), emptyMap())
        }
        if (refresh) refreshAfterChange()
    }

    /** Replaces a stored entry (e.g. simulating a same-UID reinstall with a new installId). */
    fun replaceEntry(app: SandboxedApp) {
        stored.replaceAll { if (it.uid == app.uid) app else it }
        _apps.value = stored.map { it.copy(items = applies(it.settings)) }
    }

    override suspend fun release(
        packageName: String,
        userId: Int,
        refresh: Boolean,
        uid: Int?,
        installId: String?,
    ) {
        check()
        failsToRelease[packageName]?.let { throw it }
        val current = stored.firstOrNull { it.packageName == packageName }
        if (current != null && uid != null && current.uid != uid) {
            throw RecordsException.CommandFailed()
        }
        if (current != null && !installId.isNullOrBlank() && current.installId.isNotBlank() && current.installId != installId) {
            throw RecordsException.CommandFailed()
        }
        released += packageName
        releaseGuards += uid to installId
        stored.replaceAll { if (it.packageName == packageName) it.copy(enabled = false, autoIsolatedAt = null) else it }
        if (refresh) refreshAfterChange()
    }

    override suspend fun releaseAll(): Int {
        check()
        val kept = stored.filter { it.enabled }.take(releaseAllLeaves).toSet()
        stored.replaceAll { if (it in kept) it else it.copy(enabled = false) }
        refreshAfterChange()
        return kept.size
    }

    override suspend fun setItems(
        packageName: String,
        userId: Int,
        changes: Map<SandboxItem, SandboxMode?>,
        refresh: Boolean,
    ): SandboxedApp? {
        check()
        setItemsCalls += changes
        stored.replaceAll { app ->
            if (app.packageName != packageName) return@replaceAll app
            val settings = app.settings.toMutableMap()
            changes.forEach { (item, mode) -> if (mode == null) settings.remove(item) else settings[item] = mode }
            val recording = when (changes[SandboxItem.NETWORK_RECORD]) {
                SandboxMode.ON -> app.recordingSince ?: 1L
                SandboxMode.OFF -> null
                else -> app.recordingSince
            }
            app.copy(settings = settings, recordingSince = recording)
        }
        return if (refreshAfterChange()) _apps.value?.firstOrNull { it.packageName == packageName && it.userId == userId } else null
    }

    override suspend fun setFolder(packageName: String, userId: Int, folder: String, shared: Boolean) {
        check()
        stored.replaceAll { app ->
            if (app.packageName != packageName) return@replaceAll app
            app.copy(sharedFolders = if (shared) (app.sharedFolders + folder).distinct().sorted() else app.sharedFolders - folder)
        }
        refreshAfterChange()
    }

    override suspend fun setGlobal(changes: Map<SandboxItem, SandboxMode>) {
        check()
        setGlobalCalls += changes
        globalModes += changes
        refreshAfterChange()
    }

    override suspend fun setAutoIsolate(on: Boolean) {
        check()
        autoIsolateOn = on
        refreshAfterChange()
    }

    private fun applies(own: Map<SandboxItem, SandboxMode>): Map<SandboxItem, SandboxMode> = SandboxItem.entries.associateWith { own[it] ?: globalModes[it] ?: it.default }

    private suspend fun refreshAfterChange(): Boolean = try {
        refresh()
        true
    } catch (_: RecordsException) {
        // Made all the same.
        false
    }

    private fun check() {
        failure?.let { throw it }
    }
}
