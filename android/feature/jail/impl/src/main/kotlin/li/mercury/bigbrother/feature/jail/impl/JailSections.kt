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

package li.mercury.bigbrother.feature.jail.impl

import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.ui.ITEM_ORDER
import li.mercury.bigbrother.core.ui.SandboxItemGroup

/** Nearly every app asks for these, so that one did says nothing about it. */
private val COMMON_ITEMS = SandboxItemGroup.DEVICE.items.toSet()

/** The personal data an isolated app asked for: [items], in the order the settings list them, [last] at. */
internal data class PersonalRequests(val app: IsolatedApp, val items: List<SandboxItem>, val last: Long)

/** The jail's apps, each in one section: the first that fits. */
internal data class JailSections(
    /** Isolated automatically a short while ago, the latest first. */
    val newlyIsolated: List<IsolatedApp>,
    /** Asked for personal data, the latest first. */
    val requesting: List<PersonalRequests>,
    val others: List<IsolatedApp>,
)

/** [requests] are the times each app, by uid, last asked for the data of each item. */
internal fun jailSections(apps: List<IsolatedApp>, requests: Map<Int, Map<SandboxItem, Long>>, nowSeconds: Long): JailSections {
    val (fresh, rest) = apps.partition { it.isNewlyAutoIsolated(nowSeconds) }
    val since = nowSeconds - REQUESTS_HOURS * SECONDS_PER_HOUR
    val requesting = rest.mapNotNull { app ->
        app.personalRequests(requests[app.app.uid].orEmpty().filterValues { it >= since })
    }
    val asked = requesting.mapTo(mutableSetOf()) { it.app.app.uid }
    return JailSections(
        newlyIsolated = fresh.sortedWith(compareByDescending<IsolatedApp> { it.app.autoIsolatedAt ?: Long.MIN_VALUE }.thenBy { it.name }),
        requesting = requesting.sortedByDescending { it.last },
        others = rest.filter { it.app.uid !in asked },
    )
}

/** What the app asked for of the items that are on for it; the others give it the real data. */
private fun IsolatedApp.personalRequests(requests: Map<SandboxItem, Long>): PersonalRequests? {
    val items = ITEM_ORDER.filter { it in requests && it !in COMMON_ITEMS && app.modeOf(it).isOn }
    val last = items.maxOfOrNull(requests::getValue) ?: return null
    return PersonalRequests(this, items, last)
}

private const val SECONDS_PER_HOUR = 3_600L
