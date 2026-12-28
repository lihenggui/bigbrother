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

package li.mercury.bigbrother.feature.overview.impl

import androidx.annotation.PluralsRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.ui.AppIcon
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.RevealNotNull
import li.mercury.bigbrother.core.ui.appDisplayName

/** Apps shown on the card before the rest are counted. */
private const val ICONS_SHOWN = 6

/**
 * The overview's one emphasized element: how many apps obtained personal
 * data, and which. Opens the list of apps, which starts with them.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PersonalDataCard(summary: OverviewSummary, appInfo: Map<String, AppInfo>, wide: Boolean, onClick: () -> Unit) {
    val anyObtained = summary.personal.isNotEmpty()
    val colors = MaterialTheme.colorScheme
    // With nothing obtained there is nothing to draw attention to. Another
    // range can change that, and the card changes color gradually.
    val spec = MaterialTheme.motionScheme.defaultEffectsSpec<Color>()
    val container by animateColorAsState(if (anyObtained) colors.primaryContainer else colors.surfaceContainerHigh, spec, label = "container")
    val content by animateColorAsState(if (anyObtained) colors.onPrimaryContainer else colors.onSurface, spec, label = "content")
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
    ) {
        FadeThrough(summary, kind = { it.personal.isNotEmpty() }, modifier = Modifier.fillMaxWidth().padding(20.dp)) { shown ->
            if (shown.personal.isNotEmpty()) {
                Obtained(shown, appInfo, wide)
            } else {
                Text(stringResource(R.string.no_personal_data), style = MaterialTheme.typography.headlineSmall)
            }
        }
    }
}

/** How many apps obtained personal data, and which of them. */
@Composable
private fun Obtained(summary: OverviewSummary, appInfo: Map<String, AppInfo>, wide: Boolean) {
    // System apps are only counted beside others, unless there are no others.
    val onlySystem = summary.personalApps.isEmpty()
    val apps = if (onlySystem) summary.systemApps else summary.personalApps
    val label = if (onlySystem) R.plurals.personal_system_apps_label else R.plurals.personal_apps_label
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // A new count fades through in place.
            FadeThrough(apps.size to label, kind = { it }, modifier = Modifier.weight(1f)) { (count, text) -> Count(count, text) }
            if (wide) IconStack(apps, appInfo)
        }
        if (!wide) IconStack(apps, appInfo)
        RevealNotNull(summary.systemApps.size.takeIf { it > 0 && !onlySystem }) { count ->
            Text(pluralStringResource(R.plurals.system_apps_too, count, count), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Count(count: Int, @PluralsRes label: Int) {
    Row {
        Text(count.toString(), style = MaterialTheme.typography.displayMediumEmphasized, modifier = Modifier.alignByBaseline())
        Text(
            text = pluralStringResource(label, count),
            style = MaterialTheme.typography.titleMediumEmphasized,
            modifier = Modifier.padding(start = 8.dp).alignByBaseline(),
        )
    }
}

/** The icons of the first [apps], overlapping, then how many more. */
@Composable
private fun IconStack(apps: List<AppSummary>, appInfo: Map<String, AppInfo>) {
    val ring = MaterialTheme.colorScheme.primaryContainer
    Row(verticalAlignment = Alignment.CenterVertically) {
        Overlapping(overlap = 8.dp) {
            for (app in apps.take(ICONS_SHOWN)) {
                val info = appInfo[app.packageName]
                AppIcon(
                    info = info,
                    name = appDisplayName(app, info),
                    size = 32.dp,
                    modifier = Modifier.ring(ring, 2.dp),
                )
            }
        }
        // Carries its own gap, so that there is none without it; the stack
        // widens and narrows as it comes and goes.
        FadeThrough((apps.size - ICONS_SHOWN).takeIf { it > 0 }, kind = { it }) { more ->
            if (more != null) {
                Text(stringResource(R.string.more_count, more), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 6.dp))
            }
        }
    }
}

/** Lays its children out in a row, each overlapping the previous one by [overlap], the first on top. */
@Composable
private fun Overlapping(overlap: Dp, content: @Composable () -> Unit) {
    Layout(content) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0)) }
        val step = overlap.roundToPx()
        val width = (placeables.sumOf { it.width } - step * (placeables.size - 1)).coerceAtLeast(0)
        val height = placeables.maxOfOrNull { it.height } ?: 0
        layout(width, height) {
            var x = 0
            placeables.forEachIndexed { index, placeable ->
                placeable.placeRelative(x, (height - placeable.height) / 2, zIndex = (placeables.size - index).toFloat())
                x += placeable.width - step
            }
        }
    }
}

/** A ring in [color] around a round icon, setting it off the icon it overlaps. */
private fun Modifier.ring(color: Color, width: Dp): Modifier = this
    .clip(CircleShape)
    .border(width, color, CircleShape)
