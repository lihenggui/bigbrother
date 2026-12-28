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

import android.content.Context
import android.icu.text.DateFormat
import android.icu.text.DateIntervalFormat
import android.icu.util.DateInterval
import android.icu.util.TimeZone
import android.text.format.DateUtils
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.platform.LocalContext
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale
import android.text.format.DateFormat as AndroidDateFormat

/** Wall clock for timestamps shown as elapsed time. */
val LocalWallClock = compositionLocalOf { Clock.systemUTC() }

/**
 * "5 minutes ago", localized by the platform. [epochSeconds] is a Unix
 * timestamp. Anything under a minute old reads "Moments ago" rather than the
 * platform's "0 minutes ago".
 */
fun relativeTime(epochSeconds: Long, nowMillis: Long): String {
    val then = epochSeconds * 1000
    val resolution = if (nowMillis - then < DateUtils.MINUTE_IN_MILLIS) {
        // At second resolution the platform says "Moments ago" for recent times.
        DateUtils.SECOND_IN_MILLIS
    } else {
        DateUtils.MINUTE_IN_MILLIS
    }
    return DateUtils.getRelativeTimeSpanString(then, nowMillis, resolution).toString()
}

/**
 * A local clock time with the app's locale and the user's clock preference.
 * [hourOnlyIn12HourCycle] shortens whole-hour labels while keeping the day period.
 */
fun formatClockTime(
    context: Context,
    time: Instant,
    includeSeconds: Boolean = false,
    zone: ZoneId = ZoneId.systemDefault(),
    hourOnlyIn12HourCycle: Boolean = false,
): String = formatDateAndClock(
    time,
    context.resources.configuration.locales[0],
    zone,
    AndroidDateFormat.is24HourFormat(context),
    includeSeconds,
    hourOnlyIn12HourCycle = hourOnlyIn12HourCycle,
)

/** [formatClockTime] from [first] to [last], as "2:05 – 2:41 PM", or of one time when both are in the same minute. */
fun formatClockSpan(context: Context, first: Instant, last: Instant, zone: ZoneId = ZoneId.systemDefault()): String {
    if (first.epochSecond.floorDiv(SECONDS_PER_MINUTE) == last.epochSecond.floorDiv(SECONDS_PER_MINUTE)) return formatClockTime(context, last, zone = zone)
    val skeleton = if (AndroidDateFormat.is24HourFormat(context)) "Hm" else "hm"
    val formatter = intervalFormatters.get(FormatKey(skeleton, context.resources.configuration.locales[0], zone))
    return synchronized(formatter) { formatter.format(DateInterval(first.toEpochMilli(), last.toEpochMilli())) }
}

private fun formatDateAndClock(
    time: Instant,
    locale: Locale,
    zone: ZoneId,
    is24Hour: Boolean,
    includeSeconds: Boolean,
    dateSkeleton: String = "",
    hourOnlyIn12HourCycle: Boolean = false,
): String {
    val hours = if (is24Hour) "H" else "h"
    val minutesAndSeconds = when {
        includeSeconds -> "ms"
        hourOnlyIn12HourCycle && !is24Hour -> ""
        else -> "m"
    }
    val clockSkeleton = hours + minutesAndSeconds
    return format(time, dateSkeleton + clockSkeleton, locale, zone)
}

private data class FormatKey(val skeleton: String, val locale: Locale, val zone: ZoneId)

/** Making an ICU formatter loads locale data, which is too slow for every row of a list. */
private val formatters = object : LruCache<FormatKey, DateFormat>(16) {
    override fun create(key: FormatKey): DateFormat = DateFormat.getInstanceForSkeleton(key.skeleton, key.locale).apply {
        timeZone = icuTimeZone(key.zone)
    }
}

private val intervalFormatters = object : LruCache<FormatKey, DateIntervalFormat>(4) {
    override fun create(key: FormatKey): DateIntervalFormat = DateIntervalFormat.getInstance(key.skeleton, key.locale).apply {
        timeZone = icuTimeZone(key.zone)
    }
}

/** Java supplies the GMT prefix that ICU requires for a fixed offset. */
private fun icuTimeZone(zone: ZoneId): TimeZone = TimeZone.getTimeZone(java.util.TimeZone.getTimeZone(zone).id)

private const val SECONDS_PER_MINUTE = 60L

private fun format(time: Instant, skeleton: String, locale: Locale, zone: ZoneId): String {
    val formatter = formatters.get(FormatKey(skeleton, locale, zone))
    // ICU formatters are not thread-safe.
    return synchronized(formatter) { formatter.format(Date.from(time)) }
}

