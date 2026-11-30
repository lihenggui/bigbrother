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
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import li.mercury.bigbrother.core.common.di.ApplicationScope
import li.mercury.bigbrother.core.common.di.CurrentUserId
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AppInfoRepository
import li.mercury.bigbrother.core.data.repository.SandboxStorageRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxFile
import li.mercury.bigbrother.core.model.labelOrPackageName
import li.mercury.bigbrother.core.model.userIdOf

/** Outcome of the latest export or clear action, shown once in a snackbar. */
@Immutable
sealed interface StorageActionMessage {
    data class Exported(
        val exported: Int,
        val kept: Int,
        val skipped: Int,
        val truncated: Boolean,
    ) : StorageActionMessage

    data class Cleared(
        val deleted: Int,
        val freedBytes: Long,
        val truncated: Boolean,
    ) : StorageActionMessage
}

@Immutable
data class SandboxFilesUiState(
    val packageName: String = "",
    val info: AppInfo? = null,
    val otherUser: Int? = null,
    /** Whether the app is currently isolated (false for released apps' leftover storage). */
    val enabled: Boolean = true,
    val files: List<SandboxFile> = emptyList(),
    val totalBytes: Long = 0,
    val truncated: Boolean = false,
    val omitted: Int = 0,
    val selected: Set<String> = emptySet(),
    val loading: Boolean = true,
    val busy: Boolean = false,
    val failure: LoadFailure? = null,
    val error: LoadFailure? = null,
    val message: StorageActionMessage? = null,
) {
    val name: String get() = info.labelOrPackageName(packageName)
    val selecting: Boolean get() = selected.isNotEmpty()
    val allSelected: Boolean get() = files.isNotEmpty() && selected.size == files.size
}

