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
import androidx.lifecycle.SavedStateHandle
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import li.mercury.bigbrother.core.common.di.AppPackageName
import li.mercury.bigbrother.core.common.di.CurrentUserId
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.DEFAULT
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AccessRepository
import li.mercury.bigbrother.core.data.repository.AppInfoRepository
import li.mercury.bigbrother.core.data.repository.InstalledAppRepository
import li.mercury.bigbrother.core.data.repository.SandboxRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.PackageDetails
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.isNonCoreUid
import li.mercury.bigbrother.core.model.userIdOf

@Immutable
internal data class AppDetailUiState(
    /** The app the page was opened for: its uid and package, whichever range is shown. */
    val app: AppSummary,
    val appInfo: AppInfo? = null,
    /** Everything the app touched in [recordsRange]; null until loaded. */
    val records: AppDetailRecords? = null,
    /** There were more records than are shown. */
    val truncated: Boolean = false,
    /** Why the records of [recordsRange] could not be read. */
    val failure: LoadFailure? = null,
    /** The range [records] or [failure] answer; null until the first answer. */
    val recordsRange: TimeRange? = null,
    /** The time range chosen on this page alone. */
    val range: TimeRange = TimeRange.DAY,
    /** Version and install facts; null until loaded or when not installed. */
    val packageDetails: PackageDetails? = null,
    /** Whether the app can be isolated from here: installed as recorded, for this user, and not this app. */
    val canOpenJail: Boolean = false,
    /** The Android user the app belongs to, if not the one this app runs as. */
    val otherUser: Int? = null,
    /** Whether the app is in the jail; null while not known, or when it cannot be read. */
    val isolation: Isolation? = null,
    val jailAction: JailAction? = null,
) {
    /** The records shown belong to another range than the one chosen, or none came yet. */
    val loadingRecords: Boolean get() = recordsRange != range
}

internal sealed interface Isolation {
    data object NotIsolated : Isolation

    /** In the jail, as [app] reports what applies to it and what is in effect. */
    data class Isolated(val app: SandboxedApp) : Isolation
}

internal sealed interface JailAction {
    data object Checking : JailAction
    data object Confirm : JailAction
    data object Isolating : JailAction
    data class Open(val packageName: String) : JailAction
    data class Failed(val failure: LoadFailure) : JailAction
}

