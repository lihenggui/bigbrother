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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.designsystem.icon.CageIcons
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.ui.AppPageTopBar
import li.mercury.bigbrother.core.ui.ContentKind
import li.mercury.bigbrother.core.ui.ExpandChevron
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.ITEM_ORDER
import li.mercury.bigbrother.core.ui.LoadFailureMessage
import li.mercury.bigbrother.core.ui.LocalShowsDetailBesideList
import li.mercury.bigbrother.core.ui.LocalWallClock
import li.mercury.bigbrother.core.ui.Note
import li.mercury.bigbrother.core.ui.OpenChevron
import li.mercury.bigbrother.core.ui.Pop
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.appLabelArgument
import li.mercury.bigbrother.core.ui.appLabelStyle
import li.mercury.bigbrother.core.ui.appNameWithUser
import li.mercury.bigbrother.core.ui.categoriesSummary
import li.mercury.bigbrother.core.ui.dataCategories
import li.mercury.bigbrother.core.ui.label
import li.mercury.bigbrother.feature.jail.impl.network.NetworkSectionActions
import li.mercury.bigbrother.feature.jail.impl.network.networkSection
import li.mercury.bigbrother.feature.jail.impl.storage.AppStorageSummaryState
import li.mercury.bigbrother.feature.jail.impl.storage.JailAppReleaseDialog
import li.mercury.bigbrother.feature.jail.impl.storage.storageSection
import li.mercury.bigbrother.core.ui.R as UiR

/** What the sandbox keeps from one app in the jail, item by item. */
@Composable
fun JailAppScreen(
    onBack: () -> Unit,
    onOpenRecords: (uid: Int, packageName: String) -> Unit,
    onOpenNetwork: (uid: Int, packageName: String) -> Unit,
    onOpenStorage: (uid: Int, packageName: String, installId: String?) -> Unit,
    onLeave: () -> Unit,
    viewModel: JailAppViewModel,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val hooks = hookControls(viewModel::refresh)
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        val watch = viewModel.watchAppOps()
        onPauseOrDispose { watch.cancel() }
    }
    LeavingContent(state.left, onLeave)
    JailAppScreen(
        state = state.copy(systemScope = hooks.status.scopes.system),
        showBack = !LocalShowsDetailBesideList.current,
        onBack = onBack,
        onRefresh = hooks.onRefresh,
        onOpenRecords = onOpenRecords,
        onRelease = viewModel::requestRelease,
        onConfirmReleaseOnly = viewModel::release,
        onExportAndRelease = viewModel::exportAndRelease,
        onDismissReleasePrompt = viewModel::dismissReleasePrompt,
        onSetOn = viewModel::setOn,
        onChoose = viewModel::choose,
        visibleApps = visibleAppsControls(
            caller = appLabelArgument(state.name, state.packageName),
            callerUid = state.app?.uid,
            resetTo = state.resetTo(SandboxItem.INSTALLED_APPS),
            mode = state.app?.modeOf(SandboxItem.INSTALLED_APPS),
            inherited = !state.isCustom(SandboxItem.INSTALLED_APPS),
            onSave = { mode, result -> viewModel.saveSelection(SandboxItem.INSTALLED_APPS, mode, result) },
        ),
        contacts = contactControls(
            hooks = hooks,
            mode = state.app?.modeOf(SandboxItem.CONTACTS) ?: SandboxMode.ON,
            caller = appLabelArgument(state.name, state.packageName),
            primary = state.app?.userId == 0,
            inherited = !state.isCustom(SandboxItem.CONTACTS),
            onSave = { mode, result -> viewModel.saveSelection(SandboxItem.CONTACTS, mode, result) },
        ),
        onReset = viewModel::reset,
        onErrorDismiss = viewModel::dismissError,
        onSetRecording = viewModel::setRecording,
        onOpenNetwork = onOpenNetwork,
        onOpenStorage = onOpenStorage,
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun JailAppScreen(
    state: JailAppUiState,
    showBack: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpenRecords: (uid: Int, packageName: String) -> Unit,
    onRelease: () -> Unit,
    onSetOn: (SandboxItem, Boolean) -> Unit,
    onChoose: (SandboxItem, SandboxMode?) -> Unit,
    onReset: () -> Unit,
    onErrorDismiss: () -> Unit,
    onSetRecording: (Boolean) -> Unit,
    onOpenNetwork: (uid: Int, packageName: String) -> Unit,
    modifier: Modifier = Modifier,
    visibleApps: VisibleAppsControls = VisibleAppsControls(),
    contacts: ContactControls = ContactControls(),
    onConfirmReleaseOnly: () -> Unit = onRelease,
    onExportAndRelease: () -> Unit = onRelease,
    onDismissReleasePrompt: () -> Unit = {},
    onOpenStorage: (uid: Int, packageName: String, installId: String?) -> Unit = { _, _, _ -> },
    initiallyExpanded: SandboxItem? = null,
) {
    val snackbar = remember { SnackbarHostState() }
    ErrorEffect(state.error, snackbar, onErrorDismiss)
    ReleaseIncompleteEffect(state.releaseIncomplete, snackbar, onErrorDismiss)
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val background = MaterialTheme.colorScheme.surfaceContainer
    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = background,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            AppPageTopBar(
                icon = { IsolatedAppIcon(state.info, state.name) },
                title = appNameWithUser(state.name, state.otherUser, state.packageName),
                packageName = state.packageName,
                showBack = showBack,
                onBack = onBack,
                background = background,
                scrollBehavior = scrollBehavior,
                titleStyle = { appLabelStyle(state.name, state.packageName, state.otherUser) },
            )
        },
    ) { padding ->
        JailAppBody(
            state = state,
            padding = padding,
            initiallyExpanded = initiallyExpanded,
            onRefresh = onRefresh,
            onRelease = onRelease,
            onOpenRecords = onOpenRecords,
            onOpenNetwork = onOpenNetwork,
            onOpenStorage = onOpenStorage,
            onReset = onReset,
            onSetOn = onSetOn,
            onChoose = onChoose,
            visibleApps = visibleApps,
            contacts = contacts,
            onSetRecording = onSetRecording,
        )
    }
    JailAppReleaseDialog(
        prompt = state.releasePrompt,
        onExportAndRelease = onExportAndRelease,
        onReleaseOnly = onConfirmReleaseOnly,
        onDismiss = onDismissReleasePrompt,
    )
}

