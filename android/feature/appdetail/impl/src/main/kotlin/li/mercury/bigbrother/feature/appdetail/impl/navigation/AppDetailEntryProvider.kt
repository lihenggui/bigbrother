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

package li.mercury.bigbrother.feature.appdetail.impl.navigation

import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.navigation3.ListDetailSceneStrategy
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.navigation.BottomSheetSceneStrategy
import li.mercury.bigbrother.core.navigation.Navigator
import li.mercury.bigbrother.feature.appdetail.api.navigation.AppDetailNavKey
import li.mercury.bigbrother.feature.appdetail.api.navigation.AppFilesNavKey
import li.mercury.bigbrother.feature.appdetail.api.navigation.AppRecordsNavKey
import li.mercury.bigbrother.feature.appdetail.api.navigation.RecordNavKey
import li.mercury.bigbrother.feature.appdetail.api.navigation.navigateToAppFiles
import li.mercury.bigbrother.feature.appdetail.api.navigation.navigateToAppRecords
import li.mercury.bigbrother.feature.appdetail.api.navigation.navigateToRecord
import li.mercury.bigbrother.feature.appdetail.impl.AppDetailScreen
import li.mercury.bigbrother.feature.appdetail.impl.AppDetailViewModel
import li.mercury.bigbrother.feature.appdetail.impl.AppFilesScreen
import li.mercury.bigbrother.feature.appdetail.impl.AppFilesViewModel
import li.mercury.bigbrother.feature.appdetail.impl.AppRecordsScreen
import li.mercury.bigbrother.feature.appdetail.impl.AppRecordsViewModel
import li.mercury.bigbrother.feature.appdetail.impl.OpenAppFilesCallback
import li.mercury.bigbrother.feature.appdetail.impl.OpenAppRecordCallback
import li.mercury.bigbrother.feature.appdetail.impl.RecordScreen
import li.mercury.bigbrother.feature.appdetail.impl.RecordViewModel

/**
 * Registers an app's page and the page of all its records as the detail
 * pane, and its file browser and records as the extra pane beside them. In compact and medium windows a
 * record opens in a bottom sheet over the page instead.
 */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
