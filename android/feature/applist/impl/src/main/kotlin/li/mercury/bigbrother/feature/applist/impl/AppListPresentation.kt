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

package li.mercury.bigbrother.feature.applist.impl

import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.core.ui.dataCategories
import li.mercury.bigbrother.core.ui.isUnknownProcess
import li.mercury.bigbrother.core.ui.obtainedDeviceFacts
import li.mercury.bigbrother.core.ui.obtainedTracking
import li.mercury.bigbrother.core.ui.personalDataObtained
import li.mercury.bigbrother.core.ui.personalDataWithheld

/** How the app list is ordered. */
internal enum class SortOrder(val label: Int) {
    /** By the kinds of data they obtained, most sensitive tier first (see [Sensitivity]), most recent first within. */
    SENSITIVITY(R.string.sort_sensitivity),
    RECENT(R.string.sort_recent),
    NAME(R.string.sort_name),
}

/** Where an app stands in sensitivity order, by the result of what it asked for. Each app is in exactly one. */
internal enum class AppGroup(
    /** Shown as one row that expands to the apps, since none of them obtained personal data. */
    val folded: Boolean = false,
) {
    PERSONAL,
    PERSONAL_SYSTEM,

    /** Isolated apps that obtained no personal data, but asked for some. */
    WITHHELD,
    TRACKING(folded = true),
    DEVICE(folded = true),
    NOTHING(folded = true),

    /** Processes that could not be traced to an app. */
    PROCESSES(folded = true),
}

internal fun AppSummary.group(isSystem: Boolean): AppGroup = when {
    personalDataObtained().isNotEmpty() -> if (isSystem) AppGroup.PERSONAL_SYSTEM else AppGroup.PERSONAL
    isUnknownProcess -> AppGroup.PROCESSES
    personalDataWithheld().isNotEmpty() -> AppGroup.WITHHELD
    obtainedTracking -> AppGroup.TRACKING
    obtainedDeviceFacts -> AppGroup.DEVICE
    else -> AppGroup.NOTHING
}

/** Apps listed together: one [group], or, in the other orders, all of them. */
internal data class AppListSection(val group: AppGroup?, val apps: List<AppSummary>)

internal data class AppListFilter(val sort: SortOrder = SortOrder.SENSITIVITY, val category: DataCategory? = null)

internal data class AppListPresentation(
    val state: AppListUiState = AppListUiState(),
    val filter: AppListFilter = AppListFilter(),
    val sections: List<AppListSection>? = null,
    val categories: List<DataCategory> = emptyList(),
)

internal fun AppListUiState.present(filter: AppListFilter, displayName: (AppSummary, AppInfo?) -> String): AppListPresentation {
    val entries = apps?.map { it to it.dataCategories() } ?: return AppListPresentation(this, filter)
    val (sort, category) = filter
    // A category stays in the menu when nothing is left in it, so that the
    // filter can always be cleared where it was set.
    val present = DataCategory.entries.filter { c -> c == category || entries.any { (_, categories) -> c in categories } }
    val matching = entries.filter { (_, categories) -> category == null || category in categories }.map { it.first }
    val shown = when (sort) {
        SortOrder.SENSITIVITY -> matching.map { it to it.sensitivity() }
            .sortedWith(compareBy<Pair<AppSummary, Sensitivity>> { it.second }.thenByDescending { it.first.lastSeen })
            .map { it.first }

        // The daemon already lists the most recent first.
        SortOrder.RECENT -> matching

        SortOrder.NAME -> matching.sortedBy { displayName(it, appInfo[it.packageName]).lowercase() }
    }
    val sections = if (sort == SortOrder.SENSITIVITY && category == null) {
        shown.groupBy { it.group(isSystem = appInfo[it.packageName]?.isSystem == true) }
            .toSortedMap()
            .map { (group, members) -> AppListSection(group, members) }
    } else {
        listOf(AppListSection(null, shown))
    }
    return AppListPresentation(this, filter, sections, present)
}
