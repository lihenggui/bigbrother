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

import li.mercury.bigbrother.core.model.Access
import li.mercury.bigbrother.core.model.AccessPeriod
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.ClipboardUse
import li.mercury.bigbrother.core.model.clipboardUse
import kotlin.math.roundToInt

/** Run and observation second matching a navigated timeline timestamp interval. */
internal data class HighlightedObservation(val runIndex: Int, val time: Long)

/** Locates the run and latest access second strictly inside `[targetStart, targetEnd]`. */
internal fun findHighlightedObservation(
    runs: List<AccessRun>,
    targetStart: Long,
    targetEnd: Long = targetStart,
): HighlightedObservation? {
    val start = minOf(targetStart, targetEnd)
    val end = maxOf(targetStart, targetEnd)
    for ((runIndex, run) in runs.withIndex()) {
        if (run.end < start || run.start > end) continue
        val matched = run.times.firstOrNull { it.time in start..end }?.time
        if (matched != null) return HighlightedObservation(runIndex, matched)
    }
    return null
}

/** What an access did, as its line names it. */
sealed interface AccessKind {
    data class Performed(val action: Action, val viaProvider: Boolean) : AccessKind

    data class Clipboard(val use: ClipboardUse) : AccessKind

    /**
     * From the system's permission records, which say that a permission was
     * used, not how. Those of the clipboard say which way it was used.
     */
    data class Permission(val use: ClipboardUse? = null) : AccessKind
}

/**
 * How many accesses of one kind there were, how many of them were refused,
 * and whether the app was isolated from what the others asked for.
 */
data class AccessCount(val kind: AccessKind, val allowed: Int, val denied: Int, val withheld: Boolean = false)

/** The accesses of one second. */
data class AccessTime(val time: Long, val counts: List<AccessCount>)

/** How often a run's accesses came, rounded to what reads well. */
sealed interface AccessRate {
    data class PerMinute(val times: Int) : AccessRate

    data class EveryMinutes(val minutes: Int) : AccessRate
}

/**
 * Accesses no more than [RUN_GAP_SECONDS] apart: its [times], most recent
 * first, and what they did in all.
 */
data class AccessRun(val times: List<AccessTime>, val counts: List<AccessCount>, val rate: AccessRate?) {
    val start: Long get() = times.last().time
    val end: Long get() = times.first().time
    val denied: Boolean get() = counts.all { it.allowed == 0 }
}

/** The longest gap between accesses of one run. */
internal const val RUN_GAP_SECONDS = 5 * 60L

/** Distinct times a run needs before its rate says anything. */
private const val RATE_MIN_TIMES = 3

/**
 * [periods] in runs of accesses no more than [RUN_GAP_SECONDS] apart, most
 * recent first. History is stored per second: an app polling every minute
 * reads as one run rather than a row a minute.
 */
internal fun accessRuns(periods: List<AccessPeriod>): List<AccessRun> {
    val times = periods.groupBy { it.time }.entries
        .sortedByDescending { it.key }
        .map { (time, ofTime) -> AccessTime(time, countsOf(ofTime.flatMap(::outcomesOf))) }
    val runs = mutableListOf<MutableList<AccessTime>>()
    for (time in times) {
        val current = runs.lastOrNull()
        if (current != null && current.last().time - time.time <= RUN_GAP_SECONDS) current += time else runs += mutableListOf(time)
    }
    return runs.map { run ->
        val counts = countsOf(run.flatMap { it.counts })
        AccessRun(run, counts, accessRate(run, counts.sumOf { it.allowed + it.denied }))
    }
}

/** What the accesses of one [period] did, those withheld apart from those refused. */
private fun outcomesOf(period: AccessPeriod): List<AccessCount> {
    val kind = kindOf(period)
    if (period.allowed == 0 || !period.withheld) return listOf(AccessCount(kind, period.allowed, period.denied))
    val withheld = AccessCount(kind, period.allowed, denied = 0, withheld = true)
    return if (period.denied == 0) listOf(withheld) else listOf(withheld, AccessCount(kind, allowed = 0, period.denied))
}

private fun kindOf(period: AccessPeriod): AccessKind {
    val path = period.subject
    val use = path?.let(::clipboardUse)
    return when {
        path?.startsWith(APPOP_PREFIX) == true -> AccessKind.Permission(use)
        use != null -> AccessKind.Clipboard(use)
        else -> AccessKind.Performed(period.action, period.viaProvider)
    }
}

/** [counts] summed by kind, those withheld apart, in the order they first appear. */
private fun countsOf(counts: List<AccessCount>): List<AccessCount> = counts.groupBy { it.kind to it.withheld }
    .map { (key, alike) -> AccessCount(key.first, alike.sumOf { it.allowed }, alike.sumOf { it.denied }, key.second) }

/**
 * The average gap between the [accesses] of a run over its [times], as
 * "about N times a minute" or "about once every N minutes". Accesses in one
 * second count each, so that the rate agrees with the count beside it.
 * Runs are bounded by [RUN_GAP_SECONDS], so the gap never reaches an hour.
 */
private fun accessRate(times: List<AccessTime>, accesses: Int): AccessRate? {
    if (times.size < RATE_MIN_TIMES) return null
    val gap = (times.first().time - times.last().time).toDouble() / (accesses - 1)
    val minutes = (gap / SECONDS_PER_MINUTE).roundToInt()
    return if (minutes >= 2) {
        AccessRate.EveryMinutes(minutes)
    } else {
        AccessRate.PerMinute((SECONDS_PER_MINUTE / gap).roundToInt().coerceAtLeast(1))
    }
}

private const val SECONDS_PER_MINUTE = 60.0
