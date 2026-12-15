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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Phone
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.window.core.layout.WindowSizeClass
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.model.ContactField
import li.mercury.bigbrother.core.model.ContactGrant
import li.mercury.bigbrother.core.ui.ExpandChevron
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.Message
import li.mercury.bigbrother.core.ui.Reveal
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.failureReason
import li.mercury.bigbrother.core.ui.rememberPredictiveDismissProgress
import li.mercury.bigbrother.core.ui.R as UiR

@Composable
internal fun ContactPickerDialog(
    state: ContactPickerUiState,
    query: TextFieldState,
    caller: String?,
    inherited: Boolean,
    onClose: () -> Unit,
    onToggle: (ContactGrant) -> Unit,
    onSelectedOnly: (Boolean) -> Unit,
    onPreview: (Boolean) -> Unit,
    onClear: () -> Unit,
    onRemoveUnavailable: () -> Unit,
    onRetry: () -> Unit,
    onSave: () -> Unit,
    saveHint: Int? = null,
) {
    val window = currentWindowAdaptiveInfoV2().windowSizeClass
    val landscape = window.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND) &&
        !window.isHeightAtLeastBreakpoint(WindowSizeClass.HEIGHT_DP_MEDIUM_LOWER_BOUND)
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            dismissOnBackPress = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            securePolicy = SecureFlagPolicy.SecureOn,
        ),
    ) {
        val progress by rememberPredictiveDismissProgress(onClose)
        val background = MaterialTheme.colorScheme.surfaceContainer
        SystemBarsOver(background)
        Surface(
            modifier = Modifier.fillMaxSize().graphicsLayer {
                scaleX = 1f - 0.1f * progress
                scaleY = scaleX
            },
            color = background,
        ) {
            BoxWithConstraints(Modifier.systemBarsPadding().imePadding(), contentAlignment = Alignment.Center) {
                val wide = !landscape && maxWidth >= 840.dp
                val density = LocalDensity.current
                val short = maxHeight < 340.dp * density.fontScale
                val searching = short && WindowInsets.ime.getBottom(density) > 0
                Column(Modifier.widthIn(max = 1200.dp).fillMaxSize()) {
                    if (!searching) ContactHeader(state, caller, inherited, wide, short, onClose, onPreview)
                    when {
                        state.failure != null -> Message(
                            title = failureReason(state.failure),
                            body = "",
                            actionLabel = stringResource(UiR.string.retry),
                            onAction = onRetry,
                        )

                        state.contacts == null -> BigBrotherLoadingIndicator(Modifier.fillMaxSize())

                        else -> {
                            Row(Modifier.weight(1f)) {
                                FadeThrough(state, kind = { it.previewing && !wide }, modifier = Modifier.weight(1f)) { shown ->
                                    if (shown.previewing && !wide) {
                                        ContactPreview(shown)
                                    } else {
                                        ContactList(shown, query, landscape, searching, onToggle, onSelectedOnly, onClear, onRemoveUnavailable)
                                    }
                                }
                                if (wide) {
                                    VerticalDivider()
                                    ContactPreview(state, Modifier.weight(0.85f))
                                }
                            }
                            if (!searching) ContactFooter(state, short, saveHint, onSave)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContactHeader(
    state: ContactPickerUiState,
    caller: String?,
    inherited: Boolean,
    wide: Boolean,
    short: Boolean,
    onClose: () -> Unit,
    onPreview: (Boolean) -> Unit,
) {
    val preview = state.previewing && !wide
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClose, enabled = !state.saving) {
            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.jail_close))
        }
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(
                stringResource(if (preview) R.string.jail_contacts_preview else R.string.jail_contacts_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!short || caller != null) {
                val scope = when {
                    caller == null -> stringResource(R.string.jail_contacts_global)
                    inherited -> stringResource(R.string.jail_contacts_pin, caller)
                    else -> stringResource(R.string.jail_contacts_local, caller)
                }
                Text(scope, style = MaterialTheme.typography.bodySmall, maxLines = if (short) 1 else 3, overflow = TextOverflow.Ellipsis)
            }
        }
        if (!wide && state.contacts != null) {
            TextButton(onClick = { onPreview(!preview) }, enabled = !state.saving) {
                Text(stringResource(if (preview) R.string.jail_contacts_edit else R.string.jail_contacts_preview))
            }
        }
    }
}

@Composable
private fun ContactFooter(state: ContactPickerUiState, short: Boolean, saveHint: Int?, onSave: () -> Unit) {
    Column {
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = if (short) 0.dp else 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                val count = state.preview.size
                if (!short) Text(pluralStringResource(R.plurals.jail_contacts_count, count, count), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.jail_contacts_limit, state.selected.size, ContactGrant.MAX_ROWS),
                    style = MaterialTheme.typography.bodySmall,
                )
                saveHint?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
                state.saveError?.let { Text(failureReason(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
            Button(onClick = onSave, enabled = state.canSave && saveHint == null) { Text(stringResource(R.string.jail_visible_save)) }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ContactList(
    state: ContactPickerUiState,
    query: TextFieldState,
    landscape: Boolean,
    searching: Boolean,
    onToggle: (ContactGrant) -> Unit,
    onSelectedOnly: (Boolean) -> Unit,
    onClear: () -> Unit,
    onRemoveUnavailable: () -> Unit,
) {
    val people = state.contacts.orEmpty()
    var expanded by remember { mutableStateOf<Long?>(null) }
    // A landscape keyboard can leave just enough height for the search field.
    Row(Modifier.fillMaxSize()) {
        if (landscape) {
            Column(Modifier.weight(0.85f)) {
                PickerSearch(query, stringResource(R.string.jail_contacts_search))
                if (!searching) ContactFilters(state, onSelectedOnly, onClear)
            }
        }
        LazyColumn(Modifier.weight(1f)) {
            if (!landscape) {
                item {
                    PickerSearch(query, stringResource(R.string.jail_contacts_search))
                    if (!searching) ContactFilters(state, onSelectedOnly, onClear)
                }
            }
            if (state.unavailable.isNotEmpty()) {
                item {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        val count = state.unavailable.size
                        Text(pluralStringResource(R.plurals.jail_contacts_missing, count, count), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = onRemoveUnavailable, enabled = !state.saving) { Text(stringResource(R.string.jail_contacts_remove)) }
                    }
                }
            }
            if (people.isEmpty()) {
                item { Text(stringResource(R.string.jail_contacts_empty), Modifier.padding(20.dp)) }
            }
            items(people, key = { it.id }) { person ->
                ContactRow(
                    person = person,
                    state = state,
                    expanded = person.id == expanded,
                    onExpand = { expanded = person.id.takeUnless { it == expanded } },
                    onToggle = onToggle,
                    modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
                )
            }
        }
    }
}

@Composable
private fun ContactFilters(state: ContactPickerUiState, onSelectedOnly: (Boolean) -> Unit, onClear: () -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        PickerFilters(state.selectedOnly, state.preview.size, onSelectedOnly)
        TextButton(onClick = onClear, enabled = state.selected.isNotEmpty() && !state.saving) {
            Text(stringResource(R.string.jail_contacts_clear))
        }
    }
}

@Composable
private fun ContactRow(
    person: PickerContact,
    state: ContactPickerUiState,
    expanded: Boolean,
    onExpand: () -> Unit,
    onToggle: (ContactGrant) -> Unit,
    modifier: Modifier = Modifier,
) {
    val count = person.fields.count { it.grant in state.selected }
    Surface(
        modifier = modifier.padding(horizontal = 16.dp, vertical = 3.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceBright,
    ) {
        Column {
            val action = stringResource(if (expanded) R.string.jail_contacts_collapse else R.string.jail_contacts_expand)
            Surface(color = if (count == 0) MaterialTheme.colorScheme.surfaceBright else MaterialTheme.colorScheme.secondaryContainer) {
                Row(
                    Modifier.fillMaxWidth().clickable(onClickLabel = action, onClick = onExpand).padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Outlined.Person, contentDescription = null)
                    Column(Modifier.weight(1f)) {
                        Text(person.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val detail = person.fields.getOrNull(1)?.value
                        if (count > 0 || detail != null) {
                            val label = if (count > 0) stringResource(R.string.jail_contacts_progress, count, person.fields.size) else detail.orEmpty()
                            Text(label, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    ExpandChevron(expanded)
                }
            }
            Reveal(expanded) {
                Column {
                    for (field in person.fields) {
                        val checked = field.grant in state.selected
                        val room = state.selected.size < ContactGrant.MAX_ROWS || state.selected.any { it.rowId == field.grant.rowId }
                        FieldRow(field, checked, !state.saving && room) { onToggle(field.grant) }
                    }
                }
            }
        }
    }
}

@Composable
private fun FieldRow(field: ContactField, checked: Boolean? = null, enabled: Boolean = true, onToggle: () -> Unit = {}) {
    val (icon, type) = when (field.kind) {
        ContactField.Kind.NAME -> Icons.Outlined.Person to R.string.jail_contacts_name
        ContactField.Kind.PHONE -> Icons.Outlined.Phone to R.string.jail_contacts_phone
        ContactField.Kind.EMAIL -> Icons.Outlined.Email to R.string.jail_contacts_email
    }
    val toggle = if (checked == null) Modifier else Modifier.toggleable(checked, enabled, Role.Checkbox) { onToggle() }
    Row(
        Modifier.fillMaxWidth().then(toggle).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f)) {
            Text(stringResource(type), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(field.value, style = MaterialTheme.typography.bodyLarge)
        }
        if (checked != null) Checkbox(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun ContactPreview(state: ContactPickerUiState, modifier: Modifier = Modifier) {
    LazyColumn(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Text(
                stringResource(if (state.preview.isEmpty()) R.string.jail_contacts_none else R.string.jail_contacts_preview_detail),
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        items(state.preview, key = { it.id }) { person ->
            Surface(
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.surfaceBright,
                shape = MaterialTheme.shapes.large,
            ) {
                Column { person.fields.forEach { FieldRow(it) } }
            }
        }
    }
}
