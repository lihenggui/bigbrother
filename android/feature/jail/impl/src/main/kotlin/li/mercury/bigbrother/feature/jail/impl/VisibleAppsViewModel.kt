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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.DEFAULT
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AppInfoRepository
import li.mercury.bigbrother.core.data.repository.InstalledAppRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.domain.GetAppVisibilityUseCase
import li.mercury.bigbrother.core.model.InstalledApp
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.appIdOf
import li.mercury.bigbrother.core.model.isNonCoreUid
import javax.inject.Inject

/** The list of candidates includes apps already in Jail. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class VisibleAppsViewModel @Inject constructor(
    private val installedAppRepository: InstalledAppRepository,
    getAppVisibility: GetAppVisibilityUseCase,
    @Dispatcher(DEFAULT) private val dispatcher: CoroutineDispatcher,
    private val appInfoRepository: AppInfoRepository,
) : ViewModel() {
    // Each open and retry needs a fresh read, even for the same caller.
    private class Request(val callerUid: Int?, val original: Set<String>)

    private data class Catalog(
        val source: Request?,
        val apps: List<InstalledApp>? = null,
        val failure: LoadFailure? = null,
    )

    private data class Draft(
        val source: Request,
        val editor: VisibilityEditor,
        val selected: Set<String> = source.original,
        val query: String = "",
    )

    private val draft = MutableStateFlow<Draft?>(null)
    private val catalog = draft.map { it?.source }.distinctUntilChanged().transformLatest { source ->
        emit(Catalog(source))
        if (source == null) return@transformLatest
        try {
            val installed = installedAppRepository.getInstalledApps()
            val apps = withContext(dispatcher) {
                val callerId = source.callerUid?.let(::appIdOf)
                installed.filter { app ->
                    !app.info.isSystem && isNonCoreUid(app.uid) && appIdOf(app.uid) != callerId
                }.sortedByName { it.info.label }
            }
            emit(Catalog(source, apps))
        } catch (e: RecordsException) {
            emit(Catalog(source, failure = e.toLoadFailure()))
        }
    }

    val uiState: StateFlow<AppPickerState> = combine(catalog, draft, getAppVisibility()) { catalog, current, visibility ->
        if (current == null) return@combine AppPickerState()
        val state = AppPickerState(selected = current.selected, visibility = current.editor)
        if (catalog.source !== current.source) return@combine state
        val installed = catalog.apps ?: return@combine state.copy(failure = catalog.failure)
        withContext(dispatcher) {
            val shown = installed.filter(visibility::isShown)
            // Hidden or uninstalled exceptions must still be removable.
            val missing = current.source.original - shown.mapTo(hashSetOf()) { it.packageName }
            fun included(name: String) = !current.editor.selectedOnly || name in current.selected
            state.copy(
                apps = shown.filter { included(it.packageName) && it.matches(current.query) },
                unavailable = missing.filter { included(it) && it.contains(current.query, ignoreCase = true) }.sorted(),
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppPickerState())

    suspend fun preview(names: List<String>) = try {
        appInfoRepository.getAppInfo(names)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Labels and icons are optional. A failed lookup still leaves editable package names.
        emptyMap()
    }

    fun open(callerUid: Int?, current: SandboxMode, caller: String? = null, inherited: Boolean = false) {
        val original = (current as? SandboxMode.Allow)?.packages.orEmpty()
        draft.value = Draft(Request(callerUid, original), VisibilityEditor(caller, inherited))
    }

    fun retry() {
        draft.update {
            // The write callback belongs to this request until it settles.
            if (it == null || it.editor.saving) it else it.copy(source = Request(it.source.callerUid, it.source.original))
        }
    }

    fun requestClose() {
        draft.update {
            when {
                it == null || it.editor.saving -> it
                it.editor.changed -> it.copy(editor = it.editor.copy(confirmDiscard = true))
                else -> null
            }
        }
    }

    fun keepEditing() {
        draft.update { it?.copy(editor = it.editor.copy(confirmDiscard = false)) }
    }

    fun close() {
        draft.update { it?.takeIf { it.editor.saving } }
    }

    fun setQuery(text: String) {
        draft.update { it?.copy(query = text) }
    }

    fun showSelected(only: Boolean) {
        draft.update { it?.copy(editor = it.editor.copy(selectedOnly = only)) }
    }

    fun toggle(name: String) {
        draft.update { current ->
            if (current == null || current.editor.saving) return@update current
            val selected = if (name in current.selected) current.selected - name else current.selected + name
            current.copy(selected = selected, editor = current.editor.copy(changed = selected != current.source.original, error = null))
        }
    }

    /** Read the current draft even if the filtered list is still catching up to the last tap. */
    fun save(write: (SandboxMode, (LoadFailure?) -> Unit) -> Unit) {
        val current = draft.value ?: return
        if (current.editor.saving || current.editor.confirmDiscard || (!current.editor.inherited && !current.editor.changed)) return
        val mode = when {
            current.selected.isEmpty() -> SandboxMode.ON
            SandboxMode.validSelection(current.selected) -> SandboxMode.Allow(current.selected)
            else -> return
        }
        draft.value = current.copy(editor = current.editor.copy(saving = true, error = null))
        write(mode) { failure ->
            draft.update {
                when {
                    it?.source !== current.source -> it
                    failure == null -> null
                    else -> it.copy(editor = it.editor.copy(saving = false, error = failure))
                }
            }
        }
    }
}
