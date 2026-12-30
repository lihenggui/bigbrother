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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.GlobalPreset
import li.mercury.bigbrother.core.ui.Pop
import li.mercury.bigbrother.core.ui.isModeSupported
import li.mercury.bigbrother.core.ui.R as UiR

/** Connected Material 3 Expressive preset selector for global Jail defaults. */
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
            ConnectedButtons(
                options = GlobalPreset.entries,
                selected = active,
                onSelect = onSelect,
                label = { preset ->
                    when (preset) {
                        GlobalPreset.BALANCED -> stringResource(UiR.string.jail_preset_balanced)
                        GlobalPreset.STRICT -> stringResource(UiR.string.jail_preset_strict)
                    }
                },
            )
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
