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

package li.mercury.bigbrother.feature.jail.impl.storage

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Deselect
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.designsystem.component.segmentShape
import li.mercury.bigbrother.core.model.SandboxFile
import li.mercury.bigbrother.core.model.SandboxFileKind
import li.mercury.bigbrother.core.ui.AppIcon
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.Pop
import li.mercury.bigbrother.core.ui.appLabelStyle
import li.mercury.bigbrother.core.ui.appNameWithUser
import li.mercury.bigbrother.core.ui.isolateLtr
import li.mercury.bigbrother.core.ui.ltrContent
import li.mercury.bigbrother.core.ui.shortTime
import li.mercury.bigbrother.feature.jail.impl.IsolatedAppIcon
import li.mercury.bigbrother.feature.jail.impl.JailAppTopBar
import li.mercury.bigbrother.feature.jail.impl.R
import li.mercury.bigbrother.feature.jail.impl.network.formatBytes

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun StorageTopBar(
    state: SandboxFilesUiState,
    background: Color,
    scrollBehavior: TopAppBarScrollBehavior,
    onBack: () -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
) {
    FadeThrough(state.selecting, kind = { it }) { selecting ->
        if (selecting) {
            TopAppBar(
                title = {
                    Text(
                        pluralStringResource(
                            R.plurals.jail_storage_selected_count,
                            state.selected.size,
                            state.selected.size,
                        ),
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onClearSelection, enabled = !state.busy) {
                        Icon(
                            Icons.Outlined.Close,
                            contentDescription = stringResource(R.string.jail_storage_clear_selection),
                        )
                    }
                },
                actions = {
                    val allSelected = state.allSelected
                    IconButton(
                        onClick = if (allSelected) onClearSelection else onSelectAll,
                        enabled = !state.busy,
                    ) {
                        Icon(
                            if (allSelected) Icons.Outlined.Deselect else Icons.Outlined.SelectAll,
                            contentDescription = stringResource(
                                if (allSelected) R.string.jail_storage_clear_selection else R.string.jail_storage_select_all,
                            ),
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            )
        } else {
            JailAppTopBar(
                title = appNameWithUser(state.name, state.otherUser, state.packageName),
                titleStyle = { appLabelStyle(state.name, state.packageName, state.otherUser) },
                subtitle = stringResource(R.string.jail_storage_title),
                showBack = true,
                background = background,
                scrollBehavior = scrollBehavior,
                onBack = onBack,
                actions = {
                    if (state.enabled) {
                        IsolatedAppIcon(state.info, state.name, Modifier.padding(end = 16.dp))
                    } else {
                        AppIcon(state.info, state.name, 40.dp, Modifier.padding(end = 16.dp))
                    }
                },
            )
        }
    }
}

@Composable
internal fun StorageActionsBar(
    selecting: Boolean,
    hasFiles: Boolean,
    busy: Boolean,
    onExportAll: () -> Unit,
    onExportSelection: () -> Unit,
    onClearAll: () -> Unit,
    onClearSelection: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 4.dp),
    ) {
        FilledTonalButton(
            onClick = if (selecting) onExportSelection else onExportAll,
            enabled = !busy && hasFiles,
            modifier = Modifier.weight(1f),
        ) {
            Icon(Icons.Outlined.FileDownload, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            FadeThrough(selecting, kind = { it }) { isSelecting ->
                Text(
                    stringResource(if (isSelecting) R.string.jail_storage_export else R.string.jail_storage_export_all),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        OutlinedButton(
            onClick = if (selecting) onClearSelection else onClearAll,
            enabled = !busy,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.weight(1f),
        ) {
            Icon(Icons.Outlined.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(8.dp))
            FadeThrough(selecting, kind = { it }) { isSelecting ->
                Text(
                    stringResource(if (isSelecting) R.string.jail_storage_delete else R.string.jail_storage_clear_all),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SandboxFileRow(
    file: SandboxFile,
    selected: Boolean,
    selecting: Boolean,
    busy: Boolean,
    index: Int,
    count: Int,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val defaultColors = ListItemDefaults.segmentedColors()
    val containerColor by animateColorAsState(
        targetValue = if (selected) colors.secondaryContainer else defaultColors.containerColor,
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "file-row-color",
    )
    val separator = stringResource(R.string.jail_summary_separator)
    val supporting = listOfNotNull(
        file.folder.takeIf { it.isNotEmpty() }?.let(::isolateLtr),
        formatBytes(file.size),
        shortTime(file.modifiedTs),
    ).joinToString(separator)

    ListItem(
        modifier = modifier
            .clip(segmentShape(index, count))
            .toggleable(
                value = selected,
                enabled = !busy,
                role = Role.Checkbox,
                onValueChange = { onToggle() },
            ),
        shapes = ListItemDefaults.segmentedShapes(index, count),
        colors = ListItemDefaults.segmentedColors(containerColor = containerColor),
        leadingContent = {
            FadeThrough(selected, kind = { it }) { checked ->
                if (checked) {
                    ShapedIcon(
                        Icons.Outlined.Check,
                        containerColor = colors.primary,
                        contentColor = colors.onPrimary,
                    )
                } else {
                    ShapedIcon(file.kind.icon())
                }
            }
        },
        trailingContent = {
            Pop(selecting) {
                Checkbox(checked = selected, onCheckedChange = null)
            }
        },
        supportingContent = {
            Text(
                text = supporting,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = file.name,
            style = MaterialTheme.typography.bodyLarge.ltrContent(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun StorageNoticeBanner(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(text, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun SandboxFileKind.icon(): ImageVector = when (this) {
    SandboxFileKind.IMAGE -> Icons.Outlined.Image
    SandboxFileKind.VIDEO -> Icons.Outlined.VideoFile
    SandboxFileKind.AUDIO -> Icons.Outlined.AudioFile
    SandboxFileKind.DOCUMENT -> Icons.Outlined.Description
    SandboxFileKind.OTHER -> Icons.AutoMirrored.Outlined.InsertDriveFile
}
