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

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import li.mercury.bigbrother.core.model.TimeRange

/**
 * The time range of a screen, as a chip that names the current range and
 * opens a menu of [options]: one control on every screen with a range.
 */
@Composable
fun TimeRangeChip(
    range: TimeRange,
    onRange: (TimeRange) -> Unit,
    modifier: Modifier = Modifier,
    options: List<TimeRange> = TimeRange.entries,
) {
    val label = stringResource(range.label)
    MenuFilterChip(
        label = label,
        options = rememberMenuOptions(options) { it.label },
        selected = range,
        // The range shown already is no change: nothing is saved and no pane closes.
        onSelect = { if (it != range) onRange(it) },
        modifier = modifier,
        // The value alone, "Last 24 hours", does not say what the chip filters.
        contentDescription = stringResource(R.string.range_chip_description, label),
    )
}

/** One option of a [MenuFilterChip]. */
data class MenuOption<T>(val value: T, val label: String)

@Composable
fun <T> rememberMenuOptions(values: List<T>, label: (T) -> Int): List<MenuOption<T>> {
    val resources = LocalResources.current
    val configuration = LocalConfiguration.current
    return remember(values, resources, configuration, label) {
        values.map { value -> MenuOption(value, resources.getString(label(value))) }
    }
}

/**
 * A filter chip showing the current choice; the whole chip opens a menu of
 * the choices, as Material asks for in compact windows. [extra] adds items
 * below the choices, after a divider.
 */
@Composable
fun <T> MenuFilterChip(
    label: String,
    options: List<MenuOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    contentDescription: String? = null,
    extra: (@Composable (close: () -> Unit) -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        FilterChip(
            selected = highlighted,
            onClick = { expanded = true },
            modifier = if (contentDescription != null) Modifier.semantics { this.contentDescription = contentDescription } else Modifier,
            label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            trailingIcon = {
                Icon(
                    Icons.Filled.ArrowDropDown,
                    contentDescription = null,
                    modifier = Modifier.size(FilterChipDefaults.IconSize),
                )
            },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (option in options) {
                val isSelected = option.value == selected
                DropdownMenuItem(
                    text = { Text(option.label) },
                    // The check mark is drawn only; this says which choice is current.
                    modifier = Modifier.semantics {
                        role = Role.RadioButton
                        this.selected = isSelected
                    },
                    trailingIcon = if (isSelected) {
                        { Icon(Icons.Filled.Check, contentDescription = null) }
                    } else {
                        null
                    },
                    onClick = {
                        onSelect(option.value)
                        expanded = false
                    },
                )
            }
            if (extra != null) {
                HorizontalDivider()
                extra { expanded = false }
            }
        }
    }
}
