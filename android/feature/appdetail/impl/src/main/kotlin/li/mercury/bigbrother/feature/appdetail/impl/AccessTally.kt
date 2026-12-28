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

import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.ClipboardCounts
import li.mercury.bigbrother.core.model.ClipboardUse
import li.mercury.bigbrother.core.model.clipboardUse

/**
 * How often an app obtained one kind of data, was refused it, and got nothing
 * for being isolated from it. Where all it got while isolated was refusals,
 * these are what was withheld.
 */
internal data class AccessTally(val obtained: Long = 0, val refused: Long = 0, val withheld: Long = 0)

/**
 * Whether what a call or a connection was answered is not seen: the daemon
 * records that the app asked, and only the system's permission records tell
 * whether it was refused.
 */
internal val Category.answerUnseen: Boolean
    get() = this == Category.SERVICE || this == Category.NETWORK

/**
 * Counts the accesses to one kind of data, whoever recorded them. What the
 * daemon saw an app do is often in the system's permission records too, so
 * those are counted only for what the daemon has no record of. Once a refusal
 * is on record, a call whose answer is unseen does not count as answered,
 * which is also how the daemon tells what an app obtained.
 */
internal class AccessCounter {
    private var asked = 0L
    private var confirmed = 0L
    private var refused = 0L
    private var reported = 0L
    private var reportedRefused = 0L
    private var refusedWhileWithheld = 0L
    private var withheld = 0L
    private var reportedWithheld = 0L

    fun add(category: Category, allowed: Long, denied: Long, isWithheld: Boolean) {
        val permission = category == Category.PERMISSION
        when {
            // While isolated, the system's record of a call is mostly that it refused it.
            isWithheld && permission -> reportedWithheld += allowed + denied

            isWithheld -> {
                withheld += allowed
                refusedWhileWithheld += denied
            }

            permission -> {
                reported += allowed
                reportedRefused += denied
            }

            else -> {
                if (category.answerUnseen) asked += allowed else confirmed += allowed
                refused += denied
            }
        }
    }

    fun tally(): AccessTally {
        val refusals = refused.orElse(reportedRefused)
        val seen = if (refusals > 0L) confirmed else confirmed + asked
        return AccessTally(
            obtained = seen.orElse(reported),
            refused = if (withheld > 0L) refusals + refusedWhileWithheld else refusals,
            withheld = withheld.orElse(refusedWhileWithheld).orElse(reportedWithheld),
        )
    }

    private fun Long.orElse(other: Long): Long = if (this > 0L) this else other
}

/** [AccessCounter] for each way the clipboard is used, leaving out what was withheld. */
internal class ClipboardCounter {
    private val uses = HashMap<ClipboardUse, AccessCounter>()

    fun add(category: Category, subject: String, allowed: Long, denied: Long) {
        val use = clipboardUse(subject) ?: return
        uses.getOrPut(use, ::AccessCounter).add(category, allowed, denied, isWithheld = false)
    }

    /** Null when no record says which way the clipboard was used. */
    fun counts(): ClipboardCounts? {
        if (uses.isEmpty()) return null
        fun of(use: ClipboardUse) = uses[use]?.tally() ?: AccessTally()
        val read = of(ClipboardUse.READ)
        val listened = of(ClipboardUse.LISTEN)
        val written = of(ClipboardUse.WRITE)
        return ClipboardCounts(
            read = read.obtained,
            readDenied = read.refused,
            listened = listened.obtained,
            listenDenied = listened.refused,
            written = written.obtained,
            writeDenied = written.refused,
        )
    }
}
