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
import androidx.compose.animation.animateContentSize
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
import androidx.compose.material3.ListItem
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.model.AccessPeriod
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.ClipboardUse
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.ScreenSessionKind
import li.mercury.bigbrother.core.model.clipboardUse
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.InlineMessage
import li.mercury.bigbrother.core.ui.LoadFailureMessage
import li.mercury.bigbrother.core.ui.LocalShowsDetailBesideList
import li.mercury.bigbrother.core.ui.LocalWallClock
import li.mercury.bigbrother.core.ui.Message
import li.mercury.bigbrother.core.ui.Reveal
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.appDisplayName
import li.mercury.bigbrother.core.ui.appLabelArgument
import li.mercury.bigbrother.core.ui.appLabelStyle
import li.mercury.bigbrother.core.ui.exactDateTime
import li.mercury.bigbrother.core.ui.failureReason
import li.mercury.bigbrother.core.ui.ltrContent
import li.mercury.bigbrother.core.ui.rawTextSemantics
import li.mercury.bigbrother.core.ui.relativeTime
import li.mercury.bigbrother.core.ui.topicIcon
import li.mercury.bigbrother.core.ui.topicRecordsSummary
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

            // Records age out of the range, so a link can outlive them.
            group == null -> item(key = "gone", contentType = "empty") {
                Message(stringResource(UiR.string.empty_title), "", Modifier.animatedRow(this, MaterialTheme.motionScheme).fillParentMaxHeight(0.5f))
            }

            else -> {
                recordDetailsSection(group)
                sensorSessionsSection(state, now, onRetry)
                screenSessionsSection(state, group.topic, now, onRetry)
                recordHistorySection(state, group.fromPermissions, onRetry)
            }
        }
    }
}

private fun LazyListScope.recordDetailsSection(group: TopicGroup) {
    val details = recordDetails(group.accesses.map { it.path }, titled = topicTitle(group.topic) != null)
        .filterIsInstance<RecordDetail.Plain>()
    if (details.isNotEmpty()) {
        item(key = "details-header", contentType = "section") { SectionHeader(stringResource(R.string.record_details), Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
        item(key = "details", contentType = "details") { Details(details, Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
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

private fun LazyListScope.recordHistorySection(state: RecordUiState, fromPermissions: Boolean, onRetry: () -> Unit) {
    val periods = state.periods
    item(key = "history-header", contentType = "section") { SectionHeader(stringResource(R.string.record_history), Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
    if (state.historyFailure != null) {
        item(key = "history-failure", contentType = "history-failure") { HistoryFailure(onRetry, Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
    } else if (periods == null) {
        item(key = "history-loading", contentType = "loading") {
            BigBrotherLoadingIndicator(Modifier.animatedRow(this, MaterialTheme.motionScheme).fillMaxWidth().padding(vertical = 24.dp))
        }
    } else {
        val keys = periodKeys(periods)
        itemsIndexed(periods, key = { index, _ -> keys[index] }, contentType = { _, _ -> "period" }) { index, period ->
            PeriodItem(period, fromPermissions, index, periods.size, Modifier.animatedRow(this, MaterialTheme.motionScheme))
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

/**
 * Keys that stay with a period when newer ones are added above it, so that
 * the rows move rather than change. Periods alike in every field are told
 * apart by their order among themselves.
 */
internal fun periodKeys(periods: List<AccessPeriod>): List<String> {
    val seen = HashMap<String, Int>()
    return periods.map { period ->
        val key = with(period) { "period:$time:$action:$viaProvider:$subject" }
        val repeat = seen.merge(key, 1, Int::plus) ?: 1
        if (repeat == 1) key else "$key#$repeat"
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
                val subtitle = group?.let { stringResource(R.string.header_subtitle, appLabelArgument(app, packageName), stringResource(it.category.title)) }
                    ?: app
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

/** How often the record happened, how it ended and when last. */
@Composable
private fun Summary(group: TopicGroup, modifier: Modifier = Modifier) {
    val clock = LocalWallClock.current
    val asked = remember(group) { appsAsked(group) }
    val last = remember(group, clock) { relativeTime(group.lastSeen, clock.millis()) }
    val records = remember(group) { group.records }
    val summary = if (group.allowed == 0) {
        topicRecordsSummary(group.topic, records)
            ?: pluralStringResource(R.plurals.total_blocked, group.denied, group.denied)
    } else {
        outcome(group, group.allowed, asked)
    } + stringResource(R.string.time_separator) + last
    if (group.allowed == 0) DeniedText(summary, modifier) else Text(summary, modifier, style = MaterialTheme.typography.bodyLarge)
}

/** What exactly was accessed: commands run, addresses contacted. */
@Composable
private fun Details(details: List<RecordDetail.Plain>, modifier: Modifier = Modifier) {
    var showAll by rememberSaveable { mutableStateOf(false) }
    val shown = if (showAll) details else details.take(DETAILS_SHOWN)
    Column(
        modifier = modifier
            .fillMaxWidth()
            // Showing all grows the list rather than pushing what follows down at once.
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (detail in shown) {
                    Text(detail.text, style = MaterialTheme.typography.bodySmall.ltrContent(), fontFamily = FontFamily.Monospace)
                }
            }
        }
        Reveal(shown.size < details.size) {
            TextButton(onClick = { showAll = true }, contentPadding = PaddingValues(0.dp)) {
                Text(stringResource(R.string.show_all_details, details.size))
            }
        }
    }
}

/** What an access to the clipboard did, as a verb: "Read", "Watched", "Written". */
private val ClipboardUse.label: Int
    get() = when (this) {
        ClipboardUse.READ -> R.string.action_read
        ClipboardUse.LISTEN -> R.string.action_watch
        ClipboardUse.WRITE -> R.string.action_clipboard_write
    }

/** One access, or several in the same second. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PeriodItem(period: AccessPeriod, fromPermissions: Boolean, index: Int, count: Int, modifier: Modifier = Modifier) {
    // The system's permission records say a permission was used, not how;
    // the clipboard's say which way.
    val clipboard = period.subject?.let(::clipboardUse)
    val label = when {
        clipboard != null -> stringResource(clipboard.label)
        fromPermissions -> stringResource(R.string.action_used)
        else -> actionLabel(period.action, period.viaProvider)
    }
    ListItem(
        modifier = modifier,
        shapes = ListItemDefaults.segmentedShapes(index, count),
        colors = ListItemDefaults.segmentedColors(),
        supportingContent = {
            when {
                period.allowed == 0 -> DeniedText(stringResource(R.string.access_blocked, label, period.denied))

                period.denied > 0 -> Text(
                    stringResource(
                        R.string.access_partly_blocked,
                        label,
                        period.allowed + period.denied,
                        period.denied,
                    ),
                )

                else -> Text(stringResource(R.string.access_allowed, label, period.allowed))
            }
        },
    ) {
        Text(exactDateTime(period.time))
    }
}