@Composable
private fun JailAppBody(
    state: JailAppUiState,
    padding: PaddingValues,
    initiallyExpanded: SandboxItem?,
    onRefresh: () -> Unit,
    onRelease: () -> Unit,
    onOpenRecords: (uid: Int, packageName: String) -> Unit,
    onOpenNetwork: (uid: Int, packageName: String) -> Unit,
    onOpenStorage: (uid: Int, packageName: String, installId: String?) -> Unit,
    onReset: () -> Unit,
    onSetOn: (SandboxItem, Boolean) -> Unit,
    onChoose: (SandboxItem, SandboxMode?) -> Unit,
    visibleApps: VisibleAppsControls,
    contacts: ContactControls,
    onSetRecording: (Boolean) -> Unit,
) {
    FadeThrough(state, kind = { it.kind() }) { shown ->
        val app = shown.app
        when {
            shown.failure != null -> LoadFailureMessage(shown.failure, onRetry = onRefresh, modifier = Modifier.padding(padding))

            shown.loading -> BigBrotherLoadingIndicator(Modifier.fillMaxSize().padding(padding))

            // Only while the page leaves, for an app that was not in the sandbox when it opened.
            app == null -> Unit

            else -> {
                var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
                ObserveContacts(contacts, expanded)
                var showAll by rememberSaveable { mutableStateOf(false) }
                JailAppItems(
                    state = shown,
                    app = app,
                    padding = padding,
                    expanded = expanded,
                    showAll = showAll,
                    onExpand = { expanded = it },
                    onToggleShowAll = { showAll = !showAll },
                    onRelease = onRelease,
                    onOpenRecords = onOpenRecords,
                    onOpenNetwork = onOpenNetwork,
                    onOpenStorage = onOpenStorage,
                    onReset = onReset,
                    onSetOn = onSetOn,
                    onChoose = onChoose,
                    visibleApps = visibleApps,
                    contacts = contacts,
                    onSetRecording = onSetRecording,
                )
            }
        }
    }
}

@Composable
private fun ReleaseIncompleteEffect(incomplete: Boolean, snackbar: SnackbarHostState, onDismiss: () -> Unit) {
    val text = stringResource(R.string.jail_storage_release_incomplete)
    LaunchedEffect(incomplete) {
        if (!incomplete) return@LaunchedEffect
        snackbar.showSnackbar(text)
        onDismiss()
    }
}

private fun JailAppUiState.kind(): ContentKind = when {
    failure != null -> ContentKind.Failure
    loading -> ContentKind.Loading
    app == null -> ContentKind.Empty
    else -> ContentKind.Content
}

