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

package li.mercury.bigbrother.feature.jail.impl

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.segmentShape
import li.mercury.bigbrother.core.designsystem.icon.CageIcons
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.ui.AppIcon
import li.mercury.bigbrother.core.ui.FirstFittingLine
import li.mercury.bigbrother.core.ui.rawTextSemantics

/**
 * A row that opens something, in a segmented group. [selected] is whether it is what
 * the pane beside the list shows, null without such a pane. [trailing] ends the row.
 * [supportingForms] are forms of a line above [supporting], longest first, of
 * which the first that fits is shown.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun LinkRow(
    title: String,
    supporting: String?,
    onClick: () -> Unit,
    index: Int,
    count: Int,
    leading: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean? = null,
    enabled: Boolean = true,
    titleStyle: @Composable TextStyle.() -> TextStyle = { this },
    trailing: (@Composable () -> Unit)? = null,
    supportingForms: List<String> = emptyList(),
    supportingColor: Color = Color.Unspecified,
) {
    val hasSupporting = supporting != null || supportingForms.isNotEmpty()
    ListItem(
        modifier = modifier
            .clip(segmentShape(index, count))
            .clickable(enabled = enabled, onClick = onClick)
            // Told as selected or not only where one of the rows can be.
            .then(if (selected != null) Modifier.semantics { this.selected = selected } else Modifier),
        shapes = ListItemDefaults.segmentedShapes(index, count),
        colors = if (selected == true) {
            ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
        } else {
            ListItemDefaults.segmentedColors()
        },
        leadingContent = leading,
        trailingContent = trailing,
        supportingContent = if (hasSupporting) {
            {
                Column {
                    if (supportingForms.isNotEmpty()) FirstFittingLine(supportingForms)
                    supporting?.let { Text(it, color = supportingColor) }
                }
            }
        } else {
            null
        },
        verticalAlignment = Alignment.CenterVertically,
    ) { Text(title, modifier = Modifier.rawTextSemantics(title), style = LocalTextStyle.current.titleStyle()) }
}

/** Jail messages can have display-only isolates around app labels or destinations. */
@Composable
internal fun JailSnackbarHost(state: SnackbarHostState, modifier: Modifier = Modifier) {
    SnackbarHost(state, modifier) { data ->
        val message = data.visuals.message
        val messageModifier = Modifier.rawTextSemantics(message)
        if (messageModifier == Modifier) {
            Snackbar(data)
        } else {
            val action = data.visuals.actionLabel
            Snackbar(
                modifier = Modifier.padding(12.dp),
                action = action?.let {
                    {
                        TextButton(
                            onClick = data::performAction,
                            colors = ButtonDefaults.textButtonColors(contentColor = SnackbarDefaults.actionColor),
                        ) { Text(it) }
                    }
                },
            ) { Text(message, modifier = messageModifier) }
        }
    }
}

/** An app's icon, with the cage that marks it as isolated. */
@Composable
internal fun IsolatedAppIcon(info: AppInfo?, name: String, modifier: Modifier = Modifier, size: Int = 40) {
    Box(modifier) {
        AppIcon(info, name, size.dp)
        Surface(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .size((size * 0.45f).dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.tertiary,
            contentColor = MaterialTheme.colorScheme.onTertiary,
            border = androidx.compose.foundation.BorderStroke(1.5.dp, MaterialTheme.colorScheme.surfaceBright),
        ) {
            Icon(CageIcons.Badge, contentDescription = null, modifier = Modifier.padding((size * 0.09f).dp))
        }
    }
}

/** A warning about a part of the sandbox that does not work on this device. */
@Composable
internal fun SandboxWarningCard(title: String, body: String?, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(Icons.Outlined.Warning, contentDescription = null)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                if (body != null) Text(body, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
