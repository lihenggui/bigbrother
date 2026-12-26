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

package li.mercury.bigbrother.feature.settings.impl

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.GppGood
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.designsystem.component.ShapedIcon
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.model.HookTarget
import li.mercury.bigbrother.core.model.ScopeEntry
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.OpenChevron
import li.mercury.bigbrother.core.ui.SectionHeader
import li.mercury.bigbrother.core.ui.UserSettingsWriter
import li.mercury.bigbrother.core.ui.animatedSegmentedShapes
import li.mercury.bigbrother.core.ui.rememberSettingsWriteSnackbar
import li.mercury.bigbrother.core.ui.scopeSummary
import li.mercury.bigbrother.core.ui.R as UiR

@Composable
fun ModuleScopesScreen(onBack: () -> Unit, viewModel: ModuleScopesViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose { viewModel.pause() }
    }
    ModuleScopesScreen(
        state = state,
        onBack = onBack,
        onRefresh = viewModel::refresh,
        onShowReminder = viewModel::setShowReminder,
        onAdd = viewModel::addScopes,
        onCancelRequest = viewModel::cancelRequest,
        onSettingsWriteResult = viewModel::onMessageShown,
    )
}

@Composable
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
internal fun ModuleScopesScreen(
    state: ModuleScopesUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onShowReminder: (Boolean) -> Unit,
    onAdd: (List<ScopeEntry>) -> Unit,
    onCancelRequest: () -> Unit,
    onSettingsWriteResult: (UserSettingsWriter.Failure, Boolean) -> Unit = { _, _ -> },
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val background = MaterialTheme.colorScheme.surfaceContainer
    val snackbar = rememberSettingsWriteSnackbar(state.message, onSettingsWriteResult)
    var detail by rememberSaveable { mutableStateOf<HookTarget?>(null) }
    val scopes = state.scopes
    val manager = rememberManagerAction(scopes?.manager, state.launcher)
    val addLabel = stringResource(R.string.scopes_add)
    fun actionFor(entries: List<ScopeEntry>) = if (entries.isEmpty()) manager else ScopeAction(addLabel) { onAdd(entries) }
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = background,
        topBar = {
            MediumFlexibleTopAppBar(
                title = { Text(stringResource(R.string.scopes_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(UiR.string.back))
                    }
                },
                actions = { RefreshScopes(onRefresh) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = background, scrolledContainerColor = background),
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (scopes != null) ScopeActions(state.showReminder, onShowReminder, actionFor(state.requestable))
        },
    ) { padding ->
        if (scopes == null) {
            BigBrotherLoadingIndicator(Modifier.fillMaxSize().padding(padding))
        } else {
            BoxWithConstraints(
                Modifier.fillMaxSize().padding(padding).wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = 1080.dp),
            ) {
                val wide = maxWidth >= 840.dp
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = if (wide) 24.dp else 16.dp)) {
                    FadeThrough(scopes, kind = { it }) { shown ->
                        Column {
                            ScopeHeader(shown, canAdd = state.requestable.isNotEmpty())
                            ScopeGroups(shown.entries, wide, onOpen = { detail = it })
                        }
                    }
                    Text(
                        stringResource(R.string.scopes_note),
                        modifier = Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    scopes?.entries?.find { it.target == detail }?.let { entry ->
        ScopeDetail(entry, actionFor(state.requestable.filter { it == entry }), onDismiss = { detail = null })
    }
    if (state.request == ScopeRequest.WAITING) {
        ScopeRequestDialog(scopes?.manager, onCancelRequest)
    }
}

@Composable
private fun RefreshScopes(onRefresh: () -> Unit) {
    val scope = rememberCoroutineScope()
    val angle = remember { Animatable(0f) }
    val motion = MaterialTheme.motionScheme
    IconButton(
        onClick = {
            onRefresh()
            scope.launch {
                angle.snapTo(0f)
                angle.animateTo(360f, motion.slowEffectsSpec())
            }
        },
    ) {
        Icon(Icons.Outlined.Refresh, stringResource(R.string.scopes_refresh), Modifier.graphicsLayer { rotationZ = angle.value })
    }
}

@Composable
private fun ScopeActions(showReminder: Boolean, onShowReminder: (Boolean) -> Unit, action: ScopeAction) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        FlowRow(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().wrapContentWidth().widthIn(max = 1080.dp)
                .fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = { onShowReminder(!showReminder) }) {
                Text(stringResource(if (showReminder) UiR.string.scopes_hide else R.string.scopes_restore))
            }
            Button(onClick = action.onClick) { Text(action.label) }
        }
    }
}