/** A storage volume's root: `/storage/emulated/<user>` or `/storage/<volume id>`. */
val VOLUME_ROOT = Regex("^/storage/(?:emulated/\\d+|[^/]+)")

/**
 * When something happened, for the end of a list row: the time of day for
 * today, otherwise the date, in the device's locale and time zone. The year
 * is shown only when it is not the current one.
 */
fun shortTime(context: Context, epochSeconds: Long): String {
    val millis = epochSeconds * 1000
    return if (DateUtils.isToday(millis)) timeOfDay(context, epochSeconds) else DateUtils.formatDateTime(context, millis, ABBREVIATED_DATE)
}

/** [shortTime] in composition. */
@Composable
fun shortTime(epochSeconds: Long): String = shortTime(LocalContext.current, epochSeconds)

/** Time of day, optionally with an abbreviated date or seconds, in the device's locale and time zone. */
fun timeOfDay(context: Context, epochSeconds: Long, includeDate: Boolean = false, includeSeconds: Boolean = false): String {
    val time = Instant.ofEpochSecond(epochSeconds)
    val zone = ZoneId.systemDefault()
    if (!includeDate) return formatClockTime(context, time, includeSeconds, zone)
    val dateSkeleton = if (time.atZone(zone).year == LocalDate.now(zone).year) "MMMd" else "yMMMd"
    return formatDateAndClock(
        time,
        context.resources.configuration.locales[0],
        zone,
        AndroidDateFormat.is24HourFormat(context),
        includeSeconds,
        dateSkeleton = dateSkeleton,
    )
}

/** Time of day, with the date added for days other than today. */
@Composable
fun timeWithDateIfNotToday(epochSeconds: Long): String = timeOfDay(
    LocalContext.current,
    epochSeconds,
    includeDate = !DateUtils.isToday(epochSeconds * 1000),
)

/** A date with its weekday, abbreviated in the device's locale. */
@Composable
fun dateWithWeekday(epochSeconds: Long): String = DateUtils.formatDateTime(
    LocalContext.current,
    epochSeconds * 1000,
    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_ALL,
)

/** A date with its weekday, formatted in explicit [zone] so it always matches [zone]-based grouping. */
fun formatDateWithWeekday(context: Context, time: Instant, zone: ZoneId): String = formatDateSkeleton(
    context,
    time,
    zone,
    skeleton = "EEEMMMd",
)

/** A short date formatted in explicit [zone]: numeric (`11/9`) when [numeric] is true, abbreviated month (`Nov 9`) otherwise. */
fun formatShortDate(context: Context, time: Instant, zone: ZoneId, numeric: Boolean = false): String = formatDateSkeleton(
    context,
    time,
    zone,
    skeleton = if (numeric) "Md" else "MMMd",
)

/** Date and clock time formatted in explicit [zone], including the year when it differs from [referenceYear]. */
fun formatDateAndClockTime(
    context: Context,
    time: Instant,
    zone: ZoneId,
    referenceYear: Int,
    includeSeconds: Boolean = false,
): String {
    val dateSkeleton = if (time.atZone(zone).year == referenceYear) "MMMd" else "yMMMd"
    return formatDateAndClock(
        time,
        context.resources.configuration.locales[0],
        zone,
        AndroidDateFormat.is24HourFormat(context),
        includeSeconds,
        dateSkeleton = dateSkeleton,
    )
}

/** Short UTC offset label (`UTC`, `UTC-7`, `UTC+5:30`) used to disambiguate DST fall-back times. */
fun formatShortZoneOffset(offset: ZoneOffset): String {
    val totalSeconds = offset.totalSeconds
    if (totalSeconds == 0) return "UTC"
    val sign = if (totalSeconds >= 0) "+" else "-"
    val abs = kotlin.math.abs(totalSeconds)
    val hours = abs / 3_600
    val minutes = (abs % 3_600) / 60
    return if (minutes == 0) "UTC$sign$hours" else "UTC$sign$hours:${minutes.toString().padStart(2, '0')}"
}

/** Preserves modulo-100 plural rules for values above [Int.MAX_VALUE]. */
fun Long.pluralSelector(): Int = if (this <= Int.MAX_VALUE) coerceAtLeast(0L).toInt() else (1_000_000L + this % 1_000_000L).toInt()

private fun formatDateSkeleton(context: Context, time: Instant, zone: ZoneId, skeleton: String): String = format(time, skeleton, context.resources.configuration.locales[0], zone)

private const val ABBREVIATED_DATE = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH
