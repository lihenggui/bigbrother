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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import li.mercury.bigbrother.core.model.Occasions
import li.mercury.bigbrother.core.model.TimeRange

/**
 * How often something happened in the range a page shows: on how many of
 * its days, or for the last 24 hours in how many of its hours. Says more
 * than the number of calls, which depends on how an app is written.
 */
internal sealed interface Frequency {
    /** On each of the last 7 days. */
    data object EveryDay : Frequency

    /** On [days] of the last 7 days, fewer than all. */
    data class DaysOfWeek(val days: Int) : Frequency

    /** In each of the last 24 hours. */
    data object EveryHour : Frequency

    /** In [hours] of the last 24 hours, fewer than all. */
    data class HoursOfDay(val hours: Int) : Frequency

    /** On [days] days, in a range without a limit. */
    data class Days(val days: Int) : Frequency
}

private const val DAYS_IN_WEEK = 7
private const val HOURS_IN_DAY = 24

/**
 * How often [occasions] fall in [range]; null when that says nothing: within
 * one hour, or for records of a module too old to tell when they happened.
 * Occasions are counted back from the current hour, so a range that starts
 * within an hour touches one more: its first hour, or the 24 hours that
 * hour ends, count with the rest, and doing something in all but one of
 * them is doing it every hour or every day.
 */
internal fun frequency(occasions: Occasions, range: TimeRange): Frequency? = when (range) {
    TimeRange.HOUR -> null

    TimeRange.DAY -> when (val hours = occasions.hoursIn(HOURS_IN_DAY + 1)) {
        0 -> null
        in HOURS_IN_DAY..HOURS_IN_DAY + 1 -> Frequency.EveryHour
        else -> Frequency.HoursOfDay(hours)
    }

    TimeRange.WEEK -> when (val days = occasions.daysIn(DAYS_IN_WEEK + 1)) {
        0 -> null
        in DAYS_IN_WEEK..DAYS_IN_WEEK + 1 -> Frequency.EveryDay
        else -> Frequency.DaysOfWeek(days)
    }

    TimeRange.ALL -> occasions.daysIn(Long.SIZE_BITS).takeIf { it > 0 }?.let(Frequency::Days)
}

/**
 * [what] was done, followed by how often in [range]: "Read · on 4 of 7
 * days". [what] alone when how often is not known.
 */
@Composable
internal fun withFrequency(what: String, occasions: Occasions, range: TimeRange): String {
    val often = howOften(occasions, range) ?: return what
    return what + stringResource(R.string.time_separator) + often
}

/** How often in [range], on its own: "On 4 of 7 days"; null when that is not known. */
@Composable
internal fun frequencyAlone(occasions: Occasions, range: TimeRange): String? {
    val locale = LocalLocale.current.platformLocale
    // Elsewhere it follows other words, so it is translated without a capital.
    return howOften(occasions, range)?.replaceFirstChar { it.titlecase(locale) }
}

@Composable
private fun howOften(occasions: Occasions, range: TimeRange): String? = when (val frequency = remember(occasions, range) { frequency(occasions, range) }) {
    null -> null
    Frequency.EveryDay -> stringResource(R.string.frequency_every_day)
    is Frequency.DaysOfWeek -> pluralStringResource(R.plurals.frequency_days_of_week, frequency.days, frequency.days)
    Frequency.EveryHour -> stringResource(R.string.frequency_every_hour)
    is Frequency.HoursOfDay -> pluralStringResource(R.plurals.frequency_hours_of_day, frequency.hours, frequency.hours)
    is Frequency.Days -> pluralStringResource(R.plurals.frequency_days, frequency.days, frequency.days)
}
