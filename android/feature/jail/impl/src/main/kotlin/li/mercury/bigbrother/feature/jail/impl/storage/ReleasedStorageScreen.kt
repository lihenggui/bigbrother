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

package li.mercury.bigbrother.feature.jail.impl.storage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import li.mercury.bigbrother.core.designsystem.component.BigBrotherLoadingIndicator
import li.mercury.bigbrother.core.ui.AppIcon
import li.mercury.bigbrother.core.ui.ContentKind
import li.mercury.bigbrother.core.ui.FadeThrough
import li.mercury.bigbrother.core.ui.LoadFailureMessage
import li.mercury.bigbrother.core.ui.Message
import li.mercury.bigbrother.core.ui.animatedRow
import li.mercury.bigbrother.core.ui.appLabelStyle
import li.mercury.bigbrother.core.ui.appNameWithUser
import li.mercury.bigbrother.feature.jail.impl.JailAppTopBar
import li.mercury.bigbrother.feature.jail.impl.LinkRow
import li.mercury.bigbrother.feature.jail.impl.R
import li.mercury.bigbrother.feature.jail.impl.network.formatBytes

/** Lists released apps that still keep saved files in isolated storage. */
@Composable
fun ReleasedStorageScreen(
    onBack: () -> Unit,
    onOpenStorage: (uid: Int, packageName: String, installId: String?) -> Unit,
    viewModel: ReleasedStorageViewModel,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose {}
    }
    ReleasedStorageScreen(
        state = state,
        onBack = onBack,
        onRefresh = viewModel::refresh,
        onOpenStorage = onOpenStorage,
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ReleasedStorageScreen(
    state: ReleasedStorageUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpenStorage: (uid: Int, packageName: String, installId: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val background = MaterialTheme.colorScheme.surfaceContainer

    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = background,
        topBar = {
            JailAppTopBar(
                title = stringResource(R.string.jail_storage_released_title),
                subtitle = stringResource(R.string.jail_storage_released_subtitle),
                showBack = true,
                background = background,
                scrollBehavior = scrollBehavior,
                onBack = onBack,
            )
        },
    ) { padding ->
        FadeThrough(state, kind = { it.contentKind() }) { shown ->
            when {
                shown.failure != null -> LoadFailureMessage(
                    shown.failure,
                    onRetry = onRefresh,
                    modifier = Modifier.padding(padding),
                )

                shown.loading -> BigBrotherLoadingIndicator(Modifier.fillMaxSize().padding(padding))

                shown.apps.isEmpty() && shown.lockedUsers.isEmpty() -> Message(
                    title = stringResource(R.string.jail_storage_released_empty_title),
                    body = stringResource(R.string.jail_storage_released_empty_body),
                    modifier = Modifier.padding(padding),
                )

                else -> ReleasedStorageList(shown, padding, onOpenStorage)
            }
        }
    }
}

@Composable
private fun ReleasedStorageList(
    state: ReleasedStorageUiState,
    padding: PaddingValues,
    onOpenStorage: (uid: Int, packageName: String, installId: String?) -> Unit,
) {
    val separator = stringResource(R.string.jail_summary_separator)
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .wrapContentWidth(Alignment.CenterHorizontally)
            .widthIn(max = 840.dp),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = padding.calculateTopPadding() + 8.dp,
            bottom = 24.dp + padding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        if (state.lockedUsers.isNotEmpty()) {
            item(key = "locked", contentType = "notice") {
                StorageNoticeBanner(
                    text = stringResource(R.string.jail_storage_locked_summary),
                    modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme).padding(bottom = 8.dp),
                )
            }
        }
        state.apps.forEachIndexed { index, item ->
            val app = item.storage
            item(key = "${app.uid}:${app.packageName}:${app.installId}", contentType = "app") {
                val countText = if (app.truncated) {
                    pluralStringResource(R.plurals.jail_storage_file_count_plus, app.fileCount, app.fileCount)
                } else {
                    pluralStringResource(R.plurals.jail_storage_file_count, app.fileCount, app.fileCount)
                }
                LinkRow(
                    title = appNameWithUser(item.name, item.otherUser, app.packageName),
                    titleStyle = { appLabelStyle(item.name, app.packageName, item.otherUser) },
                    supporting = listOf(countText, formatBytes(app.totalBytes)).joinToString(separator),
                    onClick = { onOpenStorage(app.uid, app.packageName, app.installId.takeIf { it.isNotBlank() }) },
                    index = index,
                    count = state.apps.size,
                    leading = { AppIcon(item.info, item.name, 40.dp) },
                    modifier = Modifier.animatedRow(this, MaterialTheme.motionScheme),
                )
            }
        }
    }
}

private fun ReleasedStorageUiState.contentKind(): ContentKind = when {
    failure != null -> ContentKind.Failure
    loading -> ContentKind.Loading
    apps.isEmpty() && lockedUsers.isEmpty() -> ContentKind.Empty
    else -> ContentKind.Content
}