@Composable
private fun LeavingContent(left: Boolean, onLeave: () -> Unit) {
    LaunchedEffect(left) { if (left) onLeave() }
}

@Composable
private fun JailAppItems(
    state: JailAppUiState,
    app: SandboxedApp,
    padding: PaddingValues,
    expanded: SandboxItem?,
    showAll: Boolean,
    onExpand: (SandboxItem?) -> Unit,
    onToggleShowAll: () -> Unit,
    onRelease: () -> Unit,
    onOpenRecords: (uid: Int, packageName: String) -> Unit,
    onOpenNetwork: (uid: Int, packageName: String) -> Unit,
    onOpenStorage: (uid: Int, packageName: String, installId: String?) -> Unit,
    onReset: () -> Unit,
    onSetOn: (SandboxItem, Boolean) -> Unit,
    onChoose: (SandboxItem, SandboxMode?) -> Unit,
    visibleApps: VisibleAppsControls,
    contacts: ContactControls,
    onSetRecording: (Boolean) -> Unit,
) {
    val activeRecent = rememberActiveRecent(state.recentActivity, app)
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .wrapContentWidth(Alignment.CenterHorizontally)
            .widthIn(max = 840.dp),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = padding.calculateTopPadding(),
            bottom = 24.dp + padding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        item(key = "records", contentType = "link") {
            RecordsRow(state.records, { onOpenRecords(app.uid, app.packageName) }, Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(top = 8.dp))
        }
        jailAppItemSection(state, app, activeRecent, expanded, showAll, onExpand, onToggleShowAll, onSetOn, onChoose, visibleApps, contacts, onReset)
        val storageInstallId = (state.storage as? AppStorageSummaryState.Ready)?.installId?.takeIf { it.isNotBlank() }
        storageSection(
            app = app,
            storage = state.storage,
            onOpenStorage = { onOpenStorage(app.uid, app.packageName, storageInstallId) },
        )
        networkSection(
            app = app,
            resetTo = state.resetTo(SandboxItem.NETWORK),
            requested = state.requested,
            destinations = state.destinations,
            destinationsFailure = state.destinationsFailure,
            expanded = expanded == SandboxItem.NETWORK,
            actions = NetworkSectionActions(
                onExpandedChange = { open -> onExpand(SandboxItem.NETWORK.takeIf { open }) },
                onSetBlocked = { blocked -> onSetOn(SandboxItem.NETWORK, blocked) },
                onChoose = { mode -> onChoose(SandboxItem.NETWORK, mode) },
                onSetRecording = onSetRecording,
                onOpenActivity = { onOpenNetwork(app.uid, app.packageName) },
            ),
        )
        // Last, as in the global settings: what ends the page comes after what it is for.
        item(key = "release", contentType = "release") {
            ReleaseRow(onRelease, enabled = !state.releasing, Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(top = 24.dp))
        }
    }
}

private data class ActiveRecent(val items: Map<SandboxItem, Long>, val nowMillis: Long)

private const val RECENT_WINDOW_SECONDS = 3_600L

@Composable
private fun rememberActiveRecent(recentActivity: Map<SandboxItem, Long>, app: SandboxedApp): ActiveRecent {
    val clock = LocalWallClock.current
    var nowMillis by remember(recentActivity, clock) { mutableLongStateOf(clock.millis()) }
    val active = remember(recentActivity, app, nowMillis) {
        val cutoff = nowMillis / 1_000L - RECENT_WINDOW_SECONDS
        recentActivity.filter { (item, ts) -> app.modeOf(item).isOn && ts > cutoff }
    }
    LaunchedEffect(active, nowMillis, clock) {
        if (active.isEmpty()) return@LaunchedEffect
        val earliestExpiryMs = active.values.minOf { (it + RECENT_WINDOW_SECONDS) * 1_000L }
        val waitMs = (earliestExpiryMs - clock.millis()).coerceIn(1_000L, 60_000L)
        delay(waitMs)
        nowMillis = clock.millis()
    }
    return ActiveRecent(active, nowMillis)
}

