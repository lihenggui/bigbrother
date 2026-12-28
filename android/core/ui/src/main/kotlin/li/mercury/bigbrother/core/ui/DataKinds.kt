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
fun AppSummary.personalDataObtained(): List<Int> = personalData(readFiles, obtained)

/** The names of the personal data an app asked for and was only kept from, being isolated. */
fun AppSummary.personalDataWithheld(): List<Int> = personalData(!readFiles && (filesWithheld > 0 || collectionsWithheld > 0), withheld)

/** Whether an app obtained what recognizes the device over time or profiles its owner. */
val AppSummary.obtainedTracking: Boolean
    get() = obtained.any { topicTier(it) == Tier.TRACKING }

/** Whether an app obtained what describes the device, or found out what is on it. */
val AppSummary.obtainedDeviceFacts: Boolean
    get() = filesFound > 0 || obtained.any { topicTier(it).let { tier -> tier == Tier.ENVIRONMENT || tier == Tier.DEVICE } }

private fun personalData(files: Boolean, topics: List<String>): List<Int> = buildList {
    if (files) add(DataCategory.FILES.title)
    topics.filter { topicTier(it) == Tier.PERSONAL }
        .sortedBy { topicCategory(it) }
        .mapNotNullTo(this) { topicTitle(it) }
}
