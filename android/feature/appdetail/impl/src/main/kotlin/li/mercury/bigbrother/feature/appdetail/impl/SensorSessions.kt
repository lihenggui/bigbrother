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

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import li.mercury.bigbrother.core.model.SensorSession
import li.mercury.bigbrother.core.ui.sensorName
import java.text.NumberFormat

/** The sessions of one sensor, most recent first. */
internal class SensorSessionGroup(val sensor: String, val sessions: List<SensorSession>) {
    /** Whether the app ever asked this sensor for a high rate. */
    val highRate: Boolean get() = sessions.any { it.highRate }

    /** How long the sensor was on in all, in seconds; sessions still going count up to [now]. */
    fun totalSeconds(now: Long): Long = totalSeconds(sessions, now)
}

/**
 * Sessions grouped by sensor: the sensor used most recently first, each
 * group's sessions in the order given, which is most recent first.
 */
internal fun groupSessions(sessions: List<SensorSession>): List<SensorSessionGroup> = sessions
    .sortedByDescending { it.start }
    .groupBy { it.sensor }
    .map { (sensor, group) -> SensorSessionGroup(sensor, group) }

/** A rate as a number: whole from 10 Hz, to a tenth below ("50", "0.5"). */
internal fun formatRate(hz: Double, format: NumberFormat): String {
    format.maximumFractionDigits = if (hz >= WHOLE_RATE_FROM_HZ) 0 else 1
    return format.format(hz)
}

private const val WHOLE_RATE_FROM_HZ = 10.0

/** The rate a session asked for: "50 Hz", "Fastest"; null for sensors that report on change or once. */
@Composable
private fun rateText(session: SensorSession): String? {
    val period = session.periodNs ?: return null
    val hz = session.rateHz
    return when {
        period == 0L -> stringResource(R.string.rate_fastest)

        hz != null -> {
            val locale = LocalLocale.current.platformLocale
            val format = remember(locale) { NumberFormat.getNumberInstance(locale) }
            stringResource(R.string.rate_hz, formatRate(hz, format))
        }

        else -> null
    }
}

/**
 * One sensor and when it was on: the sensor, how many times and how long in
 * all; tapped, each time it was on, with the rate the app asked for.
 */
@Composable
internal fun SensorGroup(group: SensorSessionGroup, now: Long, initiallyExpanded: Boolean, modifier: Modifier = Modifier) {
    PeriodGroup(
        title = sensorName(group.sensor, group.highRate),
        periods = group.sessions,
        now = now,
        initiallyExpanded = initiallyExpanded,
        stateKey = group.sensor,
        ongoing = stringResource(R.string.sensor_still_on),
        modifier = modifier,
        details = { session -> listOfNotNull(rateText(session), if (session.highRate) stringResource(R.string.high_rate) else null) },
        trailing = { session ->
            if (session.highRate) {
                { Icon(Icons.Outlined.Speed, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary) }
            } else {
                null
            }
        },
    )
}
