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

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.ScreenSessionKind
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.InlineMessage
import li.mercury.bigbrother.core.ui.LoadFailureMessage
import li.mercury.bigbrother.core.ui.LocalShowsDetailBesideList
import li.mercury.bigbrother.core.ui.LocalWallClock
import li.mercury.bigbrother.core.ui.Message
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.SummaryCounts
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.appDisplayName
import li.mercury.bigbrother.core.ui.appLabelArgument
import li.mercury.bigbrother.core.ui.appLabelStyle
import li.mercury.bigbrother.core.ui.clipboardSummary
import li.mercury.bigbrother.core.ui.failureReason
import li.mercury.bigbrother.core.ui.label
import li.mercury.bigbrother.core.ui.ltrContent
import li.mercury.bigbrother.core.ui.pluralSelector
import li.mercury.bigbrother.core.ui.rawTextSemantics
import li.mercury.bigbrother.core.ui.relativeTime
import li.mercury.bigbrother.core.ui.topicIcon
import li.mercury.bigbrother.core.ui.topicTitle
import li.mercury.bigbrother.core.ui.R as UiR

/**
 * One kind of data an app accessed: what exactly, when it last happened and
 * each time it did. Shown in a bottom sheet over the app's page in compact
 * windows, and as a pane beside it in wider ones.
 */
@Composable
fun RecordScreen(uid: Int, packageName: String, onClose: () -> Unit, viewModel: RecordViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    RecordScreen(uiState, uid, packageName, onClose, viewModel::retry)
}

/** Details listed before the rest are asked for. */
private const val DETAILS_SHOWN = 8

/** Properties listed before the rest are asked for: each takes two lines. */
private const val PROPERTIES_SHOWN = 5

/** Periods up to which every group's are shown open. */
private const val SESSIONS_SHOWN_OPEN = 12

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RecordScreen(
    state: RecordUiState,
    uid: Int,
    packageName: String,
    onClose: () -> Unit,
    onRetry: () -> Unit,
) {
    val group = state.group
    val clock = LocalWallClock.current
    // Sessions still going are counted up to when they were loaded.
    val now = remember(state.sensorSessions, state.screenSessions, clock) { clock.millis() / 1000 }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    // As a pane it reaches the top of the window, under the status bar; in a
    // bottom sheet it starts below it.
    val top = if (LocalShowsDetailBesideList.current) Modifier.statusBarsPadding() else Modifier
    var showAllDetails by rememberSaveable { mutableStateOf(false) }
    LazyColumn(
        modifier = top,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp + bottom),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        item(key = "header", contentType = "record-header") {
            Header(state, uid, packageName, onClose, Modifier.animatedRow(this, MaterialTheme.motionScheme))
        }
        when {
            state.failure != null -> item(key = "failure", contentType = "failure") {
                LoadFailureMessage(state.failure, onRetry, Modifier.animatedRow(this, MaterialTheme.motionScheme).fillParentMaxHeight(0.5f))
            }

            !state.loaded -> item(key = "loading", contentType = "loading") {
                BigBrotherLoadingIndicator(Modifier.animatedRow(this, MaterialTheme.motionScheme).fillMaxWidth().padding(vertical = 48.dp))
            }

            // Records age out of the range, so a link can outlive them; never claim empty when truncated.
            group == null -> item(key = "gone", contentType = "empty") {
                val message = stringResource(if (state.truncated) R.string.results_truncated else UiR.string.empty_title)
                Message(message, "", Modifier.animatedRow(this, MaterialTheme.motionScheme).fillParentMaxHeight(0.5f))
            }

            else -> {
                recordDetailsSection(state.details, showAllDetails, onShowAll = { showAllDetails = true })
                sensorSessionsSection(state, now, onRetry)
                screenSessionsSection(state, group.topic, now, onRetry)
                recordHistorySection(state, onRetry)
            }
        }
    }
}

private fun LazyListScope.recordDetailsSection(
    details: List<RecordDetail>,
    showAll: Boolean,
    onShowAll: () -> Unit,
) {
    if (details.isEmpty()) return
    val limit = if (details.any { it is RecordDetail.Property }) PROPERTIES_SHOWN else DETAILS_SHOWN
    val shown = if (showAll) details else details.take(limit)
    item(key = "details-header", contentType = "section") {
        SectionHeader(stringResource(R.string.record_details), Modifier.animatedRow(this, MaterialTheme.motionScheme))
    }
    itemsIndexed(shown, key = { index, detail -> "detail:$index:${detail.hashCode()}" }, contentType = { _, _ -> "detail" }) { _, detail ->
        SelectionContainer(
            modifier = Modifier
                .animatedRow(this, MaterialTheme.motionScheme)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 1.dp),
        ) {
            Detail(detail)
        }
    }
    if (shown.size < details.size) {
        item(key = "details-more", contentType = "action") {
            TextButton(
                onClick = onShowAll,
                contentPadding = PaddingValues(0.dp),
                modifier = Modifier
                    .animatedRow(this, MaterialTheme.motionScheme)
                    .padding(horizontal = 16.dp),
            ) {
                Text(stringResource(R.string.show_all_details, details.size))
            }
        }
    }
}

