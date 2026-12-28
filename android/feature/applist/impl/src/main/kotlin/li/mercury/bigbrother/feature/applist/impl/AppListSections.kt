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

package li.mercury.bigbrother.feature.applist.impl

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.ui.AppListItem
import li.mercury.bigbrother.core.ui.DataCategory
import li.mercury.bigbrother.core.ui.DataKind
import li.mercury.bigbrother.core.ui.ExpandChevron
import li.mercury.bigbrother.core.ui.KindOutcome
import li.mercury.bigbrother.core.ui.Note
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.animatedSegmentedShapes
import li.mercury.bigbrother.core.ui.appResultForms
import li.mercury.bigbrother.core.ui.kindDetail
import li.mercury.bigbrother.core.ui.onlyWithheldPersonalData
import li.mercury.bigbrother.core.ui.outcomeOf
import li.mercury.bigbrother.core.ui.personalDataForms
import li.mercury.bigbrother.core.ui.personalDataWithheld
import li.mercury.bigbrother.core.ui.shortTime
import li.mercury.bigbrother.core.ui.withOutcome
import li.mercury.bigbrother.core.ui.R as UiR

/** What the rows of every section need beside their app. */
internal class AppRows(
    val appInfo: Map<String, AppInfo>,
    /** The kind of data the list is narrowed to. */
    val category: DataCategory?,
    val selectedUid: Int?,
    val onOpen: (AppSummary) -> Unit,
)

/** A section whose apps are all listed, under its title, if it has one. */
internal fun LazyListScope.listedSection(section: AppListSection, rows: AppRows) {
    val group = section.group
    if (group != null) {
        item(key = "header:$group", contentType = "section") {
            ListedHeader(group, section.apps.size, Modifier.animatedRow(this, MaterialTheme.motionScheme))
        }
    }
    itemsIndexed(section.apps, key = { _, app -> app.uid }, contentType = { _, _ -> "app" }) { index, app ->
        AppRow(app, group, index, section.apps.size, rows)
    }
}

@Composable
private fun ListedHeader(group: AppGroup, count: Int, modifier: Modifier = Modifier) {
    when (group) {
        AppGroup.PERSONAL -> SectionHeader(pluralStringResource(R.plurals.list_group_personal, count, count), modifier)

        AppGroup.WITHHELD -> Column(modifier) {
            SectionHeader(stringResource(UiR.string.isolated_apps), trailing = count.toString())
            Note(stringResource(UiR.string.isolated_apps_note))
        }

        else -> SectionHeader(stringResource(R.string.section_system_apps), modifier, trailing = count.toString())
    }
}

/** The apps without personal data, a row for each group, then the processes of unknown apps on their own. */
internal fun LazyListScope.foldedSections(sections: List<AppListSection>, expanded: List<AppGroup>, onToggle: (AppGroup) -> Unit, rows: AppRows) {
    val (processes, apps) = sections.partition { it.group == AppGroup.PROCESSES }
    if (apps.isNotEmpty()) {
        item(key = "header:folded", contentType = "section") {
            SectionHeader(stringResource(R.string.section_no_personal_data), Modifier.animatedRow(this, MaterialTheme.motionScheme))
        }
        foldedRows(apps, expanded, onToggle, rows)
    }
    if (processes.isNotEmpty()) {
        item(key = "gap", contentType = "gap") { Spacer(Modifier.animatedRow(this, MaterialTheme.motionScheme).height(12.dp)) }
        foldedRows(processes, expanded, onToggle, rows)
    }
}

/** Rows that expand in place to their apps; together they are one segmented group. */
private fun LazyListScope.foldedRows(sections: List<AppListSection>, expanded: List<AppGroup>, onToggle: (AppGroup) -> Unit, rows: AppRows) {
    val total = sections.sumOf { 1 + if (it.group in expanded) it.apps.size else 0 }
    var next = 0
    for (section in sections) {
        val group = section.group ?: continue
        val open = group in expanded
        val at = next
        item(key = "fold:$group", contentType = "fold") {
            FoldRow(group, section.apps.size, open, at, total, onClick = { onToggle(group) }, Modifier.animatedRow(this, MaterialTheme.motionScheme))
        }
        next++
        if (open) {
            itemsIndexed(section.apps, key = { _, app -> app.uid }, contentType = { _, _ -> "app" }) { index, app ->
                AppRow(app, group, at + 1 + index, total, rows)
            }
            next += section.apps.size
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FoldRow(group: AppGroup, count: Int, expanded: Boolean, index: Int, total: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val counted = if (group == AppGroup.PROCESSES) R.plurals.process_count else UiR.plurals.app_count
    ListItem(
        onClick = onClick,
        // Screen readers say from the action whether the row is expanded.
        modifier = modifier.semantics {
            val toggle = {
                onClick()
                true
            }
            if (expanded) collapse(action = toggle) else expand(action = toggle)
        },
        shapes = animatedSegmentedShapes(index, total),
        colors = ListItemDefaults.segmentedColors(),
        leadingContent = { ShapedIcon(group.icon) },
        supportingContent = { Text(pluralStringResource(counted, count, count)) },
        trailingContent = { ExpandChevron(expanded) },
    ) {
        Text(stringResource(group.title))
    }
}

private val AppGroup.title: Int
    get() = when (this) {
        AppGroup.TRACKING -> DataKind.Tracking.title
        AppGroup.DEVICE -> DataKind.DeviceFacts.title
        AppGroup.PROCESSES -> UiR.string.unknown_processes
        else -> UiR.string.kinds_other
    }

private val AppGroup.icon: ImageVector
    get() = when (this) {
        AppGroup.TRACKING -> DataKind.Tracking.icon
        AppGroup.DEVICE -> DataKind.DeviceFacts.icon
        AppGroup.PROCESSES -> Icons.Outlined.Terminal
        else -> Icons.Outlined.Apps
    }

/** What an app got, without what the [group] it is listed in says already. */
@Composable
private fun resultIn(group: AppGroup?, app: AppSummary): List<String> = when (group) {
    AppGroup.WITHHELD -> personalDataForms(app.personalDataWithheld())
    AppGroup.TRACKING -> kindDetail(app, DataKind.Tracking)
    AppGroup.DEVICE -> kindDetail(app, DataKind.DeviceFacts)
    else -> appResultForms(app)
}

/** What an app got of the one kind of data the list is narrowed to. */
@Composable
private fun resultOf(category: DataCategory, app: AppSummary): List<String> {
    val kind = DataKind.of(category.name)
    val detail = kindDetail(app, kind)
    return when (app.outcomeOf(kind)) {
        KindOutcome.WITHHELD -> withOutcome(detail, stringResource(UiR.string.summary_isolated))

        // Files say themselves that they were not read.
        KindOutcome.NOT_OBTAINED if kind != DataKind.Files -> withOutcome(detail, stringResource(UiR.string.not_obtained))

        else -> detail
    }
}

@Composable
private fun LazyItemScope.AppRow(app: AppSummary, group: AppGroup?, index: Int, count: Int, rows: AppRows) {
    AppListItem(
        app = app,
        info = rows.appInfo[app.packageName],
        supporting = rows.category?.let { resultOf(it, app) } ?: resultIn(group, app),
        trailing = shortTime(app.lastSeen),
        index = index,
        count = count,
        selected = app.uid == rows.selectedUid,
        isolated = rows.category?.let { app.outcomeOf(DataKind.of(it.name)) == KindOutcome.WITHHELD } ?: app.onlyWithheldPersonalData,
        onClick = { rows.onOpen(app) },
        modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
    )
}
