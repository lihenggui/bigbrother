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

package li.mercury.bigbrother.feature.settings.impl

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.model.HookManager
import li.mercury.bigbrother.core.model.HookTarget
import li.mercury.bigbrother.core.model.ScopeEntry
import li.mercury.bigbrother.core.ui.ltrContent

internal data class ScopeInfo(val icon: ImageVector, val title: Int, val summary: Int, val description: Int)

internal fun HookTarget.info(): ScopeInfo = when (this) {
    HookTarget.SYSTEM -> ScopeInfo(Icons.Outlined.Security, R.string.scope_system, R.string.scope_system_summary, R.string.scope_system_details)
    HookTarget.CONTACTS -> ScopeInfo(Icons.Outlined.Contacts, R.string.scope_contacts, R.string.scope_contacts_summary, R.string.scope_contacts_details)
    HookTarget.MEDIA -> ScopeInfo(Icons.Outlined.PhotoLibrary, R.string.scope_media, R.string.scope_media_summary, R.string.scope_media_details)
    HookTarget.STORAGE -> ScopeInfo(Icons.Outlined.FolderOpen, R.string.scope_storage, R.string.scope_storage_summary, R.string.scope_storage_details)
    HookTarget.DOWNLOADS -> ScopeInfo(Icons.Outlined.Download, R.string.scope_downloads, R.string.scope_downloads_summary, R.string.scope_downloads_details)
    HookTarget.MESSAGES -> ScopeInfo(Icons.Outlined.Sms, R.string.scope_messages, R.string.scope_messages_summary, R.string.scope_messages_details)
    HookTarget.CALENDAR -> ScopeInfo(Icons.Outlined.CalendarMonth, R.string.scope_calendar, R.string.scope_calendar_summary, R.string.scope_calendar_details)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScopeDetail(entry: ScopeEntry, action: ScopeAction, onDismiss: () -> Unit) {
    val info = entry.target.info()
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ShapedIcon(info.icon)
                Column {
                    Text(stringResource(info.title), style = MaterialTheme.typography.titleLarge)
                    Text(stringResource(entry.group.title), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                }
            }
            Text(stringResource(info.description))
            val clipboard = LocalClipboard.current
            val scope = rememberCoroutineScope()
            val copy = stringResource(R.string.scopes_copy)
            Surface(
                onClick = {
                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(copy, entry.packageName))) }
                },
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
            ) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = entry.packageName,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall.ltrContent().copy(lineBreak = LineBreak.Heading),
                    )
                    Icon(Icons.Outlined.ContentCopy, copy)
                }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.scopes_close)) }
                Button(onClick = {
                    onDismiss()
                    action.onClick()
                }) { Text(action.label) }
            }
        }
    }
}

@Composable
internal fun managerName(manager: HookManager?): String = manager?.label ?: stringResource(R.string.scopes_managers)

/** Shown until the user answers the framework's notification. A tap beside it does not cancel the request. */
@Composable
internal fun ScopeRequestDialog(manager: HookManager?, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.scopes_request)) },
        text = { Text(stringResource(R.string.scopes_request_message, managerName(manager))) },
        confirmButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
        },
        properties = DialogProperties(dismissOnClickOutside = false),
    )
}

internal data class ScopeAction(val label: String, val onClick: () -> Unit)

@Composable
internal fun rememberManagerAction(manager: HookManager?, launcher: String?): ScopeAction {
    val context = LocalContext.current
    var instructions by rememberSaveable { mutableStateOf(false) }
    if (instructions) {
        AlertDialog(
            onDismissRequest = { instructions = false },
            title = { Text(stringResource(R.string.scopes_help)) },
            text = { Text(stringResource(R.string.scopes_manual, managerName(manager))) },
            confirmButton = {
                TextButton(onClick = { instructions = false }) { Text(stringResource(R.string.scopes_close)) }
            },
        )
    }
    // Embedded managers have no public launcher. Don't guess at a host activity.
    val intent = if (manager == null || launcher == null) null else Intent.makeMainActivity(ComponentName(manager.packageName, launcher))
    val label = if (intent == null || manager == null) stringResource(R.string.scopes_help) else stringResource(R.string.scopes_open, manager.label)
    return ScopeAction(label) {
        if (intent == null) {
            instructions = true
        } else {
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: ActivityNotFoundException) {
                instructions = true
            } catch (_: SecurityException) {
                instructions = true
            }
        }
    }
}
