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

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.DEFAULT
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.bbd.BbdDataSource
import li.mercury.bigbrother.core.data.bbd.BbdSandboxGlobal
import li.mercury.bigbrother.core.data.bbd.asExternalModel
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.model.SandboxedApp
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The jail: the apps put in the sandbox, what it keeps from each, the global
 * settings, and whether newly installed apps are put in. The daemon keeps all
 * of it; every change goes through it, and what it then reports is what
 * [apps], [global] and [autoIsolate] hold.
 *
 * A change throws only if the daemon did not make it. If the lists cannot be
 * read again afterwards, they stay as they were until the next [refresh].
 */
interface SandboxRepository {
    /** The apps in the sandbox, and those that were and kept their settings; null until read. */
    val apps: StateFlow<List<SandboxedApp>?>

    /** Every item's mode for an app without its own; null until read. */
    val global: StateFlow<Map<SandboxItem, SandboxMode>?>

    /** Whether apps installed from now on are isolated, with the global settings; null until read. */
    val autoIsolate: StateFlow<Boolean?>

    /** Which parts of the sandbox work on this device; null until read, and if the last read failed. */
    val status: StateFlow<SandboxStatus?>

    /** Reads [apps], [global] and [autoIsolate] again. If the hooks changed, a [status] read before is too. */
    suspend fun refresh()

    /** Reads [status] again, and the [apps] if the hooks changed. */
    suspend fun refreshStatus()

    /** Latest access timestamp (epochSeconds) per sandbox item within the last [hours] for this installation. */
    suspend fun getRecentActivity(packageName: String, userId: Int, hours: Int = 1): Map<SandboxItem, Long>

    /** [getRecentActivity] of every isolated app that asked for anything, by uid. */
    suspend fun getRecentActivities(hours: Int): Map<Int, Map<SandboxItem, Long>>

    /** Puts an app, with every package that shares its uid, in the sandbox. Batch callers can defer the list read. */
    suspend fun isolate(packageName: String, userId: Int, refresh: Boolean = true)

    /**
     * Takes an app out of the sandbox; it keeps its settings. Batch callers
     * can defer the list read. When [uid] or [installId] is provided, the
     * daemon refuses if a replacement installation now owns the package.
     */
    suspend fun release(
        packageName: String,
        userId: Int,
        refresh: Boolean = true,
        uid: Int? = null,
        installId: String? = null,
    )

    /** Takes every app out of the sandbox; returns how many are in it still. */
    suspend fun releaseAll(): Int

    /**
     * Sets the modes, with null meaning the global setting. Returns the app from
     * a fresh read when available.
     */
    suspend fun setItems(
        packageName: String,
        userId: Int,
        changes: Map<SandboxItem, SandboxMode?>,
        refresh: Boolean = true,
    ): SandboxedApp?

    /**
     * Has the app read and write [folder] of the device's storage, such as
     * `Documents/Notes`, although its storage is isolated; or with [shared]
     * false no longer. The files stay as they are.
     */
    suspend fun setFolder(packageName: String, userId: Int, folder: String, shared: Boolean)

    suspend fun setGlobal(changes: Map<SandboxItem, SandboxMode>)

    /** Turns the isolation of newly installed apps on or off; turning it on leaves installed apps as they are. */
    suspend fun setAutoIsolate(on: Boolean)
}

