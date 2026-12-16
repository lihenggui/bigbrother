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

package li.mercury.bigbrother.feature.appdetail.impl

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.DEFAULT
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AccessRepository
import li.mercury.bigbrother.core.data.repository.AppInfoRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.ScreenSession
import li.mercury.bigbrother.core.model.SensorSession
import li.mercury.bigbrother.core.model.TimeRange

@Immutable
data class RecordUiState(
    val appInfo: AppInfo? = null,
    /** The records of the kind shown; null until loaded, or if there are none any more. */
    val group: TopicGroup? = null,
    /** What the group's records were: commands run, properties read, addresses contacted. */
    val details: List<RecordDetail> = emptyList(),
    /** The accesses in runs, most recent first; null until loaded. */
    val runs: List<AccessRun>? = null,
    /** Index into [runs] matching the originating timeline observation, if any. */
    val highlightedRunIndex: Int? = null,
    /** Exact (or nearest) access second within the highlighted run, if any. */
    val highlightedTimestamp: Long? = null,
    /** Only the most recent accesses, or those of some of the paths, were loaded. */
    val partialHistory: Boolean = false,
    /** Why the history could not be loaded, when the records could. */
    val historyFailure: LoadFailure? = null,
    /**
     * For sensors: when each was on, most recent first, once loaded.
     */
    val sensorSessions: List<SensorSession>? = null,
    val sensorSessionsFailure: LoadFailure? = null,
    /**
     * For the screen: what the app did with it and whether it can capture it
     * without asking, most recent first, once loaded.
     */
    val screenSessions: List<ScreenSession>? = null,
    val screenSessionsFailure: LoadFailure? = null,
    val loaded: Boolean = false,
    /** The access scan hit its page limit before reaching every older record. */
    val truncated: Boolean = false,
    val range: TimeRange = TimeRange.DAY,
    /** Opened from a focused chart period while showing the full [range] record. */
    val fromFocusedPeriod: Boolean = false,
    val failure: LoadFailure? = null,
)

