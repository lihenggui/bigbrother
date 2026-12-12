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

import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.ui.Tier
import li.mercury.bigbrother.core.ui.topicTier

/**
 * How many kinds of data an app obtained in each [Tier], and how many more
 * it went after without obtaining them, indexed by tier. Apps compare by
 * what they obtained, most sensitive tier first, so that one more kind of
 * personal data outweighs any number of device facts; what they went
 * after without success only breaks ties. How many times does not count:
 * it says how an app is written more than what it learns.
 */
internal class Sensitivity(private val obtained: IntArray, private val missed: IntArray) : Comparable<Sensitivity> {
    /** The most sensitive tier it obtained anything in, or null when it obtained nothing. */
    val highest: Tier? = Tier.entries.firstOrNull { obtained[it.ordinal] > 0 }

    /** More sensitive first. */
    override fun compareTo(other: Sensitivity): Int {
        for (tier in Tier.entries) {
            val compared = other.obtained[tier.ordinal].compareTo(obtained[tier.ordinal])
            if (compared != 0) return compared
        }
        for (tier in Tier.entries) {
            val compared = other.missed[tier.ordinal].compareTo(missed[tier.ordinal])
            if (compared != 0) return compared
        }
        return 0
    }
}

/**
 * User files count as kinds of their own: files read and the media library
 * as personal data, files looked for as a check of the device, since what
 * is left of those after the daemon's filtering mostly asks whether a tool
 * is installed.
 */
internal fun AppSummary.sensitivity(): Sensitivity {
    val obtained = IntArray(Tier.entries.size)
    val missed = IntArray(Tier.entries.size)
    val gotten = this.obtained.toSet()
    for (topic in topics) {
        val counts = if (topic in gotten) obtained else missed
        counts[topicTier(topic).ordinal]++
    }
    if (filesRead > 0) obtained[Tier.PERSONAL.ordinal]++
    // The daemon records each query of the media library and what it opened
    // through it as the system served them.
    if (count(Category.PROVIDER) > 0) obtained[Tier.PERSONAL.ordinal]++
    when {
        filesFound > 0 -> obtained[Tier.ENVIRONMENT.ordinal]++
        count(Category.STORAGE) > filesRead -> missed[Tier.ENVIRONMENT.ordinal]++
    }
    return Sensitivity(obtained, missed)
}
