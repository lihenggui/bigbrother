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
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.model.TimelineActivityBucket
import java.time.ZoneId

internal typealias OpenTimelineFilesCallback = (
    location: String?,
    showAllAccess: Boolean,
    targetPath: String?,
    targetTimestamp: Long?,
    targetEndTimestamp: Long?,
) -> Unit

internal typealias OpenTimelineRecordCallback = (
    entryId: String,
    topic: String,
    source: String,
    targetTimestamp: Long,
    targetEndTimestamp: Long,
) -> Unit

typealias OpenAppFilesCallback = (
    location: String?,
    range: TimeRange,
    showAllAccess: Boolean,
    fromFocusedPeriod: Boolean,
    targetPath: String?,
    targetTimestamp: Long?,
    targetEndTimestamp: Long?,
) -> Unit

typealias OpenAppRecordCallback = (
    topic: String,
    source: String,
    range: TimeRange,
    fromFocusedPeriod: Boolean,
    entryId: String?,
    targetTimestamp: Long?,
    targetEndTimestamp: Long?,
) -> Unit

@Immutable
internal data class AppRecordsTimeline(
    /** Loaded chronological entries for the current range and optional [focusedWindow], newest first. */
    val entries: List<AppTimelineEntry>? = null,
    /** Opaque continuation cursor for the next older page; null when exhausted or unloaded. */
    val nextCursor: String? = null,
    val loadingMore: Boolean = false,
    /** Loading the next page failed; existing [entries] remain visible with an inline retry. */
    val loadMoreFailure: LoadFailure? = null,
    /** Full-range sparse hourly counts from page 1; kept while focusing a single chart bar. */
    val activity: List<TimelineActivityBucket>? = null,
    /** Frozen half-open `[rangeSince, rangeUntil)` that [activity] spans. */
    val rangeSince: Long? = null,
    val rangeUntil: Long? = null,
    /** Monotonic identifier for the full-range load that produced [activity]. */
    val chartGeneration: Long = 0L,
    /** Focused bar window, or null when viewing the entire range. */
    val focusedWindow: TimeWindow? = null,
    /** True while loading page 1 of a newly focused chart bar. */
    val loadingFocus: Boolean = false,
    /** Error loading page 1 of the timeline or the focused window. */
    val failure: LoadFailure? = null,
    /** The range [entries] or [failure] answer; null until the first timeline answer. */
    val loadedRange: TimeRange? = null,
)

@Immutable
internal data class AppRecordsUiState(
    /** The app the page was opened for: its uid and package, whichever range is shown. */
    val app: AppSummary,
    val appInfo: AppInfo? = null,
    /** The Android user the app belongs to, if not the one this app runs as. */
    val otherUser: Int? = null,
    val timeline: AppRecordsTimeline = AppRecordsTimeline(),
    /** The time range chosen on this page alone. */
    val range: TimeRange = TimeRange.DAY,
    /** Result of requesting file access to open a file directly from a timeline burst sheet. */
    val fileAccessResult: FileAccessResult? = null,
) {
    /** The timeline belongs to another range than the one chosen, or none came yet. */
    val loading: Boolean get() = timeline.loadedRange != range
}

/** UI state paired with off-main-thread grouped timeline rows and activity chart. */
@Immutable
internal data class AppRecordsPresentation(
    val state: AppRecordsUiState,
    val zone: ZoneId,
    val items: List<AppTimelineItem> = emptyList(),
    val chart: AppTimelineChart? = null,
)

internal fun AppRecordsUiState.present(zone: ZoneId): AppRecordsPresentation {
    val items = buildAppTimelineItems(timeline.entries.orEmpty(), zone)
    val chart = timeline.rangeSince?.let { since ->
        timeline.rangeUntil?.let { until ->
            buildActivityChart(
                range = timeline.loadedRange ?: range,
                since = since,
                until = until,
                buckets = timeline.activity,
                zone = zone,
                generation = timeline.chartGeneration,
            )
        }
    }
    return AppRecordsPresentation(this, zone, items, chart)
}
