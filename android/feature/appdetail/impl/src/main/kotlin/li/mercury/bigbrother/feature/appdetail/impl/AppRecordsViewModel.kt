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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import li.mercury.bigbrother.core.common.di.CurrentUserId
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.DEFAULT
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AccessRepository
import li.mercury.bigbrother.core.data.repository.AppInfoRepository
import li.mercury.bigbrother.core.data.repository.FileAccessRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.AppTimelinePage
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.model.TimelineActivityBucket
import li.mercury.bigbrother.core.model.userIdOf
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

/** Every record of one app in time order, loaded page by page, with the counts of the activity chart. */
@HiltViewModel(assistedFactory = AppRecordsViewModel.Factory::class)
class AppRecordsViewModel @AssistedInject constructor(
    private val accessRepository: AccessRepository,
    private val appInfoRepository: AppInfoRepository,
    private val fileAccessRepository: FileAccessRepository,
    @CurrentUserId private val currentUserId: Int,
    @Dispatcher(DEFAULT) private val defaultDispatcher: CoroutineDispatcher,
    private val savedStateHandle: SavedStateHandle,
    @Assisted private val uid: Int,
    @Assisted private val packageName: String,
    @Assisted initialRange: TimeRange,
) : ViewModel() {
    private val initialSavedRange = TimeRange.fromHours(savedStateHandle.get<Int>(RANGE_HOURS) ?: initialRange.hours)

    // One value, so that range, refresh, focus and page change together and
    // no request goes out for a state in between.
    private val requests = MutableStateFlow(TimelineLoad(range = initialSavedRange))

    private val mutableUiState = MutableStateFlow(
        AppRecordsUiState(
            app = AppSummary(uid, packageName, counts = emptyMap(), lastSeen = 0),
            range = initialSavedRange,
            otherUser = userIdOf(uid).takeIf { it != currentUserId },
        ),
    )

    /** The last load that finished; any load started since clears it. */
    private var completed: TimelineLoad? = null

    /** Full-range timeline snapshot kept in memory so clearing a chart focus is instant. */
    private var unfocusedSnapshot: UnfocusedSnapshot? = null

    /** Per-generation pagination guard for cursor cycles, bounds and chronological order. */
    private var paginationSession: PaginationSession? = null

    /** Most recently built presentation chart token and active bar set for selection validation. */
    @Volatile
    private var activeChart: ActiveChartSnapshot? = null
    private val chartTokenSeq = AtomicLong(0L)

    private val fileAccessRequester = FileAccessRequester(fileAccessRepository, viewModelScope) { result ->
        mutableUiState.update { it.copy(fileAccessResult = result) }
    }

    internal val uiState: StateFlow<AppRecordsUiState> = channelFlow {
        launch {
            requests.collectLatest { request -> if (request != completed) loadTimeline(request) }
        }
        launch { loadAppInfo() }
        mutableUiState.collect { send(it) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), mutableUiState.value)

    /**
     * Builds timeline grouping and chart bars off the main thread for the active [zone],
     * incrementally appending paginated chunks and caching chart reconstruction independently.
     */
    internal fun present(zone: Flow<ZoneId>): Flow<AppRecordsPresentation> {
        val cache = TimelinePresentationCache(chartTokenSeq) { activeChart = it }
        return combine(uiState, zone) { state, currentZone -> cache.present(state, currentZone) }
            .flowOn(defaultDispatcher)
    }

    fun retry() {
        val state = mutableUiState.value
        val timeline = state.timeline
        // Retrying a focused chart bar keeps the full-range snapshot intact.
        if (timeline.focusedWindow != null && timeline.loadedRange == state.range && timeline.activity != null) {
            requests.update { it.copy(version = it.version + 1, window = timeline.focusedWindow, cursor = null) }
            return
        }
        unfocusedSnapshot = null
        paginationSession = null
        mutableUiState.update { it.copy(timeline = AppRecordsTimeline()) }
        requests.update { it.copy(refresh = it.refresh + 1, version = it.version + 1, window = null, cursor = null) }
    }

    /** Shows the records of [range], resetting timeline state immediately until the new range loads. */
    fun setRange(range: TimeRange) {
        if (range == requests.value.range) return
        savedStateHandle[RANGE_HOURS] = range.hours
        unfocusedSnapshot = null
        paginationSession = null
        activeChart = null
        mutableUiState.update { it.copy(range = range, timeline = AppRecordsTimeline()) }
        requests.update { it.copy(range = range, version = it.version + 1, window = null, cursor = null) }
    }

    /**
     * Focuses the timeline on a single chart bar's [window], or clears focus when null.
     * Rejects stale or out-of-range selections when the range is [TimeRange.HOUR], the
     * chart is loading, or [chartGeneration] no longer matches the active chart
     * reconstruction.
     */
    fun selectWindow(window: TimeWindow?, chartGeneration: Long? = null) {
        val request = requests.value
        val state = mutableUiState.value
        if (window == state.timeline.focusedWindow) return
        if (!matchesChartToken(state, chartGeneration)) return
        if (window != null && !canAcceptWindow(request, state, window)) return
        val snapshot = unfocusedSnapshot?.takeIf { window == null && it.matches(request.refresh, request.range) }
        val next = request.copy(version = request.version + 1, window = window, cursor = null)
        if (snapshot != null) {
            // Restore the full-range snapshot and pagination session atomically so no
            // intermediate state ever shows focused entries without a focus indicator.
            paginationSession = snapshot.session
            completed = next
            mutableUiState.update { it.copy(timeline = snapshot.toTimeline()) }
            requests.value = next
            return
        }
        mutableUiState.update { current ->
            val timeline = if (window != null) {
                current.timeline.copy(
                    focusedWindow = window,
                    loadingFocus = true,
                    loadMoreFailure = null,
                    loadingMore = false,
                )
            } else {
                // Without a full-range snapshot, show an explicit first-page loader
                // rather than presenting focused entries as the complete timeline.
                AppRecordsTimeline()
            }
            current.copy(timeline = timeline)
        }
        requests.value = next
    }

    private fun matchesChartToken(state: AppRecordsUiState, chartGeneration: Long?): Boolean {
        if (chartGeneration == null) return true
        val active = activeChart
        return if (active != null) {
            chartGeneration == active.token
        } else {
            chartGeneration == state.timeline.chartGeneration
        }
    }

    private fun canAcceptWindow(
        request: TimelineLoad,
        state: AppRecordsUiState,
        window: TimeWindow,
    ): Boolean {
        val timeline = state.timeline
        if (request.range == TimeRange.HOUR) return false
        if (state.loading || timeline.loadedRange != request.range) return false
        if (timeline.activity.isNullOrEmpty()) return false
        if (window.since >= window.until) return false
        val active = activeChart
        if (active != null) return window in active.barWindows
        val rangeSince = timeline.rangeSince ?: return false
        val rangeUntil = timeline.rangeUntil ?: return false
        return window.since >= rangeSince && window.until <= rangeUntil
    }

    /** Loads the next, older, page for the current range and optional focused window. */
    fun loadMore() {
        val request = requests.value
        val state = mutableUiState.value
        if (state.loading || state.timeline.loadingFocus) return
        val cursor = state.timeline.nextCursor ?: return
        if (request != completed) return
        requests.update { it.copy(version = it.version + 1, cursor = cursor) }
    }

    /** Obtain all-files access before opening a recorded file directly from the timeline. */
    fun ensureFileAccess(path: String) = fileAccessRequester.ensureAccess(path)

    internal fun onFileAccessHandled(result: FileAccessResult) {
        mutableUiState.update { if (it.fileAccessResult === result) it.copy(fileAccessResult = null) else it }
    }

    private suspend fun loadAppInfo() {
        if (packageName.isEmpty() || mutableUiState.value.appInfo != null) return
        try {
            val info = appInfoRepository.getAppInfo(packageName)
            currentCoroutineContext().ensureActive()
            mutableUiState.update { it.copy(appInfo = info) }
        } catch (_: RecordsException) {
            // The package name stands in for the label until the page is opened again.
        }
    }

    private suspend fun loadTimeline(request: TimelineLoad) {
        val isLoadMore = request.cursor != null
        if (isLoadMore) {
            mutableUiState.update { it.copy(timeline = it.timeline.copy(loadingMore = true, loadMoreFailure = null)) }
        } else if (request.window != null) {
            mutableUiState.update { it.copy(timeline = it.timeline.copy(loadingFocus = true, failure = null, loadMoreFailure = null)) }
        }
        completed = null

        try {
            val (page, reloadedFromStale) = fetchTimelinePage(request, isLoadMore)
            val append = isLoadMore && !reloadedFromStale
            val prepared = prepareTimelinePage(request, page, append)
            currentCoroutineContext().ensureActive()
            if (requests.value != request) return
            publishTimelinePage(request, page, prepared, append, reloadedFromStale)
        } catch (e: RecordsException) {
            currentCoroutineContext().ensureActive()
            if (requests.value != request) return
            publishTimelineFailure(request, isLoadMore, e.toLoadFailure())
        }
        completed = request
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
                timeline = AppRecordsTimeline(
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
                AppRecordsTimeline(failure = failure, loadedRange = request.range)
            }
            state.copy(timeline = next)
        }
    }

    @AssistedFactory
    interface Factory {
        fun create(uid: Int, packageName: String, range: TimeRange): AppRecordsViewModel
    }
}

/** A load of the timeline: refresh, range, version, optional focus window and cursor. */
private data class TimelineLoad(
    val range: TimeRange,
    val refresh: Long = 0L,
    val version: Long = 0L,
    val window: TimeWindow? = null,
    val cursor: String? = null,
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

    fun toTimeline() = AppRecordsTimeline(
        entries = entries,
        nextCursor = nextCursor,
        activity = activity,
        rangeSince = since,
        rangeUntil = until,
        chartGeneration = chartGeneration,
        loadedRange = range,
    )
}

private const val RANGE_HOURS = "rangeHours"

/** Entries requested per page of the timeline. */
internal const val TIMELINE_PAGE_SIZE = 100
