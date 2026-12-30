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

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.designsystem.component.SwitchStateIcon
import li.mercury.bigbrother.core.designsystem.component.segmentCornerSize
import li.mercury.bigbrother.core.model.Chip
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.SandboxEffect
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SystemHooks
import li.mercury.bigbrother.core.model.effect
import li.mercury.bigbrother.core.model.known
import li.mercury.bigbrother.core.ui.ExpandChevron
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.LocalWallClock
import li.mercury.bigbrother.core.ui.OpenChevron
import li.mercury.bigbrother.core.ui.Reveal
import li.mercury.bigbrother.core.ui.StatusLine
import li.mercury.bigbrother.core.ui.afterRestart
import li.mercury.bigbrother.core.ui.isModeSupported
import li.mercury.bigbrother.core.ui.relativeTime
import li.mercury.bigbrother.core.ui.title
import li.mercury.bigbrother.core.ui.R as UiR

/**
 * One item of the sandbox: what it keeps from the app, a switch that turns it
 * on and off, and, opened, the ways it can be on, or for an item with one
 * way, what that way does. Opened, the row stands apart from its
 * neighbours, with every corner rounded. The processor's row opens a sheet
 * instead, and warns while the chip shown is in [exceedingChips].
 *
 * [mode] is what applies. [resetTo] is the global mode of an item with a
 * setting of its own, null otherwise: such an item is tagged, and opened
 * offers a way back to that mode.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ItemRow(
    item: SandboxItem,
    mode: SandboxMode,
    resetTo: SandboxMode?,
    unmet: Set<SandboxPart>,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onCheckedChange: (Boolean) -> Unit,
    onChoose: (SandboxMode?) -> Unit,
    index: Int,
    count: Int,
    modifier: Modifier = Modifier,
    appOpsChecking: Boolean = false,
    hooks: SystemHooks = SystemHooks(),
    recentAccessAt: Long? = null,
    nowMillis: Long = LocalWallClock.current.millis(),
    canAsk: Boolean? = null,
    decisions: ClipboardDecisions = ClipboardDecisions(),
    clipboard: ClipboardControls = ClipboardControls(),
    visibleApps: VisibleAppsControls = VisibleAppsControls(),
    contacts: ContactControls = ContactControls(),
    exceedingChips: Set<Chip> = emptySet(),
) {
    val activeRemembered = rememberActiveClipboardDecisions(clipboard.remembered)
    val liveDecisions = rememberLiveClipboardDecisions(decisions)
    val liveClipboard = if (activeRemembered === clipboard.remembered) clipboard else clipboard.copy(remembered = activeRemembered)
    val onModes = item.availableModes(mode, canAsk = canAsk != null).filter { it.isOn }
    val expandable = !item.opensSheet && (item.explained || resetTo != null)
    val open = expanded && expandable
    val spatial = MaterialTheme.motionScheme.fastSpatialSpec<Dp>()
    val top by animateDpAsState(segmentCornerSize(outer = open || index == 0), spatial, label = "top")
    val bottom by animateDpAsState(segmentCornerSize(outer = open || index == count - 1), spatial, label = "bottom")
    val gap = animateDpAsState(if (open) 6.dp else 0.dp, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "gap")
    val title = stringResource(item.title)
    val askUnavailableHint = askHint(hooks).takeIf { item == SandboxItem.CLIPBOARD && canAsk == false }
    Surface(
        modifier = modifier.verticalGap(gap),
        shape = RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom),
        color = MaterialTheme.colorScheme.surfaceBright,
    ) {
        Column {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
                ItemRowHeader(
                    item, title, mode, resetTo != null, liveDecisions,
                    savedClipboardCount = activeRemembered.size.takeIf { item == SandboxItem.CLIPBOARD } ?: 0,
                    unmet, expanded.takeIf { expandable }, appOpsChecking, contacts.globalHint(mode),
                    contacts.status.scope,
                    mayCrash = item == SandboxItem.CPU_INFO && mode.shownChip in exceedingChips,
                    hooks, recentAccessAt, nowMillis, onExpandedChange,
                )
                VerticalDivider(Modifier.fillMaxHeight().padding(vertical = 20.dp))
                val clearsList = item == SandboxItem.INSTALLED_APPS && mode is SandboxMode.Allow && !visibleApps.inherited
                val clearsContacts = mode is SandboxMode.SelectedContacts && !contacts.inherited
                val turnOff = confirmSelectionLoss(clearsList, clearsContacts, modeLabel(item, SandboxMode.OFF)) { onCheckedChange(false) }
                ItemSwitch(title, mode.isOn) { on -> if (on) onCheckedChange(true) else turnOff() }
            }
            Reveal(open) {
                ItemChoices(item, mode, onModes, askUnavailableHint, liveDecisions, liveClipboard, visibleApps, contacts, resetTo, onChoose)
            }
        }
    }
}

/** Space of [gap] above and below, read while laying out so that it can animate without composing again. */
private fun Modifier.verticalGap(gap: State<Dp>): Modifier = layout { measurable, constraints ->
    val space = gap.value.roundToPx()
    val placeable = measurable.measure(constraints.offset(vertical = -2 * space))
    layout(placeable.width, placeable.height + 2 * space) { placeable.place(0, space) }
}

