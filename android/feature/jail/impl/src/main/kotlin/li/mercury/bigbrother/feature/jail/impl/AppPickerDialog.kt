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

import android.view.WindowInsetsController
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.core.layout.WindowSizeClass
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.designsystem.component.segmentShape
import li.mercury.bigbrother.core.model.InstalledApp
import li.mercury.bigbrother.core.ui.AppIcon
import li.mercury.bigbrother.core.ui.ContentKind
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.Message
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.appLabelStyle
import li.mercury.bigbrother.core.ui.failureReason
import li.mercury.bigbrother.core.ui.ltrContent
import li.mercury.bigbrother.core.ui.rememberPredictiveDismissProgress
import li.mercury.bigbrother.core.ui.R as UiR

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
    AppPickerDialog(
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

/**
 * Choose apps to isolate or keep visible. Full-screen on
 * a phone, a dialog on wider windows. The search field edits [query]
 * directly; [state] lists the apps that match it once they are worked out.
 */
@Composable
internal fun AppPickerDialog(
    state: AppPickerState,
    query: TextFieldState,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    onRetry: () -> Unit,
    onSelectedOnly: (Boolean) -> Unit = {},
) {
    // Material keeps full-screen dialogs to compact windows.
    val compact = !currentWindowAdaptiveInfoV2().windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)
    // Full-screen, it covers the system bars too, as the screen behind it does.
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = !compact,
        ),
    ) {
        val progress by rememberPredictiveDismissProgress(onDismiss)
        AppPickerSheet(
            state,
            query,
            compact,
            onToggle,
            onDismiss,
            onConfirm,
            onRetry,
            onSelectedOnly = onSelectedOnly,
            modifier = Modifier.graphicsLayer {
                val fraction = PredictiveBackEasing.transform(progress)
                scaleX = 1f - 0.1f * fraction
                scaleY = scaleX
            },
        )
    }
}

private val PredictiveBackEasing = CubicBezierEasing(0.1f, 0.1f, 0f, 1f)

/** What the dialog shows: the whole window when [compact], a card otherwise. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AppPickerSheet(
    state: AppPickerState,
    query: TextFieldState,
    compact: Boolean,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    onSelectedOnly: (Boolean) -> Unit = {},
) {
    if (compact) SystemBarsOver(MaterialTheme.colorScheme.surfaceContainer)
    Surface(
        modifier = if (compact) {
            modifier.fillMaxSize()
        } else {
            modifier
                .padding(24.dp)
                .widthIn(max = 560.dp)
                .heightIn(max = 640.dp)
        },
        shape = if (compact) RectangleShape else MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(if (compact) Modifier.systemBarsPadding().imePadding() else Modifier) {
            AppPickerContent(state, query, onToggle, onDismiss, onConfirm, onRetry, onSelectedOnly)
        }
    }
}

/**
 * Has the dialog's window draw the system bars' icons dark over a light
 * [background], as the app's own window does; the window starts with
 * light icons, unreadable there.
 */
