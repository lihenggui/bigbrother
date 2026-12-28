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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
 * One run of accesses: from when to when, what they did and how often.
 * Starts collapsed even when highlighted from the timeline so opening a
 * high-frequency record never floods the sheet with per-second rows; tapping
 * reveals compact timestamp chips.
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
    var expanded by rememberSaveable(run.start) { mutableStateOf(false) }
    val colors = if (highlighted) {
        ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    } else {
        ListItemDefaults.segmentedColors()
    }
    val supporting: @Composable () -> Unit = {
        Column {
            val summary = runSummary(run)
            if (run.denied) DeniedText(summary, wrap = true) else Text(summary)
            Reveal(expanded) { RunTimes(run, highlightedTime, Modifier.padding(top = 12.dp)) }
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

/** "Read 2×", "Read 2×, denied", "Read 3× (1× denied)", "Read 2×, withheld". */
@Composable
private fun countText(count: AccessCount): String {
    val label = kindLabel(count.kind)
    return when {
        count.withheld -> stringResource(R.string.access_withheld, label, count.allowed)
        count.allowed == 0 -> stringResource(R.string.access_blocked, label, count.denied)
        count.denied > 0 -> stringResource(R.string.access_partly_blocked, label, count.allowed + count.denied, count.denied)
        else -> stringResource(R.string.access_allowed, label, count.allowed)
    }
}

@Composable
private fun kindLabel(kind: AccessKind): String = when (kind) {
    is AccessKind.Performed -> actionLabel(kind.action, kind.viaProvider)

    is AccessKind.Clipboard -> stringResource(kind.use.label)

    is AccessKind.Permission -> {
        val source = stringResource(R.string.source_permissions)
        kind.use?.let { source + stringResource(R.string.time_separator) + stringResource(it.label) } ?: source
    }
}

/** What an access to the clipboard did, as a verb: "Read", "Watched", "Written". */
private val ClipboardUse.label: Int
    get() = when (this) {
        ClipboardUse.READ -> R.string.action_read
        ClipboardUse.LISTEN -> R.string.action_watch
        ClipboardUse.WRITE -> R.string.action_clipboard_write
    }

/**
 * Timestamps of an expanded run, most recent first. When every timestamp shares
 * the same single action and outcome, compact chips omit the repeated verb and
 * show only the time (plus `×N` when greater than 1). Starts with
 * [INITIAL_RUN_TIMES_SHOWN] entries and expands to [RUN_TIMES_SHOWN] on tap.
 */
@Composable
private fun RunTimes(run: AccessRun, highlightedTime: Long?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val targetIndex = remember(run, highlightedTime) {
        highlightedTime?.let { ts -> run.times.indexOfFirst { it.time == ts } } ?: -1
    }
    var showAll by rememberSaveable(run.start) { mutableStateOf(false) }
    val cappedMax = maxOf(RUN_TIMES_SHOWN, if (targetIndex >= 0) targetIndex + 1 else 0)
    val initialLimit = maxOf(INITIAL_RUN_TIMES_SHOWN, if (targetIndex in 0 until cappedMax) targetIndex + 1 else 0)
    val visibleLimit = if (showAll) cappedMax else minOf(initialLimit, run.times.size)
    val times = run.times.take(visibleLimit)
    val labels = remember(run, visibleLimit, context) {
        val zone = ZoneId.systemDefault()
        fun day(time: Long) = Instant.ofEpochSecond(time).atZone(zone).toLocalDate()
        val seconds = run.times.map { Math.floorDiv(it.time, SECONDS_PER_MINUTE) }.distinct().size < run.times.size
        times.map { timeOfDay(context, it.time, includeDate = day(it.time) != day(run.start), includeSeconds = seconds) }
    }
    val uniformOutcome = remember(run) { hasUniformKindAndOutcome(run) }
    val hiddenInCap = minOf(run.times.size, cappedMax) - times.size
    val beyondCap = (run.times.size - cappedMax).coerceAtLeast(0)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (uniformOutcome) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                times.forEachIndexed { index, time ->
                    val count = time.counts.sumOf { it.allowed + it.denied }
                    val chipText = if (count > 1) "${labels[index]} ×$count" else labels[index]
                    RunTimeChip(chipText, highlighted = time.time == highlightedTime)
                }
            }
        } else {
            val separator = stringResource(R.string.time_separator)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                times.forEachIndexed { index, time ->
                    val counts = time.counts.map { countText(it) }.joinToString(stringResource(R.string.access_separator))
                    RunTimeChip(labels[index] + separator + counts, highlighted = time.time == highlightedTime)
                }
            }
        }
        if (hiddenInCap > 0) {
            TextButton(
                onClick = { showAll = true },
                contentPadding = PaddingValues(0.dp),
            ) {
                Text(pluralStringResource(R.plurals.run_times_more, hiddenInCap + beyondCap, hiddenInCap + beyondCap))
            }
        } else if (beyondCap > 0) {
            Text(
                text = pluralStringResource(R.plurals.run_times_more, beyondCap, beyondCap),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun hasUniformKindAndOutcome(run: AccessRun): Boolean {
    if (run.counts.size != 1) return false
    val first = run.counts.single()
    val allAllowed = first.denied == 0
    val allDenied = first.allowed == 0
    if (!allAllowed && !allDenied) return false
    return run.times.all { time ->
        time.counts.size == 1 &&
            ((allAllowed && time.counts[0].denied == 0) || (allDenied && time.counts[0].allowed == 0))
    }
}

@Composable
private fun RunTimeChip(text: String, highlighted: Boolean) {
    val container = if (highlighted) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val content = if (highlighted) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Surface(
        color = container,
        contentColor = content,
        shape = RoundedCornerShape(8.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .then(if (highlighted) Modifier.semantics { selected = true } else Modifier),
        )
    }
}

/** Initial timestamps shown when a run is expanded; avoids overwhelming long runs. */
private const val INITIAL_RUN_TIMES_SHOWN = 12

/** Maximum timestamps expanded in one run. */
private const val RUN_TIMES_SHOWN = 60

private const val SECONDS_PER_MINUTE = 60L
