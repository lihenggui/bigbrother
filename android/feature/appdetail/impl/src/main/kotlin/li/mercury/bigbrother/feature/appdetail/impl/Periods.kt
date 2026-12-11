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

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.TimeSpan
import li.mercury.bigbrother.core.ui.ExpandChevron
import li.mercury.bigbrother.core.ui.Reveal
import li.mercury.bigbrother.core.ui.animatedSegmentedShapes
import li.mercury.bigbrother.core.ui.timeOfDay
import li.mercury.bigbrother.core.ui.timeWithDateIfNotToday
import java.time.Instant
import java.time.ZoneId
import li.mercury.bigbrother.core.ui.R as UiR

/** How long a period lasted, in seconds, as [shownDuration] counts it; one still going, up to [now]. */
internal fun TimeSpan.seconds(now: Long): Long = shownDuration(start, end ?: now)

/**
 * How much time [periods] covered, in seconds, each stretch counted as
 * [shownDuration] counts it; periods still going count up to [now].
 * Overlapping periods, such as virtual displays that exist side by side,
 * count once; periods that only touch stay apart.
 */
internal fun totalSeconds(periods: List<TimeSpan>, now: Long): Long {
    var total = 0L
    var from = 0L
    var to: Long? = null
    for (period in periods.sortedBy { it.start }) {
        val end = maxOf(period.start, period.end ?: now)
        val current = to
        if (current != null && period.start < current) {
            to = maxOf(current, end)
        } else {
            if (current != null) total += shownDuration(from, current)
            from = period.start
            to = end
        }
    }
    return to?.let { total + shownDuration(from, it) } ?: total
}

/**
 * How long from [start] to [end] reads, in seconds: under a minute, as it
 * was; from a minute on, the minutes between the times as they are shown,
 * to the minute, so that "2:02 PM – 2:17 PM" lasts 15 minutes.
 */
internal fun shownDuration(start: Long, end: Long): Long {
    val seconds = (end - start).coerceAtLeast(0)
    if (seconds < SECONDS_PER_MINUTE) return seconds
    return (Math.floorDiv(end, SECONDS_PER_MINUTE) - Math.floorDiv(start, SECONDS_PER_MINUTE)) * SECONDS_PER_MINUTE
}

/** A length of time in the units it reads best in: seconds, minutes, hours and minutes, or days and hours. */
internal data class DurationParts(val days: Long = 0, val hours: Long = 0, val minutes: Long = 0, val seconds: Long = 0)

/** [totalSeconds] split for reading; past a minute to the minute, past a day rounded to the hour. */
internal fun durationParts(totalSeconds: Long): DurationParts {
    val seconds = totalSeconds.coerceAtLeast(0)
    if (seconds < SECONDS_PER_MINUTE) return DurationParts(seconds = seconds)
    val minutes = seconds / SECONDS_PER_MINUTE
    if (minutes < MINUTES_PER_HOUR) return DurationParts(minutes = minutes)
    if (minutes < MINUTES_PER_DAY) return DurationParts(hours = minutes / MINUTES_PER_HOUR, minutes = minutes % MINUTES_PER_HOUR)
    val hours = (minutes + MINUTES_PER_HOUR / 2) / MINUTES_PER_HOUR
    return DurationParts(days = hours / HOURS_PER_DAY, hours = hours % HOURS_PER_DAY)
}

private const val SECONDS_PER_MINUTE = 60L
private const val MINUTES_PER_HOUR = 60L
private const val HOURS_PER_DAY = 24L
private const val MINUTES_PER_DAY = MINUTES_PER_HOUR * HOURS_PER_DAY

/** Periods listed per group before the rest are asked for. */
private const val PERIODS_SHOWN = 10

/** "15 min", "1 h 12 min", "45 s". */
@Composable
internal fun durationText(totalSeconds: Long): String {
    val parts = durationParts(totalSeconds)
    return when {
        parts.days > 0 && parts.hours > 0 -> stringResource(R.string.duration_days_hours, parts.days, parts.hours)
        parts.days > 0 -> stringResource(R.string.duration_days, parts.days)
        parts.hours > 0 && parts.minutes > 0 -> stringResource(R.string.duration_hours_minutes, parts.hours, parts.minutes)
        parts.hours > 0 -> stringResource(R.string.duration_hours, parts.hours)
        parts.minutes > 0 -> stringResource(R.string.duration_minutes, parts.minutes)
        else -> stringResource(R.string.duration_seconds, parts.seconds)
    }
}

