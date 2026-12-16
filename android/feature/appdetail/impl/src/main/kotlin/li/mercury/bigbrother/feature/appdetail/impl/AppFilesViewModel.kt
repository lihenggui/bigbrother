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

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.DEFAULT
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AccessRepository
import li.mercury.bigbrother.core.data.repository.AppInfoRepository
import li.mercury.bigbrother.core.data.repository.FileAccessRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.Access
import li.mercury.bigbrother.core.model.AccessPeriod
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.TimeRange

/** The file whose access history is shown. */
data class FileDetails(
    val path: String,
    /** Null while loading. */
    val periods: List<AccessPeriod>? = null,
    /** The history reached the daemon's limit: older accesses are left out. */
    val partial: Boolean = false,
    val failure: LoadFailure? = null,
    /** Index into the grouped access runs matching the navigated observation, if any. */
    val highlightedRunIndex: Int? = null,
    /** Exact (or nearest) access second matching the navigated observation, if any. */
    val highlightedTimestamp: Long? = null,
)

internal sealed interface FileAccessResult {
    data class Granted(val path: String) : FileAccessResult
    data class Failed(val failure: LoadFailure) : FileAccessResult
}

internal data class AppFilesUiState(
    val packageName: String,
    val range: TimeRange = TimeRange.DAY,
    val fromFocusedPeriod: Boolean = false,
    val targetPath: String? = null,
    val targetTimestamp: Long? = null,
    val appInfo: AppInfo? = null,
    val browser: FileBrowser? = null,
    val searching: Boolean = false,
    val query: String = "",
    val truncated: Boolean = false,
    val failure: LoadFailure? = null,
    /** Set while the details of one file are open. */
    val fileDetails: FileDetails? = null,
    val fileAccessResult: FileAccessResult? = null,
)

