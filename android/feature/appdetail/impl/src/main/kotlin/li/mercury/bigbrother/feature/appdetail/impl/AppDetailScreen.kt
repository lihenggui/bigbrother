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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.ui.AppIcon
import li.mercury.bigbrother.core.ui.AppPageTopBar
import li.mercury.bigbrother.core.ui.LocalShowsDetailBesideList
import li.mercury.bigbrother.core.ui.Pop
import li.mercury.bigbrother.core.ui.appDisplayName
import li.mercury.bigbrother.core.ui.appLabelStyle
import li.mercury.bigbrother.core.ui.appNameWithUser

/**
 * What one app obtained, on one page: the personal data it got, what was kept
 * from it, then the rest and what the app is. Rows open the detail: the file
 * browser, the record of one kind of data, or every record in time order.
 */
@Composable
fun AppDetailScreen(
    focusCategory: String?,
    openRecord: String?,
    onBack: () -> Unit,
    onOpenFiles: OpenAppFilesCallback,
    onOpenRecord: OpenAppRecordCallback,
    onOpenAllRecords: (range: TimeRange) -> Unit,
    onRangeChange: () -> Unit,
    onOpenJail: (packageName: String) -> Unit,
    viewModel: AppDetailViewModel,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    LifecycleResumeEffect(viewModel) {
        viewModel.onScreenResumed()
        onPauseOrDispose { viewModel.onScreenPaused() }
    }
    val action = uiState.jailAction
    val openJail by rememberUpdatedState(onOpenJail)
    LaunchedEffect(action) {
        if (action is JailAction.Open) {
            viewModel.dismissJailAction()
            openJail(action.packageName)
        }
    }
    val range = uiState.range
    AppDetailScreen(
        state = uiState,
        focusCategory = focusCategory,
        openRecord = openRecord,
        onBack = onBack,
        onRetry = viewModel::retry,
        onRange = {
            viewModel.setRange(it)
            onRangeChange()
        },
        onOpenFiles = { location, showAllAccess -> onOpenFiles(location, range, showAllAccess, false, null, null, null) },
        onOpenRecord = { topic -> onOpenRecord(topic, range, false, null, null, null) },
        onOpenAllRecords = { onOpenAllRecords(range) },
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
    onOpenFiles: (location: String?, showAllAccess: Boolean) -> Unit,
    onOpenRecord: (topic: String) -> Unit,
    onOpenAllRecords: () -> Unit,
    onOpenJail: (packageName: String) -> Unit,
    onRequestJail: () -> Unit,
    onConfirmIsolation: () -> Unit,
    onDismissJailAction: () -> Unit,
) {
    val name = appDisplayName(state.app, state.appInfo)
    JailActionDialog(state.jailAction, name, state.app.packageName, onConfirmIsolation, onDismissJailAction)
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
            state = state,
            padding = padding,
            focusCategory = focusCategory,
            openRecord = openRecord,
            onRetry = onRetry,
            onRange = onRange,
            onOpenFiles = onOpenFiles,
            onOpenRecord = onOpenRecord,
            onOpenAllRecords = onOpenAllRecords,
            onOpenJail = onOpenJail,
            onIsolate = onRequestJail,
        )
    }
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
