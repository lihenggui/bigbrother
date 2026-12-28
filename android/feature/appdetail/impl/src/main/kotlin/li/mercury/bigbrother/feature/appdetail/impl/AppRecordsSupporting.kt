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

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import li.mercury.bigbrother.core.ui.SummaryCounts
import li.mercury.bigbrother.core.ui.clipboardSummary
import li.mercury.bigbrother.core.ui.isolateLtr
import li.mercury.bigbrother.core.ui.namedList
import li.mercury.bigbrother.core.ui.pluralSelector
import li.mercury.bigbrother.core.ui.topicRecordsSummary
import li.mercury.bigbrother.core.ui.R as UiR

/** A supporting line, and whether it tells of a refusal alone. */
private class Told(val text: String, val refused: Boolean = false)

@Composable
internal fun RowSupporting(row: TimelineRow) {
    val told = row.files?.let { filesTold(it, row.tally) } ?: kindTold(row)
    if (told.refused) DeniedText(told.text, wrap = true) else Text(told.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun kindTold(row: TimelineRow): Told {
    val tally = row.tally
    val topic = (row.kind as? TimelineKind.Topic)?.topic
    val clipboard = row.clipboard
    val saysMore = when {
        clipboard != null -> clipboardSummary(clipboard, SummaryCounts.FULL).ifEmpty { null }
        tally.obtained > 0L -> topicRecordsSummary(topic, row.records, SummaryCounts.FULL)
        else -> null
    }
    if (saysMore != null) {
        // The clipboard's words tell of refused reads and writes themselves.
        val refused = if (clipboard != null) clipboard.listenDenied else tally.refused
        return Told(
            tallyText(saysMore, refused, tally.withheld),
            refused = clipboard != null && clipboard.read == 0L && clipboard.listened == 0L && clipboard.written == 0L && tally.withheld == 0L,
        )
    }
    return when {
        tally.obtained > 0L -> Told(tallyText(times(tally.obtained), tally.refused, tally.withheld) + names(row))
        tally.withheld > 0L -> Told(withheldText(times(tally.withheld), tally.refused))
        row.onlyCommands -> Told(stringResource(R.string.outcome_not_run), refused = true)
        else -> Told(pluralStringResource(R.plurals.total_blocked, tally.refused.pluralSelector(), tally.refused), refused = true)
    }
}

/** The apps or collections a row is about, which its title does not say. */
@Composable
private fun names(row: TimelineRow): String {
    val names = remember(row) { row.namedApps() }.map(::isolateLtr).ifEmpty {
        remember(row) { row.collectionLabels() }.map { stringResource(it) }
    }
    return namedList(names)?.let { stringResource(UiR.string.dot_separator) + it }.orEmpty()
}

/**
 * "3 files · DCIM", or the folders alone when it is not known how many files
 * there were; files only looked for are said to be so.
 */
@Composable
private fun filesTold(files: TimelineFiles, tally: AccessTally): Told {
    val separator = stringResource(UiR.string.dot_separator)
    val folders = namedList(files.folders.map(::isolateLtr), total = files.folderCount)
    val inFolders = folders?.let { separator + it }.orEmpty()

    @Composable
    fun told(total: FileTotal): String = if (total.exact || folders == null) fileCount(total.count) else folders

    @Composable
    fun inFoldersOf(total: FileTotal): String = if (total.exact) inFolders else ""
    val looked = if (files.lookedForTotal.exact) {
        pluralStringResource(R.plurals.timeline_paths_looked, files.lookedForTotal.count.pluralSelector(), files.lookedForTotal.count)
    } else {
        stringResource(R.string.timeline_files_looked_section)
    }
    return when {
        files.openedTotal.any -> Told(tallyText(told(files.openedTotal), tally.refused, files.withheldTotal.count) + inFoldersOf(files.openedTotal))
        files.withheldTotal.any -> Told(withheldText(told(files.withheldTotal), tally.refused) + inFoldersOf(files.withheldTotal))
        tally.obtained == 0L && tally.withheld == 0L -> Told(stringResource(R.string.outcome_denied) + separator + looked + inFolders, refused = true)
        else -> Told(tallyText(looked, tally.refused, 0L) + inFolders)
    }
}

@Composable
internal fun fileCount(count: Long): String = pluralStringResource(UiR.plurals.summary_storage, count.pluralSelector(), count)

@Composable
internal fun times(count: Long): String = pluralStringResource(R.plurals.times, count.pluralSelector(), count)

@Composable
internal fun itemCount(count: Int): String = pluralStringResource(R.plurals.item_count, count, count)

/** "Withheld · 3 times, 1 more denied". */
@Composable
internal fun withheldText(what: String, refused: Long): String = tallyText(stringResource(R.string.withheld) + stringResource(UiR.string.dot_separator) + what, refused, 0L)

/** What an app obtained, then how often it was [refused] the same and how often it was [withheld]. */
@Composable
internal fun tallyText(obtained: String, refused: Long, withheld: Long): String {
    val withRefused = if (refused > 0L) pluralStringResource(R.plurals.more_denied, refused.pluralSelector(), obtained, refused) else obtained
    return if (withheld > 0L) pluralStringResource(R.plurals.more_withheld, withheld.pluralSelector(), withRefused, withheld) else withRefused
}
