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

package li.mercury.bigbrother.feature.overview.impl

import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.ui.DataKind
import li.mercury.bigbrother.core.ui.KindOutcome
import li.mercury.bigbrother.core.ui.PERSONAL_KIND_ORDER
import li.mercury.bigbrother.core.ui.isUnknownProcess
import li.mercury.bigbrother.core.ui.outcomeOf
import li.mercury.bigbrother.core.ui.personalDataWithheld
import li.mercury.bigbrother.core.ui.personalKindsObtained

/** A kind of data and the apps that obtained it, in the order of [userAppsFirst]. */
data class KindOverview(val kind: DataKind, val apps: List<AppSummary>)

/** What the apps with records obtained, by kind. Apps are in the order of [userAppsFirst]. */
data class OverviewSummary(
    /** Apps that obtained personal data, other than [systemApps]. */
    val personalApps: List<AppSummary> = emptyList(),
    /** System apps that obtained personal data. */
    val systemApps: List<AppSummary> = emptyList(),
    /** The kinds of personal data any app obtained, files first. */
    val personal: List<KindOverview> = emptyList(),
    /** Isolated apps that were kept from personal data. */
    val isolated: List<AppSummary> = emptyList(),
    /** Tracking and device facts, where any app obtained some. Processes no app is known for are not counted. */
    val other: List<KindOverview> = emptyList(),
    /** Whether there are any records at all, also of requests that got nothing. */
    val hasRecords: Boolean = false,
)

/** User apps before system apps, the most recent first in each. */
internal fun List<AppSummary>.userAppsFirst(appInfo: Map<String, AppInfo>): List<AppSummary> = sortedWith(compareBy<AppSummary> { it.isSystem(appInfo) }.thenByDescending { it.lastSeen })

private fun AppSummary.isSystem(appInfo: Map<String, AppInfo>): Boolean = appInfo[packageName]?.isSystem == true

internal fun overviewOf(apps: List<AppSummary>, appInfo: Map<String, AppInfo>): OverviewSummary {
    val ordered = apps.userAppsFirst(appInfo)
    val personal = ordered
        .flatMap { app -> app.personalKindsObtained().map { it to app } }
        .groupBy({ it.first }, { it.second })
        .toSortedMap(PERSONAL_KIND_ORDER)
        .map { (kind, members) -> KindOverview(kind, members) }
    val (systemApps, personalApps) = ordered.filter { it.personalKindsObtained().isNotEmpty() }.partition { it.isSystem(appInfo) }
    return OverviewSummary(
        personalApps = personalApps,
        systemApps = systemApps,
        personal = personal,
        isolated = ordered.filter { it.personalDataWithheld().isNotEmpty() },
        other = listOf(DataKind.Tracking, DataKind.DeviceFacts)
            .map { kind -> KindOverview(kind, ordered.filter { it.outcomeOf(kind) == KindOutcome.OBTAINED && !it.isUnknownProcess }) }
            .filter { it.apps.isNotEmpty() },
        hasRecords = apps.isNotEmpty(),
    )
}
