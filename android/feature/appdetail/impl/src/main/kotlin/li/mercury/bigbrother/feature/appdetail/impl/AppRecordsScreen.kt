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
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimeWindow
import li.mercury.bigbrother.core.ui.LocalShowsDetailBesideList
import li.mercury.bigbrother.core.ui.LocalWallClock
import li.mercury.bigbrother.core.ui.appDisplayName
import li.mercury.bigbrother.core.ui.appLabelStyle
import li.mercury.bigbrother.core.ui.appNameWithUser
import li.mercury.bigbrother.core.ui.rawTextSemantics
import java.time.LocalDate
import java.time.ZoneId
import li.mercury.bigbrother.core.ui.R as UiR

/**
 * Every record of one app in time order, under a chart of when it was
 * active. Rows open the detail: the file browser, or the record of one kind
 * of data.
 */
@Composable
fun AppRecordsScreen(
    openRecord: Boolean,
    onBack: () -> Unit,
    onOpenFiles: OpenAppFilesCallback,
    onOpenRecord: OpenAppRecordCallback,
    onRangeChange: () -> Unit,
    viewModel: AppRecordsViewModel,
) {
    val (currentZone, today) = rememberSystemZoneAndDay()
    val zoneState = rememberUpdatedState(currentZone)
    val initialPresentation = remember(viewModel, currentZone) {
        AppRecordsPresentation(viewModel.uiState.value, currentZone)
    }
    val presentation by remember(viewModel) {
        viewModel.present(snapshotFlow { zoneState.value })
    }.collectAsStateWithLifecycle(initialValue = initialPresentation)
    val uiState = presentation.state
    FileAccessResultEffect(uiState.fileAccessResult, viewModel::onFileAccessHandled)
    var selectedEntryId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(openRecord) {
        if (!openRecord) selectedEntryId = null
    }
    // Callbacks that captured the whole state would change, and recompose
    // every row, with each page loaded.
    val shownRange = uiState.range
    val focused = uiState.timeline.focusedWindow != null
    AppRecordsScreen(
        presentation = presentation,
        today = today,
        selectedEntryId = selectedEntryId,
        onBack = onBack,
        onRetry = viewModel::retry,
        onRange = { range ->
            selectedEntryId = null
            viewModel.setRange(range)
            onRangeChange()
        },
        onSelectWindow = { window, generation ->
            selectedEntryId = null
            viewModel.selectWindow(window, generation)
            onRangeChange()
        },
        onLoadMore = viewModel::loadMore,
        onOpenFiles = { location, showAllAccess, targetPath, targetTimestamp, targetEndTimestamp ->
            onOpenFiles(location, shownRange, showAllAccess, focused, targetPath, targetTimestamp, targetEndTimestamp)
        },
        onOpenFile = viewModel::ensureFileAccess,
        onOpenRecord = { entryId, topic, targetTimestamp, targetEndTimestamp ->
            selectedEntryId = entryId
            onOpenRecord(topic, shownRange, focused, entryId, targetTimestamp, targetEndTimestamp)
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppRecordsScreen(
    presentation: AppRecordsPresentation,
    today: LocalDate,
    selectedEntryId: String?,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onRange: (TimeRange) -> Unit,
    onSelectWindow: (TimeWindow?, Long?) -> Unit,
    onLoadMore: () -> Unit,
    onOpenFiles: OpenTimelineFilesCallback,
    onOpenFile: (String) -> Unit,
    onOpenRecord: OpenTimelineRecordCallback,
) {
    val state = presentation.state
    val name = appDisplayName(state.app, state.appInfo)
    // Beside the list the panes stay the same without this page, so that the
    // system's back would skip the app's page under it.
    BackHandler(enabled = LocalShowsDetailBesideList.current, onBack = onBack)
    var shownFiles by remember { mutableStateOf<TimelineRow?>(null) }
    val openFiles = { row: TimelineRow, location: String?, showAllAccess: Boolean ->
        onOpenFiles(location, showAllAccess, row.samplePath, row.firstSeen, row.lastSeen)
    }
    shownFiles?.let { row ->
        val files = row.files ?: return@let
        TimelineFilesSheet(
            row = row,
            files = files,
            appName = name,
            zone = presentation.zone,
            today = today,
            onOpenFile = onOpenFile,
            onBrowseAll = {
                shownFiles = null
                openFiles(row, files.location, files.needsAllAccess)
            },
            onDismiss = { shownFiles = null },
        )
    }
    val onOpen = { row: TimelineRow ->
        when (val kind = row.kind) {
            TimelineKind.Files -> if (row.files?.named == true) shownFiles = row else openFiles(row, row.files?.location, row.files?.needsAllAccess == true)
            TimelineKind.Media -> openFiles(row, Location.MEDIA, false)
            is TimelineKind.Topic -> kind.topic?.let { onOpenRecord(row.id, it, row.firstSeen, row.lastSeen) }
        }
        Unit
    }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val background = MaterialTheme.colorScheme.surfaceContainer
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = background,
        topBar = { AppRecordsTopBar(state, name, background, scrollBehavior, onBack) },
    ) { padding ->
        AppRecordsList(
            presentation = presentation,
            today = today,
            padding = padding,
            selectedEntryId = selectedEntryId,
            onRetry = onRetry,
            onRange = onRange,
            onSelectWindow = onSelectWindow,
            onLoadMore = onLoadMore,
            onOpen = onOpen,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AppRecordsTopBar(
    state: AppRecordsUiState,
    name: String,
    background: Color,
    scrollBehavior: TopAppBarScrollBehavior,
    onBack: () -> Unit,
) {
    val packageName = state.app.packageName
    val appName = appNameWithUser(name, state.otherUser, packageName)
    MediumFlexibleTopAppBar(
        title = { Text(stringResource(R.string.all_records), maxLines = 2, overflow = TextOverflow.Ellipsis) },
        subtitle = {
            Text(
                appName,
                modifier = Modifier.rawTextSemantics(appName),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = LocalTextStyle.current.appLabelStyle(name, packageName, state.otherUser),
            )
        },
        navigationIcon = {
            // Kept beside the list too: it leads back to the app's page.
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(UiR.string.back))
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = background, scrolledContainerColor = background),
        scrollBehavior = scrollBehavior,
    )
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
