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

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import li.mercury.bigbrother.core.common.di.HookFingerprint
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.IO
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.root.ModulePaths
import li.mercury.bigbrother.core.data.root.RootShell
import li.mercury.bigbrother.core.datastore.HookVersionsDataSource
import li.mercury.bigbrother.core.model.HookManager
import li.mercury.bigbrother.core.model.HookScopes
import javax.inject.Inject
import javax.inject.Singleton

/** Before this build, Vector looked for a package called "system" when the user approved it, and refused. */
private const val VECTOR_ADDS_SYSTEM = 3085L

interface HookStatusRepository {
    /** Collect again on resume to pick up changes made in the framework manager. */
    val scopes: Flow<HookScopes>

    /** Asks the user to add [packages] to the module's scope. True once the framework reports all of them approved. */
    suspend fun requestScopes(packages: Set<String>): Boolean

    /** Embedded managers may have no public launcher activity. */
    suspend fun launcherActivity(manager: HookManager): String?

    /** True only if the provider answered the hook's read-only check. */
    suspend fun checkContacts(): Boolean
}

@Singleton
internal class DefaultHookStatusRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: RootShell,
    private val hookVersions: HookVersionsDataSource,
    @HookFingerprint private val hookFingerprint: String,
    @Dispatcher(IO) private val dispatcher: CoroutineDispatcher,
) : HookStatusRepository {
    private val services = MutableStateFlow(emptySet<XposedService>())

    init {
        // libxposed has one listener per process and replays connections received before registration.
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(service: XposedService) = services.update { it + service }
            override fun onServiceDied(service: XposedService) = services.update { it - service }
        })
    }

    private val history = ScopeHistory()
    private val lock = Mutex()

    override val scopes = services.map { connected ->
        // Several screens can be visible together. Keep the order of observations and
        // never infer a change from two reads that completed in the opposite order.
        lock.withLock {
            val sameHook = versionsWithSameHook()
            val snapshots = connected.map { it.readScope(sameHook) }
            var complete = true
            val targets = scopeTargets { authority ->
                try {
                    val info = context.packageManager.resolveContentProvider(authority, 0)
                    info?.let { Provider(it.packageName, it.applicationInfo.uid, it.processName) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: RuntimeException) {
                    // Missing providers are normal. A failed lookup leaves coverage unknown.
                    complete = false
                    null
                }
            }
            history.snapshot(targets, snapshots, complete)
        }
    }.flowOn(dispatcher)

    /** The earlier versions of this app whose hook is the installed one. Empty if that is unknown. */
    private suspend fun versionsWithSameHook(): Set<Long> = readOrNull {
        val installed = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        hookVersions.remember(installed, hookFingerprint)
    }.orEmpty()

    override suspend fun requestScopes(packages: Set<String>): Boolean = withContext(dispatcher) {
        val service = services.value.singleOrNull() ?: return@withContext false
        // The page may still list scopes approved a moment ago.
        val missing = packages - readOrNull { service.scope }.orEmpty().toSet()
        if (missing.isEmpty()) return@withContext true
        awaitScopes(missing, disconnected = services.filter { service !in it }) { listener ->
            service.requestScope(missing.toList(), listener)
        }
    }

    override suspend fun launcherActivity(manager: HookManager): String? = withContext(dispatcher) {
        readOrNull { context.packageManager.getLaunchIntentForPackage(manager.packageName)?.component?.className }
    }

    override suspend fun checkContacts(): Boolean {
        // A distinct entry point keeps an older helper from executing the contact picker.
        val command = "${ModulePaths.LOCATE}; CLASSPATH=${ModulePaths.MODULE_DIR}/helper.apk " +
            "timeout -k 1 4 /system/bin/app_process /system/bin li.mercury.bigbrother.catalog.ContactProbe"
        val result = shell.run(command, "Check contact filtering", timeoutMs = 6000L, bulk = true)
        if (!result.isSuccess) throw RecordsException.CommandFailed()
        return when (result.output) {
            "ready" -> true
            "missing" -> false
            else -> throw RecordsException.BadResponse()
        }
    }
}

private fun XposedService.readScope(sameHook: Set<Long>): FrameworkScope {
    val manager = readOrNull { frameworkName }?.let { name ->
        HookManager.entries.firstOrNull { it.label.equals(name, ignoreCase = true) }
    }
    val packages = readOrNull { scope.toSet() }
    val running = readOrNull {
        if (packages == null || apiVersion < XposedService.API_102) return@readOrNull emptyList()
        runningTargets.map { target ->
            RunningModule(target.uid, target.processName, moduleState(target.state, target.loadedVersionCode, sameHook))
        }
    }.orEmpty()
    return FrameworkScope(manager, packages, running, canRequestSystem(manager, readOrNull { frameworkVersionCode }))
}

internal fun canRequestSystem(manager: HookManager?, build: Long?): Boolean = manager != HookManager.VECTOR || (build != null && build >= VECTOR_ADDS_SYSTEM)

/** The framework calls a process stale after any app update. It needs a restart only if the hook changed too. */
internal fun moduleState(state: HookedTarget.State, loadedVersion: Long, sameHook: Set<Long>): ModuleState = when (state) {
    HookedTarget.State.UP_TO_DATE -> ModuleState.CURRENT
    HookedTarget.State.STALE -> if (loadedVersion in sameHook) ModuleState.CURRENT else ModuleState.OUTDATED
    else -> ModuleState.UNKNOWN
}

private inline fun <T> readOrNull(read: () -> T): T? = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    // A disconnected service or inaccessible provider says nothing about the configured scope.
    null
}