fun EntryProviderScope<NavKey>.appDetailEntries(navigator: Navigator, onOpenJail: (uid: Int, packageName: String) -> Unit) {
    appDetailEntry(navigator, onOpenJail)
    appRecordsEntry(navigator)
    appFilesEntry(navigator)
    recordEntry(navigator)
}

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
private fun EntryProviderScope<NavKey>.appDetailEntry(navigator: Navigator, onOpenJail: (uid: Int, packageName: String) -> Unit) {
    entry<AppDetailNavKey>(metadata = ListDetailSceneStrategy.detailPane()) { key ->
        // The record open beside the page, whose row is marked as selected.
        val openRecord = navigator.state.currentSubStack.lastOrNull() as? RecordNavKey
        AppDetailScreen(
            focusCategory = key.category,
            openRecord = openRecord?.takeIf { it.uid == key.uid }?.let { "${it.topic}:${it.source}" },
            onBack = navigator::goBack,
            onOpenFiles = navigator.openFiles(key.uid, key.packageName),
            onOpenRecord = navigator.openRecord(key.uid, key.packageName),
            onOpenAllRecords = { shown -> navigator.navigateToAppRecords(key.uid, key.packageName, shown) },
            onRangeChange = navigator::closeFilesAndRecord,
            onOpenJail = { packageName -> onOpenJail(key.uid, packageName) },
            viewModel = hiltViewModel<AppDetailViewModel, AppDetailViewModel.Factory>(
                key = "${key.uid}:${key.rangeHours}:${key.category.orEmpty()}",
            ) { factory ->
                factory.create(key.uid, key.packageName, TimeRange.fromHours(key.rangeHours))
            },
        )
    }
}

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
private fun EntryProviderScope<NavKey>.appRecordsEntry(navigator: Navigator) {
    entry<AppRecordsNavKey>(metadata = ListDetailSceneStrategy.detailPane()) { key ->
        AppRecordsScreen(
            openRecord = navigator.state.currentSubStack.lastOrNull() is RecordNavKey,
            onBack = navigator::goBack,
            onOpenFiles = navigator.openFiles(key.uid, key.packageName),
            onOpenRecord = navigator.openRecord(key.uid, key.packageName),
            onRangeChange = navigator::closeFilesAndRecord,
            viewModel = hiltViewModel<AppRecordsViewModel, AppRecordsViewModel.Factory>(
                key = "records:${key.uid}:${key.rangeHours}",
            ) { factory ->
                factory.create(key.uid, key.packageName, TimeRange.fromHours(key.rangeHours))
            },
        )
    }
}

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
private fun EntryProviderScope<NavKey>.appFilesEntry(navigator: Navigator) {
    entry<AppFilesNavKey>(metadata = ListDetailSceneStrategy.extraPane()) { key ->
        AppFilesScreen(
            uid = key.uid,
            initialLocation = key.location,
            onBack = navigator::goBack,
            viewModel = hiltViewModel<AppFilesViewModel, AppFilesViewModel.Factory>(
                key = "${key.uid}:${key.rangeHours}:${key.location.orEmpty()}:${key.showAllAccess}:${key.fromFocusedPeriod}:${key.targetPath.orEmpty()}:${key.targetTimestamp}:${key.targetEndTimestamp}",
            ) { factory ->
                factory.create(
                    key.uid,
                    key.packageName,
                    TimeRange.fromHours(key.rangeHours),
                    key.location,
                    key.showAllAccess,
                    key.fromFocusedPeriod,
                    key.targetPath,
                    key.targetTimestamp,
                    key.targetEndTimestamp,
                )
            },
        )
    }
}

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
private fun EntryProviderScope<NavKey>.recordEntry(navigator: Navigator) {
    entry<RecordNavKey>(
        metadata = ListDetailSceneStrategy.extraPane() + BottomSheetSceneStrategy.bottomSheet(),
    ) { key ->
        RecordScreen(
            uid = key.uid,
            packageName = key.packageName,
            onClose = navigator::goBack,
            viewModel = hiltViewModel<RecordViewModel, RecordViewModel.Factory>(
                key = "${key.uid}:${key.rangeHours}:${key.topic}:${key.source}:${key.fromFocusedPeriod}:${key.entryId.orEmpty()}:${key.targetTimestamp}:${key.targetEndTimestamp}",
            ) { factory ->
                factory.create(
                    key.uid,
                    key.packageName,
                    TimeRange.fromHours(key.rangeHours),
                    key.topic,
                    key.source,
                    key.fromFocusedPeriod,
                    key.targetTimestamp,
                    key.targetEndTimestamp,
                )
            },
        )
    }
}

/** Opens an app's files or a record of it beside the page they were chosen on, whichever of its pages that is. */
private fun Navigator.openFiles(uid: Int, packageName: String): OpenAppFilesCallback = { location, range, showAllAccess, fromFocusedPeriod, targetPath, targetTimestamp, targetEndTimestamp ->
    navigateToAppFiles(uid, packageName, range, location, showAllAccess, fromFocusedPeriod, targetPath, targetTimestamp, targetEndTimestamp)
}

private fun Navigator.openRecord(uid: Int, packageName: String): OpenAppRecordCallback = { topic, source, range, fromFocusedPeriod, entryId, targetTimestamp, targetEndTimestamp ->
    navigateToRecord(uid, packageName, range, topic, source, fromFocusedPeriod, entryId, targetTimestamp, targetEndTimestamp)
}

/** What is open beside a page belongs to the range it was opened in. */
private fun Navigator.closeFilesAndRecord() {
    state.currentSubStack.removeAll { it is AppFilesNavKey || it is RecordNavKey }
}