@Composable
private fun ScopeHeader(scopes: HookScopes, canAdd: Boolean) {
    val colors = MaterialTheme.colorScheme
    val (icon, message) = when {
        canAdd -> Icons.Outlined.GppGood to R.string.scopes_add_note
        scopes.missing > 0 -> Icons.Outlined.GppGood to R.string.scopes_instructions
        scopes.pending > 0 -> Icons.Outlined.RestartAlt to R.string.scopes_recheck
        scopes.unknown -> Icons.AutoMirrored.Outlined.HelpOutline to R.string.scopes_check
        else -> Icons.Outlined.CheckCircle to R.string.scopes_done
    }
    Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.primaryContainer) {
        Row(Modifier.fillMaxWidth().padding(20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(icon, null)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(scopeSummary(scopes), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(message, managerName(scopes.manager)), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

internal enum class ScopeGroup(val title: Int) {
    MISSING(R.string.scopes_not_selected),
    RESTART(R.string.scopes_waiting),
    UNKNOWN(R.string.scopes_unconfirmed),
    SELECTED(R.string.scopes_checked),
}

internal val ScopeEntry.group: ScopeGroup
    get() = when {
        scope == HookScope.EXCLUDED -> ScopeGroup.MISSING
        needsRestart -> ScopeGroup.RESTART
        scope == HookScope.UNKNOWN -> ScopeGroup.UNKNOWN
        else -> ScopeGroup.SELECTED
    }

@Composable
private fun ScopeGroups(entries: List<ScopeEntry>, wide: Boolean, onOpen: (HookTarget) -> Unit) {
    val groups = entries.groupBy { it.group }.toSortedMap()
    if (wide && groups.size > 1) {
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Column(Modifier.weight(1f)) {
                groups.entries.toList().dropLast(1).forEach { (group, rows) -> ScopeSection(group, rows, onOpen) }
            }
            Column(Modifier.weight(1f)) {
                val (group, rows) = groups.entries.last()
                ScopeSection(group, rows, onOpen)
            }
        }
    } else {
        groups.forEach { (group, rows) -> ScopeSection(group, rows, onOpen) }
    }
}

@Composable
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun ScopeSection(group: ScopeGroup, entries: List<ScopeEntry>, onOpen: (HookTarget) -> Unit) {
    SectionHeader(stringResource(group.title), trailing = entries.size.toString())
    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        entries.forEachIndexed { index, entry ->
            val info = entry.target.info()
            val selection = stringResource(group.title)
            ListItem(
                modifier = Modifier.semantics { stateDescription = selection },
                onClick = { onOpen(entry.target) },
                shapes = animatedSegmentedShapes(index, entries.size),
                colors = ListItemDefaults.segmentedColors(),
                leadingContent = { ShapedIcon(info.icon) },
                supportingContent = { Text(stringResource(info.summary)) },
                trailingContent = {
                    when (group) {
                        ScopeGroup.MISSING -> OpenChevron()
                        ScopeGroup.RESTART -> Icon(Icons.Outlined.Schedule, null)
                        ScopeGroup.UNKNOWN -> Icon(Icons.AutoMirrored.Outlined.HelpOutline, null)
                        ScopeGroup.SELECTED -> Icon(Icons.Outlined.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
                    }
                },
            ) {
                Text(stringResource(info.title))
            }
        }
    }
}
