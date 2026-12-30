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

package li.mercury.bigbrother.feature.overview.impl

import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.DEFAULT
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AccessRepository
import li.mercury.bigbrother.core.data.repository.HookStatusRepository
import li.mercury.bigbrother.core.data.repository.ModuleRepository
import li.mercury.bigbrother.core.data.repository.ModuleUpdate
import li.mercury.bigbrother.core.data.repository.ModuleUpdater
import li.mercury.bigbrother.core.data.repository.RecordingAutoStart
import li.mercury.bigbrother.core.data.repository.UserDataRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.domain.AppRecords
import li.mercury.bigbrother.core.domain.GetAppRecordsUseCase
import li.mercury.bigbrother.core.domain.GetAppVisibilityUseCase
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.RecordingPause
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.ui.ScopeMonitor
import li.mercury.bigbrother.core.ui.UserSettingsWriter
import timber.log.Timber
import javax.inject.Inject

/** Progress of installing the module from inside the app. */
sealed interface ModuleSetup {
    data object Idle : ModuleSetup
    data object Installing : ModuleSetup
    data class Failed(val failure: LoadFailure) : ModuleSetup
}

@Immutable
data class OverviewUiState(
    val range: TimeRange = TimeRange.DAY,
    /** The overview of the apps shown; null until the first load finishes. */
    val summary: OverviewSummary? = null,
    /** Names and icons by package name. */
    val appInfo: Map<String, AppInfo> = emptyMap(),
    /** Whether the daemon is recording; null until known. */
    val recording: Boolean? = null,
    /** Why recording is paused while the daemon runs, if it is. */
    val recordingPause: RecordingPause? = null,
    val refreshing: Boolean = false,
    val failure: LoadFailure? = null,
    val moduleSetup: ModuleSetup = ModuleSetup.Idle,
    /** Bringing the installed module up to date, when it is older than this app's. */
    val moduleUpdate: ModuleUpdate = ModuleUpdate.Idle,
    /** A module update is installed and waits for a restart. */
    val modulePendingReboot: Boolean = false,
    /** A request to start the daemon is in progress. */
    val daemonStarting: Boolean = false,
    /** Why the last request to start the daemon failed, if it did. */
    val daemonStartError: LoadFailure? = null,
    val showScopeReminder: Boolean = true,
    val scopeReminder: HookScopes? = null,
    val message: UserSettingsWriter.Failure? = null,
)

