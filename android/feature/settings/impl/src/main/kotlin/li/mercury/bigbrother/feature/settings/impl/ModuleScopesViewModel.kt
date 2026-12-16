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

package li.mercury.bigbrother.feature.settings.impl

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import li.mercury.bigbrother.core.data.repository.HookStatusRepository
import li.mercury.bigbrother.core.data.repository.UserDataRepository
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.ui.ScopeMonitor
import li.mercury.bigbrother.core.ui.UserSettingsWriter
import timber.log.Timber
import javax.inject.Inject

@Immutable
internal data class ModuleScopesUiState(
    val scopes: HookScopes? = null,
    val launcher: String? = null,
    val showReminder: Boolean = true,
    val message: UserSettingsWriter.Failure? = null,
)

@HiltViewModel
class ModuleScopesViewModel @Inject constructor(
    hookStatusRepository: HookStatusRepository,
    private val settings: UserDataRepository,
) : ViewModel() {
    private val monitor = ScopeMonitor(hookStatusRepository.scopes)
    private val writer = UserSettingsWriter(viewModelScope) { Timber.w(it) }

    private val scopeState = monitor.scopes.map { scopes ->
        ModuleScopesUiState(scopes, scopes?.manager?.let { hookStatusRepository.launcherActivity(it) })
    }

    internal val uiState: StateFlow<ModuleScopesUiState> = combine(scopeState, settings.userData, writer.message) { state, data, message ->
        state.copy(showReminder = data.showScopeReminder, message = message)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ModuleScopesUiState())

    fun refresh() = monitor.refresh()
    fun pause() = monitor.pause()

    fun setShowReminder(show: Boolean) = writer.save(UserSettingsWriter.Setting.SHOW_SCOPE_REMINDER) {
        settings.setShowScopeReminder(show)
    }

    fun onMessageShown(failure: UserSettingsWriter.Failure, retry: Boolean) = writer.resolve(failure, retry)
}