/**
 * Something and when it went on: its [title], how many times and how long
 * in all; tapped, each of its [periods], most recent first, which grow in
 * below it.
 *
 * [stateKey] tells the group apart from others on the screen, so that each
 * keeps whether it is open. A period still going reads as [ongoing]; the
 * line under each period adds its [details], and [trailing] may mark it.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun <T : TimeSpan> PeriodGroup(
    title: String,
    periods: List<T>,
    now: Long,
    initiallyExpanded: Boolean,
    stateKey: String,
    ongoing: String,
    modifier: Modifier = Modifier,
    details: @Composable (T) -> List<String> = { emptyList() },
    trailing: (T) -> (@Composable () -> Unit)? = { null },
) {
    var expanded by rememberSaveable(stateKey) { mutableStateOf(initiallyExpanded) }
    var showAll by rememberSaveable(stateKey) { mutableStateOf(false) }
    // Kept while collapsed, so that the periods shrink away rather than vanish first.
    val shown = if (showAll) periods else periods.take(PERIODS_SHOWN)
    val separator = stringResource(R.string.time_separator)
    val state = stringResource(if (expanded) R.string.expanded else R.string.collapsed)
    Column(modifier = modifier) {
        ListItem(
            onClick = { expanded = !expanded },
            modifier = Modifier.semantics { stateDescription = state },
            shapes = animatedSegmentedShapes(0, if (expanded) 1 + shown.size else 1),
            colors = ListItemDefaults.segmentedColors(),
            supportingContent = {
                val times = pluralStringResource(UiR.plurals.sensor_times, periods.size, periods.size)
                Text(times + separator + stringResource(R.string.period_total, durationText(totalSeconds(periods, now))))
            },
            trailingContent = { ExpandChevron(expanded) },
        ) {
            Text(title)
        }
        Reveal(expanded) {
            // Showing all grows the periods rather than pushing what follows down at once.
            Column(
                modifier = Modifier.animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                // The gap below the header goes with the periods, so that there is none without them.
                Spacer(Modifier)
                shown.forEachIndexed { index, period ->
                    val line = listOf(if (period.end == null) ongoing else durationText(period.seconds(now))) + details(period)
                    SpanItem(period, line.joinToString(separator), trailing(period), index + 1, 1 + shown.size)
                }
                Reveal(shown.size < periods.size) {
                    TextButton(onClick = { showAll = true }, contentPadding = PaddingValues(horizontal = 16.dp)) {
                        Text(stringResource(R.string.show_all_details, periods.size))
                    }
                }
            }
        }
    }
}

/** One period: from when to when, and [details] below. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SpanItem(period: TimeSpan, details: String, trailing: (@Composable () -> Unit)?, index: Int, count: Int) {
    ListItem(
        shapes = animatedSegmentedShapes(index, count),
        colors = ListItemDefaults.segmentedColors(),
        trailingContent = trailing,
        supportingContent = { Text(details) },
    ) {
        Text(periodSpan(period.start, period.end))
    }
}

/**
 * When a period was: "2:02 PM – 2:17 PM", just "2:02 PM" when it began and
 * ended within that minute (its duration says how long), or "Since 2:02 PM"
 * while it goes on. A day other than today is given with its date, as is an
 * end on another day than the start.
 */
@Composable
internal fun periodSpan(start: Long, end: Long?): String {
    val context = LocalContext.current
    val zone = ZoneId.systemDefault()
    fun day(time: Long) = Instant.ofEpochSecond(time).atZone(zone).toLocalDate()
    val from = timeWithDateIfNotToday(start)
    if (end == null) return stringResource(R.string.period_since, from)
    if (sameMinute(start, end)) return from
    val to = timeOfDay(context, end, includeDate = day(end) != day(start))
    return stringResource(R.string.session_span, from, to)
}

/**
 * Whether [start] and [end] fall in one minute, which reads as one time.
 * Compared as instants: when clocks fall back, times an hour apart read
 * the same.
 */
internal fun sameMinute(start: Long, end: Long): Boolean = Math.floorDiv(start, SECONDS_PER_MINUTE) == Math.floorDiv(end, SECONDS_PER_MINUTE)

/** A line under periods that says how to read them. */
@Composable
internal fun PeriodsNote(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}
