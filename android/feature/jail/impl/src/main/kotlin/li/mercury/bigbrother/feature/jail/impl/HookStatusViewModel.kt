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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.HookStatusRepository
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.HookScopes
import javax.inject.Inject

internal enum class ContactCheck { CHECKING, READY, MISSING, UNKNOWN }

@Immutable
internal data class HookStatusUiState(
    val scopes: HookScopes = HookScopes(),
    val contacts: ContactCheck = ContactCheck.CHECKING,
) {
    val contactHint: Int?
        get() = when (contacts) {
            ContactCheck.CHECKING -> R.string.jail_status_checking

            ContactCheck.READY -> null

            ContactCheck.UNKNOWN -> R.string.jail_contacts_unknown

            ContactCheck.MISSING -> when (scopes.contacts) {
                HookScope.EXCLUDED -> R.string.jail_contacts_enable
                HookScope.SELECTED -> R.string.jail_contacts_restart
                HookScope.LOADED -> R.string.jail_contacts_inactive
                HookScope.UNKNOWN -> R.string.jail_contacts_check_scope
            }
        }
}

@HiltViewModel
@OptIn(ExperimentalCoroutinesApi::class)
internal class HookStatusViewModel @Inject constructor(repository: HookStatusRepository) : ViewModel() {
    private val refreshes = MutableStateFlow(0L)
    private val inspectContacts = MutableStateFlow(false)

    // No provider calls from the jail list or while editing unrelated settings.
    private val check = inspectContacts.transformLatest { needed ->
        emit(ContactCheck.CHECKING)
        if (needed) {
            val result = try {
                if (repository.checkContacts()) ContactCheck.READY else ContactCheck.MISSING
            } catch (_: RecordsException) {
                ContactCheck.UNKNOWN
            }
            emit(result)
        }
    }

    val uiState: StateFlow<HookStatusUiState> = refreshes.flatMapLatest { request ->
        // Wait for resume before the first read. A paused, visible pane keeps its current display.
        if (request == 0L) return@flatMapLatest emptyFlow()
        // The provider can answer even when a framework is slow to report its scope.
        combine(repository.scopes.onStart { emit(HookScopes()) }, check, ::HookStatusUiState)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), HookStatusUiState())

    fun refresh() = refreshes.update { it + 1 }

    fun pause() {
        refreshes.value = 0L
    }

    fun inspectContacts(needed: Boolean) {
        inspectContacts.value = needed
    }
}

internal class HookControls(
    val status: HookStatusUiState,
    val onInspect: (Boolean) -> Unit,
    val onRefresh: () -> Unit,
)

@Composable
internal fun hookControls(onRefresh: () -> Unit, viewModel: HookStatusViewModel = hiltViewModel()): HookControls {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose { viewModel.pause() }
    }
    return HookControls(state, viewModel::inspectContacts) {
        viewModel.refresh()
        onRefresh()
    }
}