@Singleton
internal class RootSandboxRepository @Inject constructor(
    private val bbd: BbdDataSource,
    @Dispatcher(DEFAULT) private val defaultDispatcher: CoroutineDispatcher,
) : SandboxRepository {
    private val _apps = MutableStateFlow<List<SandboxedApp>?>(null)
    override val apps: StateFlow<List<SandboxedApp>?> = _apps.asStateFlow()

    private val _global = MutableStateFlow<Map<SandboxItem, SandboxMode>?>(null)
    override val global: StateFlow<Map<SandboxItem, SandboxMode>?> = _global.asStateFlow()

    private val _autoIsolate = MutableStateFlow<Boolean?>(null)
    override val autoIsolate: StateFlow<Boolean?> = _autoIsolate.asStateFlow()

    private val _status = MutableStateFlow<SandboxStatus?>(null)
    override val status: StateFlow<SandboxStatus?> = _status.asStateFlow()

    private val readLock = Mutex()

    override suspend fun refresh(): Unit = withContext(defaultDispatcher) {
        readLock.withLock {
            val apps = listApps()
            // The apps are told apart by how they differ from the global
            // settings, so those are published first; without them, the apps still are.
            try {
                publishGlobal(bbd.getSandboxGlobal())
            } finally {
                publishApps(apps)
            }
        }
    }

    override suspend fun refreshStatus(): Unit = withContext(defaultDispatcher) {
        readLock.withLock {
            readStatus()
            if (!hooksDiffer()) return@withLock
            try {
                publishApps(listApps())
            } catch (e: RecordsException) {
                Timber.w("Sandbox status read, isolated apps not: %s", e.toLoadFailure())
            }
        }
    }

    private suspend fun listApps(): List<SandboxedApp> = bbd.listSandboxApps().map { it.asExternalModel() }

    private suspend fun publishApps(apps: List<SandboxedApp>) {
        _apps.value = apps
        if (!hooksDiffer()) return
        try {
            readStatus()
        } catch (e: RecordsException) {
            Timber.w("Isolated apps read, status not: %s", e.toLoadFailure())
        }
    }

    /**
     * App ops reported not held while no app needed them say nothing about
     * an app put in afterwards, which the daemon holds them for first.
     */
    private suspend fun readStatus() {
        _status.value = try {
            bbd.getSandboxStatus().asExternalModel().relevantTo(_apps.value.orEmpty())
        } catch (e: RecordsException) {
            _status.value = null
            throw e
        }
    }

    /** Whether the hooks changed between reading [apps] and [status], which both tell of them. */
    private fun hooksDiffer(): Boolean {
        val listed = _apps.value?.firstOrNull() ?: return false
        val status = _status.value ?: return false
        return listed.hookHealth != status.hookHealth
    }

    private fun publishGlobal(settings: BbdSandboxGlobal) {
        _global.value = settings.items
        _autoIsolate.value = settings.auto
    }

    override suspend fun getRecentActivity(packageName: String, userId: Int, hours: Int): Map<SandboxItem, Long> = bbd.getSandboxRecentActivity(packageName, userId, hours)

    override suspend fun getRecentActivities(hours: Int): Map<Int, Map<SandboxItem, Long>> = bbd.getSandboxRecentActivities(hours)

    override suspend fun isolate(packageName: String, userId: Int, refresh: Boolean) {
        bbd.enableSandbox(packageName, userId)
        if (refresh) refreshAfter("enable")
    }

    override suspend fun release(
        packageName: String,
        userId: Int,
        refresh: Boolean,
        uid: Int?,
        installId: String?,
    ) {
        bbd.disableSandbox(packageName, userId, uid, installId)
        if (refresh) refreshAfter("disable")
    }

    override suspend fun releaseAll(): Int {
        val answer = try {
            bbd.disableAllSandboxes()
        } catch (e: RecordsException.BadResponse) {
            // The command ran and may have released apps even though the count is unreadable.
            refreshAfter("disable --all")
            throw e
        }
        refreshAfter("disable --all")
        return answer.failedCount
    }

    override suspend fun setItems(
        packageName: String,
        userId: Int,
        changes: Map<SandboxItem, SandboxMode?>,
        refresh: Boolean,
    ): SandboxedApp? {
        if (changes.isEmpty()) return null
        bbd.setSandboxItems(packageName, userId, changes)
        if (!refresh) return null
        return refreshAfter("set") {
            withContext(defaultDispatcher) {
                readLock.withLock {
                    val apps = listApps()
                    publishApps(apps)
                    val updated = apps.firstOrNull { it.packageName == packageName && it.userId == userId }
                    if (_global.value == null) publishGlobal(bbd.getSandboxGlobal())
                    updated
                }
            }
        }
    }

    override suspend fun setFolder(packageName: String, userId: Int, folder: String, shared: Boolean) {
        bbd.setSandboxFolder(packageName, userId, folder, shared)
        refreshAfter(if (shared) "share" else "unshare")
    }

    override suspend fun setGlobal(changes: Map<SandboxItem, SandboxMode>) {
        if (changes.isEmpty()) return
        withContext(defaultDispatcher) {
            readLock.withLock {
                val settings = bbd.setSandboxGlobal(changes)
                // Take the returned settings even when refreshing the apps fails.
                if (settings != null) publishGlobal(settings)
                refreshAfter("global") {
                    publishApps(listApps())
                    if (settings == null) publishGlobal(bbd.getSandboxGlobal())
                }
            }
        }
    }

    override suspend fun setAutoIsolate(on: Boolean) {
        withContext(defaultDispatcher) {
            readLock.withLock {
                val confirmed = bbd.setSandboxAuto(on)
                _autoIsolate.value = confirmed ?: on
                if (confirmed == null || _global.value == null) {
                    refreshAfter("auto") { publishGlobal(bbd.getSandboxGlobal()) }
                }
            }
        }
    }

    /**
     * Reads the lists again after [command] was made. The change stands even
     * if they cannot be read: failing it here would have the caller report
     * as not made what the daemon did.
     */
    private suspend fun refreshAfter(command: String) {
        refreshAfter(command) { refresh() }
    }

    private suspend fun <T> refreshAfter(command: String, read: suspend () -> T): T? = try {
        read()
    } catch (e: RecordsException) {
        Timber.w("bbd sandbox %s made, state not read again: %s", command, e.toLoadFailure())
        null
    }
}
