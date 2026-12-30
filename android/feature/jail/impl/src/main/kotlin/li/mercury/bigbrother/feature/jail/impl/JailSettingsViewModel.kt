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

import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.DEFAULT
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AppInfoRepository
import li.mercury.bigbrother.core.data.repository.HookStatusRepository
import li.mercury.bigbrother.core.data.repository.SandboxRepository
import li.mercury.bigbrother.core.data.repository.SandboxStorageRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.domain.GetAppVisibilityUseCase
import li.mercury.bigbrother.core.model.HookProblem
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxAppStorage
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.model.SystemHooks
import li.mercury.bigbrother.core.model.labelOrPackageName
import li.mercury.bigbrother.core.model.userIdOf
import li.mercury.bigbrother.core.ui.GlobalPreset
import li.mercury.bigbrother.core.ui.SandboxItemGroup
import li.mercury.bigbrother.core.ui.ScopeMonitor
import javax.inject.Inject

@Immutable
data class JailSettingsUiState(
    /** Every item's global mode; null until read. */
    val global: Map<SandboxItem, SandboxMode>? = null,
    /** Whether apps installed from now on are isolated with these settings. */
    val autoIsolate: Boolean = false,
    /** Null until known; as it bears on the apps in the sandbox. */
    val status: SandboxStatus? = null,
    /** How many apps are in the sandbox. */
    val isolated: Int = 0,
    /** Whether any isolated app currently blocks network access. */
    val appBlocksNetwork: Boolean = false,
    /** Released apps that still retain saved files in isolated storage. */
    val releasedStorageApps: Int = 0,
    val releasedStorageFiles: Int = 0,
    val releasedStorageBytes: Long = 0,
    val releasedStorageTruncated: Boolean = false,
    val storageLocked: Boolean = false,
    val releasedStorageFailure: LoadFailure? = null,
    val failure: LoadFailure? = null,
    /** Why the last change was not made, to be told once. */
    val error: LoadFailure? = null,
    /** How many apps releasing them all left in the sandbox, to be told once. */
    val notReleased: Int = 0,
    /** True while applying a global preset across isolated apps. */
    val applyingPreset: Boolean = false,
    /** Optimistic preset state shown on the preset card while mutations are in flight. */
    val pendingPreset: PendingPreset = PendingPreset.None,
    val rememberedClipboard: List<RememberedClipboardApp> = emptyList(),
    val scopes: HookScopes = HookScopes(),
) {
    fun modeOf(item: SandboxItem): SandboxMode = global?.get(item) ?: item.default

    internal val hooks: SystemHooks = scopes.systemHooks(status?.hookHealth.orEmpty())

    /** What the closed advanced options have to report. */
    internal val advancedUnmet: UnmetItems = SandboxItemGroup.ADVANCED.unmetItems(::modeOf, ::unmet, hooks)

    /** Why hooks are not in place on this device, including hooks that no item here needs. */
    internal val hookNotices: List<HookNotice> = status?.lacking(global.orEmpty()).orEmpty().let { lacking ->
        hooks.notices(listOf(lacking), missing = status?.unmetHooks.orEmpty() + lacking.values.flatten())
    }

    /** Why any hook that an item needs is not in place. No notice names the one for visible apps, which exposes nothing. */
    internal val hookProblems: Set<HookProblem> = buildSet {
        hookNotices.mapTo(this) { it.problem }
        val visibleApps = SandboxPart.VISIBLE_APPS_HOOK
        if (visibleApps in unmet(SandboxItem.INSTALLED_APPS)) add(hooks.problemOf(visibleApps))
    }

    /** The parts of [item] in its global mode not in place on this device. */
    fun unmet(item: SandboxItem): Set<SandboxPart> = status?.unmet(item, modeOf(item)).orEmpty()
}

private data class ReleasedStorageItem(
    val storage: SandboxAppStorage,
    val isSystem: Boolean,
)

private data class ReleasedStorageSnapshot(
    val apps: List<ReleasedStorageItem> = emptyList(),
    val locked: Boolean = false,
    val failure: LoadFailure? = null,
)

