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

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.ScreenSession
import li.mercury.bigbrother.core.model.ScreenSessionKind

/** The kind of screen periods the record of [topic] shows; null for a topic without them. */
internal fun screenSessionKind(topic: String): ScreenSessionKind? = when (topic) {
    "screen_capture" -> ScreenSessionKind.CAPTURE
    "screen_reading" -> ScreenSessionKind.READING
    "virtual_display" -> ScreenSessionKind.DISPLAY
    else -> null
}

/** What the record of one screen topic shows of the app's screen sessions. */
internal class ScreenPeriods(
    val kind: ScreenSessionKind,
    /** The periods of [kind], most recent first. */
    val periods: List<ScreenSession>,
    /** The app can start a screen capture now without the system asking; said on the record of captures only. */
    val capturesWithoutAsking: Boolean,
) {
    val isEmpty: Boolean get() = periods.isEmpty() && !capturesWithoutAsking
}

/** [sessions] as the record of [kind] shows them. */
internal fun screenPeriods(kind: ScreenSessionKind, sessions: List<ScreenSession>): ScreenPeriods = ScreenPeriods(
    kind = kind,
    periods = sessions.filter { it.kind == kind }.sortedByDescending { it.start },
    // A grant is a state rather than activity: only whether it holds now is told.
    capturesWithoutAsking = kind == ScreenSessionKind.CAPTURE &&
        sessions.any { it.kind == ScreenSessionKind.GRANT && it.end == null },
)

/** The name of a group of periods of [kind]. */
@get:StringRes
private val ScreenSessionKind.periodsTitle: Int
    get() = when (this) {
        ScreenSessionKind.CAPTURE, ScreenSessionKind.GRANT -> R.string.screen_capture_periods
        ScreenSessionKind.DISPLAY -> R.string.screen_display_periods
        ScreenSessionKind.READING -> R.string.screen_reading_periods
    }

/** When the app recorded the screen, had a virtual display, or read the screen or key presses. */
@Composable
internal fun ScreenGroup(screen: ScreenPeriods, now: Long, initiallyExpanded: Boolean, modifier: Modifier = Modifier) {
    PeriodGroup(
        title = stringResource(screen.kind.periodsTitle),
        periods = screen.periods,
        now = now,
        initiallyExpanded = initiallyExpanded,
        stateKey = screen.kind.id,
        ongoing = stringResource(R.string.period_ongoing),
        modifier = modifier,
    )
}

/** The app may record the screen without the system asking first. */
@Composable
internal fun CaptureWithoutAskingNotice(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Info, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary)
        Text(stringResource(R.string.screen_capture_grant), style = MaterialTheme.typography.bodyMedium)
    }
}
