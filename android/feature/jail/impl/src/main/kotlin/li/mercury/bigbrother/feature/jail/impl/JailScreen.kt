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

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.Fingerprint
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.designsystem.component.BigBrotherPullToRefreshBox
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.designsystem.icon.CageIcons
import li.mercury.bigbrother.core.model.InstalledApp
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxHookState
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxStatus
import li.mercury.bigbrother.core.ui.ContentKind
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.LoadFailureMessage
import li.mercury.bigbrother.core.ui.LocalShowsDetailBesideList
import li.mercury.bigbrother.core.ui.LocalWallClock
import li.mercury.bigbrother.core.ui.Pop
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.appLabelArgument
import li.mercury.bigbrother.core.ui.appLabelStyle
import li.mercury.bigbrother.core.ui.appNameWithUser
import li.mercury.bigbrother.core.ui.failureReason
import li.mercury.bigbrother.core.ui.itemsSummary
import li.mercury.bigbrother.core.ui.relativeTime
import li.mercury.bigbrother.core.ui.sandboxedAppSummary
import li.mercury.bigbrother.core.ui.R as UiR

/**
 * The jail: the apps the user put in the sandbox, the global settings, and
 * adding apps. On wide screens it is the list beside an app's settings.
 */
@Composable
fun JailScreen(
    selectedUid: Int?,
    settingsSelected: Boolean,
    onOpenApp: (IsolatedApp) -> Unit,
    onOpenSettings: () -> Unit,
    viewModel: JailViewModel,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LifecycleResumeEffect(Unit) {
        viewModel.refresh()
        onPauseOrDispose {}
    }
    var adding by rememberSaveable { mutableStateOf(false) }
    JailScreen(
        state = state,
        selectedUid = selectedUid,
        settingsSelected = settingsSelected,
        onRefresh = viewModel::refresh,
        onOpenApp = onOpenApp,
        onOpenSettings = onOpenSettings,
        onAdd = { adding = true },
        onUndo = { shown ->
            when (shown) {
                is JailMessage.Isolated -> viewModel.undoIsolate(shown.apps)
                is JailMessage.NotIsolated, is JailMessage.NotReleased -> Unit
            }
        },
        onMessageDismiss = viewModel::onMessageShown,
        modifier = modifier,
    )
    if (adding) {
        AddAppsDialog(
            onDismiss = { adding = false },
            onIsolate = { apps ->
                adding = false
                viewModel.isolate(apps)
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun JailScreen(
    state: JailUiState,
    selectedUid: Int?,
    settingsSelected: Boolean,
    onRefresh: () -> Unit,
    onOpenApp: (IsolatedApp) -> Unit,
    onOpenSettings: () -> Unit,
    onAdd: () -> Unit,
    onUndo: (JailMessage) -> Unit,
    onMessageDismiss: (JailMessage) -> Unit,
    modifier: Modifier = Modifier,
) {
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, onUndo, onMessageDismiss)
    val listState = rememberLazyListState()
    // The button says what it does while the list is at its top, and gets
    // out of the way as it scrolls.
    val atTop by remember { derivedStateOf { listState.firstVisibleItemIndex == 0 } }
    Scaffold(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        snackbarHost = { JailSnackbarHost(snackbar) },
        floatingActionButton = {
            // With no app isolated yet, the empty page has the button of its own.
            Pop(!state.apps.isNullOrEmpty()) {
                ExtendedFloatingActionButton(
                    onClick = onAdd,
                    expanded = atTop,
                    icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    text = { Text(stringResource(R.string.jail_add_apps)) },
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
        },
    ) { padding ->
        BigBrotherPullToRefreshBox(
            isRefreshing = state.refreshing && state.apps != null,
            onRefresh = onRefresh,
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding()),
        ) {
            FadeThrough(state, kind = { ContentKind.of(it.failure, it.apps) }) { shown ->
                val apps = shown.apps
                when {
                    shown.failure != null -> LoadFailureMessage(shown.failure, onRetry = onRefresh)
                    apps == null -> BigBrotherLoadingIndicator(Modifier.fillMaxSize())
                    else -> JailList(shown, apps, padding, listState, selectedUid, settingsSelected, onOpenApp, onOpenSettings, onAdd)
                }
            }
        }
    }
}

@Composable
private fun JailList(
    state: JailUiState,
    apps: List<IsolatedApp>,
    padding: PaddingValues,
    listState: androidx.compose.foundation.lazy.LazyListState,
    selectedUid: Int?,
    settingsSelected: Boolean,
    onOpenApp: (IsolatedApp) -> Unit,
    onOpenSettings: () -> Unit,
    onAdd: () -> Unit,
) {
    val beside = LocalShowsDetailBesideList.current
    val clock = LocalWallClock.current
    var tick by remember(clock) { mutableIntStateOf(0) }
    val nowMillis = remember(clock, apps, tick) { clock.millis() }
    val nowSeconds = nowMillis / 1_000L
    val (newlyIsolated, otherIsolated) = remember(apps, nowSeconds) {
        val (fresh, rest) = apps.partition { it.isNewlyAutoIsolated(nowSeconds) }
        fresh.sortedWith(compareByDescending<IsolatedApp> { it.app.autoIsolatedAt ?: Long.MIN_VALUE }.thenBy { it.name }) to rest
    }
    LaunchedEffect(newlyIsolated, clock) {
        if (newlyIsolated.isEmpty()) return@LaunchedEffect
        while (true) {
            delay(60_000L)
            tick++
        }
    }
    val effectiveGlobal = remember(state.global) {
        SandboxItem.entries.associateWith { state.global[it] ?: it.default }
    }
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 4.dp,
            // Room for the button over the end of the list.
            bottom = 96.dp + padding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        sandboxWarnings(state.status)
        if (apps.isEmpty()) {
            item(key = "empty", contentType = "empty") { EmptyJail(onAdd, Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
        } else {
            if (newlyIsolated.isNotEmpty()) {
                item(key = "newly_isolated", contentType = "section") {
                    SectionHeader(stringResource(R.string.jail_section_newly_isolated), Modifier.animatedRow(this, MaterialTheme.motionScheme), trailing = newlyIsolated.size.toString())
                }
                isolatedAppRows(newlyIsolated, beside, selectedUid, nowMillis, showAutoAge = true, onOpenApp = onOpenApp)
            }
            if (otherIsolated.isNotEmpty()) {
                item(key = "isolated", contentType = "section") {
                    SectionHeader(stringResource(R.string.jail_section_isolated), Modifier.animatedRow(this, MaterialTheme.motionScheme), trailing = otherIsolated.size.toString())
                }
                isolatedAppRows(otherIsolated, beside, selectedUid, nowMillis, showAutoAge = false, onOpenApp = onOpenApp)
            }
        }
        item(key = "settings", contentType = "section") { SectionHeader(stringResource(R.string.jail_section_settings), Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
        item(key = "global", contentType = "link") {
            val globalSummary = itemsSummary(effectiveGlobal)
            val supporting = if (state.autoIsolate) {
                listOf(globalSummary, stringResource(R.string.jail_summary_auto_isolate)).joinToString(stringResource(R.string.jail_summary_separator))
            } else {
                globalSummary
            }
            LinkRow(
                title = stringResource(R.string.jail_global_settings),
                supporting = supporting,
                onClick = onOpenSettings,
                index = 0,
                count = 1,
                leading = { ShapedIcon(Icons.Outlined.Tune) },
                modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
                selected = if (beside) settingsSelected else null,
            )
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.isolatedAppRows(
    apps: List<IsolatedApp>,
    beside: Boolean,
    selectedUid: Int?,
    nowMillis: Long,
    showAutoAge: Boolean,
    onOpenApp: (IsolatedApp) -> Unit,
) {
    itemsIndexed(apps, key = { _, app -> app.app.uid }, contentType = { _, _ -> "isolated-app" }) { index, app ->
        val summary = sandboxedAppSummary(app.app)
        val supporting = if (showAutoAge && app.app.autoIsolatedAt != null) {
            listOf(
                stringResource(R.string.jail_auto_isolated_age, relativeTime(app.app.autoIsolatedAt!!, nowMillis)),
                summary,
            ).joinToString(stringResource(R.string.jail_summary_separator))
        } else {
            summary
        }
        LinkRow(
            title = appNameWithUser(app.name, app.otherUser, app.app.packageName),
            titleStyle = { appLabelStyle(app.name, app.app.packageName, app.otherUser) },
            supporting = supporting,
            onClick = { onOpenApp(app) },
            index = index,
            count = apps.size,
            leading = { IsolatedAppIcon(app.info, app.name) },
            selected = if (beside) app.app.uid == selectedUid else null,
            modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
        )
    }
}

/** What is not in effect on this device, said before anything else. */
private fun androidx.compose.foundation.lazy.LazyListScope.sandboxWarnings(status: SandboxStatus?) {
    if (status == null) return
    val unmet = status.unmetHooks()
    if (unmet.isNotEmpty()) {
        val failure = hookFailure(unmet, status.hookHealth)
        val (title, body) = when (failure) {
            SandboxHookState.NOT_LOADED -> {
                if (anyHookLoaded(status.hookHealth)) {
                    R.string.jail_hook_unavailable to R.string.jail_not_in_effect_until_restart
                } else {
                    R.string.jail_hook_missing_title to R.string.jail_hook_missing
                }
            }

            SandboxHookState.INCOMPATIBLE -> R.string.jail_hook_unavailable to R.string.jail_hook_incompatible

            SandboxHookState.DEGRADED -> R.string.jail_hook_unavailable to R.string.jail_hook_degraded

            else -> R.string.jail_hook_unavailable to R.string.jail_hook_status_unknown
        }
        item(key = "hook", contentType = "warning") {
            SandboxWarningCard(
                title = stringResource(title),
                body = stringResource(body),
                modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(bottom = 8.dp),
            )
        }
    }
    if (!status.gate) {
        item(key = "gate", contentType = "warning") {
            SandboxWarningCard(
                title = stringResource(R.string.jail_gate_missing_title),
                body = stringResource(R.string.jail_gate_missing),
                modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(bottom = 8.dp),
            )
        }
    }
    if (!status.appOps) {
        item(key = "appops", contentType = "warning") {
            SandboxWarningCard(
                title = stringResource(R.string.jail_appops_missing_title),
                body = stringResource(R.string.jail_appops_missing),
                modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(bottom = 8.dp),
            )
        }
    }
}

/** No app in the jail: what it does, and how to put one in. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun EmptyJail(onAdd: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        ShapedIcon(
            CageIcons.Filled,
            size = 96.dp,
            iconSize = 44.dp,
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            stringResource(R.string.jail_empty_title),
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        val facts = listOf(
            Triple(Icons.Outlined.Folder, R.string.jail_empty_files_title, R.string.jail_empty_files),
            Triple(Icons.Outlined.Contacts, R.string.jail_empty_permissions_title, R.string.jail_empty_permissions),
            Triple(Icons.Outlined.Fingerprint, R.string.jail_empty_device_title, R.string.jail_empty_device),
        )
        facts.forEachIndexed { index, (icon, title, body) ->
            ListItem(
                shapes = ListItemDefaults.segmentedShapes(index, facts.size),
                colors = ListItemDefaults.segmentedColors(),
                leadingContent = { ShapedIcon(icon) },
                supportingContent = { Text(stringResource(body)) },
                verticalAlignment = Alignment.CenterVertically,
            ) { Text(stringResource(title)) }
        }
        Spacer(Modifier.height(24.dp))
        Button(onClick = onAdd, modifier = Modifier.heightIn(min = 56.dp)) {
            Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(24.dp))
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.jail_add_apps), style = MaterialTheme.typography.titleMedium)
        }
    }
}

/** Shows [message] once, with a way to undo what it tells of. */
@Composable
private fun MessageEffect(
    message: JailMessage?,
    snackbar: SnackbarHostState,
    onUndo: (JailMessage) -> Unit,
    onDismiss: (JailMessage) -> Unit,
) {
    val text = message?.let { messageText(it) }
    val undo = stringResource(R.string.jail_undo)
    LaunchedEffect(message) {
        if (message == null || text == null) return@LaunchedEffect
        val canUndo = message is JailMessage.Isolated
        val result = snackbar.showSnackbar(
            message = text,
            actionLabel = if (canUndo) undo else null,
            duration = if (canUndo) SnackbarDuration.Long else SnackbarDuration.Short,
        )
        // Only now: taken away earlier, the message would end its own showing.
        onDismiss(message)
        if (result == SnackbarResult.ActionPerformed) onUndo(message)
    }
}

/** What [message] says: the apps by name, or by number once there are several that failed. */
@Composable
private fun messageText(message: JailMessage): String {
    val separator = stringResource(R.string.jail_list_separator)
    return when (message) {
        is JailMessage.Isolated -> {
            val names = message.apps.joinToString(separator, transform = InstalledApp::labelArgument)
            val left = message.notIsolated
            when (left.size) {
                0 -> stringResource(R.string.jail_isolated, names)
                1 -> stringResource(R.string.jail_isolated_partly, names, left.single().labelArgument())
                else -> pluralStringResource(R.plurals.jail_isolated_partly_count, left.size, names, left.size)
            }
        }

        is JailMessage.NotIsolated -> notChanged(message.apps, R.string.jail_not_isolated, R.plurals.jail_not_isolated_count, message.failure)

        is JailMessage.NotReleased -> notChanged(message.apps, R.string.jail_not_released, R.plurals.jail_not_released_count, message.failure)
    }
}

/** [one] with the app's name, or [several] with the number of apps, then why. */
@Composable
private fun notChanged(apps: List<InstalledApp>, @StringRes one: Int, @PluralsRes several: Int, failure: LoadFailure): String {
    val reason = failureReason(failure)
    return if (apps.size == 1) stringResource(one, apps.single().labelArgument(), reason) else pluralStringResource(several, apps.size, apps.size, reason)
}

private fun InstalledApp.labelArgument(): String = appLabelArgument(info.label, packageName)

/** Opens the list of apps to add, and puts those chosen in the sandbox. */
@Composable
internal fun AddAppsDialog(
    onDismiss: () -> Unit,
    onIsolate: (List<InstalledApp>) -> Unit,
    viewModel: AddAppsViewModel = androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // The field keeps its own text, and the list follows it. Given back the
    // text with the list, worked out on another thread, it would lose what
    // is typed in the meantime, and break input methods' composing text.
    val query = rememberTextFieldState()
    LaunchedEffect(query) {
        snapshotFlow { query.text.toString() }.collect(viewModel::setQuery)
    }
    AddAppsDialog(
        state = state,
        query = query,
        onToggle = viewModel::toggle,
        onRetry = viewModel::retry,
        onDismiss = {
            viewModel.clear()
            onDismiss()
        },
        onConfirm = {
            val chosen = viewModel.chosen()
            if (chosen.isNotEmpty()) {
                viewModel.clear()
                onIsolate(chosen)
            }
        },
    )
}
