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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.HookStatusRepository
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.HookScopes
import javax.inject.Inject

internal enum class ContactCheck { CHECKING, READY, MISSING, UNKNOWN }

/** Whether the hook in the contacts provider filters, and the [scope] that tells what to do if it does not. */
@Immutable
internal data class ContactStatus(
    val check: ContactCheck = ContactCheck.CHECKING,
    val scope: HookScope = HookScope.UNKNOWN,
) {
    val hint: Int?
        get() = when (check) {
            ContactCheck.CHECKING -> R.string.jail_status_checking

            ContactCheck.READY -> null

            ContactCheck.UNKNOWN -> R.string.jail_contacts_unknown

            ContactCheck.MISSING -> when (scope) {
                HookScope.EXCLUDED -> R.string.jail_contacts_enable
                HookScope.SELECTED -> R.string.jail_contacts_restart
                HookScope.LOADED -> R.string.jail_contacts_inactive
                HookScope.UNKNOWN -> R.string.jail_contacts_check_scope
            }
        }
}

@HiltViewModel
@OptIn(ExperimentalCoroutinesApi::class)
internal class ContactCheckViewModel @Inject constructor(private val repository: HookStatusRepository) : ViewModel() {
    private val refreshes = MutableStateFlow(0L)
    private val needed = MutableStateFlow(false)

    val uiState: StateFlow<ContactCheck> = refreshes.flatMapLatest { request ->
        // Wait for resume before the first read. A paused, visible pane keeps its current display.
        if (request == 0L) emptyFlow() else needed.transformLatest { needed -> check(needed) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), ContactCheck.CHECKING)

    // No provider calls while editing unrelated settings.
    private suspend fun FlowCollector<ContactCheck>.check(needed: Boolean) {
        emit(ContactCheck.CHECKING)
        if (!needed) return
        val result = try {
            if (repository.checkContacts()) ContactCheck.READY else ContactCheck.MISSING
        } catch (_: RecordsException) {
            ContactCheck.UNKNOWN
        }
        emit(result)
    }

    fun refresh() = refreshes.update { it + 1 }

    fun pause() {
        refreshes.value = 0L
    }

    /** The hook in the provider may be another one now. */
    fun onScopesChanged() = refreshes.update { if (it == 0L) it else it + 1 }

    fun inspect(needed: Boolean) {
        this.needed.value = needed
    }
}

internal class ContactCheckControls(
    val status: ContactStatus,
    val onInspect: (Boolean) -> Unit,
    val onRefresh: () -> Unit,
)

@Composable
internal fun contactCheckControls(scopes: HookScopes, onRefresh: () -> Unit, viewModel: ContactCheckViewModel = hiltViewModel()): ContactCheckControls {
    val check by viewModel.uiState.collectAsStateWithLifecycle()
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose { viewModel.pause() }
    }
    LaunchedEffect(viewModel, scopes) { viewModel.onScopesChanged() }
    return ContactCheckControls(ContactStatus(check, scopes.contacts), viewModel::inspect) {
        viewModel.refresh()
        onRefresh()
    }
}
