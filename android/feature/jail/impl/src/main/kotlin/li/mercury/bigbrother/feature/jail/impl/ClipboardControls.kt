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

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.ClipboardDecision
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.ui.AppIcon

/** Active remembered read and write clipboard decisions for one app. */
@Immutable
data class ClipboardDecisions(
    val read: ClipboardDecision? = null,
    val write: ClipboardDecision? = null,
) {
    val isEmpty: Boolean get() = read == null && write == null

    fun activeAt(elapsedMillis: Long): ClipboardDecisions = ClipboardDecisions(
        read = read?.takeIf { it.isActiveAt(elapsedMillis) },
        write = write?.takeIf { it.isActiveAt(elapsedMillis) },
    )

    fun nextExpiryMillis(): Long? = listOfNotNull(
        read?.untilElapsedMillis?.takeIf { it > 0L },
        write?.untilElapsedMillis?.takeIf { it > 0L },
    ).minOrNull()
}

/** An app that currently has a remembered clipboard prompt decision. */
@Immutable
data class RememberedClipboardApp(
    val uid: Int,
    val packageName: String,
    val label: String,
    val info: AppInfo?,
    val decisions: ClipboardDecisions,
    /** The app's own clipboard override, or null when inheriting global settings. */
    val customMode: SandboxMode?,
)

/** Controls for displaying and clearing remembered clipboard prompt decisions. */
internal data class ClipboardControls(
    val remembered: List<RememberedClipboardApp> = emptyList(),
    val onClearApp: (RememberedClipboardApp) -> Unit = {},
    val onClearAll: () -> Unit = {},
    val onClearSingle: (() -> Unit)? = null,
)

internal fun ClipboardDecision.isActiveAt(elapsedMillis: Long): Boolean = untilElapsedMillis == 0L || untilElapsedMillis > elapsedMillis

/** Filters out timed decisions as soon as their elapsed deadline passes while the screen stays open. */
@Composable
internal fun rememberActiveClipboardDecisions(entries: List<RememberedClipboardApp>): List<RememberedClipboardApp> {
    if (entries.isEmpty()) return emptyList()
    var now by remember(entries) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val active = remember(entries, now) {
        entries.mapNotNull { entry ->
            val live = entry.decisions.activeAt(now)
            if (live.isEmpty) null else entry.copy(decisions = live)
        }
    }
    LaunchedEffect(active, now) {
        val nextExpiry = active.mapNotNull { it.decisions.nextExpiryMillis() }.minOrNull()
            ?: return@LaunchedEffect
        val waitMs = (nextExpiry - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
        delay(minOf(waitMs, 60_000L))
        now = SystemClock.elapsedRealtime()
    }
    return active
}

/** Returns only the unexpired entries of [decisions], re-evaluating at the earliest deadline. */
@Composable
internal fun rememberLiveClipboardDecisions(decisions: ClipboardDecisions): ClipboardDecisions {
    if (decisions.isEmpty) return decisions
    if (decisions.nextExpiryMillis() == null) return decisions
    var now by remember(decisions) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val active = remember(decisions, now) { decisions.activeAt(now) }
    LaunchedEffect(active, now) {
        val nextExpiry = active.nextExpiryMillis() ?: return@LaunchedEffect
        val waitMs = (nextExpiry - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
        delay(minOf(waitMs, 60_000L))
        now = SystemClock.elapsedRealtime()
    }
    return active
}

@Composable
internal fun ClipboardSavedChoices(
    controls: ClipboardControls,
    singleDecisions: ClipboardDecisions,
    modifier: Modifier = Modifier,
) {
    val showClearSingle = !singleDecisions.isEmpty && controls.onClearSingle != null
    if (!showClearSingle && controls.remembered.isEmpty()) return
    Column(modifier = modifier.fillMaxWidth()) {
        if (showClearSingle) {
            TextButton(onClick = checkNotNull(controls.onClearSingle)) {
                Icon(Icons.Outlined.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.jail_clipboard_clear_choice))
            }
        }
        if (controls.remembered.isNotEmpty()) {
            HorizontalDivider(modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.jail_clipboard_saved_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (controls.remembered.size > 1) {
                    TextButton(onClick = controls.onClearAll) {
                        Text(stringResource(R.string.jail_clipboard_clear_all))
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                for (entry in controls.remembered) {
                    RememberedClipboardRow(entry = entry, onClear = { controls.onClearApp(entry) })
                }
            }
        }
    }
}

@Composable
private fun RememberedClipboardRow(
    entry: RememberedClipboardApp,
    onClear: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(entry.info, entry.label, size = 28.dp)
        Column(Modifier.weight(1f)) {
            Text(
                text = entry.label,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = clipboardStatus(entry.decisions),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onClear) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = stringResource(R.string.jail_clipboard_clear_choice),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