/** Files saved in one exact sandbox ([uid], pinned to [initialInstallId] when known). */
@HiltViewModel(assistedFactory = SandboxFilesViewModel.Factory::class)
class SandboxFilesViewModel @AssistedInject constructor(
    @Assisted private val uid: Int,
    @Assisted("packageName") private val packageName: String,
    @Assisted("installId") initialInstallId: String? = null,
    private val storageRepository: SandboxStorageRepository,
    private val appInfoRepository: AppInfoRepository,
    @ApplicationScope private val applicationScope: CoroutineScope,
    @CurrentUserId currentUserId: Int,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(
            uid: Int,
            @Assisted("packageName") packageName: String,
            @Assisted("installId") installId: String? = null,
        ): SandboxFilesViewModel
    }

    private var expectedInstallId: String? = initialInstallId?.takeIf { it.isNotBlank() }
    private var listingVerified: Boolean = false

    private val initial = SandboxFilesUiState(
        packageName = packageName,
        otherUser = userIdOf(uid).takeIf { it != currentUserId },
    )
    private val state = MutableStateFlow(initial)

    val uiState: StateFlow<SandboxFilesUiState> = state.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        initial,
    )

    fun refresh() {
        viewModelScope.launch {
            try {
                val info = appInfoRepository.getAppInfo(packageName)
                val listing = storageRepository.listFiles(uid, packageName, expectedInstallId)
                if (expectedInstallId == null && listing.installId.isNotBlank()) {
                    expectedInstallId = listing.installId
                }
                listingVerified = true
                val validPaths = listing.files.mapTo(mutableSetOf()) { it.path }
                state.update { current ->
                    current.copy(
                        info = info,
                        enabled = listing.enabled,
                        files = listing.files,
                        totalBytes = listing.totalBytes,
                        truncated = listing.truncated,
                        omitted = listing.omitted,
                        selected = current.selected.intersect(validPaths),
                        loading = false,
                        failure = null,
                    )
                }
            } catch (e: RecordsException) {
                state.update { it.copy(loading = false, failure = e.toLoadFailure()) }
            }
        }
    }

    fun toggleSelection(path: String) {
        state.update { current ->
            if (current.busy) return@update current
            val next = if (path in current.selected) current.selected - path else current.selected + path
            current.copy(selected = next)
        }
    }

    fun selectAll() {
        state.update { current ->
            if (current.busy) return@update current
            current.copy(selected = current.files.mapTo(mutableSetOf()) { it.path })
        }
    }

    fun clearSelection() {
        state.update { it.copy(selected = emptySet()) }
    }

    /**
     * Runs confirmed export on [applicationScope] so navigating back mid-transfer
     * cannot abandon remaining batches or MediaStore indexing.
     */
    fun export(all: Boolean, move: Boolean) {
        val current = state.value
        if (current.busy || current.loading || current.failure != null || !listingVerified) return
        val paths = if (all) null else current.selected.toList()
        if (paths != null && paths.isEmpty()) return

        val installId = expectedInstallId
        state.update { it.copy(busy = true, error = null) }
        val work = applicationScope.async {
            try {
                val result = storageRepository.exportFiles(uid, packageName, paths, move, installId)
                ActionOutcome.Success(
                    message = StorageActionMessage.Exported(
                        exported = result.exported,
                        kept = result.kept,
                        skipped = result.skipped,
                        truncated = result.truncated,
                    ),
                    partialFailure = result.partialFailure,
                )
            } catch (e: RecordsException) {
                ActionOutcome.Failed(e.toLoadFailure())
            }
        }
        viewModelScope.launch {
            when (val outcome = work.await()) {
                is ActionOutcome.Success -> refreshAfterAction(outcome.message, outcome.partialFailure)
                is ActionOutcome.Failed -> refreshAfterError(outcome.failure)
            }
        }
    }

    /**
     * Runs confirmed deletion on [applicationScope] so navigating back mid-clear
     * cannot abandon remaining batches.
     */
    fun clear(all: Boolean) {
        val current = state.value
        if (current.busy || current.loading || current.failure != null || !listingVerified) return
        val paths = if (all) null else current.selected.toList()
        if (paths != null && paths.isEmpty()) return

        val installId = expectedInstallId
        state.update { it.copy(busy = true, error = null) }
        val work = applicationScope.async {
            try {
                val result = storageRepository.clearFiles(uid, packageName, paths, installId)
                ActionOutcome.Success(
                    message = StorageActionMessage.Cleared(
                        deleted = result.deleted,
                        freedBytes = result.freedBytes,
                        truncated = result.truncated,
                    ),
                    partialFailure = result.partialFailure,
                )
            } catch (e: RecordsException) {
                ActionOutcome.Failed(e.toLoadFailure())
            }
        }
        viewModelScope.launch {
            when (val outcome = work.await()) {
                is ActionOutcome.Success -> refreshAfterAction(outcome.message, outcome.partialFailure)
                is ActionOutcome.Failed -> refreshAfterError(outcome.failure)
            }
        }
    }

    private sealed interface ActionOutcome {
        data class Success(
            val message: StorageActionMessage,
            val partialFailure: LoadFailure?,
        ) : ActionOutcome

        data class Failed(val failure: LoadFailure) : ActionOutcome
    }

    fun dismissError() {
        state.update { it.copy(error = null) }
    }

    fun dismissMessage() {
        state.update { it.copy(message = null) }
    }

    private suspend fun refreshAfterAction(message: StorageActionMessage, partialFailure: LoadFailure?) {
        try {
            val listing = storageRepository.listFiles(uid, packageName, expectedInstallId)
            state.update {
                it.copy(
                    enabled = listing.enabled,
                    files = listing.files,
                    totalBytes = listing.totalBytes,
                    truncated = listing.truncated,
                    omitted = listing.omitted,
                    selected = emptySet(),
                    busy = false,
                    failure = null,
                    message = message,
                    error = partialFailure,
                )
            }
        } catch (e: RecordsException) {
            listingVerified = false
            state.update {
                it.copy(
                    selected = emptySet(),
                    busy = false,
                    message = message,
                    failure = e.toLoadFailure(),
                    error = partialFailure,
                )
            }
        }
    }

    /** Refresh after a failed write so any files moved or removed before the error stay reflected. */
    private suspend fun refreshAfterError(error: LoadFailure) {
        try {
            val listing = storageRepository.listFiles(uid, packageName, expectedInstallId)
            state.update {
                it.copy(
                    enabled = listing.enabled,
                    files = listing.files,
                    totalBytes = listing.totalBytes,
                    truncated = listing.truncated,
                    omitted = listing.omitted,
                    selected = emptySet(),
                    busy = false,
                    error = error,
                )
            }
        } catch (_: RecordsException) {
            listingVerified = false
            state.update { it.copy(selected = emptySet(), busy = false, failure = error, error = null) }
        }
    }
}
