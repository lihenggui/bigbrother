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

package li.mercury.bigbrother.core.testing.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AccessRepository
import li.mercury.bigbrother.core.model.Access
import li.mercury.bigbrother.core.model.AccessPeriod
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.AppTimelinePage
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.ClipboardProbes
import li.mercury.bigbrother.core.model.PathMatch
import li.mercury.bigbrother.core.model.RecorderStatus
import li.mercury.bigbrother.core.model.ScreenSession
import li.mercury.bigbrother.core.model.SensorSession
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.model.TimelinePage

/**
 * Serves records set by a test in place of the daemon. [failure], when set, is
 * thrown by every read, as the daemon's errors are. Reads are counted.
 */
class TestAccessRepository(
    var apps: List<AppSummary> = emptyList(),
    var accesses: List<Access> = emptyList(),
    var history: List<AccessPeriod> = emptyList(),
    var isolatedHistory: List<AccessPeriod> = emptyList(),
    var timelinePages: Map<Long?, TimelinePage> = emptyMap(),
    var appTimelinePages: Map<String?, AppTimelinePage> = emptyMap(),
    var status: RecorderStatus = RecorderStatus(recording = true),
    var sensorSessions: List<SensorSession> = emptyList(),
    var screenSessions: List<ScreenSession> = emptyList(),
    var clipboardProbes: ClipboardProbes = ClipboardProbes(),
    var paths: suspend (PathQuery) -> List<PathMatch> = { emptyList() },
) : AccessRepository {
    data class PathQuery(
        val text: String,
        val categories: Collection<Category>,
        val uids: Collection<Int>,
        val range: TimeRange,
        val limit: Int,
    )

    data class AppTimelineRequest(
        val uid: Int,
        val range: TimeRange,
        val cursor: String?,
        val limit: Int,
        val includeActivity: Boolean,
        val window: TimeWindow?,
    )

    val timelineCursors = mutableListOf<Long?>()
    val appTimelineCursors = mutableListOf<String?>()
    val appTimelineRequests = mutableListOf<AppTimelineRequest>()

    /** Custom handler for [getAppTimeline]; when set, takes precedence over [appTimelinePages]. */
    var appTimelineHandler: (suspend (AppTimelineRequest) -> AppTimelinePage)? = null

    /** Runs inside each [getAppTimeline] call, after it is recorded. */
    var beforeAppTimeline: suspend (AppTimelineRequest) -> Unit = {}
    var failure: RecordsException? = null

    /** Thrown by [getAppTimeline] alone. */
    var appTimelineFailure: RecordsException? = null

    /** Thrown by [getApps] alone, e.g. a legacy schema awaiting daemon migration. */
    var appsFailure: RecordsException? = null

    /** Thrown by [getSensorSessions] alone, as by a module that does not keep sensor sessions. */
    var sensorSessionsFailure: RecordsException? = null

    /** Thrown by [getScreenSessions] alone, as by a module that does not keep screen sessions. */
    var screenSessionsFailure: RecordsException? = null
    val appRefreshes = mutableListOf<Boolean>()
    val accessRefreshes = mutableListOf<Boolean>()

    /** The range of each [getApps] call, in order. */
    val appRanges = mutableListOf<TimeRange>()

    /** Runs inside each [getApps] call, after it is counted: a test can hold a range's read here. */
    var beforeApps: suspend (TimeRange) -> Unit = {}

    /** The range of each [getAccesses] call, in order. */
    val accessRanges = mutableListOf<TimeRange>()

    /** Runs inside each [getAccesses] call, after it is counted: a test can hold a range's read here. */
    var beforeAccesses: suspend (TimeRange) -> Unit = {}
    var appReads = 0
        private set
    var sensorSessionReads = 0
        private set
    var screenSessionReads = 0
        private set

    private val _recorderStatus = MutableStateFlow<RecorderStatus?>(null)
    override val recorderStatus: StateFlow<RecorderStatus?> = _recorderStatus

    private fun check() {
        failure?.let { throw it }
    }

    override suspend fun getApps(range: TimeRange, forceRefresh: Boolean): List<AppSummary> {
        check()
        appsFailure?.let { throw it }
        appReads++
        appRefreshes += forceRefresh
        appRanges += range
        beforeApps(range)
        return apps
    }

    override suspend fun getAccesses(
        uid: Int,
        range: TimeRange,
        limit: Int,
        offset: Int,
        categories: Set<Category>,
        topic: String?,
        forceRefresh: Boolean,
    ): List<Access> {
        check()
        accessRefreshes += forceRefresh
        accessRanges += range
        beforeAccesses(range)
        return accesses
            .filter { (categories.isEmpty() || it.category in categories) && (topic == null || topic == (it.topic ?: it.path)) }
            .drop(offset)
            .take(limit)
    }

    override suspend fun getHistory(uid: Int, paths: List<String>, range: TimeRange, isolated: Boolean?): List<AccessPeriod> {
        check()
        val read = when (isolated) {
            true -> isolatedHistory
            false -> history
            null -> (history + isolatedHistory).sortedByDescending { it.time }
        }
        return read.filter { it.subject == null || it.subject in paths }
    }

    override suspend fun getSensorSessions(uid: Int, range: TimeRange): List<SensorSession> {
        check()
        sensorSessionReads++
        sensorSessionsFailure?.let { throw it }
        return sensorSessions
    }

    override suspend fun getScreenSessions(uid: Int, range: TimeRange): List<ScreenSession> {
        check()
        screenSessionReads++
        screenSessionsFailure?.let { throw it }
        return screenSessions
    }

    override suspend fun getClipboardProbes(uid: Int, range: TimeRange): ClipboardProbes {
        check()
        return clipboardProbes
    }

    override suspend fun getRecorderStatus(): RecorderStatus {
        check()
        return status.also { _recorderStatus.value = it }
    }

    override suspend fun getTimeline(range: TimeRange, before: Long?, limit: Int): TimelinePage {
        check()
        timelineCursors += before
        return timelinePages[before] ?: TimelinePage(emptyList(), nextBefore = null)
    }

    override suspend fun getAppTimeline(
        uid: Int,
        range: TimeRange,
        cursor: String?,
        limit: Int,
        includeActivity: Boolean,
        window: TimeWindow?,
    ): AppTimelinePage {
        check()
        appTimelineFailure?.let { throw it }
        val request = AppTimelineRequest(uid, range, cursor, limit, includeActivity, window)
        appTimelineCursors += cursor
        appTimelineRequests += request
        beforeAppTimeline(request)
        appTimelineHandler?.let { return it(request) }
        return appTimelinePages[cursor] ?: AppTimelinePage(
            since = window?.since ?: 0L,
            until = window?.until ?: 1L,
            entries = emptyList(),
            nextCursor = null,
            activity = if (includeActivity) emptyList() else null,
        )
    }

    override suspend fun searchPaths(
        text: String,
        categories: Collection<Category>,
        uids: Collection<Int>,
        range: TimeRange,
        limit: Int,
    ): List<PathMatch> {
        check()
        return paths(PathQuery(text, categories, uids, range, limit))
    }
}
