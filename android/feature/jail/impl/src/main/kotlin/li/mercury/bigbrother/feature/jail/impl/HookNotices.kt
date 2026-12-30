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

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.HookProblem
import li.mercury.bigbrother.core.model.SYSTEM_HOOKS
import li.mercury.bigbrother.core.model.SandboxEffect
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.model.SystemHooks
import li.mercury.bigbrother.core.model.effect
import li.mercury.bigbrother.core.ui.ITEM_ORDER
import li.mercury.bigbrother.core.ui.ReminderCard
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.namedList
import li.mercury.bigbrother.core.ui.title

/** Why hooks are not in place, and the [items] that are not in effect without them. */
@Immutable
internal data class HookNotice(val problem: HookProblem, val items: List<SandboxItem>)

/**
 * One notice for each reason the hooks in [missing] are not in place. [lacking]
 * holds what the items that are on lack, for each app shown. An item is named
 * for what keeps it from being in effect, and under a restart only if that is
 * all it needs.
 */
internal fun SystemHooks.notices(
    lacking: List<Map<SandboxItem, Set<SandboxPart>>>,
    missing: Set<SandboxPart> = lacking.flatMapTo(mutableSetOf()) { it.values.flatten() },
): List<HookNotice> {
    val problems = (missing intersect SYSTEM_HOOKS).map(::problemOf).toSortedSet()
    // Restarting the device for a stopped hook also loads the waiting ones.
    if (HookProblem.DEGRADED in problems) problems -= HookProblem.AWAITS_RESTART
    val restart = if (HookProblem.DEGRADED in problems) HookProblem.DEGRADED else HookProblem.AWAITS_RESTART
    fun reasons(item: SandboxItem, unmet: Set<SandboxPart>): Set<HookProblem> = when (item.effect(unmet, this)) {
        SandboxEffect.AFTER_DEVICE_RESTART -> setOf(restart)
        SandboxEffect.NONE -> (item.failing(unmet) intersect SYSTEM_HOOKS).map(::problemOf).toSet() - HookProblem.AWAITS_RESTART
        else -> emptySet()
    }
    // Without the hook for visible apps, more of them are hidden. The item's row says so.
    val reasons = ITEM_ORDER.associateWith { item -> lacking.flatMapTo(mutableSetOf()) { reasons(item, it[item].orEmpty() - SandboxPart.VISIBLE_APPS_HOOK) } }
    return problems.map { problem -> HookNotice(problem, ITEM_ORDER.filter { problem in reasons.getValue(it) }) }
}

/** The parts of each item that the cards above the list of apps report: the [notices], and those for storage and app ops. */
internal fun SandboxStatus?.coveredParts(notices: List<HookNotice>): Map<SandboxItem, Set<SandboxPart>> = SandboxItem.entries.associateWith { item ->
    buildSet {
        addAll(SYSTEM_HOOKS)
        // Without it, only name lookups get through a blocked network: no card says so.
        if (this@coveredParts?.gate == false && item != SandboxItem.NETWORK) add(SandboxPart.MOUNTS)
        if (this@coveredParts?.appOps == false) add(SandboxPart.APP_OPS)
        if (notices.any { it.problem == HookProblem.AWAITS_RESTART || it.problem == HookProblem.DEGRADED }) {
            // Restarting the device also restarts every app and service.
            add(SandboxPart.DEVICE_STATE)
            add(SandboxPart.ANSWER_KEPT)
        }
    }
}

/** Cards for the failures. For a pending restart, the rows of the items say so. */
internal fun LazyListScope.hookFailures(notices: List<HookNotice>, hooks: SystemHooks) {
    for (notice in notices) {
        if (notice.problem == HookProblem.AWAITS_RESTART) continue
        item(key = "hook-${notice.problem}", contentType = "warning") {
            HookNoticeCard(notice, hooks, Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(top = 8.dp))
        }
    }
}

@Composable
internal fun HookNoticeCard(notice: HookNotice, hooks: SystemHooks, modifier: Modifier = Modifier) {
    val exposed = exposedItems(notice.items)
    when (notice.problem) {
        HookProblem.AWAITS_RESTART -> ReminderCard(
            icon = Icons.Outlined.RestartAlt,
            title = stringResource(hooks.restartReason.title),
            supporting = named(notice.items)?.let { stringResource(R.string.jail_items_await_restart, it) },
            modifier = modifier,
        )

        HookProblem.NOT_SELECTED -> SandboxWarningCard(
            title = stringResource(R.string.jail_some_not_in_effect),
            body = listOfNotNull(exposed, stringResource(R.string.jail_hook_missing)).joinToString("\n"),
            modifier = modifier,
        )

        HookProblem.DEGRADED -> SandboxWarningCard(stringResource(R.string.jail_hook_degraded_title), exposed, modifier)

        HookProblem.INCOMPATIBLE -> SandboxWarningCard(stringResource(R.string.jail_hook_incompatible_title), exposed, modifier)

        HookProblem.UNKNOWN -> SandboxWarningCard(stringResource(R.string.jail_hook_unknown_title), exposed, modifier)
    }
}

/** What apps may have access to without the [items], or null if there are none. */
@Composable
internal fun exposedItems(items: List<SandboxItem>): String? = named(items)?.let { stringResource(R.string.jail_items_exposed, it) }

@Composable
private fun named(items: List<SandboxItem>): String? = namedList(items.map { stringResource(it.title) }, most = NAMED_ITEMS)

private const val NAMED_ITEMS = 4
