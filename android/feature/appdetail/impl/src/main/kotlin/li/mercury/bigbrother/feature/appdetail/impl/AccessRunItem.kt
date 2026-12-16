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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.ClipboardUse
import li.mercury.bigbrother.core.ui.ExpandChevron
import li.mercury.bigbrother.core.ui.Reveal
import li.mercury.bigbrother.core.ui.timeOfDay
import java.time.Instant
import java.time.ZoneId

/**
 * One run of accesses: from when to when, what they did and how often;
 * tapped, the time of each, which grow in below.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AccessRunItem(
    run: AccessRun,
    shapes: ListItemShapes,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    highlightedTime: Long? = null,
) {
    var expanded by rememberSaveable(highlighted, highlightedTime) { mutableStateOf(highlighted) }
    val colors = if (highlighted) {
        ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    } else {
        ListItemDefaults.segmentedColors()
    }
    val supporting: @Composable () -> Unit = {
        Column {
            val summary = runSummary(run)
            if (run.denied) DeniedText(summary, wrap = true) else Text(summary)
            Reveal(expanded) { RunTimes(run, highlightedTime, Modifier.padding(top = 8.dp)) }
        }
    }
    val headline: @Composable () -> Unit = { Text(periodSpan(run.start, run.end)) }
    if (run.times.size > 1) {
        val state = stringResource(if (expanded) R.string.expanded else R.string.collapsed)
        ListItem(
            onClick = { expanded = !expanded },
            modifier = modifier.semantics { stateDescription = state },
            shapes = shapes,
            colors = colors,
            supportingContent = supporting,
            trailingContent = { ExpandChevron(expanded) },
            content = headline,
        )
    } else {
        ListItem(
            modifier = modifier,
            shapes = shapes,
            colors = colors,
            supportingContent = supporting,
            content = headline,
        )
    }
}

/** "Executed 12× · About once a minute". */
@Composable
private fun runSummary(run: AccessRun): String {
    val counts = run.counts.map { countText(it) }.joinToString(stringResource(R.string.access_separator))
    val rate = run.rate?.let { rateText(it) } ?: return counts
    return counts + stringResource(R.string.time_separator) + rate
}

@Composable
private fun rateText(rate: AccessRate): String = when (rate) {
    is AccessRate.PerMinute -> if (rate.times == 1) {
        // Apart from the plural: in some languages its form for one also reads 21.
        stringResource(R.string.access_rate_once_a_minute)
    } else {
        pluralStringResource(R.plurals.access_rate_per_minute, rate.times, rate.times)
    }

    is AccessRate.EveryMinutes -> pluralStringResource(R.plurals.access_rate_every_minutes, rate.minutes, rate.minutes)
}

/** "Read 2×", "Read 2×, denied", "Read 3× (1× denied)". */
@Composable
private fun countText(count: AccessCount): String {
    val label = kindLabel(count.kind)
    return when {
        count.allowed == 0 -> stringResource(R.string.access_blocked, label, count.denied)
        count.denied > 0 -> stringResource(R.string.access_partly_blocked, label, count.allowed + count.denied, count.denied)
        else -> stringResource(R.string.access_allowed, label, count.allowed)
    }
}

@Composable
private fun kindLabel(kind: AccessKind): String = when (kind) {
    is AccessKind.Performed -> actionLabel(kind.action, kind.viaProvider)
    is AccessKind.Clipboard -> stringResource(kind.use.label)
    AccessKind.Used -> stringResource(R.string.action_used)
}

/** What an access to the clipboard did, as a verb: "Read", "Watched", "Written". */
private val ClipboardUse.label: Int
    get() = when (this) {
        ClipboardUse.READ -> R.string.action_read
        ClipboardUse.LISTEN -> R.string.action_watch
        ClipboardUse.WRITE -> R.string.action_clipboard_write
    }

/**
 * The time of each access of a run, most recent first, up to
 * [RUN_TIMES_SHOWN] and how many more. Seconds tell apart accesses within
 * one minute; a date, those on another day than the run's first. A run of
 * single accesses of one kind is a list of times, as the summary above says
 * what each did; otherwise each time says what it did.
 */
@Composable
private fun RunTimes(run: AccessRun, highlightedTime: Long?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val targetIndex = remember(run, highlightedTime) {
        highlightedTime?.let { ts -> run.times.indexOfFirst { it.time == ts } } ?: -1
    }
    val limit = if (targetIndex >= RUN_TIMES_SHOWN) targetIndex + 1 else RUN_TIMES_SHOWN
    val times = run.times.take(limit)
    val labels = remember(run, limit, context) {
        val zone = ZoneId.systemDefault()
        fun day(time: Long) = Instant.ofEpochSecond(time).atZone(zone).toLocalDate()
        val seconds = run.times.map { Math.floorDiv(it.time, SECONDS_PER_MINUTE) }.distinct().size < run.times.size
        times.map { timeOfDay(context, it.time, includeDate = day(it.time) != day(run.start), includeSeconds = seconds) }
    }
    val single = run.counts.size == 1 && run.times.all { time -> time.counts.all { it.allowed == 1 && it.denied == 0 } }
    val more = run.times.size - times.size
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (single) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                times.forEachIndexed { index, time ->
                    RunTimeText(labels[index], highlighted = time.time == highlightedTime)
                }
            }
        } else {
            val separator = stringResource(R.string.time_separator)
            times.forEachIndexed { index, time ->
                val counts = time.counts.map { countText(it) }.joinToString(stringResource(R.string.access_separator))
                RunTimeText(labels[index] + separator + counts, highlighted = time.time == highlightedTime)
            }
        }
        if (more > 0) {
            Text(pluralStringResource(R.plurals.run_times_more, more, more), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun RunTimeText(text: String, highlighted: Boolean) {
    if (highlighted) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            shape = MaterialTheme.shapes.small,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .padding(horizontal = 6.dp, vertical = 2.dp)
                    .semantics { selected = true },
            )
        }
    } else {
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Times listed in an open run; a run of thousands would take long to lay out and to read. */
private const val RUN_TIMES_SHOWN = 60

private const val SECONDS_PER_MINUTE = 60L
