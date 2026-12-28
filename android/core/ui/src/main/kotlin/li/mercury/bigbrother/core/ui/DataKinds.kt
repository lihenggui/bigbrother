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

package li.mercury.bigbrother.core.ui

import li.mercury.bigbrother.core.model.AppSummary

/** The names of the personal data an app obtained: files first, then in the order of [DataCategory]. */
fun AppSummary.personalDataObtained(): List<Int> = personalKindsObtained().map { it.title }

/** The personal data an app obtained, in the order of [personalDataObtained]. */
fun AppSummary.personalKindsObtained(): List<DataKind> = personalKinds(KindOutcome.OBTAINED, obtained)

/** The names of the personal data an app asked for and was only kept from, being isolated. */
fun AppSummary.personalDataWithheld(): List<Int> = personalKinds(KindOutcome.WITHHELD, withheld).map { it.title }

/** Whether these are the records of a process that no app is known for, and that obtained no personal data. Lists keep them apart from apps. */
val AppSummary.isUnknownProcess: Boolean
    get() = isUnattributedIsolated && personalDataObtained().isEmpty()

/** Whether an app obtained what recognizes the device over time or profiles its owner. */
val AppSummary.obtainedTracking: Boolean
    get() = outcomeOf(DataKind.Tracking) == KindOutcome.OBTAINED

/** Whether an app obtained what describes the device, or found out what is on it. */
val AppSummary.obtainedDeviceFacts: Boolean
    get() = outcomeOf(DataKind.DeviceFacts) == KindOutcome.OBTAINED

/** Files first, then by category; topics of one category in a fixed order, so that every list agrees. */
val PERSONAL_KIND_ORDER: Comparator<DataKind> = compareBy({ it.category }, { it.id })

private fun AppSummary.personalKinds(outcome: KindOutcome, topics: List<String>): List<DataKind> = buildList {
    if (outcomeOf(DataKind.Files) == outcome) add(DataKind.Files)
    topics.filter { topicTier(it) == Tier.PERSONAL }.mapTo(this) { DataKind.Topic(it) }
}.sortedWith(PERSONAL_KIND_ORDER)
