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
import android.provider.ContactsContract
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.IO
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.root.ModulePaths
import li.mercury.bigbrother.core.data.root.RootShell
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.HookScopes
import javax.inject.Inject
import javax.inject.Singleton

interface HookStatusRepository {
    /** Collect again on resume to pick up changes made in the framework manager. */
    val scopes: Flow<HookScopes>

    /** True only if the provider answered the hook's read-only check. */
    suspend fun checkContacts(): Boolean
}

@Singleton
internal class DefaultHookStatusRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: RootShell,
    @Dispatcher(IO) dispatcher: CoroutineDispatcher,
) : HookStatusRepository {
    private val services = MutableStateFlow(emptySet<XposedService>())

    init {
        // libxposed has one listener per process and replays connections received before registration.
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(service: XposedService) = services.update { it + service }
            override fun onServiceDied(service: XposedService) = services.update { it - service }
        })
    }

    override val scopes = services.map { connected ->
        if (connected.isEmpty()) return@map HookScopes()
        val provider = readOrNull { context.packageManager.resolveContentProvider(ContactsContract.AUTHORITY, 0) }
        val snapshots = connected.map snapshot@{ service ->
            val scope = readOrNull { service.scope } ?: return@snapshot HookScopes()
            val loaded = provider != null && readOrNull {
                service.apiVersion >= XposedService.API_102 && service.runningTargets.any {
                    it.uid == provider.applicationInfo.uid && it.processName == provider.processName && it.state == HookedTarget.State.UP_TO_DATE
                }
            } == true
            scopeSnapshot(scope, provider?.packageName, loaded)
        }
        HookScopes(snapshots.map { it.system }.combined(), snapshots.map { it.contacts }.combined())
    }.flowOn(dispatcher)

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

internal fun scopeSnapshot(scope: List<String>, provider: String?, loaded: Boolean): HookScopes = HookScopes(
    system = if ("system" in scope) HookScope.SELECTED else HookScope.EXCLUDED,
    contacts = when {
        provider == null -> HookScope.UNKNOWN
        provider !in scope -> HookScope.EXCLUDED
        loaded -> HookScope.LOADED
        else -> HookScope.SELECTED
    },
)

private fun List<HookScope>.combined(): HookScope = when {
    HookScope.LOADED in this -> HookScope.LOADED
    HookScope.SELECTED in this -> HookScope.SELECTED
    HookScope.UNKNOWN in this -> HookScope.UNKNOWN
    else -> HookScope.EXCLUDED
}

private inline fun <T> readOrNull(read: () -> T): T? = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    // A disconnected service or inaccessible provider says nothing about the configured scope.
    null
}