@Composable
internal fun SystemBarsOver(background: Color) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    val light = background.luminance() > 0.5f
    SideEffect {
        val flags = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window?.insetsController?.setSystemBarsAppearance(if (light) flags else 0, flags)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ColumnScope.AppPickerContent(
    state: AppPickerState,
    query: TextFieldState,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    onRetry: () -> Unit,
    onSelectedOnly: (Boolean) -> Unit,
) {
    AppPickerHeader(state, onDismiss, onConfirm)
    val editor = state.visibility
    PickerSearch(query, stringResource(R.string.jail_add_search))
    if (editor != null) PickerFilters(editor.selectedOnly, state.selected.size, onSelectedOnly)
    AppPickerBody(state, onToggle, onRetry)
    if (editor == null || state.invalidSelection || editor.error != null) {
        HorizontalDivider()
        AppPickerFooter(state)
    }
}

@Composable
private fun AppPickerHeader(state: AppPickerState, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onDismiss, enabled = state.visibility?.saving != true) {
            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.jail_close))
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 4.dp, end = 8.dp),
        ) {
            Text(
                stringResource(if (state.forVisibility) R.string.jail_visible_picker else R.string.jail_add_apps),
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            state.visibility?.caller?.let { caller ->
                Text(
                    caller,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val count = state.selected.size
        Button(onClick = onConfirm, enabled = state.canConfirm) {
            Text(
                if (state.forVisibility) {
                    stringResource(R.string.jail_visible_save)
                } else if (count == 0) {
                    stringResource(R.string.jail_add_confirm_none)
                } else {
                    pluralStringResource(R.plurals.jail_add_confirm, count, count)
                },
            )
        }
    }
}

@Composable
internal fun PickerFilters(selectedOnly: Boolean, count: Int, onSelectedOnly: (Boolean) -> Unit) {
    Row(Modifier.padding(horizontal = 16.dp)) {
        FilterChip(
            selected = selectedOnly,
            onClick = { onSelectedOnly(!selectedOnly) },
            label = {
                Text(
                    stringResource(R.string.jail_visible_selected, count),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            },
            leadingIcon = if (selectedOnly) {
                { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize)) }
            } else {
                null
            },
        )
    }
}

@Composable
internal fun PickerSearch(query: TextFieldState, search: String) {
    TextField(
        state = query,
        textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .semantics { contentDescription = search },
        placeholder = { Text(search, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        lineLimits = TextFieldLineLimits.SingleLine,
        shape = CircleShape,
        colors = TextFieldDefaults.colors(
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
        ),
    )
}

@Composable
private fun ColumnScope.AppPickerBody(state: AppPickerState, onToggle: (String) -> Unit, onRetry: () -> Unit) {
    FadeThrough(state, kind = { it.kind() }, modifier = Modifier.weight(1f)) { shown ->
        val apps = shown.apps
        when {
            shown.failure != null -> Message(
                title = failureReason(shown.failure),
                body = "",
                actionLabel = stringResource(UiR.string.retry),
                onAction = onRetry,
            )

            apps == null -> BigBrotherLoadingIndicator(Modifier.fillMaxSize())

            apps.isEmpty() && shown.unavailable.isEmpty() -> Text(
                stringResource(if (shown.forVisibility) R.string.jail_visible_empty else R.string.jail_add_empty),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
            )

            else -> AppPickerList(apps, shown.selected, shown.unavailable, shown.forVisibility, onToggle, Modifier.fillMaxSize())
        }
    }
}

private fun AppPickerState.kind(): ContentKind = when {
    apps?.isEmpty() == true && unavailable.isEmpty() && failure == null -> ContentKind.Empty
    else -> ContentKind.of(failure, apps)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AppPickerList(
    apps: List<InstalledApp>,
    selected: Set<String>,
    unavailable: List<String>,
    forVisibility: Boolean,
    onToggle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val scrolled by remember { derivedStateOf { listState.canScrollBackward } }
    Column(modifier) {
        if (scrolled) HorizontalDivider()
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(start = 16.dp, top = if (forVisibility) 8.dp else 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
        ) {
            items(unavailable, key = { it }) { name ->
                val checked = name in selected
                ListItem(
                    modifier = Modifier.toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle(name) }),
                    supportingContent = { Text(stringResource(R.string.jail_visible_unavailable)) },
                    trailingContent = { Checkbox(checked = checked, onCheckedChange = null) },
                ) { Text(name, style = LocalTextStyle.current.ltrContent(), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            itemsIndexed(apps, key = { _, app -> app.packageName }) { index, app ->
                val checked = app.packageName in selected
                ListItem(
                    modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme)
                        .clip(segmentShape(index, apps.size))
                        .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle(app.packageName) }),
                    shapes = ListItemDefaults.segmentedShapes(index, apps.size),
                    colors = ListItemDefaults.segmentedColors(),
                    leadingContent = { AppIcon(app.info, app.info.label, 40.dp) },
                    supportingContent = { Text(app.packageName, style = LocalTextStyle.current.ltrContent(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingContent = { Checkbox(checked = checked, onCheckedChange = null) },
                    verticalAlignment = Alignment.CenterVertically,
                ) { Text(app.info.label, style = LocalTextStyle.current.appLabelStyle(app.info.label, app.packageName), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
    }
}

@Composable
private fun AppPickerFooter(state: AppPickerState) {
    val error = state.visibility?.error
    val isError = error != null || state.invalidSelection
    val tone = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (state.forVisibility) Icons.Outlined.Info else Icons.Outlined.RestartAlt,
            contentDescription = null,
            tint = tone,
            modifier = Modifier.size(18.dp),
        )
        Text(
            if (error != null) {
                failureReason(error)
            } else {
                stringResource(if (state.forVisibility) R.string.jail_visible_invalid else R.string.jail_add_restart)
            },
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = tone,
        )
    }
}