/** The global settings of the jail, which apps follow unless they have their own. */
@HiltViewModel
class JailSettingsViewModel @Inject constructor(
    private val sandboxRepository: SandboxRepository,
    private val storageRepository: SandboxStorageRepository,
    private val appInfoRepository: AppInfoRepository,
    getAppVisibility: GetAppVisibilityUseCase,
    private val globalMutations: JailGlobalMutations,
    hookStatusRepository: HookStatusRepository,
    @Dispatcher(DEFAULT) defaultDispatcher: CoroutineDispatcher,
) : ViewModel() {
    private val load = MutableStateFlow(JailSettingsUiState())
    private val monitor = ScopeMonitor(hookStatusRepository.scopes)
    private val storageRefreshTicks = MutableStateFlow(0L)
    private var lastLoadedStorageTick = 0L
    private var lastLoadedStorage = ReleasedStorageSnapshot()
    private var refreshJob: Job? = null
    private var statusJob: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    private val releasedStorage = flow {
        emit(lastLoadedStorage)
        val initialRevision = storageRepository.revision.value
        combine(storageRefreshTicks, storageRepository.revision) { tick, rev -> tick to rev }
            .filter { (tick, rev) -> tick != lastLoadedStorageTick || rev != initialRevision }
            .mapLatest { (tick, _) ->
                loadReleasedStorage().also { snapshot ->
                    lastLoadedStorage = snapshot
                    lastLoadedStorageTick = tick
                }
            }
            .collect { emit(it) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val clipboardAppInfos = combine(
        sandboxRepository.apps
            .map { apps ->
                apps.orEmpty()
                    .filter { it.enabled && (it.clipboardDecision != null || it.clipboardWriteDecision != null) }
                    .map { it.packageName }
                    .distinct()
                    .sorted()
            }
            .distinctUntilChanged(),
        storageRefreshTicks,
    ) { packages, _ -> packages }
        .mapLatest { packages ->
            if (packages.isEmpty()) {
                emptyMap()
            } else {
                try {
                    appInfoRepository.getAppInfo(packages)
                } catch (_: RecordsException) {
                    // Fall back to package names so PackageManager failures do not cancel uiState.
                    emptyMap()
                }
            }
        }

    private val repoState = combine(
        sandboxRepository.apps,
        sandboxRepository.global,
        sandboxRepository.autoIsolate,
        combine(load, sandboxRepository.status, monitor.scopes) { loaded, status, scopes -> loaded.copy(status = status, scopes = scopes ?: HookScopes()) },
        globalMutations.state,
    ) { apps, global, autoIsolate, loaded, mutationState ->
        loaded.copy(
            global = global,
            autoIsolate = autoIsolate == true,
            status = loaded.status?.relevantTo(apps.orEmpty()),
            // Another page may have read the status since.
            failure = loaded.failure.takeIf { global == null || loaded.status == null },
            isolated = apps.orEmpty().count { it.enabled },
            appBlocksNetwork = apps.orEmpty().any { it.enabled && (it.modeOf(SandboxItem.NETWORK).isOn || it.networkRules > 0) },
            applyingPreset = mutationState.applyingPreset,
            pendingPreset = mutationState.pendingPreset,
        )
    }

    val uiState: StateFlow<JailSettingsUiState> = combine(
        repoState,
        releasedStorage,
        getAppVisibility(),
        sandboxRepository.apps,
        clipboardAppInfos,
    ) { base, storage, visibility, apps, appInfos ->
        val visible = storage.apps.filter { visibility.isShown(it.storage.packageName, it.isSystem) }
        val nowElapsed = SystemClock.elapsedRealtime()
        val remembered = apps.orEmpty()
            .mapNotNull { app ->
                val decisions = if (app.enabled && app.modeOf(SandboxItem.CLIPBOARD) == SandboxMode.ASK) {
                    ClipboardDecisions(read = app.clipboardDecision, write = app.clipboardWriteDecision).activeAt(nowElapsed)
                } else {
                    ClipboardDecisions()
                }
                if (decisions.isEmpty) return@mapNotNull null
                val info = appInfos[app.packageName]
                RememberedClipboardApp(
                    uid = app.uid,
                    packageName = app.packageName,
                    label = info.labelOrPackageName(app.packageName),
                    info = info,
                    decisions = decisions,
                    customMode = app.settings[SandboxItem.CLIPBOARD],
                )
            }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, RememberedClipboardApp::label).thenBy(RememberedClipboardApp::uid))
        base.copy(
            releasedStorageApps = visible.size,
            releasedStorageFiles = visible.sumOf { it.storage.fileCount },
            releasedStorageBytes = visible.sumOf { it.storage.totalBytes },
            releasedStorageTruncated = visible.any { it.storage.truncated },
            storageLocked = storage.locked,
            releasedStorageFailure = storage.failure,
            rememberedClipboard = remembered,
        )
    }.flowOn(defaultDispatcher).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), JailSettingsUiState())

    fun refresh() {
        monitor.refresh()
        storageRefreshTicks.update { it + 1 }
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            try {
                sandboxRepository.refresh()
                launchStatus().join()
            } catch (e: RecordsException) {
                val failure = e.toLoadFailure()
                if (sandboxRepository.global.value == null) {
                    load.update { it.copy(failure = failure) }
                } else {
                    showError(failure)
                }
            }
        }
    }

    fun pause() = monitor.pause()

    fun clearClipboardChoice(app: RememberedClipboardApp) {
        val targetUid = app.uid
        globalMutations.enqueue(onError = ::showError, onSettled = ::refreshStatusAsync) {
            // Re-read live repository state at execution time so queued edits are never overwritten.
            val live = sandboxRepository.apps.value.orEmpty()
                .firstOrNull { it.uid == targetUid && it.enabled && it.modeOf(SandboxItem.CLIPBOARD) == SandboxMode.ASK }
                ?: return@enqueue
            sandboxRepository.setItems(
                live.packageName,
                userIdOf(live.uid),
                mapOf(SandboxItem.CLIPBOARD to live.settings[SandboxItem.CLIPBOARD]),
            )
        }
    }

    fun clearAllClipboardChoices() {
        globalMutations.enqueue(onError = ::showError, onSettled = ::refreshStatusAsync) {
            val nowElapsed = SystemClock.elapsedRealtime()
            val liveTargets = sandboxRepository.apps.value.orEmpty().filter { app ->
                app.enabled &&
                    app.modeOf(SandboxItem.CLIPBOARD) == SandboxMode.ASK &&
                    !ClipboardDecisions(app.clipboardDecision, app.clipboardWriteDecision).activeAt(nowElapsed).isEmpty
            }
            if (liveTargets.isEmpty()) return@enqueue
            var firstFailure: RecordsException? = null
            for (app in liveTargets) {
                try {
                    sandboxRepository.setItems(
                        app.packageName,
                        userIdOf(app.uid),
                        mapOf(SandboxItem.CLIPBOARD to app.settings[SandboxItem.CLIPBOARD]),
                        refresh = false,
                    )
                } catch (e: RecordsException) {
                    if (firstFailure == null) firstFailure = e
                }
            }
            try {
                sandboxRepository.refresh()
            } catch (e: RecordsException) {
                if (firstFailure == null) firstFailure = e
            }
            if (firstFailure != null) {
                refreshStatusAsync()
                throw firstFailure
            }
        }
    }

    fun setOn(item: SandboxItem, on: Boolean) {
        choose(item, if (on) SandboxMode.ON else SandboxMode.OFF)
    }

    fun choose(item: SandboxItem, mode: SandboxMode) {
        globalMutations.choose(
            item = item,
            mode = mode,
            onError = ::showError,
            onSettled = ::refreshStatusAsync,
        )
    }

    fun saveSelection(item: SandboxItem, mode: SandboxMode, onResult: (LoadFailure?) -> Unit) {
        globalMutations.choose(
            item = item,
            mode = mode,
            onError = onResult,
            onSettled = ::refreshStatusAsync,
            onApplied = { onResult(null) },
        )
    }

    fun setAutoIsolate(on: Boolean) {
        globalMutations.enqueue(onError = ::showError, onSettled = ::refreshStatusAsync) {
            sandboxRepository.setAutoIsolate(on)
        }
    }

    fun applyPreset(preset: GlobalPreset, sdkInt: Int = Build.VERSION.SDK_INT) {
        globalMutations.applyPreset(
            preset = preset,
            sdkInt = sdkInt,
            onError = ::showError,
            onSettled = ::refreshStatusAsync,
        )
    }

    fun releaseAll() {
        globalMutations.enqueue(onError = ::showError, onSettled = ::refreshStatusAsync) {
            val left = sandboxRepository.releaseAll()
            load.update { it.copy(notReleased = left) }
            storageRefreshTicks.update { it + 1 }
        }
    }

    fun dismissError() {
        load.update { it.copy(error = null, notReleased = 0) }
    }

    private suspend fun loadReleasedStorage(): ReleasedStorageSnapshot = try {
        val summary = storageRepository.getSummary()
        val released = summary.apps.filter { !it.enabled && it.hasContent }
        val infos = appInfoRepository.getAppInfo(released.map { it.packageName })
        ReleasedStorageSnapshot(
            apps = released.map { app ->
                val isSystem = infos[app.packageName]?.isSystem ?: appInfoRepository.isSystemPackage(app.packageName)
                ReleasedStorageItem(app, isSystem)
            },
            locked = summary.lockedUsers.isNotEmpty(),
            failure = null,
        )
    } catch (e: RecordsException) {
        val failure = e.toLoadFailure()
        if (e is RecordsException.ModuleOutdated) {
            load.update { it.copy(error = failure) }
        }
        // Clear stale counts and surface the read failure on the released-storage row.
        ReleasedStorageSnapshot(failure = failure)
    }

    private fun showError(failure: LoadFailure) {
        load.update { it.copy(error = failure) }
    }

    private fun refreshStatusAsync() {
        // Confine statusJob updates to Main even when mutations settle on a background dispatcher.
        viewModelScope.launch { launchStatus() }
    }

    private fun launchStatus(): Job {
        statusJob?.cancel()
        return viewModelScope.launch { refreshStatus() }.also { statusJob = it }
    }

    private suspend fun refreshStatus() {
        try {
            sandboxRepository.refreshStatus()
            load.update { it.copy(failure = null) }
        } catch (e: RecordsException) {
            load.update { it.copy(failure = e.toLoadFailure()) }
        }
    }
}
