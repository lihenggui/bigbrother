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

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.Pop

/**
 * Built-in global isolation presets for items in [ITEM_ORDER].
 * Network access and connection recording are left untouched.
 */
enum class GlobalPreset {
    BALANCED,
    STRICT,
    ;

    fun modes(sdkInt: Int = Build.VERSION.SDK_INT): Map<SandboxItem, SandboxMode> = when (this) {
        STRICT -> ITEM_ORDER.associateWith { SandboxMode.ON }

        BALANCED -> ITEM_ORDER.associateWith { item ->
            when (item) {
                SandboxItem.STORAGE -> if (isModeSupported(SandboxMode.SELECTED_PHOTOS, sdkInt)) {
                    SandboxMode.SELECTED_PHOTOS
                } else {
                    SandboxMode.ON
                }

                SandboxItem.LOCATION, SandboxItem.CAMERA, SandboxItem.MICROPHONE -> SandboxMode.FOREGROUND

                else -> SandboxMode.ON
            }
        }
    }
}

/** The preset that matches every item in [ITEM_ORDER], or null for a custom combination. */
internal fun matchingGlobalPreset(
    global: Map<SandboxItem, SandboxMode>,
    sdkInt: Int = Build.VERSION.SDK_INT,
): GlobalPreset? {
    val effective = ITEM_ORDER.associateWith { global[it] ?: it.default }
    return GlobalPreset.entries.firstOrNull { it.modes(sdkInt) == effective }
}

/** Connected Material 3 Expressive preset selector for global Jail defaults. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun GlobalPresetCard(
    active: GlobalPreset?,
    applying: Boolean,
    onSelect: (GlobalPreset) -> Unit,
    modifier: Modifier = Modifier,
    sdkInt: Int = Build.VERSION.SDK_INT,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceBright,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.jail_preset_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Pop(applying) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }
            GlobalPresetButtons(active = active, onSelect = onSelect)
            FadeThrough(active, kind = { it }) { shown ->
                val summary = when (shown) {
                    GlobalPreset.BALANCED -> if (isModeSupported(SandboxMode.SELECTED_PHOTOS, sdkInt)) {
                        stringResource(R.string.jail_preset_balanced_summary)
                    } else {
                        stringResource(R.string.jail_preset_balanced_summary_legacy)
                    }

                    GlobalPreset.STRICT -> stringResource(R.string.jail_preset_strict_summary)

                    null -> stringResource(R.string.jail_preset_custom_summary)
                }
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun GlobalPresetButtons(
    active: GlobalPreset?,
    onSelect: (GlobalPreset) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        GlobalPreset.entries.forEachIndexed { index, preset ->
            val isSelected = active == preset
            val shapes = when (index) {
                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                else -> ButtonGroupDefaults.connectedTrailingButtonShapes()
            }
            val label = when (preset) {
                GlobalPreset.BALANCED -> stringResource(R.string.jail_preset_balanced)
                GlobalPreset.STRICT -> stringResource(R.string.jail_preset_strict)
            }
            ToggleButton(
                checked = isSelected,
                onCheckedChange = { if (!isSelected) onSelect(preset) },
                shapes = shapes,
                modifier = Modifier
                    .weight(1f)
                    .semantics {
                        role = Role.RadioButton
                        selected = isSelected
                    },
            ) {
                if (isSelected) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        modifier = Modifier.size(ToggleButtonDefaults.IconSize),
                    )
                    Spacer(Modifier.width(ToggleButtonDefaults.IconSpacing))
                }
                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
