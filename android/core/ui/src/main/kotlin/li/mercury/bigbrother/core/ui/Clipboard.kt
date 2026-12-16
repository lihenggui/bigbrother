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

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import li.mercury.bigbrother.core.model.ClipboardCounts

/**
 * Which way an app used the clipboard, reads and listening before writes,
 * and how many times if [style] says so: "Read 3 times · Listens for
 * changes · Written once", or "Read · Listens for changes · Written".
 * Reads and writes the system refused are counted with the rest and said
 * how many ("Read 3 times (1 denied)", "Read (some denied)"), or on their
 * own if it refused all.
 */
@Composable
fun clipboardSummary(counts: ClipboardCounts, style: SummaryCounts): String {
    val parts = when (style) {
        SummaryCounts.NONE -> listOfNotNull(
            wayWithDenied(counts.read, counts.readDenied, R.string.clipboard_way_read, R.string.clipboard_way_read_denied),
            if (counts.listened > 0) stringResource(R.string.clipboard_listens) else null,
            wayWithDenied(counts.written, counts.writeDenied, R.string.clipboard_way_written, R.string.clipboard_way_write_denied),
        )

        SummaryCounts.FULL -> listOfNotNull(
            pluralsWithDenied(counts.read, counts.readDenied, R.plurals.clipboard_read, R.plurals.clipboard_read_denied),
            if (counts.listened > 0) stringResource(R.string.clipboard_listens) else null,
            pluralsWithDenied(counts.written, counts.writeDenied, R.plurals.clipboard_written, R.plurals.clipboard_write_denied),
        )
    }
    return parts.joinToString(stringResource(R.string.dot_separator))
}

@Composable
private fun wayWithDenied(allowed: Long, denied: Long, @StringRes done: Int, @StringRes refused: Int): String? = when {
    allowed > 0L && denied > 0L -> stringResource(R.string.clipboard_way_some_denied, stringResource(done))
    allowed > 0L -> stringResource(done)
    denied > 0L -> stringResource(refused)
    else -> null
}

@Composable
private fun pluralsWithDenied(allowed: Long, denied: Long, @PluralsRes done: Int, @PluralsRes refused: Int): String? = when {
    allowed > 0L && denied > 0L -> {
        val total = if (Long.MAX_VALUE - allowed < denied) Long.MAX_VALUE else allowed + denied
        stringResource(R.string.clipboard_partly_denied, pluralStringResource(done, total.pluralSelector(), total), denied)
    }

    allowed > 0L -> pluralStringResource(done, allowed.pluralSelector(), allowed)

    denied > 0L -> pluralStringResource(refused, denied.pluralSelector(), denied)

    else -> null
}
