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

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import li.mercury.bigbrother.core.common.di.CurrentUserId
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.DEFAULT
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AppInfoRepository
import li.mercury.bigbrother.core.data.repository.HookStatusRepository
import li.mercury.bigbrother.core.data.repository.SandboxRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppReport
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.model.InstalledApp
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.model.SystemHooks
import li.mercury.bigbrother.core.model.labelOrPackageName
import li.mercury.bigbrother.core.model.report
import li.mercury.bigbrother.core.ui.ITEM_ORDER
import li.mercury.bigbrother.core.ui.ScopeMonitor
import timber.log.Timber
import javax.inject.Inject

/** How far back the list looks for what isolated apps asked for. */
internal const val REQUESTS_HOURS: Int = 7 * 24

/** Window during which an auto-isolated app stays highlighted at the top of Jail. */
internal const val NEWLY_ISOLATED_WINDOW_SECONDS: Long = 24L * 3600L

/** Small future-clock tolerance for NTP adjustments on newly auto-isolated timestamps. */
internal const val NEWLY_ISOLATED_FUTURE_SKEW_SECONDS: Long = 300L

/**
 * An app in the jail, with its name and icon if it is installed, and
 * [otherUser], the Android user it belongs to, if not the one this app runs as.
 */
data class IsolatedApp(val app: SandboxedApp, val info: AppInfo?, val otherUser: Int? = null) {
    val name: String get() = info.labelOrPackageName(app.packageName)
}

internal fun IsolatedApp.isNewlyAutoIsolated(nowSeconds: Long): Boolean {
    val at = app.autoIsolatedAt ?: return false
    val age = nowSeconds - at
    return age in -NEWLY_ISOLATED_FUTURE_SKEW_SECONDS until NEWLY_ISOLATED_WINDOW_SECONDS
}

@Immutable
data class JailUiState(
    /** The apps in the sandbox, by name; null until read. */
    val apps: List<IsolatedApp>? = null,
    val global: Map<SandboxItem, SandboxMode> = emptyMap(),
    val autoIsolate: Boolean = false,
    /** When each app, by uid, last asked for the data of each item, within [REQUESTS_HOURS]. */
    val requests: Map<Int, Map<SandboxItem, Long>> = emptyMap(),
    /** Null until known; as it bears on the apps in the sandbox. */
    val status: SandboxStatus? = null,
    val refreshing: Boolean = false,
    val failure: LoadFailure? = null,
    val message: JailMessage? = null,
    val scopes: HookScopes = HookScopes(),
) {
    /** What the items that are on lack: in each app, or under the global settings while there are none. */
    private val lacking: List<Map<SandboxItem, Set<SandboxPart>>> =
        if (apps.isNullOrEmpty()) listOfNotNull(status?.lacking(global)) else apps.map { it.app.lacking }

    internal val hooks: SystemHooks = scopes.systemHooks(apps?.firstOrNull()?.app?.hookHealth ?: status?.hookHealth.orEmpty())

    /** Why hooks that the apps need are not in place. */
    internal val hookNotices: List<HookNotice> = hooks.notices(lacking)

    /** The items not in effect because apps start without their mounts. */
    internal val itemsWithoutMounts: List<SandboxItem> = ITEM_ORDER.filter { item -> lacking.any { SandboxPart.MOUNTS in it[item].orEmpty() } }

    /** What the rows of the apps leave to the cards above them. */
    internal val covered: Map<SandboxItem, Set<SandboxPart>> = status.coveredParts(hookNotices)

    /** What is wrong with an app itself, by uid. */
    internal val reports: Map<Int, AppReport> = buildMap {
        for ((app) in apps.orEmpty()) app.report(hooks, covered)?.let { put(app.uid, it) }
    }
}

/** What a change did, to be told once. */
sealed interface JailMessage {
    /**
     * [apps] were put in the sandbox, and can be taken out again.
     * [notIsolated] are the apps chosen with them that could not be.
     */
    data class Isolated(
        val apps: List<InstalledApp>,
        val notIsolated: List<InstalledApp> = emptyList(),
    ) : JailMessage

    /** None of the apps chosen, [apps], could be put in the sandbox, first for [failure]. */
    data class NotIsolated(val apps: List<InstalledApp>, val failure: LoadFailure) : JailMessage

    /** Undoing left [apps] in the sandbox, first for [failure]. */
    data class NotReleased(val apps: List<InstalledApp>, val failure: LoadFailure) : JailMessage
}

