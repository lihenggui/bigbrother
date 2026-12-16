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

package li.mercury.bigbrother.core.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * The header of a page about one app: its [icon] left of its [title], the
 * package under them. The app's records and its page in the jail share it,
 * so that one reads as the other's counterpart.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppPageTopBar(
    icon: @Composable () -> Unit,
    title: String,
    packageName: String,
    showBack: Boolean,
    onBack: () -> Unit,
    background: Color,
    scrollBehavior: TopAppBarScrollBehavior,
    modifier: Modifier = Modifier,
    titleStyle: @Composable TextStyle.() -> TextStyle = { this },
    titleTrailing: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val showTitleTrailing = titleTrailing != null && scrollBehavior.state.collapsedFraction < COLLAPSED_TRAILING_THRESHOLD
    MediumFlexibleTopAppBar(
        modifier = modifier,
        title = {
            Row(
                // MediumFlexibleTopAppBar pads the title row 8dp on the trailing edge; add 8dp to align with 16dp content cards.
                modifier = if (showTitleTrailing) Modifier.fillMaxWidth().padding(end = 8.dp) else Modifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = if (showTitleTrailing) Modifier.weight(1f) else Modifier,
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    icon()
                    Text(
                        title,
                        modifier = Modifier.rawTextSemantics(title),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = LocalTextStyle.current.titleStyle(),
                    )
                }
                if (showTitleTrailing) {
                    titleTrailing()
                }
            }
        },
        subtitle = {
            // An isolated process has no package to name.
            if (packageName.isNotEmpty()) {
                Text(packageName, maxLines = 1, overflow = TextOverflow.Ellipsis, style = LocalTextStyle.current.ltrContent())
            }
        },
        navigationIcon = {
            if (showBack) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                }
            }
        },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = background, scrolledContainerColor = background),
        scrollBehavior = scrollBehavior,
    )
}

private const val COLLAPSED_TRAILING_THRESHOLD = 0.5f