/** The row's icon, title and status; [expanded] is null for a row that does not expand. */
@Composable
private fun RowScope.ItemRowHeader(
    item: SandboxItem,
    title: String,
    mode: SandboxMode,
    tagged: Boolean,
    decisions: ClipboardDecisions,
    savedClipboardCount: Int,
    unmet: Set<SandboxPart>,
    expanded: Boolean?,
    appOpsChecking: Boolean,
    contactHint: Int?,
    contactScope: HookScope,
    mayCrash: Boolean,
    hooks: SystemHooks,
    recentAccessAt: Long?,
    nowMillis: Long,
    onExpandedChange: (Boolean) -> Unit,
) {
    val toggle = when {
        expanded != null -> {
            val state = stringResource(if (expanded) R.string.jail_choices_shown else R.string.jail_choices_hidden)
            val action = stringResource(if (expanded) R.string.jail_hide_choices else R.string.jail_show_choices)
            Modifier
                .clickable(onClickLabel = action, onClick = { onExpandedChange(!expanded) })
                .semantics { stateDescription = state }
        }

        item.opensSheet -> Modifier.clickable(role = Role.Button) { onExpandedChange(true) }

        else -> Modifier
    }
    Row(
        modifier = Modifier
            .weight(1f)
            .heightIn(min = 72.dp)
            .then(toggle)
            .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ShapedIcon(item.icon)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            val hint = contactHint.takeIf { expanded != true }
            val status = itemStatus(item, mode, decisions, savedClipboardCount, unmet, appOpsChecking, hint, contactScope, hooks)
            val color = if (status.problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            // The tag leads the status line, so that it never pushes the title onto another line.
            TagThenStatus(tagged) {
                // A new status, or the same one turning into a problem, fades through in place.
                FadeThrough((if (mayCrash && !status.problem) withCrashWarning(status.text) else AnnotatedString(status.text)) to color, kind = { it }) { (text, tint) ->
                    Text(text, style = MaterialTheme.typography.bodyMedium, color = tint)
                }
            }
            RecentAccessCue(recentAccessAt.takeIf { mode.isOn }, nowMillis)
        }
        if (expanded != null) ExpandChevron(expanded, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        if (item.opensSheet) OpenChevron()
    }
}

/** What the item does to the app now, or why it does not. */
@Composable
private fun itemStatus(
    item: SandboxItem,
    mode: SandboxMode,
    decisions: ClipboardDecisions,
    savedClipboardCount: Int,
    unmet: Set<SandboxPart>,
    appOpsChecking: Boolean,
    contactHint: Int?,
    contactScope: HookScope,
    hooks: SystemHooks,
): StatusLine {
    val known = unmet.known(appOpsChecking)
    val effect = if (mode.isOn) item.effect(known, hooks) else SandboxEffect.FULL
    val restart = effect.afterRestart
    return when {
        effect == SandboxEffect.NONE && (contactHint == null || SandboxPart.CONTACTS_HOOK !in unmet) ->
            StatusLine(unmetItemReason(item, item.failing(known).filterNotTo(mutableSetOf(), hooks::awaitsRestart), hooks, contactScope), problem = true)

        appOpsChecking && mode.isOn && SandboxPart.APP_OPS in item.failing(unmet) ->
            StatusLine(stringResource(UiR.string.jail_checking_app_ops))

        restart != null -> StatusLine(stringResource(restart))

        !isModeSupported(mode) -> StatusLine(stringResource(unsupportedModeReason(mode)), problem = true)

        mode == SandboxMode.ASK && !decisions.isEmpty -> StatusLine(clipboardStatus(decisions))

        contactHint != null -> StatusLine(stringResource(contactHint), problem = effect == SandboxEffect.NONE)

        item == SandboxItem.NETWORK && mode.isOn && SandboxPart.MOUNTS in known ->
            StatusLine(stringResource(R.string.jail_network_connections_blocked))

        else -> StatusLine(modeAndSavedLabel(item, mode, savedClipboardCount))
    }
}

/** The label of [mode], and how many clipboard choices are saved if any are. */
@Composable
private fun modeAndSavedLabel(item: SandboxItem, mode: SandboxMode, savedClipboardCount: Int): String {
    val label = modeLabel(item, mode)
    if (savedClipboardCount == 0) return label
    val saved = pluralStringResource(R.plurals.jail_clipboard_saved_count, savedClipboardCount, savedClipboardCount)
    return listOf(label, saved).joinToString(stringResource(UiR.string.dot_separator))
}

@Composable
private fun RecentAccessCue(epochSeconds: Long?, nowMillis: Long) {
    // Keep the last timestamp during the exit transition so Reveal collapses smoothly.
    var shown by remember { mutableStateOf(epochSeconds) }
    if (epochSeconds != null) shown = epochSeconds
    Reveal(epochSeconds != null) {
        shown?.let { ts ->
            Text(
                text = stringResource(R.string.jail_item_recent_access, relativeTime(ts, nowMillis)),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

@Composable
private fun ItemSwitch(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = Modifier
            .padding(horizontal = 16.dp)
            .semantics { contentDescription = title },
        thumbContent = { SwitchStateIcon(checked) },
    )
}

/**
 * The custom tag, if [tagged], then the [status]: after the tag, or under it
 * where it does not fit beside it. A layout of its own: its height for a
 * width, which the row's divider is sized by, is that of the lines it lays out.
 */
@Composable
private fun TagThenStatus(tagged: Boolean, status: @Composable () -> Unit) {
    val gap = 8.dp
    Layout(
        content = {
            status()
            if (tagged) CustomTag()
        },
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val tag = measurables.getOrNull(1)?.measure(loose)
        val space = gap.roundToPx()
        val taken = tag?.width?.plus(space) ?: 0
        // Beside the tag only where the status fits there on one line.
        val sameLine = tag == null || taken + measurables[0].maxIntrinsicWidth(Constraints.Infinity) <= constraints.maxWidth
        val text = measurables[0].measure(if (sameLine) loose.copy(maxWidth = (constraints.maxWidth - taken).coerceAtLeast(0)) else loose)
        val line = maxOf(text.height, tag?.height ?: 0)
        val height = if (tag == null) {
            text.height
        } else if (sameLine) {
            line
        } else {
            tag.height + text.height
        }
        val width = if (tag != null && sameLine) tag.width + space + text.width else maxOf(text.width, tag?.width ?: 0)
        layout(width.coerceIn(constraints.minWidth, constraints.maxWidth), height) {
            when {
                tag == null -> text.placeRelative(0, 0)

                sameLine -> {
                    tag.placeRelative(0, (line - tag.height) / 2)
                    text.placeRelative(tag.width + space, (line - text.height) / 2)
                }

                else -> {
                    tag.placeRelative(0, 0)
                    text.placeRelative(0, tag.height)
                }
            }
        }
    }
}

/** Marks an item an app has a mode of its own for. */
@Composable
private fun CustomTag() {
    Surface(shape = MaterialTheme.shapes.extraSmall, color = MaterialTheme.colorScheme.primaryContainer) {
        Text(
            stringResource(R.string.jail_custom),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
        )
    }
}
