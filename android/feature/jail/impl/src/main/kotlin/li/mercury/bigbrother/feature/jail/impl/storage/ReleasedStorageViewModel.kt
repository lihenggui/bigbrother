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

package li.mercury.bigbrother.feature.jail.impl.storage

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import li.mercury.bigbrother.core.common.di.CurrentUserId
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AppInfoRepository
import li.mercury.bigbrother.core.data.repository.SandboxStorageRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.domain.GetAppVisibilityUseCase
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxAppStorage
import li.mercury.bigbrother.core.model.labelOrPackageName
import javax.inject.Inject

@Immutable
data class ReleasedStorageApp(
    val storage: SandboxAppStorage,
    val info: AppInfo?,
    val otherUser: Int?,
    val isSystem: Boolean = info?.isSystem == true,
) {
    val name: String get() = info.labelOrPackageName(storage.packageName)
}

@Immutable
data class ReleasedStorageUiState(
    val apps: List<ReleasedStorageApp> = emptyList(),
    val lockedUsers: Set<Int> = emptySet(),
    val loading: Boolean = true,
    val failure: LoadFailure? = null,
)

/** Released apps that still retain saved files inside isolated storage. */
@HiltViewModel
class ReleasedStorageViewModel @Inject constructor(
    private val storageRepository: SandboxStorageRepository,
    private val appInfoRepository: AppInfoRepository,
    getAppVisibility: GetAppVisibilityUseCase,
    @CurrentUserId private val currentUserId: Int,
) : ViewModel() {
    private val refreshTicks = MutableStateFlow(0L)
    private var lastLoadedTick = 0L
    private var lastLoadedState = ReleasedStorageUiState()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val loaded = flow {
        emit(lastLoadedState)
        val initialRevision = storageRepository.revision.value
        combine(refreshTicks, storageRepository.revision) { tick, rev -> tick to rev }
            .filter { (tick, rev) -> tick != lastLoadedTick || rev != initialRevision }
            .mapLatest { (tick, _) ->
                loadReleasedStorage().also { state ->
                    lastLoadedState = state
                    lastLoadedTick = tick
                }
            }
            .collect { emit(it) }
    }

    val uiState: StateFlow<ReleasedStorageUiState> = combine(loaded, getAppVisibility()) { state, visibility ->
        state.copy(
            apps = state.apps.filter { visibility.isShown(it.storage.packageName, it.isSystem) },
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        ReleasedStorageUiState(),
    )

    fun refresh() {
        refreshTicks.update { it + 1 }
    }

    private suspend fun loadReleasedStorage(): ReleasedStorageUiState = try {
        val summary = storageRepository.getSummary()
        val raw = summary.apps.filter { !it.enabled && it.hasContent }
        val infos = appInfoRepository.getAppInfo(raw.map { it.packageName })
        val released = raw
            .map { app ->
                val info = infos[app.packageName]
                val isSystem = info?.isSystem ?: appInfoRepository.isSystemPackage(app.packageName)
                ReleasedStorageApp(
                    storage = app,
                    info = info,
                    otherUser = app.userId.takeIf { it != currentUserId },
                    isSystem = isSystem,
                )
            }
            .sortedWith(compareByDescending<ReleasedStorageApp> { it.storage.totalBytes }.thenBy { it.name })
        ReleasedStorageUiState(
            apps = released,
            lockedUsers = summary.lockedUsers,
            loading = false,
            failure = null,
        )
    } catch (e: RecordsException) {
        ReleasedStorageUiState(loading = false, failure = e.toLoadFailure())
    }
}
