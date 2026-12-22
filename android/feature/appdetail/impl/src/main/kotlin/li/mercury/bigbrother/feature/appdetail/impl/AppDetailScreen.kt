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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.ui.AppIcon
import li.mercury.bigbrother.core.ui.AppPageTopBar
import li.mercury.bigbrother.core.ui.LocalShowsDetailBesideList
import li.mercury.bigbrother.core.ui.LocalWallClock
import li.mercury.bigbrother.core.ui.OpenFileResult
import li.mercury.bigbrother.core.ui.Pop
import li.mercury.bigbrother.core.ui.appDisplayName
import li.mercury.bigbrother.core.ui.appLabelStyle
import li.mercury.bigbrother.core.ui.appNameWithUser
import li.mercury.bigbrother.core.ui.failureReason
import li.mercury.bigbrother.core.ui.openFile
import java.time.LocalDate
import java.time.ZoneId

/**
 * Everything one app accessed, on one page: its files first, then each kind
 * of private data, then what the app is. Rows open the detail: the file
 * browser, or the record of one kind of data.
 */
@Composable
fun AppDetailScreen(
    focusCategory: String?,
    openRecord: String?,
    onBack: () -> Unit,
    onOpenFiles: OpenAppFilesCallback,
    onOpenRecord: OpenAppRecordCallback,
    onRangeChange: () -> Unit,
    onOpenJail: (packageName: String) -> Unit,
    viewModel: AppDetailViewModel,
) {
    val (currentZone, today) = rememberSystemZoneAndDay()
    val zoneState = rememberUpdatedState(currentZone)
    val initialPresentation = remember(viewModel, currentZone) {
        AppDetailPresentation(viewModel.uiState.value, currentZone)
    }
    val presentation by remember(viewModel) {
        viewModel.present(snapshotFlow { zoneState.value })
    }.collectAsStateWithLifecycle(initialValue = initialPresentation)
    val uiState = presentation.state
    val action = uiState.jailAction
    val openJail by rememberUpdatedState(onOpenJail)
    LaunchedEffect(action) {
        if (action is JailAction.Open) {
            viewModel.dismissJailAction()
            openJail(action.packageName)
        }
    }
    FileAccessResultEffect(uiState.fileAccessResult, viewModel::onFileAccessHandled)
    var selectedTimelineEntryId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(openRecord) {
        if (openRecord == null) selectedTimelineEntryId = null
    }
    // Callbacks that captured the whole state would change, and recompose
    // every row, with each page loaded.
    val shownRange = uiState.range
    val focused = uiState.timeline.focusedWindow != null
    AppDetailScreen(
        presentation = presentation,
        today = today,
        focusCategory = focusCategory,
        openRecord = openRecord,
        selectedTimelineEntryId = selectedTimelineEntryId,
        onBack = onBack,
        onRetry = viewModel::retry,
        onMode = viewModel::setMode,
        onRange = { range ->
            selectedTimelineEntryId = null
            viewModel.setRange(range)
            onRangeChange()
        },
        onSelectTimelineWindow = { window, generation ->
            selectedTimelineEntryId = null
            viewModel.selectTimelineWindow(window, generation)
            onRangeChange()
        },
        onLoadMoreTimeline = viewModel::loadMoreTimeline,
        onOpenFiles = { location, showAllAccess, targetPath, targetTimestamp, targetEndTimestamp ->
            onOpenFiles(location, shownRange, showAllAccess, focused, targetPath, targetTimestamp, targetEndTimestamp)
        },
        onOpenFile = viewModel::ensureFileAccess,
        onOpenRecord = { topic, source ->
            selectedTimelineEntryId = null
            onOpenRecord(topic, source, shownRange, false, null, null, null)
        },
        onOpenTimelineRecord = { entryId, topic, source, targetTimestamp, targetEndTimestamp ->
            selectedTimelineEntryId = entryId
            onOpenRecord(topic, source, shownRange, focused, entryId, targetTimestamp, targetEndTimestamp)
        },
        onOpenJail = onOpenJail,
        onRequestJail = viewModel::requestJail,
        onConfirmIsolation = viewModel::confirmIsolation,
        onDismissJailAction = viewModel::dismissJailAction,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppDetailScreen(
    state: AppDetailUiState,
    focusCategory: String?,
    openRecord: String?,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onRange: (TimeRange) -> Unit,
    onOpenFiles: (location: String?) -> Unit,
    onOpenRecord: (topic: String, source: String) -> Unit,
    onOpenJail: (packageName: String) -> Unit,
    onRequestJail: () -> Unit,
    onConfirmIsolation: () -> Unit,
    onDismissJailAction: () -> Unit,
    onMode: (AppDetailMode) -> Unit = {},
    onSelectTimelineWindow: (TimeWindow?) -> Unit = {},
    onLoadMoreTimeline: () -> Unit = {},
    onOpenTimelineFiles: OpenTimelineFilesCallback = { location, _, _, _, _ -> onOpenFiles(location) },
    onOpenFile: (String) -> Unit = {},
    onOpenTimelineRecord: OpenTimelineRecordCallback = { _, topic, source, _, _ -> onOpenRecord(topic, source) },
    selectedTimelineEntryId: String? = null,
) {
    val (zone, today) = rememberSystemZoneAndDay()
    val presentation = remember(state, zone) { state.present(zone) }
    AppDetailScreen(
        presentation = presentation,
        today = today,
        focusCategory = focusCategory,
        openRecord = openRecord,
        selectedTimelineEntryId = selectedTimelineEntryId,
        onBack = onBack,
        onRetry = onRetry,
        onMode = onMode,
        onRange = onRange,
        onSelectTimelineWindow = { window, _ -> onSelectTimelineWindow(window) },
        onLoadMoreTimeline = onLoadMoreTimeline,
        onOpenFiles = onOpenTimelineFiles,
        onOpenFile = onOpenFile,
        onOpenRecord = onOpenRecord,
        onOpenTimelineRecord = onOpenTimelineRecord,
        onOpenJail = onOpenJail,
        onRequestJail = onRequestJail,
        onConfirmIsolation = onConfirmIsolation,
        onDismissJailAction = onDismissJailAction,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppDetailScreen(
    presentation: AppDetailPresentation,
    today: LocalDate,
    focusCategory: String?,
    openRecord: String?,
    selectedTimelineEntryId: String?,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onMode: (AppDetailMode) -> Unit,
    onRange: (TimeRange) -> Unit,
    onSelectTimelineWindow: (TimeWindow?, Long?) -> Unit,
    onLoadMoreTimeline: () -> Unit,
    onOpenFiles: OpenTimelineFilesCallback,
    onOpenFile: (String) -> Unit,
    onOpenRecord: (topic: String, source: String) -> Unit,
    onOpenTimelineRecord: OpenTimelineRecordCallback,
    onOpenJail: (packageName: String) -> Unit,
    onRequestJail: () -> Unit,
    onConfirmIsolation: () -> Unit,
    onDismissJailAction: () -> Unit,
) {
    val state = presentation.state
    val name = appDisplayName(state.app, state.appInfo)
    var activeFileBurst by remember { mutableStateOf<AppTimelineEntry?>(null) }
    JailActionDialog(state.jailAction, name, state.app.packageName, onConfirmIsolation, onDismissJailAction)
    activeFileBurst?.let { burst ->
        TimelineFileBurstSheet(
            entry = burst,
            appName = name,
            zone = presentation.zone,
            today = today,
            onOpenFile = onOpenFile,
            onBrowseAll = {
                activeFileBurst = null
                onOpenFiles(
                    entryFileLocation(burst),
                    entryPrefersAllFiles(burst),
                    burst.samplePath,
                    burst.firstSeen,
                    burst.lastSeen,
                )
            },
            onDismiss = { activeFileBurst = null },
        )
    }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    // Grouped list items are surface-colored and sit on a tonal background,
    // which is what separates the groups.
    val background = MaterialTheme.colorScheme.surfaceContainer
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = background,
        topBar = { AppDetailTopBar(state, name, background, scrollBehavior, onBack) },
    ) { padding ->
        AppDetailList(
            presentation = presentation,
            today = today,
            padding = padding,
            focusCategory = focusCategory,
            openRecord = openRecord,
            selectedTimelineEntryId = selectedTimelineEntryId,
            onRetry = onRetry,
            onMode = onMode,
            onRange = onRange,
            onSelectTimelineWindow = onSelectTimelineWindow,
            onLoadMoreTimeline = onLoadMoreTimeline,
            onOpenFiles = onOpenFiles,
            onInspectFiles = { entry -> activeFileBurst = entry },
            onOpenRecord = onOpenRecord,
            onOpenTimelineRecord = onOpenTimelineRecord,
            onOpenJail = onOpenJail,
            onIsolate = onRequestJail,
        )
    }
}

/** Observes system time-zone, clock and date changes alongside lifecycle resume. */
@Composable
private fun rememberSystemZoneAndDay(): Pair<ZoneId, LocalDate> {
    val context = LocalContext.current
    val wallClock = LocalWallClock.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { tick++ }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                tick++
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        onDispose { context.unregisterReceiver(receiver) }
    }
    val zone = remember(tick) { ZoneId.systemDefault() }
    val today = remember(tick, wallClock, zone) { wallClock.instant().atZone(zone).toLocalDate() }
    return zone to today
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppDetailTopBar(
    state: AppDetailUiState,
    name: String,
    background: Color,
    scrollBehavior: TopAppBarScrollBehavior,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val app = state.app
    AppPageTopBar(
        icon = { AppIcon(state.appInfo, name, size = 40.dp) },
        title = appNameWithUser(name, state.otherUser, app.packageName),
        packageName = app.packageName,
        // Beside the list, the list itself is the way back.
        showBack = !LocalShowsDetailBesideList.current,
        onBack = onBack,
        background = background,
        scrollBehavior = scrollBehavior,
        titleStyle = { appLabelStyle(name, app.packageName, state.otherUser) },
        actions = {
            // It depends on what loads after the page opens.
            Pop(state.packageDetails != null) {
                IconButton(onClick = { context.startActivity(appSettingsIntent(app.packageName)) }) {
                    Icon(
                        Icons.Outlined.Info,
                        contentDescription = stringResource(R.string.info_open_settings),
                    )
                }
            }
        },
    )
}
