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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonColors
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.ToggleButtonShapes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.ui.TimeRangeChip
import li.mercury.bigbrother.core.ui.label

/** Chooses between chronological timeline (default, leading) and categorized view. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AppDetailModeToggle(
    mode: AppDetailMode,
    onMode: (AppDetailMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val buttonColors = ToggleButtonDefaults.colors(containerColor = MaterialTheme.colorScheme.surface)
    val fontScale = LocalConfiguration.current.fontScale
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // Stack full-width when narrow and large text combine so long translations never wrap mid-word.
        val stackVertically = maxWidth < COMPACT_TOGGLE_WIDTH && fontScale >= LARGE_FONT_SCALE
        val compact = !stackVertically && (maxWidth < COMPACT_TOGGLE_WIDTH || fontScale >= LARGE_FONT_SCALE)
        val buttons: @Composable (Modifier, ToggleButtonShapes, ToggleButtonShapes) -> Unit =
            { itemModifier, leadingShapes, trailingShapes ->
                ModeToggleButton(
                    selected = mode == AppDetailMode.TIMELINE,
                    label = stringResource(R.string.app_detail_mode_timeline),
                    icon = Icons.Outlined.Schedule,
                    showIcon = !compact,
                    compact = compact,
                    shapes = leadingShapes,
                    colors = buttonColors,
                    onSelect = { onMode(AppDetailMode.TIMELINE) },
                    modifier = itemModifier,
                )
                ModeToggleButton(
                    selected = mode == AppDetailMode.CATEGORIES,
                    label = stringResource(R.string.app_detail_mode_categories),
                    icon = Icons.Outlined.GridView,
                    showIcon = !compact,
                    compact = compact,
                    shapes = trailingShapes,
                    colors = buttonColors,
                    onSelect = { onMode(AppDetailMode.CATEGORIES) },
                    modifier = itemModifier,
                )
            }
        if (stackVertically) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
            ) {
                val topShapes = ToggleButtonShapes(
                    shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 8.dp, bottomEnd = 8.dp),
                    pressedShape = RoundedCornerShape(12.dp),
                    checkedShape = CircleShape,
                )
                val bottomShapes = ToggleButtonShapes(
                    shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp, bottomStart = 20.dp, bottomEnd = 20.dp),
                    pressedShape = RoundedCornerShape(12.dp),
                    checkedShape = CircleShape,
                )
                buttons(Modifier.fillMaxWidth(), topShapes, bottomShapes)
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
            ) {
                buttons(
                    Modifier.weight(1f),
                    ButtonGroupDefaults.connectedLeadingButtonShapes(),
                    ButtonGroupDefaults.connectedTrailingButtonShapes(),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ModeToggleButton(
    selected: Boolean,
    label: String,
    icon: ImageVector,
    showIcon: Boolean,
    compact: Boolean,
    shapes: ToggleButtonShapes,
    colors: ToggleButtonColors,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ToggleButton(
        checked = selected,
        onCheckedChange = { if (it) onSelect() },
        modifier = modifier.semantics {
            role = Role.RadioButton
            this.selected = selected
        },
        shapes = shapes,
        colors = colors,
    ) {
        if (showIcon) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(ToggleButtonDefaults.IconSize))
            Spacer(Modifier.width(ToggleButtonDefaults.IconSpacing))
        }
        Text(
            label,
            maxLines = if (compact) 2 else 1,
            softWrap = compact,
            textAlign = TextAlign.Center,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val COMPACT_TOGGLE_WIDTH = 340.dp
private const val LARGE_FONT_SCALE = 1.3f

/**
 * Compact 4-option Material 3 Expressive connected range selector (`1h / 24h / 7d / All`).
 * Falls back to [TimeRangeChip] at large accessibility font scales so localized labels never clip.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AppDetailRangeSelector(
    range: TimeRange,
    onRange: (TimeRange) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (LocalConfiguration.current.fontScale >= LARGE_FONT_SCALE) {
        TimeRangeChip(range, onRange, modifier)
        return
    }
    val colors = ToggleButtonDefaults.colors(
        containerColor = MaterialTheme.colorScheme.surface,
        checkedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
        checkedContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        val options = TimeRange.entries
        options.forEachIndexed { index, option ->
            val selected = option == range
            val shapes = when (index) {
                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
            }
            val fullDescription = stringResource(option.label)
            ToggleButton(
                checked = selected,
                onCheckedChange = { if (it && option != range) onRange(option) },
                modifier = Modifier
                    .weight(1f)
                    .semantics {
                        role = Role.RadioButton
                        this.selected = selected
                        contentDescription = fullDescription
                    },
                shapes = shapes,
                colors = colors,
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
            ) {
                Text(
                    text = stringResource(option.shortLabel),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private val TimeRange.shortLabel: Int
    get() = when (this) {
        TimeRange.HOUR -> R.string.range_short_hour
        TimeRange.DAY -> R.string.range_short_day
        TimeRange.WEEK -> R.string.range_short_week
        TimeRange.ALL -> R.string.range_short_all
    }
