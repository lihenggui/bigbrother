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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.designsystem.icon.CageIcons
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.ui.ContentKind
import li.mercury.bigbrother.core.ui.DataKind
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.FirstFittingLine
import li.mercury.bigbrother.core.ui.InlineMessage
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.appDisplayName
import li.mercury.bigbrother.core.ui.appLabelArgument
import li.mercury.bigbrother.core.ui.appNameWithUser
import li.mercury.bigbrother.core.ui.namedListForms
import li.mercury.bigbrother.core.ui.otherUser
import li.mercury.bigbrother.core.ui.R as UiR

/** Where the parts of the overview lead. */
internal class OverviewActions(val onOpenKind: (DataKind) -> Unit, val onOpenApps: () -> Unit, val onOpenJail: () -> Unit)

/** The most apps a row names before it counts the rest. */
private const val APPS_NAMED = 4

/**
 * The kinds of data obtained, or, when nothing at all was recorded in the
 * range, a message; another range can fade from one to the other.
 */
@Composable
internal fun Kinds(summary: OverviewSummary, appInfo: Map<String, AppInfo>, columns: Int, actions: OverviewActions) {
    FadeThrough(
        state = summary,
        kind = { if (it.hasRecords) ContentKind.Content else ContentKind.Empty },
    ) { shown ->
        if (!shown.hasRecords) {
            // The column scrolls, so the message must not: see InlineMessage.
            InlineMessage(stringResource(UiR.string.empty_title), "", Modifier.padding(top = 24.dp))
            return@FadeThrough
        }
        val aside = shown.isolated.isNotEmpty() || shown.other.isNotEmpty()
        if (columns > 1 && shown.personal.isNotEmpty() && aside) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(columns - 1f)) { PersonalData(shown, appInfo, columns - 1, actions) }
                Column(Modifier.weight(1f)) { JailAndOther(shown, appInfo, columns = 1, actions) }
            }
        } else {
            Column {
                PersonalData(shown, appInfo, columns, actions)
                JailAndOther(shown, appInfo, columns, actions)
            }
        }
    }
}

@Composable
private fun PersonalData(summary: OverviewSummary, appInfo: Map<String, AppInfo>, columns: Int, actions: OverviewActions) {
    if (summary.personal.isEmpty()) return
    SectionHeader(stringResource(UiR.string.jail_group_personal))
    KindColumns(summary.personal, columns, actions.onOpenKind) { appNames(it, appInfo) }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun JailAndOther(summary: OverviewSummary, appInfo: Map<String, AppInfo>, columns: Int, actions: OverviewActions) {
    val isolated = summary.isolated.size
    if (isolated > 0) {
        SectionHeader(stringResource(R.string.section_jail))
        ListItem(
            onClick = actions.onOpenJail,
            shapes = ListItemDefaults.segmentedShapes(0, 1),
            colors = ListItemDefaults.segmentedColors(),
            leadingContent = {
                ShapedIcon(
                    CageIcons.Outlined,
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            },
            supportingContent = { FirstFittingLine(appNames(summary.isolated, appInfo)) },
        ) {
            Text(pluralStringResource(R.plurals.isolated_asked, isolated, isolated))
        }
    }
    if (summary.other.isNotEmpty()) {
        SectionHeader(stringResource(UiR.string.kinds_other))
        KindColumns(summary.other, columns, actions.onOpenKind) { listOf(pluralStringResource(UiR.plurals.app_count, it.size, it.size)) }
    }
}

/** The kinds in [columns] segmented groups side by side, filled column by column. */
@Composable
private fun KindColumns(kinds: List<KindOverview>, columns: Int, onOpen: (DataKind) -> Unit, supporting: @Composable (List<AppSummary>) -> List<String>) {
    val chunks = kinds.chunked((kinds.size + columns - 1) / columns)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        chunks.forEach { chunk ->
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            ) {
                chunk.forEachIndexed { index, overview ->
                    KindRow(overview.kind, supporting(overview.apps), index, chunk.size) { onOpen(overview.kind) }
                }
            }
        }
        // Keeps the last column as wide as the others when there are fewer chunks.
        repeat(columns - chunks.size) { Spacer(Modifier.weight(1f)) }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun KindRow(kind: DataKind, supporting: List<String>, index: Int, count: Int, onClick: () -> Unit) {
    ListItem(
        onClick = onClick,
        shapes = ListItemDefaults.segmentedShapes(index, count),
        colors = ListItemDefaults.segmentedColors(),
        leadingContent = { ShapedIcon(kind.icon) },
        supportingContent = { FirstFittingLine(supporting) },
    ) {
        Text(stringResource(kind.title))
    }
}

/** The names of the first [apps] and how many more, in each length of [namedListForms]. */
@Composable
private fun appNames(apps: List<AppSummary>, appInfo: Map<String, AppInfo>): List<String> {
    val names = apps.take(APPS_NAMED).map { app ->
        val name = appDisplayName(app, appInfo[app.packageName])
        app.otherUser?.let { appNameWithUser(name, it, app.packageName) } ?: appLabelArgument(name, app.packageName)
    }
    return namedListForms(names, total = apps.size, most = APPS_NAMED)
}
