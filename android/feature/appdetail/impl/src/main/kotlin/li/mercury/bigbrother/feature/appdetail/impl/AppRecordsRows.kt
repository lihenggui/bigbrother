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

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.core.ui.LocalShowsDetailBesideList
import li.mercury.bigbrother.core.ui.Reveal
import li.mercury.bigbrother.core.ui.animatedSegmentedShapes
import li.mercury.bigbrother.core.ui.formatClockSpan
import li.mercury.bigbrother.core.ui.formatClockTime
import li.mercury.bigbrother.core.ui.formatDateWithWeekday
import li.mercury.bigbrother.core.ui.formatShortZoneOffset
import li.mercury.bigbrother.core.ui.ltrContent
import li.mercury.bigbrother.core.ui.topicIcon
import li.mercury.bigbrother.core.ui.topicTitle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import li.mercury.bigbrother.core.ui.R as UiR

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AppTimelineItemRow(
    item: AppTimelineItem,
    zone: ZoneId,
    today: LocalDate,
    selectedEntryId: String?,
    onOpen: (TimelineRow) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (item) {
        is AppTimelineItem.Day -> Text(
            text = timelineDayLabel(item.dayStart, zone, today),
            style = MaterialTheme.typography.titleMediumEmphasized,
            modifier = modifier
                .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
                .semantics { heading() },
        )

        is AppTimelineItem.Hour -> TimelineHourHeader(item, zone, modifier)

        is AppTimelineItem.Entry -> TimelineKindRow(item.row, item.index, item.count, zone, selectedEntryId == item.row.id, onOpen, modifier)

        is AppTimelineItem.DeviceFacts -> DeviceFactsRow(item, zone, selectedEntryId, onOpen, modifier)
    }
}

@Composable
private fun TimelineHourHeader(item: AppTimelineItem.Hour, zone: ZoneId, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val clock = formatClockTime(context, Instant.ofEpochSecond(item.hourStart), zone = zone)
    Text(
        text = if (item.showOffset) "$clock (${formatShortZoneOffset(item.offset)})" else clock,
        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = TABULAR_FIGURES),
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

/** One kind of data in one hour: how often, what informs beyond that, and from when to when. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TimelineKindRow(
    row: TimelineRow,
    index: Int,
    count: Int,
    zone: ZoneId,
    selected: Boolean,
    onOpen: (TimelineRow) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val time = remember(row, zone, context) {
        formatClockSpan(context, Instant.ofEpochSecond(row.firstSeen), Instant.ofEpochSecond(row.lastSeen), zone)
    }
    val title = rowTitle(row.kind)
    val shapes = animatedSegmentedShapes(index, count)
    val leading: @Composable () -> Unit = { Icon(rowIcon(row.kind), contentDescription = null) }
    val trailing: @Composable () -> Unit = {
        Text(
            text = time,
            // A span wraps in large text rather than crowd out the title.
            modifier = Modifier.widthIn(max = 112.dp),
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = TABULAR_FIGURES),
            textAlign = TextAlign.End,
        )
    }
    val supporting: @Composable () -> Unit = { RowSupporting(row) }
    val headline: @Composable () -> Unit = {
        Text(
            text = title ?: (row.kind as TimelineKind.Topic).topic.orEmpty(),
            style = LocalTextStyle.current.ltrContent(title == null),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (row.kind is TimelineKind.Topic && row.kind.topic == null) {
        // Nothing is known of it to open.
        ListItem(modifier, leadingContent = leading, supportingContent = supporting, trailingContent = trailing, shapes = shapes, colors = ListItemDefaults.segmentedColors(), content = headline)
    } else {
        ListItem(
            selected = selected && LocalShowsDetailBesideList.current,
            onClick = { onOpen(row) },
            modifier = modifier,
            leadingContent = leading,
            supportingContent = supporting,
            trailingContent = trailing,
            shapes = shapes,
            colors = ListItemDefaults.segmentedColors(),
            content = headline,
        )
    }
}

/** What an app asked about the device and its environment in one hour, which opens to a row for each kind. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DeviceFactsRow(
    item: AppTimelineItem.DeviceFacts,
    zone: ZoneId,
    selectedEntryId: String?,
    onOpen: (TimelineRow) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val count = if (expanded) item.count + item.rows.size else item.count
    Column(modifier) {
        KindsRow(
            title = stringResource(UiR.string.kinds_device),
            icon = DataCategory.DEVICE_PROFILE.icon,
            supporting = { Text(itemCount(item.rows.size)) },
            expanded = expanded,
            index = item.index,
            count = count,
            onClick = { expanded = !expanded },
        )
        Reveal(expanded) {
            Column {
                item.rows.forEachIndexed { index, row ->
                    TimelineKindRow(
                        row = row,
                        index = item.count + index,
                        count = item.count + item.rows.size,
                        zone = zone,
                        selected = selectedEntryId == row.id,
                        onOpen = onOpen,
                        modifier = Modifier.padding(top = ListItemDefaults.SegmentedGap),
                    )
                }
            }
        }
    }
}

/** Null for a path, which is its own title. */
@Composable
private fun rowTitle(kind: TimelineKind): String? = when (kind) {
    TimelineKind.Files -> stringResource(R.string.files_title)
    TimelineKind.Media -> stringResource(R.string.group_media)
    is TimelineKind.Topic -> if (kind.topic == null) stringResource(kind.category.title) else topicTitle(kind.topic)?.let { stringResource(it) }
}

private fun rowIcon(kind: TimelineKind): ImageVector = when (kind) {
    TimelineKind.Files -> Icons.Outlined.Folder
    TimelineKind.Media -> Icons.Outlined.PhotoLibrary
    is TimelineKind.Topic -> topicIcon(kind.topic)
}

@Composable
private fun timelineDayLabel(dayStart: Long, zone: ZoneId, today: LocalDate): String {
    val instant = Instant.ofEpochSecond(dayStart)
    val day = instant.atZone(zone).toLocalDate()
    return when (day) {
        today -> stringResource(R.string.timeline_today)
        today.minusDays(1) -> stringResource(R.string.timeline_yesterday)
        else -> formatDateWithWeekday(LocalContext.current, instant, zone)
    }
}

private const val TABULAR_FIGURES = "tnum"