@HiltViewModel
class OverviewViewModel @Inject constructor(
    private val accessRepository: AccessRepository,
    private val moduleRepository: ModuleRepository,
    private val moduleUpdater: ModuleUpdater,
    private val recordingAutoStart: RecordingAutoStart,
    private val getAppRecords: GetAppRecordsUseCase,
    private val getAppVisibility: GetAppVisibilityUseCase,
    private val userDataRepository: UserDataRepository,
    @Dispatcher(DEFAULT) private val defaultDispatcher: CoroutineDispatcher,
    private val hookStatusRepository: HookStatusRepository,
) : ViewModel() {
    private val monitor = ScopeMonitor(hookStatusRepository.scopes)
    private val settingsWriter = UserSettingsWriter(viewModelScope) { Timber.w(it) }
    private val refreshes = MutableStateFlow(0L)
    private val screenResumed = MutableStateFlow(false)
    private val recorderBusy = MutableStateFlow(false)
    private val load = MutableStateFlow(OverviewLoad())

    /** The request the records shown answer; null while another loads. */
    private var completed: OverviewRequest? = null

    /** The last refresh whose records were read past the caches. */
    private var forced = 0L

    /** When the last successful load finished, on the elapsed realtime clock. */
    private var loadedAt = 0L

    private val ranges = userDataRepository.userData.map { it.timeRange }.distinctUntilChanged()
    private val requests = combine(ranges, refreshes, screenResumed, recorderBusy) { range, refresh, resumed, busy ->
        OverviewRequest(range, refresh).takeIf { resumed && !busy }
    }.distinctUntilChanged()

    val uiState: StateFlow<OverviewUiState> = channelFlow {
        launch {
            requests.collectLatest { request ->
                if (request != null && request != completed && screenResumed.value && !recorderBusy.value) {
                    loadOverview(request)
                }
            }
        }
        val content = combine(load, getAppVisibility()) { loaded, visibility ->
            val records = loaded.records ?: return@combine loaded.ui
            val summary = withContext(defaultDispatcher) {
                overviewOf(visibility.visibleApps(records).apps, records.appInfo)
            }
            loaded.ui.copy(summary = summary, appInfo = records.appInfo)
        }
        val showReminder = userDataRepository.userData.map { it.showScopeReminder }.distinctUntilChanged()
        combine(content, moduleUpdater.state, settingsWriter.message, monitor.scopes, showReminder) { state, update, message, scopes, show ->
            state.copy(
                moduleUpdate = update,
                message = message,
                showScopeReminder = show,
                scopeReminder = scopes?.takeIf { show && it.connected && (it.missing > 0 || it.pending > 0 || it.unknown) },
            )
        }.collect { send(it) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OverviewUiState())

    /** Recheck stale records on return, without reading them in the background. */
    fun onScreenResumed() {
        if (completed?.refresh == refreshes.value && SystemClock.elapsedRealtime() - loadedAt >= STALE_AFTER_MS) refresh()
        screenResumed.value = true
        monitor.refresh()
    }

    fun onScreenPaused() {
        screenResumed.value = false
        monitor.pause()
    }

    fun refresh() {
        refreshes.update { it + 1 }
        if (screenResumed.value) monitor.refresh()
    }

    private suspend fun loadOverview(request: OverviewRequest) {
        val start = SystemClock.elapsedRealtime()
        // The chip shows the range at once. Should this load be cancelled for
        // another, going back to the range done before has to read it again.
        completed = null
        load.update { it.copy(ui = it.ui.copy(range = request.range, refreshing = true)) }
        try {
            val failure = readOverview(request, start)
            currentCoroutineContext().ensureActive()
            val shouldUpdate = moduleUpdater.shouldUpdate(failure)
            completed = request
            forced = request.refresh
            replaceOldHooks()
            if (shouldUpdate) {
                updateModule()
            } else if (failure == LoadFailure.Operation.COMMAND_FAILED && shouldStartAutomatically()) {
                startRecording(automatic = true)
            } else if (failure != null) {
                updateState { it.copy(failure = failure) }
            } else if (shouldStartAutomatically()) {
                startRecording(automatic = true)
            }
        } catch (e: RecordsException) {
            currentCoroutineContext().ensureActive()
            // A failed comparison must be retried before an update can be offered.
            completed = request
            forced = request.refresh
            updateState { it.copy(failure = e.toLoadFailure()) }
        } finally {
            updateState { it.copy(refreshing = false) }
        }
    }

    private suspend fun readOverview(request: OverviewRequest, start: Long): LoadFailure? = try {
        val forceRefresh = request.refresh != forced
        val (records, status, pending) = withContext(defaultDispatcher) {
            Triple(
                getAppRecords(request.range, forceRefresh),
                accessRepository.getRecorderStatus(),
                moduleRepository.isUpdatePending(),
            )
        }
        loadedAt = SystemClock.elapsedRealtime()
        load.update {
            OverviewLoad(
                records = records,
                ui = it.ui.copy(
                    recording = status.recording,
                    recordingPause = status.pause,
                    refreshing = false,
                    failure = null,
                    // An installation may still be in progress when the records arrive.
                    moduleSetup = it.ui.moduleSetup.takeIf { setup -> setup == ModuleSetup.Installing } ?: ModuleSetup.Idle,
                    daemonStartError = it.ui.daemonStartError.takeUnless { status.recording },
                    modulePendingReboot = pending,
                ),
            )
        }
        Timber.i("Overview loaded in %d ms: %d apps", loadedAt - start, records.apps.size)
        null
    } catch (e: RecordsException) {
        val failure = e.toLoadFailure()
        Timber.w("Overview not loaded: %s", failure)
        // A module flashed in a root manager is not in place until the next restart.
        if (failure == LoadFailure.ModuleMissing) {
            val pending = isUpdatePending()
            updateState { it.copy(modulePendingReboot = pending) }
        } else if (failure == LoadFailure.Operation.COMMAND_FAILED) {
            // If an upgraded binary awaits first startup to migrate an older DB,
            // reading stats reveals the daemon is stopped so auto-start can run.
            probeStoppedStatus()
        }
        failure
    }

    private suspend fun probeStoppedStatus() {
        val status = try {
            withContext(defaultDispatcher) { accessRepository.getRecorderStatus() }
        } catch (e: RecordsException) {
            Timber.w("Recorder status probe failed: %s", e.toLoadFailure())
            return
        }
        if (!status.recording) {
            val pending = isUpdatePending()
            updateState { it.copy(recording = false, recordingPause = null, modulePendingReboot = pending) }
        }
    }

    private suspend fun isUpdatePending(): Boolean = try {
        withContext(defaultDispatcher) { moduleRepository.isUpdatePending() }
    } catch (e: RecordsException) {
        // Only chooses the wording of the setup message.
        Timber.w("Staged module unknown: %s", e.toLoadFailure())
        false
    }

    /** A staged module comes first: starting now would run the one it replaces. */
    private suspend fun shouldStartAutomatically(): Boolean {
        val ui = load.value.ui
        return ui.recording == false && !ui.modulePendingReboot && recordingAutoStart.claim()
    }

    fun updateModule() {
        runRecorderAction {
            moduleUpdater.updateInPlace()
            // Not left to the next load of this screen: the user can be on another one.
            replaceOldHooks()
        }
    }

    /** With an older module, an old hook works and a new one may not. */
    private suspend fun replaceOldHooks() {
        if (moduleUpdater.isCurrent()) hookStatusRepository.replaceOldHooks()
    }

    fun setShowScopeReminder(show: Boolean) = settingsWriter.save(UserSettingsWriter.Setting.SHOW_SCOPE_REMINDER) {
        userDataRepository.setShowScopeReminder(show)
    }

    fun setRange(range: TimeRange) = settingsWriter.save(UserSettingsWriter.Setting.TIME_RANGE) {
        userDataRepository.setTimeRange(range)
    }

    fun onMessageShown(failure: UserSettingsWriter.Failure, retry: Boolean) = settingsWriter.resolve(failure, retry)

    /**
     * Start the daemon when the module is installed but not running, then
     * wait for it to report in: it counts as recording only once it has
     * written its first batch, a few seconds after starting.
     */
    fun startDaemon() = startRecording(automatic = false)

    /**
     * An automatic start never turns on an installation that its boot guard
     * turned off: that is left to the user, who is offered the start as before.
     */
    private fun startRecording(automatic: Boolean) {
        runRecorderAction {
            updateState { it.copy(daemonStarting = true, daemonStartError = null) }
            val error = try {
                moduleRepository.startDaemon(turnOn = !automatic)
                moduleUpdater.awaitRecording()
                null
            } catch (e: RecordsException) {
                e.toLoadFailure().takeUnless { automatic && it == LoadFailure.Operation.MODULE_DISABLED }
            }
            if (automatic) Timber.i("Automatic start: %s", error ?: "recording")
            updateState { it.copy(daemonStarting = false, daemonStartError = error) }
        }
    }

    private fun runRecorderAction(refreshAfter: Boolean = true, action: suspend () -> Unit) {
        if (!recorderBusy.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                action()
            } finally {
                if (refreshAfter) refresh()
                recorderBusy.value = false
            }
        }
    }

    /**
     * Install the module bundled in this app's APK. The daemon is started
     * at once and reports some seconds later, when its probes are attached:
     * until then the records cannot be read, which is not a failure to show.
     */
    fun installModule() {
        runRecorderAction(refreshAfter = false) {
            updateState { it.copy(moduleSetup = ModuleSetup.Installing) }
            try {
                moduleRepository.installBundled()
                try {
                    moduleUpdater.awaitRecording()
                } catch (e: RecordsException) {
                    // Installed all the same: the load below shows recording as stopped.
                    Timber.w("Recording not confirmed after set-up: %s", e.toLoadFailure())
                }
                updateState { it.copy(moduleSetup = ModuleSetup.Idle) }
                refresh()
            } catch (e: RecordsException) {
                updateState { it.copy(moduleSetup = ModuleSetup.Failed(e.toLoadFailure())) }
            } finally {
                updateState { if (it.moduleSetup == ModuleSetup.Installing) it.copy(moduleSetup = ModuleSetup.Idle) else it }
            }
        }
    }

    private fun updateState(transform: (OverviewUiState) -> OverviewUiState) {
        load.update { it.copy(ui = transform(it.ui)) }
    }

    private data class OverviewLoad(val records: AppRecords? = null, val ui: OverviewUiState = OverviewUiState())

    private data class OverviewRequest(val range: TimeRange, val refresh: Long)
}

/** How soon after a load the screen being shown again reloads it. */
private const val STALE_AFTER_MS = 10_000L