private fun LazyListScope.jailAppItemSection(
    state: JailAppUiState,
    app: SandboxedApp,
    activeRecent: ActiveRecent,
    expanded: SandboxItem?,
    showAll: Boolean,
    onExpand: (SandboxItem?) -> Unit,
    onToggleShowAll: () -> Unit,
    onSetOn: (SandboxItem, Boolean) -> Unit,
    onChoose: (SandboxItem, SandboxMode?) -> Unit,
    visibleApps: VisibleAppsControls,
    contacts: ContactControls,
    onReset: () -> Unit,
) {
    val concerned = concernedItems(state.requested, activeRecent.items.keys, app.unmet)
    val others = ITEM_ORDER - concerned.toSet()
    item(key = "items", contentType = "section") {
        val target = if (app.settings[SandboxItem.INSTALLED_APPS] is SandboxMode.Allow) {
            globalVisibilitySummary(state.globalMode(SandboxItem.INSTALLED_APPS), visibleApps)
        } else {
            null
        }
        val clearsContacts = app.settings[SandboxItem.CONTACTS] is SandboxMode.SelectedContacts
        val detail = if (clearsContacts) {
            val contactTarget = stringResource(R.string.jail_reset_item, resetLabel(SandboxItem.CONTACTS, state.globalMode(SandboxItem.CONTACTS)))
            listOfNotNull(target, contactTarget).joinToString("\n")
        } else {
            target
        }
        val reset = confirmSelectionLoss(target != null, clearsContacts, detail, onReset)
        ItemsHeader(state.hasCustomItems, reset, Modifier.animatedRow(this, MaterialTheme.motionScheme))
    }
    item(key = "summary", contentType = "note") { Note(stringResource(R.string.jail_items_summary), Modifier.animatedRow(this, MaterialTheme.motionScheme)) }
    jailItemRows(concerned, state, app, activeRecent, expanded, onExpand, onSetOn, onChoose, visibleApps, contacts)
    if (others.isNotEmpty()) {
        item(key = "more", contentType = "show-all") {
            ShowAllToggle(showAll, others.size, onToggleShowAll, Modifier.animatedRow(this, MaterialTheme.motionScheme))
        }
        if (showAll) jailItemRows(others, state, app, activeRecent, expanded, onExpand, onSetOn, onChoose, visibleApps, contacts)
    }
    // Under the items it is about: blocking the network does not restart the app.
    item(key = "restart", contentType = "note") { Note(stringResource(R.string.jail_restart_note), Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(top = 8.dp)) }
}

private fun LazyListScope.jailItemRows(
    items: List<SandboxItem>,
    state: JailAppUiState,
    app: SandboxedApp,
    activeRecent: ActiveRecent,
    expanded: SandboxItem?,
    onExpand: (SandboxItem?) -> Unit,
    onSetOn: (SandboxItem, Boolean) -> Unit,
    onChoose: (SandboxItem, SandboxMode?) -> Unit,
    visibleApps: VisibleAppsControls,
    contacts: ContactControls,
) {
    items.forEachIndexed { index, item ->
        item(key = item.id, contentType = "jail-item") {
            ItemRow(
                item = item,
                mode = app.modeOf(item),
                visibleApps = visibleApps,
                contacts = contacts,
                decision = app.clipboardDecision.takeIf { item == SandboxItem.CLIPBOARD },
                canAsk = app.canAskForClipboard(),
                resetTo = state.resetTo(item),
                unmet = app.unmet[item].orEmpty(),
                systemScope = state.systemScope,
                hookHealth = app.hookHealth,
                appOpsChecking = app.appOpsChecking,
                recentAccessAt = activeRecent.items[item],
                nowMillis = activeRecent.nowMillis,
                expanded = expanded == item,
                onExpandedChange = { open -> onExpand(item.takeIf { open }) },
                onCheckedChange = { on -> onSetOn(item, on) },
                onChoose = { mode -> onChoose(item, mode) },
                index = index,
                count = items.size,
                modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
            )
        }
    }
}

/** The way to what the app accessed, with the kinds of data it accessed in the range that opens. */
@Composable
private fun RecordsRow(records: AppSummary?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    LinkRow(
        // The window is named: App detail may have been showing another.
        title = listOf(stringResource(R.string.jail_records), stringResource(RECORDS_RANGE.label)).joinToString(stringResource(UiR.string.dot_separator)),
        supporting = records?.dataCategories()?.let { categoriesSummary(it).firstOrNull() },
        onClick = onClick,
        index = 0,
        count = 1,
        leading = { ShapedIcon(Icons.Outlined.History) },
        modifier = modifier,
        trailing = { OpenChevron() },
    )
}

/** Takes the app out of the sandbox; its isolated storage keeps what it saved. */
@Composable
private fun ReleaseRow(onClick: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    LinkRow(
        title = stringResource(R.string.jail_release),
        supporting = stringResource(R.string.jail_release_all_summary),
        onClick = onClick,
        index = 0,
        count = 1,
        leading = { ShapedIcon(CageIcons.Open) },
        modifier = modifier,
        enabled = enabled,
    )
}
