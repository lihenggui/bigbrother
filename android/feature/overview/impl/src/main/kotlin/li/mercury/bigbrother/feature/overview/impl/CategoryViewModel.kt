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
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.UserDataRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.domain.AppRecords
import li.mercury.bigbrother.core.domain.AppVisibility
import li.mercury.bigbrother.core.domain.GetAppRecordsUseCase
import li.mercury.bigbrother.core.domain.GetAppVisibilityUseCase
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.ui.DataKind
import li.mercury.bigbrother.core.ui.KindOutcome
import li.mercury.bigbrother.core.ui.isUnknownProcess
import li.mercury.bigbrother.core.ui.outcomeOf

@Immutable
data class CategoryUiState(
    val kind: DataKind,
    val range: TimeRange = TimeRange.DAY,
    /** The apps that asked for the kind, by what they got, in the order listed; null until loaded. */
    val apps: Map<KindOutcome, List<AppSummary>>? = null,
    /** Processes that asked for it and that no app is known for. */
    val processes: List<AppSummary> = emptyList(),
    val appInfo: Map<String, AppInfo> = emptyMap(),
    val failure: LoadFailure? = null,
)

/** The apps that asked for [kind], those that obtained it first, each group in the order the overview names them. */
internal fun appsByOutcome(apps: List<AppSummary>, kind: DataKind, appInfo: Map<String, AppInfo>): Map<KindOutcome, List<AppSummary>> = apps.userAppsFirst(appInfo)
    .mapNotNull { app -> app.outcomeOf(kind)?.let { it to app } }
    .groupBy({ it.first }, { it.second })
    .toSortedMap()

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel(assistedFactory = CategoryViewModel.Factory::class)
class CategoryViewModel @AssistedInject constructor(
    private val getAppRecords: GetAppRecordsUseCase,
    getAppVisibility: GetAppVisibilityUseCase,
    userDataRepository: UserDataRepository,
    @Assisted private val kind: DataKind,
) : ViewModel() {
    private val refreshes = MutableStateFlow(0L)

    /** The last refresh whose records were read past the caches. */
    private var forced = 0L

    /** The last load that finished; null while another is under way. */
    private var completed: CategoryLoad? = null

    private val ranges = userDataRepository.userData.map { it.timeRange }.distinctUntilChanged()
    private val records = combine(ranges, refreshes, ::Pair).mapLatest { (range, refresh) ->
        completed?.takeIf { it.range == range && it.refresh == refresh && !it.outdated } ?: load(range, refresh)
    }

    val uiState: StateFlow<CategoryUiState> = combine(records, getAppVisibility(), ::present)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CategoryUiState(kind))

    /** Reload when the screen is shown again if the records are stale or the last load failed. */
    fun refreshIfStale() {
        val last = completed ?: return
        if (last.refresh == refreshes.value && last.outdated) refresh()
    }

    fun refresh() {
        refreshes.update { it + 1 }
    }

    private suspend fun load(range: TimeRange, refresh: Long): CategoryLoad {
        completed = null
        val load = try {
            CategoryLoad(range, refresh, records = getAppRecords(range, forceRefresh = refresh != forced))
        } catch (e: RecordsException) {
            CategoryLoad(range, refresh, failure = e.toLoadFailure())
        }
        currentCoroutineContext().ensureActive()
        forced = refresh
        completed = load
        return load
    }

    private fun present(load: CategoryLoad, visibility: AppVisibility): CategoryUiState {
        val records = load.records ?: return CategoryUiState(kind, load.range, emptyMap(), failure = load.failure)
        val (processes, apps) = visibility.visibleApps(records).apps.partition { it.isUnknownProcess }
        return CategoryUiState(
            kind = kind,
            range = load.range,
            apps = appsByOutcome(apps, kind, records.appInfo),
            processes = processes.filter { it.outcomeOf(kind) != null },
            appInfo = records.appInfo,
        )
    }

    private data class CategoryLoad(
        val range: TimeRange,
        /** The refresh it answers. */
        val refresh: Long,
        val records: AppRecords? = null,
        val failure: LoadFailure? = null,
        /** When it finished, on the elapsed realtime clock. */
        val loadedAt: Long = SystemClock.elapsedRealtime(),
    ) {
        /** Whether showing the screen again should read the records again. */
        val outdated: Boolean get() = failure != null || SystemClock.elapsedRealtime() - loadedAt >= STALE_AFTER_MS
    }

    @AssistedFactory
    interface Factory {
        fun create(kind: DataKind): CategoryViewModel
    }

    private companion object {
        /** How long after a load showing the screen again keeps its records. */
        const val STALE_AFTER_MS = 10_000L
    }
}
