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
import li.mercury.bigbrother.core.common.di.CurrentUserId
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.DEFAULT
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.ContactRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.ContactField
import li.mercury.bigbrother.core.model.ContactGrant
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxMode
import javax.inject.Inject

@Immutable
internal class PickerContact(val id: Long, val fields: List<ContactField>) {
    val title = fields.first().value
}

internal enum class ContactConfirmation { CLEAR, DISCARD }

@Immutable
internal class ContactPickerUiState(
    val open: Boolean = false,
    val query: String = "",
    val contacts: List<PickerContact>? = null,
    val selected: Set<ContactGrant> = emptySet(),
    val preview: List<PickerContact> = emptyList(),
    val unavailable: Set<ContactGrant> = emptySet(),
    val previewing: Boolean = false,
    val selectedOnly: Boolean = false,
    val canSave: Boolean = false,
    val saving: Boolean = false,
    val confirmation: ContactConfirmation? = null,
    val failure: LoadFailure? = null,
    val saveError: LoadFailure? = null,
)

@HiltViewModel
@OptIn(ExperimentalCoroutinesApi::class)
internal class ContactPickerViewModel @Inject constructor(
    private val repository: ContactRepository,
    @Dispatcher(DEFAULT) private val dispatcher: CoroutineDispatcher,
    @CurrentUserId userId: Int,
) : ViewModel() {
    val primaryUser = userId == 0

    private class Request(val original: Set<ContactGrant>, val inherited: Boolean)

    private class Catalog(val source: Request?, val people: List<PickerContact>? = null, val failure: LoadFailure? = null)

    private data class Draft(
        val request: Request,
        val selected: Set<ContactGrant> = request.original,
        val query: String = "",
        val selectedOnly: Boolean = false,
        val previewing: Boolean = false,
        val confirmation: ContactConfirmation? = null,
        val saving: Boolean = false,
        val error: LoadFailure? = null,
    ) {
        val changed get() = selected != request.original
        val canSave get() = !saving && confirmation == null && (changed || (request.inherited && selected.isNotEmpty()))
    }

    // The address book and search text stay in memory only while the picker is open.
    private val draft = MutableStateFlow<Draft?>(null)

    // Keep one snapshot per edit, even when the screen stops collecting during a save.
    private val catalog = draft.map { it?.request }.distinctUntilChanged().transformLatest { request ->
        emit(Catalog(request))
        if (request == null) return@transformLatest
        try {
            val fields = repository.getFields()
            val people = withContext(dispatcher) {
                fields.groupBy { it.contactId }.map { (id, rows) ->
                    PickerContact(id, rows.sortedBy { it.kind })
                }.sortedByName { it.title }
            }
            emit(Catalog(request, people))
        } catch (e: RecordsException) {
            emit(Catalog(request, failure = e.toLoadFailure()))
        }
    }.stateIn(viewModelScope, SharingStarted.Lazily, Catalog(null))

    val uiState: StateFlow<ContactPickerUiState> = combine(draft, catalog) { current, book ->
        if (current == null) return@combine ContactPickerUiState()
        if (current.request !== book.source) return@combine ContactPickerUiState(open = true, query = current.query)
        val people = book.people ?: return@combine ContactPickerUiState(open = true, query = current.query, failure = book.failure)
        withContext(dispatcher) { current.render(people) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), ContactPickerUiState())

    private fun Draft.render(people: List<PickerContact>): ContactPickerUiState {
        // Never use the address book's display name in a preview of a phone-only selection.
        val preview = people.mapNotNull { person ->
            val fields = person.fields.filter { it.grant in selected }
            if (fields.isEmpty()) null else PickerContact(person.id, fields)
        }
        val available = preview.flatMap { it.fields }.mapTo(hashSetOf()) { it.grant }
        val search = query.trim()
        val shown = people.filter { person ->
            (!selectedOnly || person.fields.any { it.grant in selected }) &&
                (search.isEmpty() || person.fields.any { it.value.contains(search, ignoreCase = true) })
        }
        return ContactPickerUiState(
            open = true,
            contacts = shown,
            query = query,
            selected = selected,
            preview = preview,
            unavailable = selected - available,
            previewing = previewing,
            selectedOnly = selectedOnly,
            canSave = canSave,
            saving = saving,
            confirmation = confirmation,
            saveError = error,
        )
    }

    fun open(mode: SandboxMode, inherited: Boolean, preview: Boolean) {
        if (!primaryUser || draft.value != null) return
        val grants = (mode as? SandboxMode.SelectedContacts)?.rows?.values.orEmpty().toSet()
        draft.value = Draft(Request(grants, inherited), previewing = preview)
    }

    private fun edit(change: Draft.() -> Draft?) {
        draft.update { if (it == null || it.saving) it else it.change() }
    }

    fun retry() = edit { copy(request = Request(request.original, request.inherited)) }
    fun search(text: String) = edit { copy(query = text) }
    fun showSelected(only: Boolean) = edit { copy(selectedOnly = only) }
    fun showPreview(show: Boolean) = edit { copy(previewing = show) }
    fun clear() = edit { copy(confirmation = ContactConfirmation.CLEAR) }
    fun dismissConfirmation() = edit { copy(confirmation = null) }

    fun requestClose() = edit {
        if (changed) copy(confirmation = ContactConfirmation.DISCARD) else null
    }

    fun confirm() = edit {
        when (confirmation) {
            ContactConfirmation.CLEAR -> copy(selected = emptySet(), confirmation = null, selectedOnly = false, error = null)
            ContactConfirmation.DISCARD -> null
            null -> this
        }
    }

    fun removeUnavailable() = edit { copy(selected = selected - uiState.value.unavailable, error = null) }

    fun toggle(grant: ContactGrant) = edit {
        // A changed field can reuse the same row ID. Only an explicit tap replaces its old grant.
        val next = if (grant in selected) selected - grant else selected.filterNot { it.rowId == grant.rowId }.toSet() + grant
        if (next.size > ContactGrant.MAX_ROWS) this else copy(selected = next, error = null)
    }

    fun save(write: (SandboxMode, (LoadFailure?) -> Unit) -> Unit) {
        val current = draft.value ?: return
        if (!current.canSave || uiState.value.contacts == null) return
        val mode = if (current.selected.isEmpty()) SandboxMode.ON else SandboxMode.SelectedContacts(current.selected)
        draft.value = current.copy(saving = true, error = null)
        write(mode) { failure ->
            draft.update {
                when {
                    it?.request !== current.request -> it
                    failure == null -> null
                    else -> it.copy(saving = false, error = failure)
                }
            }
        }
    }
}
