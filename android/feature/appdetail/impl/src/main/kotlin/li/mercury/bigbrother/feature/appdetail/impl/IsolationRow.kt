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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.icon.CageIcons
import li.mercury.bigbrother.core.ui.OpenChevron
import li.mercury.bigbrother.core.ui.sandboxedAppSummary

/**
 * Whether the app is in the jail: isolated, with what is in effect for it,
 * and a way to its page there; or not, with a way to isolate it.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun IsolationRow(
    isolation: Isolation,
    busy: Boolean,
    onOpenJail: (packageName: String) -> Unit,
    onIsolate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val leading: @Composable () -> Unit = { Icon(CageIcons.Outlined, contentDescription = null) }
    when (isolation) {
        is Isolation.Isolated -> ListItem(
            onClick = { onOpenJail(isolation.app.packageName) },
            modifier = modifier,
            shapes = ListItemDefaults.segmentedShapes(0, 1),
            colors = ListItemDefaults.segmentedColors(),
            leadingContent = leading,
            supportingContent = sandboxedAppSummary(isolation.app, isolation.global, isolation.report)?.let { status ->
                { Text(status.text, color = if (status.problem) MaterialTheme.colorScheme.error else Color.Unspecified) }
            },
            verticalAlignment = Alignment.CenterVertically,
            trailingContent = { OpenChevron() },
        ) {
            Text(stringResource(R.string.isolation_isolated))
        }

        // Only the button acts: the row is no second target for the same action.
        Isolation.NotIsolated -> ListItem(
            modifier = modifier,
            shapes = ListItemDefaults.segmentedShapes(0, 1),
            colors = ListItemDefaults.segmentedColors(),
            leadingContent = leading,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The button goes under the status when both do not fit on one line,
            // as with large text or a long translation.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.isolation_not_isolated), Modifier.padding(end = 16.dp))
                FilledTonalButton(onClick = onIsolate, enabled = !busy) {
                    Text(stringResource(R.string.isolate_app))
                }
            }
        }
    }
}
