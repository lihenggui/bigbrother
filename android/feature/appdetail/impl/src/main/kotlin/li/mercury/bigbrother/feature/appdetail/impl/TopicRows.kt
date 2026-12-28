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

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.ui.LocalShowsDetailBesideList
import li.mercury.bigbrother.core.ui.SummaryCounts
import li.mercury.bigbrother.core.ui.animatedSegmentedShapes
import li.mercury.bigbrother.core.ui.clipboardSummary
import li.mercury.bigbrother.core.ui.ltrContent
import li.mercury.bigbrother.core.ui.pluralSelector
import li.mercury.bigbrother.core.ui.shortTime
import li.mercury.bigbrother.core.ui.topicIcon
import li.mercury.bigbrother.core.ui.topicRecordsSummary
import li.mercury.bigbrother.core.ui.topicTitle
import java.text.NumberFormat

/**
 * One kind of data: what it is, what [supporting] says of it and when, which
 * is [time]. Tapping opens what exactly was accessed and each time.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TopicRow(
    group: TopicGroup,
    time: Long,
    index: Int,
    count: Int,
    selected: Boolean,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    supporting: (@Composable () -> Unit)?,
) {
    val title = topicTitle(group.topic)
    ListItem(
        selected = selected && LocalShowsDetailBesideList.current,
        onClick = onOpen,
        modifier = modifier,
        shapes = animatedSegmentedShapes(index, count),
        colors = ListItemDefaults.segmentedColors(),
        leadingContent = {
            Icon(topicIcon(group.topic.takeIf { title != null }), contentDescription = null)
        },
        supportingContent = supporting,
        trailingContent = { Text(shortTime(time), style = MaterialTheme.typography.labelMedium) },
    ) {
        Text(
            text = if (title != null) stringResource(title) else group.topic,
            style = LocalTextStyle.current.ltrContent(title == null),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * What the records of a row did, and on how many days or in how many hours
 * of [range]: "Requested · on 4 of 7 days". How often an app did something
 * says more than how many calls it took, which depends on how the app is
 * written. For lookups of other apps, how many apps were asked about; for
 * the clipboard, which way it went; for sensors, which ones. An access the
 * system always refused is marked as such, but not as an error: the refusal
 * protected the data.
 */
@Composable
internal fun TopicSummary(group: TopicGroup, range: TimeRange) {
    val asked = remember(group) { appsAsked(group) }
    val source = if (group.fromIsolated) stringResource(R.string.source_isolated) + stringResource(R.string.time_separator) else ""
    val detail = topicRecordsSummary(group.topic, remember(group) { group.records }, SummaryCounts.NONE)
    if (!group.obtained && !group.onlyWritten) {
        val refused = detail ?: stringResource(if (group.done == Done.RAN) R.string.outcome_not_run else R.string.outcome_denied)
        // How often may not fit on one line with large text.
        DeniedText(source + withFrequency(refused, group.deniedOn, range), wrap = true)
        return
    }
    val done = detail ?: appsAskedSummary(group, asked) ?: groupDoneVerb(group)
    // The clipboard's directions, the sensors' names and how often may take a second line.
    Text(source + withFrequency(done, group.allowedOn, range), maxLines = 2, overflow = TextOverflow.Ellipsis)
}

/** "Read 3 times", "Looked up 12 apps" and the like, for the page of one record, which tells each access. */
@Composable
internal fun outcome(group: TopicGroup): String {
    group.clipboard?.let { counts -> clipboardSummary(counts, SummaryCounts.FULL).ifEmpty { null }?.let { return it } }
    topicRecordsSummary(group.topic, remember(group) { group.records }, SummaryCounts.FULL)?.let { return it }
    appsAskedSummary(group, remember(group) { appsAsked(group) })?.let { return it }
    val times = group.tally.obtained
    val kind = group.observed.map { it.action }.distinct().singleOrNull()
    if (!group.fromPermissions && kind in ACTION_TIMES_KINDS) {
        val viaProvider = group.observed.all { it.viaProvider }
        val locale = LocalLocale.current.platformLocale
        val formatted = remember(locale, times) { NumberFormat.getIntegerInstance(locale).format(times) }
        return stringResource(R.string.timeline_action_times, actionLabel(kind!!, viaProvider), formatted)
    }
    return pluralStringResource(group.done.counted, times.pluralSelector(), times)
}

@Composable
private fun groupDoneVerb(group: TopicGroup): String {
    val kind = group.observed.map { it.action }.distinct().singleOrNull()
    if (!group.fromPermissions && kind in ACTION_TIMES_KINDS) {
        return actionLabel(kind!!, group.observed.all { it.viaProvider })
    }
    return stringResource(group.done.verb)
}

/** "Looked up 12 apps" and the like, or null when the records are not lookups of [asked] apps. */
@Composable
private fun appsAskedSummary(group: TopicGroup, asked: Int): String? {
    if (asked == 0) return null
    val plural = when (group.topic) {
        ROOT_CHECK -> R.plurals.root_apps_asked
        APP_PROBE -> R.plurals.absent_apps_asked
        else -> R.plurals.apps_asked
    }
    return pluralStringResource(plural, asked, asked)
}

/**
 * What the records of a group say was done, which differs by how it was
 * observed: a file was read, a service was only seen being asked.
 */
private enum class Done(@StringRes val verb: Int, @PluralsRes val counted: Int) {
    /** The system's own records say the permission was used, or several actions combined. */
    USED(R.string.action_used, R.plurals.total_used),
    QUERIED(R.string.action_query, R.plurals.timeline_queried_times),
    REQUESTED(R.string.action_call, R.plurals.total_requested),
    CONNECTED(R.string.action_connect, R.plurals.total_contacted),
    RAN(R.string.action_exec, R.plurals.total_ran),
    READ(R.string.action_read, R.plurals.total_allowed),
}

private val ACTION_TIMES_KINDS = setOf(Action.WRITE, Action.READ_WRITE, Action.LIST, Action.PROBE, Action.WATCH)

private val TopicGroup.done: Done
    get() {
        val kind = observed.map { it.action }.distinct().singleOrNull()
        return when {
            fromPermissions -> Done.USED
            kind == Action.QUERY -> Done.QUERIED
            kind == Action.CALL -> Done.REQUESTED
            kind == Action.CONNECT -> Done.CONNECTED
            kind == Action.EXEC -> Done.RAN
            kind == Action.READ -> Done.READ
            else -> Done.USED
        }
    }

/**
 * Text about a refused access, with a "blocked" icon so it is not told apart
 * by color alone. One line unless it may [wrap].
 */
@Composable
internal fun DeniedText(text: String, modifier: Modifier = Modifier, wrap: Boolean = false) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = if (wrap) Alignment.Top else Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Outlined.Block,
            contentDescription = null,
            // Centered on the first line of wrapped text.
            modifier = (if (wrap) Modifier.padding(top = 2.dp) else Modifier).size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (wrap) Int.MAX_VALUE else 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