/** Periods of a kind could not be loaded, though the record itself could. */
private fun LazyListScope.periodsFailure(key: String, @StringRes title: Int, failure: LoadFailure, onRetry: () -> Unit) {
    item(key = key, contentType = "failure") {
        InlineMessage(
            title = stringResource(title),
            body = failureReason(failure),
            modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
            actionLabel = stringResource(UiR.string.retry),
            onAction = onRetry,
        )
    }
}

private fun LazyListScope.sensorSessionsSection(state: RecordUiState, now: Long, onRetry: () -> Unit) {
    val sessions = state.sensorSessions
    if (state.sensorSessionsFailure != null) {
        periodsFailure("sensors-failure", R.string.sensor_sessions, state.sensorSessionsFailure, onRetry)
    } else if (!sessions.isNullOrEmpty()) {
        val groups = groupSessions(sessions)
        // A few are shown open; many, each sensor folded.
        val open = sessions.size <= SESSIONS_SHOWN_OPEN
        item(key = "sensors-header", contentType = "section") { SectionHeader(stringResource(R.string.sensor_sessions), Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
        for (sensorGroup in groups) {
            item(key = "sensor:${sensorGroup.sensor}", contentType = "period-group") {
                SensorGroup(sensorGroup, now, initiallyExpanded = open, modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(bottom = 8.dp))
            }
        }
        item(key = "sensors-note", contentType = "note") {
            PeriodsNote(stringResource(R.string.sensor_sessions_note), Modifier.animatedRow(this, MaterialTheme.motionScheme))
        }
    }
}

private fun LazyListScope.screenSessionsSection(state: RecordUiState, topic: String, now: Long, onRetry: () -> Unit) {
    val kind = screenSessionKind(topic) ?: return
    val sessions = state.screenSessions
    if (state.screenSessionsFailure != null) {
        periodsFailure("screen-failure", R.string.screen_sessions, state.screenSessionsFailure, onRetry)
        return
    }
    val screen = sessions?.let { screenPeriods(kind, it) }
    if (screen == null || screen.isEmpty) return
    item(key = "screen-header", contentType = "section") { SectionHeader(stringResource(R.string.screen_sessions), Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
    if (screen.capturesWithoutAsking) {
        item(key = "screen-grant", contentType = "note") { CaptureWithoutAskingNotice(Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
    }
    if (screen.periods.isNotEmpty()) {
        item(key = "screen:${kind.id}", contentType = "period-group") {
            ScreenGroup(
                screen,
                now,
                initiallyExpanded = screen.periods.size <= SESSIONS_SHOWN_OPEN,
                modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(bottom = 8.dp),
            )
        }
        if (kind == ScreenSessionKind.DISPLAY) {
            item(key = "screen-note", contentType = "note") {
                PeriodsNote(stringResource(R.string.virtual_display_note), Modifier.animatedRow(this, MaterialTheme.motionScheme))
            }
        }
    }
}

private fun LazyListScope.recordHistorySection(state: RecordUiState, onRetry: () -> Unit) {
    val runs = state.runs
    item(key = "history-header", contentType = "section") { SectionHeader(stringResource(R.string.record_history), Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
    if (state.historyFailure != null) {
        item(key = "history-failure", contentType = "history-failure") { HistoryFailure(onRetry, Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
    } else if (runs == null) {
        item(key = "history-loading", contentType = "loading") {
            BigBrotherLoadingIndicator(Modifier.animatedRow(this, MaterialTheme.motionScheme).fillMaxWidth().padding(vertical = 24.dp))
        }
    } else {
        // A run is known by its first access, which newer ones do not change.
        itemsIndexed(runs, key = { _, run -> "run:${run.start}" }, contentType = { _, _ -> "run" }) { index, run ->
            AccessRunItem(
                run = run,
                shapes = ListItemDefaults.segmentedShapes(index, runs.size),
                modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
                highlighted = index == state.highlightedRunIndex,
                highlightedTime = state.highlightedTimestamp.takeIf { index == state.highlightedRunIndex },
            )
        }
        if (state.partialHistory) {
            item(key = "partial", contentType = "note") {
                Text(
                    text = stringResource(R.string.record_history_partial),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }
}

/** The history could not be loaded, though the record itself could. */
@Composable
private fun HistoryFailure(onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(UiR.string.error_title),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRetry) { Text(stringResource(UiR.string.retry)) }
    }
}

/** What the record is, whose, how often and when last; and a way to close it. */
@Composable
private fun Header(state: RecordUiState, uid: Int, packageName: String, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val group = state.group
    Column(modifier.padding(start = 8.dp, top = 8.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            val title = group?.let { topicTitle(it.topic) }
            ShapedIcon(topicIcon(group?.topic?.takeIf { title != null }), size = 48.dp, iconSize = 24.dp)
            Column(Modifier.weight(1f)) {
                Text(
                    text = when {
                        title != null -> stringResource(title)
                        group != null -> group.topic
                        else -> ""
                    },
                    style = MaterialTheme.typography.titleLarge.ltrContent(title == null),
                )
                val app = appDisplayName(AppSummary(uid, packageName, emptyMap(), 0), state.appInfo)
                val baseSubtitle = group?.let { stringResource(R.string.header_subtitle, appLabelArgument(app, packageName), stringResource(it.category.title)) }
                    ?: app
                val subtitle = if (state.fromFocusedPeriod) {
                    baseSubtitle + stringResource(UiR.string.dot_separator) + stringResource(state.range.label)
                } else {
                    baseSubtitle
                }
                val style = MaterialTheme.typography.bodyMedium
                Text(
                    subtitle,
                    modifier = Modifier.rawTextSemantics(subtitle),
                    style = if (group == null) style.appLabelStyle(app, packageName) else style,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onClose) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.close))
            }
        }
        // The summary arrives with the record; the header grows to make room
        // for it. It carries its own gap, so that there is none without it.
        FadeThrough(group, kind = { it != null }) { shown -> shown?.let { Summary(it, Modifier.padding(top = 12.dp)) } }
    }
}

/** How often the record happened, how it ended and when last; and when the app last got something, if isolated since. */
@Composable
private fun Summary(group: TopicGroup, modifier: Modifier = Modifier) {
    val clock = LocalWallClock.current
    val tally = group.tally
    val last = remember(group, clock) { relativeTime(group.lastSeen, clock.millis()) }
    val refusedOnly = !group.obtained && !group.withheld && !group.onlyWritten
    val what = when {
        refusedOnly && group.clipboard != null -> clipboardSummary(group.clipboard, SummaryCounts.FULL)

        refusedOnly -> pluralStringResource(R.plurals.total_blocked, tally.refused.pluralSelector(), tally.refused)

        // How many of the accesses came after the last that was not withheld is not known.
        group.withheldSince || (!group.obtained && group.withheld && tally.withheld == 0L) -> stringResource(R.string.withheld)

        group.withheld && !group.obtained -> withheldText(times(tally.withheld), tally.refused)

        // The clipboard's words tell of its refusals themselves.
        else -> tallyText(outcome(group), if (group.clipboard == null) tally.refused else 0L, tally.withheld)
    }
    val separator = stringResource(R.string.time_separator)
    val summary = (if (group.fromIsolated) stringResource(R.string.source_isolated) + separator else "") + what + separator + last
    Column(modifier) {
        if (refusedOnly) DeniedText(summary, wrap = true) else Text(summary, style = MaterialTheme.typography.bodyLarge)
        // Withheld since, so the last access got nothing.
        group.lastObtained?.takeIf { group.withheldSince }?.let { time ->
            val obtained = remember(time, clock) { relativeTime(time, clock.millis()) }
            Text(
                stringResource(R.string.last_obtained, obtained),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** A detail as recorded; a property or known item shows its name first, apps show package and install state. */
@Composable
private fun Detail(detail: RecordDetail) {
    when (detail) {
        is RecordDetail.Labeled -> Text(
            text = stringResource(detail.labelRes),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(vertical = 2.dp),
        )

        is RecordDetail.App -> Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = detail.packageName,
                style = MaterialTheme.typography.bodySmall.ltrContent(),
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f),
            )
            if (detail.absent) {
                Text(
                    text = stringResource(R.string.detail_app_not_installed),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        is RecordDetail.Property -> {
            val name = propertyName(detail.property)
            Column(if (name != null) Modifier.padding(vertical = 4.dp) else Modifier) {
                if (name != null) Text(stringResource(name), style = MaterialTheme.typography.bodyLarge)
                Text(
                    detail.property,
                    style = MaterialTheme.typography.bodySmall.ltrContent(),
                    fontFamily = FontFamily.Monospace,
                    color = if (name != null) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified,
                )
            }
        }

        is RecordDetail.Plain -> Text(
            detail.text,
            style = MaterialTheme.typography.bodySmall.ltrContent(),
            fontFamily = FontFamily.Monospace,
        )
    }
}