@HiltViewModel(assistedFactory = AppDetailViewModel.Factory::class)
class AppDetailViewModel @AssistedInject constructor(
    private val accessRepository: AccessRepository,
    private val appInfoRepository: AppInfoRepository,
    private val installedAppRepository: InstalledAppRepository,
    private val sandboxRepository: SandboxRepository,
    @AppPackageName private val ownPackage: String,
    @CurrentUserId private val currentUserId: Int,
    @Dispatcher(DEFAULT) private val defaultDispatcher: CoroutineDispatcher,
    private val savedStateHandle: SavedStateHandle,
    @Assisted private val uid: Int,
    @Assisted private val packageName: String,
    @Assisted initialRange: TimeRange,
) : ViewModel() {
    // The page starts at the range of the screen it was opened from; another
    // range chosen here is kept across recreation but changes no other screen.
    private val range = savedStateHandle.getStateFlow(RANGE_HOURS, initialRange.hours)
    private val mutableUiState = MutableStateFlow(
        AppDetailUiState(
            app = AppSummary(uid, packageName, counts = emptyMap(), lastSeen = 0),
            range = TimeRange.fromHours(range.value),
            otherUser = userIdOf(uid).takeIf { it != currentUserId },
        ),
    )
    private val refreshes = MutableStateFlow(0L)

    /** The last load of the records that finished; any load started since clears it. */
    private var completed: Load? = null

    /** The last refresh whose records were read past the caches. */
    private var forced = 0L

    /** The last refresh the package facts were read for. */
    private var packageRead: Long? = null

    /**
     * The jail's list as it was before this page read it, perhaps out of date.
     * Any list read since is shown, whether this page or another read it.
     */
    private val unreadApps = sandboxRepository.apps.value
    private val sandboxRead = MutableStateFlow(false)

    internal val uiState: StateFlow<AppDetailUiState> = channelFlow {
        launch {
            combine(refreshes, range) { request, hours -> Load(request, TimeRange.fromHours(hours)) }.collectLatest { request ->
                if (request == completed) return@collectLatest
                // A load cancelled half way may have shown nothing, or part, of
                // its range: going back to the range done before reads it again.
                completed = null
                loadAccesses(request.range, forceRefresh = request.refresh > forced)
                forced = request.refresh
                completed = request
            }
        }
        // The package does not depend on the range: choosing one neither
        // cancels nor repeats its reads.
        launch {
            refreshes.collectLatest { request ->
                if (request == packageRead || packageName.isEmpty()) return@collectLatest
                loadPackage()
                packageRead = request
            }
        }
        launch {
            combine(sandboxRead, sandboxRepository.apps) { read, apps -> apps?.takeIf { read || it !== unreadApps } }
                .filterNotNull()
                .collect { apps ->
                    val isolation = withContext(defaultDispatcher) { isolationOf(apps) }
                    mutableUiState.update { it.copy(isolation = isolation) }
                }
        }
        mutableUiState.collect { send(it) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), mutableUiState.value)

    fun retry() {
        refreshes.update { it + 1 }
    }

    /** Shows the records of [range], with a loader until they are read. */
    fun setRange(range: TimeRange) {
        if (range == mutableUiState.value.range) return
        mutableUiState.update { it.copy(range = range) }
        savedStateHandle[RANGE_HOURS] = range.hours
    }

    fun requestJail() {
        val state = mutableUiState.value
        if (!state.canOpenJail || state.jailAction != null) return
        showJailAction(JailAction.Checking)
        viewModelScope.launch {
            try {
                sandboxRepository.refresh()
                val apps = sandboxRepository.apps.value.orEmpty()
                val isolated = withContext(defaultDispatcher) { apps.firstOrNull { it.uid == uid && it.enabled } }
                showJailAction(if (isolated == null) JailAction.Confirm else JailAction.Open(isolated.packageName))
            } catch (e: RecordsException) {
                showJailAction(JailAction.Failed(e.toLoadFailure()))
            }
        }
    }

    fun confirmIsolation() {
        if (mutableUiState.value.jailAction != JailAction.Confirm) return
        showJailAction(JailAction.Isolating)
        viewModelScope.launch {
            try {
                // The records can outlive an installation. Check the live package again
                // before applying restrictions to its Android user.
                if (installedAppRepository.getInstalledUid(packageName) != uid) {
                    mutableUiState.update { it.copy(canOpenJail = false, jailAction = JailAction.Failed(LoadFailure.Operation.APP_MISSING)) }
                    return@launch
                }
                sandboxRepository.isolate(packageName, mutableUiState.value.app.userId)
                val apps = sandboxRepository.apps.value.orEmpty()
                val entry = withContext(defaultDispatcher) { apps.firstOrNull { it.uid == uid && it.enabled } }
                showJailAction(JailAction.Open(entry?.packageName ?: packageName))
            } catch (e: RecordsException) {
                showJailAction(JailAction.Failed(e.toLoadFailure()))
            }
        }
    }

    fun dismissJailAction() {
        if (mutableUiState.value.jailAction != JailAction.Isolating) showJailAction(null)
    }

    private fun showJailAction(action: JailAction?) {
        mutableUiState.update { it.copy(jailAction = action) }
    }

    /** Reads what the package is and whether it is isolated, beside the records: the page does not wait for either. */
    private suspend fun loadPackage(): Unit = coroutineScope {
        launch { loadPackageInfo() }
        launch { loadIsolation() }
    }

    private suspend fun loadPackageInfo() {
        val info = appInfoRepository.getAppInfo(packageName)
        // The package manager describes this user's copy, which may be a different app.
        val details = if (info != null && userIdOf(uid) == currentUserId) appInfoRepository.getPackageDetails(packageName) else null
        val canOpenJail = packageName != ownPackage && isNonCoreUid(uid) && info?.uid == uid
        currentCoroutineContext().ensureActive()
        mutableUiState.update {
            it.copy(appInfo = info, packageDetails = details, canOpenJail = canOpenJail)
        }
    }

    /** Reads the jail's list again, so that the page does not show one from before. */
    private suspend fun loadIsolation() {
        try {
            sandboxRepository.refresh()
            sandboxRead.value = true
        } catch (_: RecordsException) {
            // Not known is shown as nothing, not as an app that is not isolated.
        }
    }

    // Matched by uid alone: an app of another Android user is isolated under
    // its own uid, though the package manager here describes this user's copy.
    private fun isolationOf(apps: List<SandboxedApp>): Isolation = apps.firstOrNull { it.uid == uid && it.enabled }?.let(Isolation::Isolated) ?: Isolation.NotIsolated

    private suspend fun loadAccesses(range: TimeRange, forceRefresh: Boolean) {
        try {
            val accesses = accessRepository.getAccesses(uid, null, range, MAX_ACCESSES, 0, forceRefresh)
            val records = withContext(defaultDispatcher) { summarizeAccesses(accesses) }
            currentCoroutineContext().ensureActive()
            mutableUiState.update {
                it.copy(records = records, truncated = accesses.size == MAX_ACCESSES, failure = null, recordsRange = range)
            }
        } catch (e: RecordsException) {
            currentCoroutineContext().ensureActive()
            mutableUiState.update { it.copy(records = null, failure = e.toLoadFailure(), recordsRange = range) }
        }
    }

    @AssistedFactory
    interface Factory {
        fun create(uid: Int, packageName: String, range: TimeRange): AppDetailViewModel
    }
}

/** A load of the records: the refresh it answers and the range it covers. */
private data class Load(val refresh: Long, val range: TimeRange)

private const val RANGE_HOURS = "rangeHours"

/** Most recent paths loaded for one app. */
internal const val MAX_ACCESSES = 5000
