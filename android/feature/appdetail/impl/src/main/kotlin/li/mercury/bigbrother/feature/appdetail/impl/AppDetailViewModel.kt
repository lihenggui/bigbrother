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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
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
import li.mercury.bigbrother.core.data.repository.FileAccessRepository
import li.mercury.bigbrother.core.data.repository.InstalledAppRepository
import li.mercury.bigbrother.core.data.repository.SandboxRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.AppTimelinePage
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.model.TimelineActivityBucket
import li.mercury.bigbrother.core.model.isNonCoreUid
import li.mercury.bigbrother.core.model.userIdOf
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

@HiltViewModel(assistedFactory = AppDetailViewModel.Factory::class)
class AppDetailViewModel @AssistedInject constructor(
    private val accessRepository: AccessRepository,
    private val appInfoRepository: AppInfoRepository,
    private val installedAppRepository: InstalledAppRepository,
    private val sandboxRepository: SandboxRepository,
    private val fileAccessRepository: FileAccessRepository,
    @AppPackageName private val ownPackage: String,
    @CurrentUserId private val currentUserId: Int,
    @Dispatcher(DEFAULT) private val defaultDispatcher: CoroutineDispatcher,
    private val savedStateHandle: SavedStateHandle,
    @Assisted private val uid: Int,
    @Assisted private val packageName: String,
    @Assisted initialRange: TimeRange,
    @Assisted initialMode: AppDetailMode,
) : ViewModel() {
    // Single immutable query state so range, mode, refresh and focus transitions
    // publish atomically without triggering intermediate daemon requests.
    private val initialSavedRange = TimeRange.fromHours(savedStateHandle.get<Int>(RANGE_HOURS) ?: initialRange.hours)
    private val initialSavedMode = AppDetailMode.fromName(savedStateHandle.get<String>(VIEW_MODE), initialMode)
    private val queryState = MutableStateFlow(QueryState(range = initialSavedRange, mode = initialSavedMode))

    private val mutableUiState = MutableStateFlow(
        AppDetailUiState(
            app = AppSummary(uid, packageName, counts = emptyMap(), lastSeen = 0),
            mode = initialSavedMode,
            range = initialSavedRange,
            otherUser = userIdOf(uid).takeIf { it != currentUserId },
        ),
    )

    /** The last categorized-records load that finished; any load started since clears it. */
    private var completedRecords: Load? = null

    /** The last timeline load that finished; any load started since clears it. */
    private var completedTimeline: TimelineLoad? = null

    /** Full-range timeline snapshot kept in memory so clearing a chart focus is instant. */
    private var unfocusedSnapshot: UnfocusedSnapshot? = null

    /** Per-generation pagination guard for cursor cycles, bounds and chronological order. */
    private var paginationSession: PaginationSession? = null

    /** Most recently built presentation chart token and active bar set for selection validation. */
    @Volatile
    private var activeChart: ActiveChartSnapshot? = null
    private val chartTokenSeq = AtomicLong(0L)

    /** The last refresh whose categorized records were read past the caches. */
    private var forced = 0L

    /** The last refresh the package facts were read for. */
    private var packageRead: Long? = null

    private val fileAccessRequester = FileAccessRequester(fileAccessRepository, viewModelScope) { result ->
        mutableUiState.update { it.copy(fileAccessResult = result) }
    }

    /**
     * The jail's list as it was before this page read it, perhaps out of date.
     * Any list read since is shown, whether this page or another read it.
     */
    private val unreadApps = sandboxRepository.apps.value
    private val sandboxRead = MutableStateFlow(false)

    internal val uiState: StateFlow<AppDetailUiState> = channelFlow {
        // Keep nullable requests in collectLatest so switching away cancels in-flight loads.
        launch {
            queryState
                .map { query -> if (query.mode == AppDetailMode.CATEGORIES) Load(query.refresh, query.range) else null }
                .distinctUntilChanged()
                .collectLatest { request ->
                    if (request == null || request == completedRecords) return@collectLatest
                    completedRecords = null
                    loadAccesses(request.range, forceRefresh = request.refresh > forced)
                    forced = request.refresh
                    completedRecords = request
                }
        }
        launch {
            queryState
                .map { query -> query.toTimelineLoad() }
                .distinctUntilChanged()
                .collectLatest { request ->
                    if (request == null || request == completedTimeline) return@collectLatest
                    loadTimeline(request)
                }
        }
        // The package does not depend on the range: choosing one neither
        // cancels nor repeats its reads.
        launch {
            queryState
                .map { it.refresh }
                .distinctUntilChanged()
                .collectLatest { request ->
                    if (request == packageRead || packageName.isEmpty()) return@collectLatest
                    loadPackage()
                    packageRead = request
                }
        }
        launch {
            combine(sandboxRead, sandboxRepository.apps, sandboxRepository.global) { read, apps, global ->
                apps?.takeIf { read || it !== unreadApps }?.let { it to global.orEmpty() }
            }
                .filterNotNull()
                .collect { (apps, global) ->
                    val isolation = withContext(defaultDispatcher) { isolationOf(apps, global) }
                    mutableUiState.update { it.copy(isolation = isolation) }
                }
        }
        mutableUiState.collect { send(it) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), mutableUiState.value)

    /**
     * Builds timeline grouping and chart bars off the main thread for the active [zone],
     * incrementally appending paginated chunks and caching chart reconstruction independently.
     */
    internal fun present(zone: Flow<ZoneId>): Flow<AppDetailPresentation> {
        val cache = TimelinePresentationCache(chartTokenSeq) { activeChart = it }
        return combine(uiState, zone) { state, currentZone -> cache.present(state, currentZone) }
            .flowOn(defaultDispatcher)
    }

    fun retry() {
        val state = mutableUiState.value
        val timeline = state.timeline
        // Retrying a focused chart bar keeps the full-range snapshot intact.
        if (state.mode == AppDetailMode.TIMELINE &&
            timeline.focusedWindow != null &&
            timeline.loadedRange == state.range &&
            timeline.activity != null
        ) {
            queryState.update {
                it.copy(
                    timelineVersion = it.timelineVersion + 1,
                    timelineWindow = timeline.focusedWindow,
                    timelineCursor = null,
                )
            }
            return
        }
        unfocusedSnapshot = null
        paginationSession = null
        mutableUiState.update { it.copy(timeline = AppDetailTimelineState()) }
        queryState.update {
            it.copy(
                refresh = it.refresh + 1,
                timelineVersion = it.timelineVersion + 1,
                timelineWindow = null,
                timelineCursor = null,
            )
        }
    }

    /** Switches between chronological timeline and categorized views without reloading cached data. */
    fun setMode(next: AppDetailMode) {
        if (next == queryState.value.mode) return
        savedStateHandle[VIEW_MODE] = next.name
        val nextQuery = queryState.value.copy(mode = next)
        mutableUiState.update { current ->
            val pendingFocusFirstPage = next == AppDetailMode.TIMELINE &&
                nextQuery.timelineWindow != null &&
                nextQuery.timelineCursor == null &&
                completedTimeline != nextQuery.toTimelineLoad()
            current.copy(
                mode = next,
                timeline = if (pendingFocusFirstPage) current.timeline.copy(loadingFocus = true) else current.timeline,
            )
        }
        queryState.value = nextQuery
    }

    /** Shows the records of [range], resetting timeline state immediately until the new range loads. */
    fun setRange(range: TimeRange) {
        if (range == queryState.value.range) return
        savedStateHandle[RANGE_HOURS] = range.hours
        unfocusedSnapshot = null
        paginationSession = null
        activeChart = null
        mutableUiState.update { it.copy(range = range, timeline = AppDetailTimelineState()) }
        queryState.update {
            it.copy(
                range = range,
                timelineVersion = it.timelineVersion + 1,
                timelineWindow = null,
                timelineCursor = null,
            )
        }
    }

    /**
     * Focuses the timeline on a single chart bar's [window], or clears focus when null.
     * Rejects stale or out-of-range selections when the mode is inactive, the range is
     * [TimeRange.HOUR], the chart is loading, or [chartGeneration] no longer matches
     * the active chart reconstruction.
     */
    fun selectTimelineWindow(window: TimeWindow?, chartGeneration: Long? = null) {
        val query = queryState.value
        val state = mutableUiState.value
        if (window == state.timeline.focusedWindow) return
        if (!matchesChartToken(state, chartGeneration)) return
        if (window != null && !canAcceptWindow(query, state, window)) return
        val snapshot = unfocusedSnapshot?.takeIf { window == null && it.matches(query.refresh, query.range) }
        val nextQuery = query.copy(
            timelineVersion = query.timelineVersion + 1,
            timelineWindow = window,
            timelineCursor = null,
        )
        if (snapshot != null) {
            // Restore the full-range snapshot and pagination session atomically so no
            // intermediate state ever shows focused entries without a focus indicator.
            paginationSession = snapshot.session
            completedTimeline = nextQuery.toTimelineLoad()
            mutableUiState.update { current ->
                current.copy(
                    timeline = AppDetailTimelineState(
                        entries = snapshot.entries,
                        nextCursor = snapshot.nextCursor,
                        activity = snapshot.activity,
                        rangeSince = snapshot.since,
                        rangeUntil = snapshot.until,
                        chartGeneration = snapshot.chartGeneration,
                        loadedRange = query.range,
                    ),
                )
            }
            queryState.value = nextQuery
            return
        }
        mutableUiState.update { current ->
            val nextTimeline = if (window != null) {
                current.timeline.copy(
                    focusedWindow = window,
                    loadingFocus = true,
                    loadMoreFailure = null,
                    loadingMore = false,
                )
            } else {
                // Without a full-range snapshot, show an explicit first-page loader
                // rather than presenting focused entries as the complete timeline.
                AppDetailTimelineState()
            }
            current.copy(timeline = nextTimeline)
        }
        queryState.value = nextQuery
    }

    private fun matchesChartToken(state: AppDetailUiState, chartGeneration: Long?): Boolean {
        if (chartGeneration == null) return true
        val active = activeChart
        return if (active != null) {
            chartGeneration == active.token
        } else {
            chartGeneration == state.timeline.chartGeneration
        }
    }

    private fun canAcceptWindow(
        query: QueryState,
        state: AppDetailUiState,
        window: TimeWindow,
    ): Boolean {
        val timeline = state.timeline
        if (query.mode != AppDetailMode.TIMELINE || query.range == TimeRange.HOUR) return false
        if (state.loadingTimeline || timeline.loadedRange != query.range) return false
        if (timeline.activity.isNullOrEmpty()) return false
        if (window.since >= window.until) return false
        val active = activeChart
        if (active != null) return window in active.barWindows
        val rangeSince = timeline.rangeSince ?: return false
        val rangeUntil = timeline.rangeUntil ?: return false
        return window.since >= rangeSince && window.until <= rangeUntil
    }

    /** Loads the next, older, timeline page for the current range and optional focused window. */
    fun loadMoreTimeline() {
        val query = queryState.value
        val state = mutableUiState.value
        if (query.mode != AppDetailMode.TIMELINE || state.loadingTimeline || state.timeline.loadingFocus) return
        val cursor = state.timeline.nextCursor ?: return
        val currentLoad = query.toTimelineLoad() ?: return
        if (currentLoad != completedTimeline) return
        queryState.update {
            it.copy(
                timelineVersion = it.timelineVersion + 1,
                timelineCursor = cursor,
            )
        }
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

    /** Obtain all-files access before opening a recorded file directly from the timeline. */
    fun ensureFileAccess(path: String) = fileAccessRequester.ensureAccess(path)

    internal fun onFileAccessHandled(result: FileAccessResult) {
        mutableUiState.update { if (it.fileAccessResult === result) it.copy(fileAccessResult = null) else it }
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
        try {
            val info = appInfoRepository.getAppInfo(packageName)
            // The package manager describes this user's copy, which may be a different app.
            val details = if (info != null && userIdOf(uid) == currentUserId) appInfoRepository.getPackageDetails(packageName) else null
            val canOpenJail = packageName != ownPackage && isNonCoreUid(uid) && info?.uid == uid
            currentCoroutineContext().ensureActive()
            mutableUiState.update {
                it.copy(appInfo = info, packageDetails = details, canOpenJail = canOpenJail)
            }
        } catch (_: RecordsException) {
            // Keep the package name visible; the next refresh retries metadata.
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
    private fun isolationOf(apps: List<SandboxedApp>, global: Map<SandboxItem, SandboxMode>): Isolation = apps.firstOrNull { it.uid == uid && it.enabled }?.let { Isolation.Isolated(it, global) } ?: Isolation.NotIsolated

    private suspend fun loadAccesses(range: TimeRange, forceRefresh: Boolean) {
        try {
            val accesses = accessRepository.getAccesses(uid, range, MAX_ACCESSES, offset = 0, forceRefresh = forceRefresh)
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

    private suspend fun loadTimeline(request: TimelineLoad) {
        val snapshot = unfocusedSnapshot
        if (request.window == null && request.cursor == null && snapshot?.matches(request.refresh, request.range) == true) {
            paginationSession = snapshot.session
            mutableUiState.update { state ->
                state.copy(
                    timeline = AppDetailTimelineState(
                        entries = snapshot.entries,
                        nextCursor = snapshot.nextCursor,
                        activity = snapshot.activity,
                        rangeSince = snapshot.since,
                        rangeUntil = snapshot.until,
                        chartGeneration = snapshot.chartGeneration,
                        loadedRange = request.range,
                    ),
                )
            }
            completedTimeline = request
            return
        }

        val isLoadMore = request.cursor != null
        val isFocusFirstPage = !isLoadMore && request.window != null
        if (isLoadMore) {
            mutableUiState.update { it.copy(timeline = it.timeline.copy(loadingMore = true, loadMoreFailure = null)) }
        } else if (isFocusFirstPage) {
            mutableUiState.update { it.copy(timeline = it.timeline.copy(loadingFocus = true, failure = null, loadMoreFailure = null)) }
        }
        completedTimeline = null

        try {
            val (page, reloadedFromStale) = fetchTimelinePage(request, isLoadMore)
            val append = isLoadMore && !reloadedFromStale
            val prepared = prepareTimelinePage(request, page, append)
            currentCoroutineContext().ensureActive()
            if (queryState.value.toTimelineLoad() != request) return
            publishTimelinePage(request, page, prepared, append, reloadedFromStale)
            completedTimeline = request
        } catch (e: RecordsException) {
            currentCoroutineContext().ensureActive()
            if (queryState.value.toTimelineLoad() != request) return
            publishTimelineFailure(request, isLoadMore, e.toLoadFailure())
            completedTimeline = request
        } catch (e: CancellationException) {
            if (queryState.value.mode != AppDetailMode.TIMELINE) {
                // Only preserve loadingFocus for an interrupted initial focus load; an
                // interrupted focused append keeps its already-loaded rows visible.
                mutableUiState.update { current ->
                    current.copy(
                        timeline = current.timeline.copy(
                            loadingMore = false,
                            loadingFocus = isFocusFirstPage && current.timeline.focusedWindow != null,
                        ),
                    )
                }
            }
            throw e
        }
    }

    private suspend fun fetchTimelinePage(
        request: TimelineLoad,
        isLoadMore: Boolean,
    ): Pair<AppTimelinePage, Boolean> {
        val includeActivity = !isLoadMore && request.window == null && request.range != TimeRange.HOUR
        val first = accessRepository.getAppTimeline(
            uid = uid,
            range = request.range,
            cursor = request.cursor,
            limit = TIMELINE_PAGE_SIZE,
            includeActivity = includeActivity,
            window = request.window,
        )
        if (!isLoadMore || !first.staleCursor) return first to false
        val reloadActivity = request.window == null && request.range != TimeRange.HOUR
        val replacement = accessRepository.getAppTimeline(
            uid = uid,
            range = request.range,
            cursor = null,
            limit = TIMELINE_PAGE_SIZE,
            includeActivity = reloadActivity,
            window = request.window,
        )
        return replacement to true
    }

    /**
     * Prepares a timeline page without mutating the committed [paginationSession] so
     * a request canceled before publication can never drop IDs or consume cursors.
     */
    private suspend fun prepareTimelinePage(
        request: TimelineLoad,
        page: AppTimelinePage,
        append: Boolean,
    ): PreparedTimelinePage = withContext(defaultDispatcher) {
        if (!append) {
            val seen = page.entries.mapTo(HashSet(page.entries.size)) { it.id }
            val session = PaginationSession(
                since = page.since,
                until = page.until,
                consumedCursors = HashSet(),
                seenIds = seen,
                oldestSeen = page.entries.lastOrNull()?.lastSeen,
            )
            return@withContext PreparedTimelinePage(TimelineEntryList.of(page.entries), session, commit = null)
        }
        val active = paginationSession ?: throw RecordsException.BadResponse()
        val usedCursor = request.cursor ?: throw RecordsException.BadResponse()
        if (page.since != active.since || page.until != active.until) throw RecordsException.BadResponse()
        if (page.nextCursor != null && (page.nextCursor == usedCursor || page.nextCursor in active.consumedCursors)) {
            throw RecordsException.BadResponse()
        }

        val fresh = ArrayList<AppTimelineEntry>(page.entries.size)
        val batchSeen = HashSet<String>(page.entries.size)
        for (entry in page.entries) {
            if (entry.id !in active.seenIds && batchSeen.add(entry.id)) {
                fresh.add(entry)
            }
        }
        val floor = active.oldestSeen
        if (floor != null && fresh.any { it.lastSeen > floor }) throw RecordsException.BadResponse()
        val nextOldest = fresh.lastOrNull()?.lastSeen ?: floor

        val existing = mutableUiState.value.timeline.entries as? TimelineEntryList ?: TimelineEntryList.empty()
        val merged = if (fresh.isEmpty()) existing else existing.append(fresh)
        PreparedTimelinePage(merged, active, PendingPaginationCommit(usedCursor, batchSeen, nextOldest))
    }

    private fun publishTimelinePage(
        request: TimelineLoad,
        page: AppTimelinePage,
        prepared: PreparedTimelinePage,
        appended: Boolean,
        reloadedFromStale: Boolean,
    ) {
        val window = request.window
        val session = prepared.session
        prepared.commit?.applyTo(session)
        paginationSession = session
        val entries = prepared.entries
        mutableUiState.update { state ->
            val prev = state.timeline
            val preserveChart = window != null || (appended && !reloadedFromStale)
            val activity = if (preserveChart) prev.activity else page.activity
            val rangeSince = if (preserveChart) prev.rangeSince else page.since
            val rangeUntil = if (preserveChart) prev.rangeUntil else page.until
            val chartGeneration = if (preserveChart) prev.chartGeneration else request.version + 1L
            if (window == null) {
                unfocusedSnapshot = UnfocusedSnapshot(
                    refresh = request.refresh,
                    range = request.range,
                    entries = entries,
                    nextCursor = page.nextCursor,
                    since = rangeSince ?: page.since,
                    until = rangeUntil ?: page.until,
                    activity = activity,
                    chartGeneration = chartGeneration,
                    session = session,
                )
            }
            state.copy(
                timeline = AppDetailTimelineState(
                    entries = entries,
                    nextCursor = page.nextCursor,
                    loadingMore = false,
                    loadMoreFailure = null,
                    activity = activity,
                    rangeSince = rangeSince,
                    rangeUntil = rangeUntil,
                    chartGeneration = chartGeneration,
                    focusedWindow = window,
                    loadingFocus = false,
                    failure = null,
                    loadedRange = request.range,
                ),
            )
        }
    }

    private fun publishTimelineFailure(request: TimelineLoad, isLoadMore: Boolean, failure: LoadFailure) {
        val window = request.window
        mutableUiState.update { state ->
            val prev = state.timeline
            val next = if (isLoadMore) {
                prev.copy(loadingMore = false, loadingFocus = false, loadMoreFailure = failure)
            } else if (window != null) {
                prev.copy(
                    entries = null,
                    nextCursor = null,
                    loadingMore = false,
                    loadMoreFailure = null,
                    focusedWindow = window,
                    loadingFocus = false,
                    failure = failure,
                    loadedRange = request.range,
                )
            } else {
                AppDetailTimelineState(failure = failure, loadedRange = request.range)
            }
            state.copy(timeline = next)
        }
    }

    @AssistedFactory
    interface Factory {
        fun create(
            uid: Int,
            packageName: String,
            range: TimeRange,
            initialMode: AppDetailMode = AppDetailMode.TIMELINE,
        ): AppDetailViewModel
    }
}

/** Single atomic query state preventing intermediate requests across range, mode and focus changes. */
private data class QueryState(
    val range: TimeRange,
    val mode: AppDetailMode,
    val refresh: Long = 0L,
    val timelineVersion: Long = 0L,
    val timelineWindow: TimeWindow? = null,
    val timelineCursor: String? = null,
) {
    fun toTimelineLoad(): TimelineLoad? = if (mode == AppDetailMode.TIMELINE) {
        TimelineLoad(refresh, range, timelineVersion, timelineWindow, timelineCursor)
    } else {
        null
    }
}

/** A load of the categorized records: the refresh it answers and the range it covers. */
private data class Load(val refresh: Long, val range: TimeRange)

/** A load of the chronological timeline: refresh, range, version, optional focus window and cursor. */
private data class TimelineLoad(
    val refresh: Long,
    val range: TimeRange,
    val version: Long,
    val window: TimeWindow?,
    val cursor: String?,
)

private class PendingPaginationCommit(
    private val cursor: String,
    private val newIds: Set<String>,
    private val nextOldest: Long?,
) {
    fun applyTo(session: PaginationSession) {
        session.consumedCursors.add(cursor)
        session.seenIds.addAll(newIds)
        session.oldestSeen = nextOldest
    }
}

private class PreparedTimelinePage(
    val entries: TimelineEntryList,
    val session: PaginationSession,
    val commit: PendingPaginationCommit?,
)

/**
 * Single-writer per-generation pagination guard enforcing cross-page cursor,
 * bound and ordering invariants with O(1) ID deduplication.
 */
private class PaginationSession(
    val since: Long,
    val until: Long,
    val consumedCursors: HashSet<String>,
    val seenIds: HashSet<String>,
    var oldestSeen: Long?,
)

/** Cached full-range timeline state so clearing a chart focus does not re-query the daemon. */
private data class UnfocusedSnapshot(
    val refresh: Long,
    val range: TimeRange,
    val entries: List<AppTimelineEntry>,
    val nextCursor: String?,
    val since: Long,
    val until: Long,
    val activity: List<TimelineActivityBucket>?,
    val chartGeneration: Long,
    val session: PaginationSession,
) {
    fun matches(currentRefresh: Long, currentRange: TimeRange): Boolean = refresh == currentRefresh && range == currentRange
}

private const val RANGE_HOURS = "rangeHours"
private const val VIEW_MODE = "viewMode"

/** Most recent paths loaded for one app in the categorized view. */
internal const val MAX_ACCESSES = 5000

/** Entries requested per page of the per-app chronological timeline. */
internal const val TIMELINE_PAGE_SIZE = 100
