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

import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.ui.failureReason
import li.mercury.bigbrother.core.ui.rawTextSemantics
import li.mercury.bigbrother.core.ui.R as UiR

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun JailAppTopBar(
    title: String,
    subtitle: String,
    showBack: Boolean,
    background: Color,
    scrollBehavior: TopAppBarScrollBehavior,
    onBack: () -> Unit,
    titleStyle: @Composable TextStyle.() -> TextStyle = { this },
    subtitleStyle: @Composable TextStyle.() -> TextStyle = { this },
    actions: @Composable RowScope.() -> Unit = {},
) {
    MediumFlexibleTopAppBar(
        title = { Text(title, modifier = Modifier.rawTextSemantics(title), style = LocalTextStyle.current.titleStyle()) },
        subtitle = { Text(subtitle, style = LocalTextStyle.current.subtitleStyle()) },
        navigationIcon = {
            if (showBack) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(UiR.string.back))
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = background, scrolledContainerColor = background),
        actions = actions,
        scrollBehavior = scrollBehavior,
    )
}

@Composable
internal fun Note(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
    )
}

/** Why a change was not made, in a line. */
@Composable
internal fun failureText(failure: LoadFailure): String = when (failure) {
    LoadFailure.NoRoot, LoadFailure.ModuleMissing, LoadFailure.ModuleOutdated -> failureReason(failure)
    else -> stringResource(R.string.jail_failed, failureReason(failure))
}

/** Tells once why a change was not made. */
@Composable
internal fun ErrorEffect(error: LoadFailure?, snackbar: SnackbarHostState, onDismiss: () -> Unit) {
    val text = error?.let { failureText(it) }
    LaunchedEffect(error) {
        if (text == null) return@LaunchedEffect
        snackbar.showSnackbar(text)
        onDismiss()
    }
}
