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
import li.mercury.bigbrother.core.model.PackageDetails
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxedApp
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

/** Which presentation of an app's records is shown on [AppDetailScreen]. */
enum class AppDetailMode {
    TIMELINE,
    CATEGORIES,
    ;

    companion object {
        fun fromName(name: String?, fallback: AppDetailMode): AppDetailMode = entries.firstOrNull { it.name == name } ?: fallback
    }
}

@Immutable
internal data class AppDetailTimelineState(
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
internal data class AppDetailUiState(
    /** The app the page was opened for: its uid and package, whichever range is shown. */
    val app: AppSummary,
    val appInfo: AppInfo? = null,
    /** Active view mode: chronological timeline (default) or grouped by category. */
    val mode: AppDetailMode = AppDetailMode.TIMELINE,
    /** Everything the app touched in [recordsRange]; null until loaded. */
    val records: AppDetailRecords? = null,
    /** There were more records than are shown. */
    val truncated: Boolean = false,
    /** Why the records of [recordsRange] could not be read. */
    val failure: LoadFailure? = null,
    /** The range [records] or [failure] answer; null until the first answer. */
    val recordsRange: TimeRange? = null,
    /** Per-app chronological timeline state for [range]. */
    val timeline: AppDetailTimelineState = AppDetailTimelineState(),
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
    /** Result of requesting file access to open a file directly from a timeline burst sheet. */
    val fileAccessResult: FileAccessResult? = null,
) {
    /** The categorized records belong to another range than the one chosen, or none came yet. */
    val loadingRecords: Boolean get() = recordsRange != range

    /** The timeline belongs to another range than the one chosen, or none came yet. */
    val loadingTimeline: Boolean get() = timeline.loadedRange != range
}

/** UI state paired with off-main-thread grouped timeline rows and activity chart. */
@Immutable
internal data class AppDetailPresentation(
    val state: AppDetailUiState,
    val zone: ZoneId,
    val timelineItems: List<AppTimelineItem> = emptyList(),
    val timelineChart: AppTimelineChart? = null,
)

internal fun AppDetailUiState.present(zone: ZoneId): AppDetailPresentation {
    if (mode != AppDetailMode.TIMELINE) return AppDetailPresentation(this, zone)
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
    return AppDetailPresentation(this, zone, items, chart)
}

internal sealed interface Isolation {
    data object NotIsolated : Isolation

    /** In the jail, as [app] reports what applies to it and what is in effect; [global] applies where it has no setting of its own. */
    data class Isolated(val app: SandboxedApp, val global: Map<SandboxItem, SandboxMode> = emptyMap()) : Isolation
}

internal sealed interface JailAction {
    data object Checking : JailAction
    data object Confirm : JailAction
    data object Isolating : JailAction
    data class Open(val packageName: String) : JailAction
    data class Failed(val failure: LoadFailure) : JailAction
}
