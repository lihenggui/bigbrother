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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.GppGood
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.ui.OpenChevron
import li.mercury.bigbrother.core.ui.RevealNotNull
import li.mercury.bigbrother.core.ui.scopeSummary
import li.mercury.bigbrother.core.ui.R as UiR

@Composable
internal fun rememberDismissScopeReminder(state: OverviewUiState, snackbar: SnackbarHostState, onShow: (Boolean) -> Unit): () -> Unit {
    var hiding by remember { mutableStateOf(false) }
    val hidden = stringResource(R.string.scopes_hidden)
    val undo = stringResource(R.string.scopes_undo)
    // A write can fail, and the card remains clickable during its exit animation.
    LaunchedEffect(state.showScopeReminder, state.message) {
        if (hiding && !state.showScopeReminder) {
            hiding = false
            if (snackbar.showSnackbar(hidden, undo, duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) onShow(true)
        } else if (state.message != null) {
            hiding = false
        }
    }
    return {
        if (!hiding && state.showScopeReminder) {
            hiding = true
            onShow(false)
        }
    }
}

@Composable
internal fun ScopeReminder(scopes: HookScopes?, onOpen: () -> Unit, onDismiss: () -> Unit) {
    RevealNotNull(scopes) { current ->
        val colors = MaterialTheme.colorScheme
        val icon = when {
            current.missing > 0 -> Icons.Outlined.GppGood
            current.pending > 0 -> Icons.Outlined.RestartAlt
            else -> Icons.AutoMirrored.Outlined.HelpOutline
        }
        Surface(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            shape = MaterialTheme.shapes.extraLarge,
            color = colors.surfaceContainerLowest,
        ) {
            Row(Modifier.padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).clickable(onClick = onOpen).padding(start = 20.dp, top = 16.dp, bottom = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(shape = CircleShape, color = colors.primaryContainer) {
                        Icon(icon, contentDescription = null, modifier = Modifier.padding(8.dp))
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(stringResource(R.string.scopes_reminder_title), style = MaterialTheme.typography.titleMedium)
                        Text(scopeSummary(current), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    }
                    OpenChevron()
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Outlined.Close, contentDescription = stringResource(UiR.string.scopes_hide))
                }
            }
        }
    }
}