@HiltViewModel
class JailViewModel @Inject constructor(
    private val sandboxRepository: SandboxRepository,
    private val appInfoRepository: AppInfoRepository,
    hookStatusRepository: HookStatusRepository,
    @CurrentUserId private val currentUserId: Int,
    @Dispatcher(DEFAULT) defaultDispatcher: CoroutineDispatcher,
) : ViewModel() {
    private val monitor = ScopeMonitor(hookStatusRepository.scopes)
    private val load = MutableStateFlow(JailUiState())
    private val infoRetries = MutableStateFlow(0L)

    private val isolated = combine(sandboxRepository.apps, infoRetries) { apps, _ -> apps }.map { apps ->
        val enabled = apps?.filter { it.enabled } ?: return@map null
        // The package manager answers for this app's user. Another user's
        // copy of a package is the same app, so it gives the name and icon.
        val infos = try {
            appInfoRepository.getAppInfo(enabled.map { it.packageName })
        } catch (_: RecordsException) {
            emptyMap()
        }
        enabled.map { IsolatedApp(it, infos[it.packageName], it.userId.takeIf { user -> user != currentUserId }) }.sortedByName { it.name }
    }

    val uiState: StateFlow<JailUiState> = combine(
        isolated,
        sandboxRepository.global,
        sandboxRepository.autoIsolate,
        sandboxRepository.status,
        load.combine(monitor.scopes) { loaded, scopes -> loaded.copy(scopes = scopes ?: HookScopes()) },
    ) { apps, global, autoIsolate, status, loaded ->
        loaded.copy(
            apps = apps,
            global = global.orEmpty(),
            autoIsolate = autoIsolate == true,
            status = status?.relevantTo(apps.orEmpty().map { it.app }),
        )
    }.flowOn(defaultDispatcher).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), JailUiState())

    /** Also when the screen resumes: the scope can have been changed in the framework's manager. */
    fun refresh() {
        monitor.refresh()
        infoRetries.update { it + 1 }
        viewModelScope.launch {
            load.update { it.copy(refreshing = true) }
            try {
                sandboxRepository.refresh()
                sandboxRepository.refreshStatus()
                load.update { it.copy(refreshing = false, failure = null) }
            } catch (e: RecordsException) {
                load.update { it.copy(refreshing = false, failure = e.toLoadFailure()) }
                return@launch
            }
            readRequests()
        }
    }

    fun pause() = monitor.pause()

    /**
     * The list is useful without them, so a failure leaves them out. Those read
     * before may be of an earlier isolation of the app and are not kept.
     */
    private suspend fun readRequests() {
        try {
            val requests = sandboxRepository.getRecentActivities(REQUESTS_HOURS)
            load.update { it.copy(requests = requests) }
        } catch (e: RecordsException) {
            load.update { it.copy(requests = emptyMap()) }
            Timber.w("Requests of the isolated apps not read: %s", e.toLoadFailure())
        }
    }

    /**
     * Puts [apps] in the sandbox, each whatever became of the others. Those
     * that were can be taken out again, also when others could not be put in.
     */
    fun isolate(apps: List<InstalledApp>) {
        viewModelScope.launch {
            val (done, failed, failure) = eachApp(apps) { sandboxRepository.isolate(it.packageName, it.userId, refresh = false) }
            val message = when {
                done.isEmpty() -> failure?.let { JailMessage.NotIsolated(failed, it) }
                else -> JailMessage.Isolated(done, notIsolated = failed)
            }
            load.update { it.copy(message = message) }
        }
    }

    /** Takes out again what [isolate] put in, each whatever became of the others. */
    fun undoIsolate(apps: List<InstalledApp>) {
        viewModelScope.launch {
            val (_, failed, failure) = eachApp(apps) { sandboxRepository.release(it.packageName, it.userId, refresh = false) }
            if (failure != null) load.update { it.copy(message = JailMessage.NotReleased(failed, failure)) }
        }
    }

    /** The message was shown: it is not shown again. */
    fun onMessageShown(message: JailMessage) {
        load.update { if (it.message === message) it.copy(message = null) else it }
    }

    /**
     * Runs [change] for each of [apps], the others' failures notwithstanding,
     * except one that would fail for every app: then those left count as
     * failed too, without a root command each.
     */
    private suspend fun eachApp(apps: List<InstalledApp>, change: suspend (InstalledApp) -> Unit): Outcome {
        val done = mutableListOf<InstalledApp>()
        val failed = mutableListOf<InstalledApp>()
        var failure: LoadFailure? = null
        try {
            for ((index, app) in apps.withIndex()) {
                try {
                    change(app)
                    done += app
                } catch (e: RecordsException) {
                    failure = failure ?: e.toLoadFailure()
                    if (e.failsEveryApp) {
                        failed += apps.subList(index, apps.size)
                        break
                    }
                    failed += app
                }
            }
        } finally {
            if (done.isNotEmpty()) {
                withContext(NonCancellable) {
                    try {
                        sandboxRepository.refresh()
                        readRequests()
                    } catch (e: RecordsException) {
                        Timber.w("Sandbox batch made, lists not read again: %s", e.toLoadFailure())
                    }
                }
            }
        }
        return Outcome(done, failed, failure)
    }

    /** The apps a change was made for and those it failed for, and why the first one failed. */
    private data class Outcome(val done: List<InstalledApp>, val failed: List<InstalledApp>, val failure: LoadFailure?)

    /** Whether no other app could fare better: root, or the daemon itself, is missing. */
    private val RecordsException.failsEveryApp: Boolean
        get() = when (this) {
            is RecordsException.NoRoot, is RecordsException.ModuleMissing, is RecordsException.ModuleOutdated -> true
            is RecordsException.CommandFailed, is RecordsException.BadResponse -> false
        }
}