@HiltViewModel(assistedFactory = RecordViewModel.Factory::class)
class RecordViewModel @AssistedInject constructor(
    private val accessRepository: AccessRepository,
    private val appInfoRepository: AppInfoRepository,
    @Dispatcher(DEFAULT) private val defaultDispatcher: CoroutineDispatcher,
    @Assisted private val uid: Int,
    @Assisted("packageName") private val packageName: String,
    @Assisted private val range: TimeRange,
    @Assisted("topic") private val topic: String,
    @Assisted("source") private val source: String,
    @Assisted private val fromFocusedPeriod: Boolean = false,
    @Assisted("targetTimestamp") private val targetTimestamp: Long? = null,
    @Assisted("targetEndTimestamp") private val targetEndTimestamp: Long? = null,
) : ViewModel() {
    private val _uiState = MutableStateFlow(RecordUiState(range = range, fromFocusedPeriod = fromFocusedPeriod))
    private val refreshes = MutableStateFlow(0L)
    private var completed: Long? = null

    val uiState: StateFlow<RecordUiState> = channelFlow {
        launch {
            refreshes.collectLatest { request ->
                if (request != completed) {
                    load(forceRefresh = request != 0L)
                    completed = request
                }
            }
        }
        _uiState.collect { send(it) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RecordUiState())

    fun retry() {
        refreshes.update { it + 1 }
    }

    private suspend fun load(forceRefresh: Boolean): Unit = coroutineScope {
        _uiState.update { it.copy(failure = null, historyFailure = null, sensorSessionsFailure = null, screenSessionsFailure = null) }
        if (packageName.isNotEmpty()) {
            launch {
                try {
                    val info = appInfoRepository.getAppInfo(packageName)
                    ensureActive()
                    _uiState.update { it.copy(appInfo = info) }
                } catch (_: RecordsException) {
                    // Keep the package name visible and retry on the next load.
                }
            }
        }
        try {
            // Paginate past MAX_ACCESSES until the target topic (and originating timestamp, if any) is reached.
            val collected = ArrayList<li.mercury.bigbrother.core.model.Access>()
            var group: TopicGroup? = null
            var offset = 0
            var truncated = false
            for (page in 0 until MAX_DRILLDOWN_PAGES) {
                val batch = accessRepository.getAccesses(uid, null, range, MAX_ACCESSES, offset, forceRefresh && page == 0)
                collected.addAll(batch)
                group = withContext(defaultDispatcher) {
                    groupByCategory(collected).values.asSequence().flatten()
                        .firstOrNull { it.topic == topic && it.source.name == source }
                }
                truncated = batch.size == MAX_ACCESSES
                // Use strict `<` so records sharing [targetTimestamp] across a page boundary are included.
                val oldestInBatch = batch.minOfOrNull { it.lastSeen }
                val reachedTargetTime = targetTimestamp == null || (oldestInBatch != null && oldestInBatch < targetTimestamp)
                if (!truncated || (group != null && reachedTargetTime)) break
                offset += MAX_ACCESSES
            }
            val details = withContext(defaultDispatcher) { group?.let(::sheetDetails).orEmpty() }
            ensureActive()
            _uiState.update { it.copy(group = group, details = details, loaded = true, truncated = truncated, failure = null) }
            if (group != null) {
                if (group.topic == SENSORS && group.source == RecordSource.APP) loadSensorSessions()
                // Reading the screen is known from the system's permission records.
                if (screenSessionKind(group.topic) != null && group.source != RecordSource.ISOLATED) loadScreenSessions()
                loadHistory(group, scanTruncated = truncated)
            }
        } catch (e: RecordsException) {
            ensureActive()
            _uiState.update { it.copy(loaded = true, failure = e.toLoadFailure()) }
        }
    }

    /**
     * The history of the paths in the group, merged. A kind of data can span
     * many paths (an app looking up hundreds of other apps); the most recent
     * ones are enough to show when it happened.
     */
    private suspend fun loadHistory(group: TopicGroup, scanTruncated: Boolean) {
        val paths = withContext(defaultDispatcher) {
            group.accesses.sortedByDescending { it.lastSeen }.map { it.path }.distinct()
        }
        try {
            val isolated = when (group.source) {
                RecordSource.APP -> false
                RecordSource.ISOLATED -> true
                RecordSource.PERMISSIONS -> null
            }
            val history = accessRepository.getHistory(uid, paths.take(MAX_HISTORY_PATHS), range, isolated)
            val runs = withContext(defaultDispatcher) { accessRuns(history.take(MAX_PERIODS), group.fromPermissions) }
            val observation = targetTimestamp?.let {
                findHighlightedObservation(runs, targetStart = it, targetEnd = targetEndTimestamp ?: it)
            }
            currentCoroutineContext().ensureActive()
            val partial = scanTruncated || paths.size > MAX_HISTORY_PATHS || history.size > MAX_PERIODS
            _uiState.update {
                it.copy(
                    runs = runs,
                    highlightedRunIndex = observation?.runIndex,
                    highlightedTimestamp = observation?.time,
                    partialHistory = partial,
                )
            }
        } catch (e: RecordsException) {
            currentCoroutineContext().ensureActive()
            _uiState.update { it.copy(historyFailure = e.toLoadFailure()) }
        }
    }

    private suspend fun loadSensorSessions() {
        try {
            val sessions = accessRepository.getSensorSessions(uid, range)
            currentCoroutineContext().ensureActive()
            _uiState.update { it.copy(sensorSessions = sessions) }
        } catch (e: RecordsException) {
            currentCoroutineContext().ensureActive()
            _uiState.update { it.copy(sensorSessions = null, sensorSessionsFailure = e.toLoadFailure()) }
        }
    }

    private suspend fun loadScreenSessions() {
        try {
            val sessions = accessRepository.getScreenSessions(uid, range)
            currentCoroutineContext().ensureActive()
            _uiState.update { it.copy(screenSessions = sessions) }
        } catch (e: RecordsException) {
            currentCoroutineContext().ensureActive()
            _uiState.update { it.copy(screenSessions = null, screenSessionsFailure = e.toLoadFailure()) }
        }
    }

    @AssistedFactory
    interface Factory {
        fun create(
            uid: Int,
            @Assisted("packageName") packageName: String,
            range: TimeRange,
            @Assisted("topic") topic: String,
            @Assisted("source") source: String,
            fromFocusedPeriod: Boolean = false,
            @Assisted("targetTimestamp") targetTimestamp: Long? = null,
            @Assisted("targetEndTimestamp") targetEndTimestamp: Long? = null,
        ): RecordViewModel
    }

    private companion object {
        const val SENSORS = "sensors"
        const val MAX_HISTORY_PATHS = 20
        const val MAX_PERIODS = 300
        const val MAX_DRILLDOWN_PAGES = 10
    }
}
