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

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import li.mercury.bigbrother.core.ui.ExpandChevron
import li.mercury.bigbrother.core.ui.animatedSegmentedShapes

/** Several kinds of data in one row, which opens in place to a row for each. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun KindsRow(
    title: String,
    icon: ImageVector,
    supporting: @Composable () -> Unit,
    expanded: Boolean,
    index: Int,
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = stringResource(if (expanded) R.string.expanded else R.string.collapsed)
    ListItem(
        onClick = onClick,
        modifier = modifier.semantics { stateDescription = state },
        shapes = animatedSegmentedShapes(index, count),
        colors = ListItemDefaults.segmentedColors(),
        leadingContent = { Icon(icon, contentDescription = null) },
        supportingContent = supporting,
        trailingContent = { ExpandChevron(expanded) },
    ) {
        Text(title)
    }
}
