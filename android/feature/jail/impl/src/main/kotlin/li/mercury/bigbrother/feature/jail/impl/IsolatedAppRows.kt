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

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.ui.AppIcon
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.StatusLine
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.appLabelStyle
import li.mercury.bigbrother.core.ui.appNameWithUser
import li.mercury.bigbrother.core.ui.namedListForms
import li.mercury.bigbrother.core.ui.relativeTime
import li.mercury.bigbrother.core.ui.shortTime
import li.mercury.bigbrother.core.ui.title
import li.mercury.bigbrother.core.ui.R as UiR

/** The most kinds of data a row spells out before counting the rest. */
private const val NAMED_REQUESTS = 4

/** The apps by what there is to say about them, each once. */
internal fun LazyListScope.appSections(
    sections: JailSections,
    summary: @Composable (SandboxedApp) -> StatusLine?,
    nowMillis: Long,
    selectedUid: Int?,
    selectable: Boolean,
    onOpenApp: (IsolatedApp) -> Unit,
) {
    val (newlyIsolated, requesting, others) = sections
    if (newlyIsolated.isNotEmpty()) {
        sectionHeader("newly_isolated", R.string.jail_section_newly_isolated) { newlyIsolated.size.toString() }
        itemsIndexed(newlyIsolated, key = { _, app -> app.app.uid }, contentType = { _, _ -> "isolated-app" }) { index, app ->
            val age = app.app.autoIsolatedAt?.let { stringResource(R.string.jail_auto_isolated_age, relativeTime(it, nowMillis)) }
            val line = summary(app.app)
            val text = listOfNotNull(age, line?.text).joinToString(stringResource(R.string.jail_summary_separator))
            IsolatedAppRow(app, StatusLine(text, problem = line?.problem == true), index, newlyIsolated.size, selectedUid, selectable, onOpenApp)
        }
    }
    if (requesting.isNotEmpty()) {
        sectionHeader("requests", R.string.jail_section_requests) { stringResource(UiR.string.range_week) }
        itemsIndexed(requesting, key = { _, request -> request.app.app.uid }, contentType = { _, _ -> "isolated-app" }) { index, request ->
            val app = request.app
            IsolatedAppRow(
                app = app,
                supporting = summary(app.app),
                index = index,
                count = requesting.size,
                selectedUid = selectedUid,
                selectable = selectable,
                onOpenApp = onOpenApp,
                asked = namedListForms(request.items.map { stringResource(it.title) }, most = NAMED_REQUESTS),
                trailing = shortTime(request.last),
            )
        }
    }
    if (others.isNotEmpty()) {
        val title = if (newlyIsolated.isEmpty() && requesting.isEmpty()) UiR.string.isolated_apps else R.string.jail_section_other_isolated
        sectionHeader("isolated", title) { others.size.toString() }
        itemsIndexed(others, key = { _, app -> app.app.uid }, contentType = { _, _ -> "isolated-app" }) { index, app ->
            IsolatedAppRow(app, summary(app.app), index, others.size, selectedUid, selectable, onOpenApp)
        }
    }
}

private fun LazyListScope.sectionHeader(key: String, @StringRes title: Int, trailing: @Composable () -> String) {
    item(key = key, contentType = "section") {
        SectionHeader(stringResource(title), Modifier.animatedRow(this, MaterialTheme.motionScheme), trailing = trailing())
    }
}

@Composable
private fun LazyItemScope.IsolatedAppRow(
    app: IsolatedApp,
    supporting: StatusLine?,
    index: Int,
    count: Int,
    selectedUid: Int?,
    selectable: Boolean,
    onOpenApp: (IsolatedApp) -> Unit,
    asked: List<String> = emptyList(),
    trailing: String? = null,
) {
    LinkRow(
        title = appNameWithUser(app.name, app.otherUser, app.app.packageName),
        titleStyle = { appLabelStyle(app.name, app.app.packageName, app.otherUser) },
        supporting = supporting?.text,
        supportingColor = if (supporting?.problem == true) MaterialTheme.colorScheme.error else Color.Unspecified,
        onClick = { onOpenApp(app) },
        index = index,
        count = count,
        leading = { AppIcon(app.info, app.name, size = 40.dp) },
        selected = if (selectable) app.app.uid == selectedUid else null,
        modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
        trailing = trailing?.let { { Text(it, style = MaterialTheme.typography.labelMedium) } },
        supportingForms = asked,
    )
}
