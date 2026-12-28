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

package li.mercury.bigbrother.feature.timeline.impl

import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.ClipboardUse
import li.mercury.bigbrother.core.model.TimelineEntry
import li.mercury.bigbrother.core.model.clipboardUse

/** What an app got from the accesses of an entry. */
enum class EntryOutcome {
    OBTAINED,

    /** The app is isolated from it and got nothing. */
    WITHHELD,

    /** The system refused it every time. */
    REFUSED,

    /** It gets an app no data: files only looked for, the clipboard only written. */
    NO_DATA,
}

internal data class OutcomeEntry(val entry: TimelineEntry, val outcome: EntryOutcome)

/**
 * The entries with their outcomes. The records of one topic in one hour can
 * be in several entries, such as a request and the permission record that
 * says it was refused, so they are judged together, by the rules the app
 * list goes by (`Kinds::finish` in `bbd/src/report/apps.rs`). Pages hold
 * whole hours, so that an older page never changes an outcome.
 */
internal fun List<TimelineEntry>.withOutcomes(): List<OutcomeEntry> {
    val byTopic = filter { it.topic != null && !it.onlyWritesClipboard }.groupBy { Triple(it.hourStart, it.app, it.topic) }
        .mapValues { (_, together) -> outcomeOfTopic(together) }
    return map { entry ->
        val outcome = when {
            entry.topic == null -> outcomeOfFiles(entry)
            entry.onlyWritesClipboard -> EntryOutcome.NO_DATA
            else -> byTopic.getValue(Triple(entry.hourStart, entry.app, entry.topic))
        }
        OutcomeEntry(entry, outcome)
    }
}

/** Of user files, the media library and other records without a topic. */
private fun outcomeOfFiles(entry: TimelineEntry): EntryOutcome = when {
    entry.category == Category.STORAGE && entry.filesRead == 0 -> EntryOutcome.NO_DATA
    entry.withheld -> EntryOutcome.WITHHELD
    entry.allowed > 0 -> EntryOutcome.OBTAINED
    else -> EntryOutcome.REFUSED
}

private fun outcomeOfTopic(entries: List<TimelineEntry>): EntryOutcome {
    val (withheld, others) = entries.partition { it.withheld }
    val got = others.filter { it.allowedToRead > 0 }
    val refused = others.any { it.deniedToRead > 0 }
    return when {
        // A request alone does not tell what was answered; a refusal of the same data does.
        got.any { !it.onlyAsked } || (got.isNotEmpty() && !refused) -> EntryOutcome.OBTAINED

        withheld.isNotEmpty() -> EntryOutcome.WITHHELD

        refused -> EntryOutcome.REFUSED

        else -> EntryOutcome.NO_DATA
    }
}

/** Whether the records only say that the app asked, not what it was given. */
private val TimelineEntry.onlyAsked: Boolean
    get() = Action.singleActionOrNull(modes).let { it == Action.CALL || it == Action.CONNECT }

private val TimelineEntry.onlyWritesClipboard: Boolean
    get() = subjects.isNotEmpty() && subjects.all { clipboardUse(it.path) == ClipboardUse.WRITE }

/** Times allowed and refused, without writes to the clipboard, which get the app nothing. */
private val TimelineEntry.allowedToRead: Long
    get() = if (subjects.isEmpty()) allowed.toLong() else subjects.sumOf { if (clipboardUse(it.path) == ClipboardUse.WRITE) 0L else it.allowed }

private val TimelineEntry.deniedToRead: Long
    get() = if (subjects.isEmpty()) denied.toLong() else subjects.sumOf { if (clipboardUse(it.path) == ClipboardUse.WRITE) 0L else it.denied }