@HiltViewModel(assistedFactory = AppFilesViewModel.Factory::class)
class AppFilesViewModel @AssistedInject constructor(
    private val accessRepository: AccessRepository,
    private val appInfoRepository: AppInfoRepository,
    private val fileAccessRepository: FileAccessRepository,
    private val savedState: SavedStateHandle,
    @Dispatcher(DEFAULT) private val defaultDispatcher: CoroutineDispatcher,
    @Assisted private val uid: Int,
    @Assisted("packageName") packageName: String,
    @Assisted private val range: TimeRange,
    @Assisted("initialLocation") private val initialLocation: String? = null,
    @Assisted("showAllAccess") private val showAllAccess: Boolean = false,
    @Assisted("fromFocusedPeriod") private val fromFocusedPeriod: Boolean = false,
    @Assisted("targetPath") private val targetPath: String? = null,
    @Assisted("targetTimestamp") private val targetTimestamp: Long? = null,
    @Assisted("targetEndTimestamp") private val targetEndTimestamp: Long? = null,
) : ViewModel() {
    private val mutableUiState = MutableStateFlow(
        AppFilesUiState(
            packageName = packageName,
            range = range,
            fromFocusedPeriod = fromFocusedPeriod,
            targetPath = targetPath,
            targetTimestamp = targetTimestamp,
            searching = savedState[SEARCHING] ?: false,
            query = savedState[QUERY] ?: "",
        ),
    )
    private val refreshes = MutableStateFlow(0L)
    private val files = MutableStateFlow<LoadedFiles?>(null)
    private val filter = MutableStateFlow(BrowserFilter(query = browserQuery(), readOnly = savedState[READ_ONLY]))
    private val detailsPath = MutableStateFlow<String?>(null)
    private var completed: Long? = null
    private var builtFor: Pair<LoadedFiles, BrowserFilter>? = null
    private var fileAccessJob: Job? = null

    internal val uiState: StateFlow<AppFilesUiState> = channelFlow {
        launch {
            refreshes.collectLatest { request ->
                if (request != completed) {
                    load(forceRefresh = request != 0L)
                    completed = request
                }
            }
        }
        launch {
            combine(files, filter, ::Pair).collectLatest { request ->
                val (files, filter) = request
                if (files != null && request != builtFor) buildBrowser(files, filter)
            }
        }
        launch {
            detailsPath.collectLatest { path ->
                val details = mutableUiState.value.fileDetails
                if (path != null && details?.periods == null && details?.failure == null) loadFileDetails(path)
            }
        }
        mutableUiState.collect { send(it) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), mutableUiState.value)

    fun retry() {
        refreshes.update { it + 1 }
    }

    private suspend fun load(forceRefresh: Boolean): Unit = coroutineScope {
        files.value = null
        builtFor = null
        mutableUiState.update { it.copy(browser = null, truncated = false, failure = null) }
        val packageName = mutableUiState.value.packageName
        if (packageName.isNotEmpty()) {
            launch {
                val info = appInfoRepository.getAppInfo(packageName)
                ensureActive()
                mutableUiState.update { it.copy(appInfo = info) }
            }
        }
        try {
            // Paginate when opened for a specific historical folder that sits past the first batch.
            val allFiles = ArrayList<Access>()
            var offset = 0
            var truncated = false
            for (page in 0 until MAX_DRILLDOWN_PAGES) {
                val batch = accessRepository.getAccesses(uid, null, range, MAX_ACCESSES, offset, forceRefresh && page == 0)
                val batchFiles = withContext(defaultDispatcher) {
                    batch.filter { access ->
                        ensureActive()
                        access.isFile()
                    }
                }
                allFiles.addAll(batchFiles)
                truncated = batch.size == MAX_ACCESSES
                // Continue past timestamp ties when an observation timestamp is known so same-path
                // operations or split bursts across page boundaries are never truncated early.
                val oldestInBatch = batch.minOfOrNull { it.lastSeen }
                val targetReached = when {
                    targetTimestamp != null -> oldestInBatch != null && oldestInBatch < targetTimestamp
                    targetPath != null -> allFiles.any { it.path == targetPath }
                    initialLocation != null -> hasLocationMatch(allFiles, initialLocation)
                    else -> true
                }
                if (!truncated || targetReached) break
                offset += MAX_ACCESSES
            }
            mutableUiState.update { it.copy(truncated = truncated) }
            files.value = LoadedFiles(allFiles)
        } catch (e: RecordsException) {
            ensureActive()
            mutableUiState.update { it.copy(failure = e.toLoadFailure()) }
        }
    }

    private fun hasLocationMatch(accesses: List<Access>, location: String): Boolean = when (location) {
        Location.ROOT -> true

        Location.MEDIA -> accesses.any { it.category == li.mercury.bigbrother.core.model.Category.PROVIDER }

        else -> {
            val prefix = if (location.endsWith('/')) location else "$location/"
            accesses.any { it.path == location || it.path.startsWith(prefix) }
        }
    }

    fun openSearch() {
        savedState[SEARCHING] = true
        mutableUiState.update { it.copy(searching = true) }
        updateBrowserQuery()
    }

    fun closeSearch() {
        savedState[SEARCHING] = false
        savedState[QUERY] = ""
        mutableUiState.update { it.copy(searching = false, query = "") }
        updateBrowserQuery()
    }

    fun search(query: String) {
        savedState[QUERY] = query
        mutableUiState.update { it.copy(query = query) }
        updateBrowserQuery()
    }

    fun showReadOnly(readOnly: Boolean) {
        if (readOnly == savedState.get<Boolean>(READ_ONLY)) return
        savedState[READ_ONLY] = readOnly
        filter.update { it.copy(readOnly = readOnly) }
    }

    private fun browserQuery(): String = with(mutableUiState.value) { if (searching) query.trim() else "" }

    private fun updateBrowserQuery() {
        filter.update { it.copy(query = browserQuery()) }
    }

    private suspend fun buildBrowser(files: LoadedFiles, filter: BrowserFilter) {
        val readOnly = filter.readOnly ?: savedState.get<Boolean>(READ_ONLY)
        val initialReadOnly = if (readOnly == null && showAllAccess) false else readOnly
        val browser = withContext(defaultDispatcher) {
            val built = fileBrowserOf(files.accesses, filter.query, initialReadOnly) { ensureActive() }
            // When opened for a folder that only has lookups/denials, switch to all access
            // automatically so the user lands on the folder they tapped instead of root.
            if (initialReadOnly == null && built.readOnly && initialLocation != null &&
                initialLocation != Location.ROOT && initialLocation != Location.MEDIA &&
                !built.tree.containsLocation(initialLocation)
            ) {
                val all = fileBrowserOf(files.accesses, filter.query, readOnly = false) { ensureActive() }
                if (all.tree.containsLocation(initialLocation)) all else built
            } else {
                built
            }
        }
        // A new load or filter can be queued while the worker finishes.
        if (this.files.value !== files || this.filter.value != filter) return
        if (readOnly == null) savedState[READ_ONLY] = browser.readOnly
        mutableUiState.update { it.copy(browser = browser) }
        builtFor = files to filter
        if (savedState.get<Boolean>(OPENED_TARGET_DETAILS) != true &&
            targetPath != null &&
            files.accesses.any { it.path == targetPath }
        ) {
            savedState[OPENED_TARGET_DETAILS] = true
            showFileDetails(targetPath)
        }
    }

    /** Open the details of the file at [path] and load when it was accessed. */
    fun showFileDetails(path: String) {
        if (detailsPath.value == path) return
        mutableUiState.update { it.copy(fileDetails = FileDetails(path)) }
        detailsPath.value = path
    }

    fun dismissFileDetails() {
        detailsPath.value = null
        mutableUiState.update { it.copy(fileDetails = null) }
    }

    private suspend fun loadFileDetails(path: String) {
        val details = try {
            val periods = accessRepository.getHistory(uid, listOf(path), range)
            val observation = if (path == targetPath && targetTimestamp != null) {
                withContext(defaultDispatcher) {
                    findHighlightedObservation(
                        accessRuns(periods, fromPermissions = false),
                        targetStart = targetTimestamp,
                        targetEnd = targetEndTimestamp ?: targetTimestamp,
                    )
                }
            } else {
                null
            }
            FileDetails(
                path = path,
                periods = periods,
                partial = periods.size >= AccessRepository.HISTORY_LIMIT,
                highlightedRunIndex = observation?.runIndex,
                highlightedTimestamp = observation?.time,
            )
        } catch (e: RecordsException) {
            FileDetails(path, failure = e.toLoadFailure())
        }
        currentCoroutineContext().ensureActive()
        if (detailsPath.value == path) mutableUiState.update { it.copy(fileDetails = details) }
    }

    /** Obtain access before the screen offers this file to another app. */
    fun ensureFileAccess(path: String) {
        if (!path.startsWith('/')) return
        fileAccessJob?.cancel()
        mutableUiState.update { it.copy(fileAccessResult = null) }
        fileAccessJob = viewModelScope.launch {
            val result = try {
                fileAccessRepository.ensureAllFilesAccess()
                FileAccessResult.Granted(path)
            } catch (e: RecordsException) {
                FileAccessResult.Failed(e.toLoadFailure())
            }
            ensureActive()
            mutableUiState.update { it.copy(fileAccessResult = result) }
        }
    }

    internal fun onFileAccessHandled(result: FileAccessResult) {
        mutableUiState.update { if (it.fileAccessResult === result) it.copy(fileAccessResult = null) else it }
    }

    private class LoadedFiles(val accesses: List<Access>)

    private data class BrowserFilter(val query: String, val readOnly: Boolean?)

    @AssistedFactory
    interface Factory {
        fun create(
            uid: Int,
            @Assisted("packageName") packageName: String,
            range: TimeRange,
            @Assisted("initialLocation") initialLocation: String? = null,
            @Assisted("showAllAccess") showAllAccess: Boolean = false,
            @Assisted("fromFocusedPeriod") fromFocusedPeriod: Boolean = false,
            @Assisted("targetPath") targetPath: String? = null,
            @Assisted("targetTimestamp") targetTimestamp: Long? = null,
            @Assisted("targetEndTimestamp") targetEndTimestamp: Long? = null,
        ): AppFilesViewModel
    }

    private companion object {
        const val SEARCHING = "searching"
        const val QUERY = "query"
        const val READ_ONLY = "readOnly"
        const val OPENED_TARGET_DETAILS = "openedTargetDetails"
        const val MAX_DRILLDOWN_PAGES = 10
    }
}
