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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxExportResult
import li.mercury.bigbrother.core.model.SandboxFile
import li.mercury.bigbrother.core.model.SandboxFileKind
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.repository.TestAppInfoRepository
import li.mercury.bigbrother.core.testing.repository.TestSandboxStorageRepository
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SandboxFilesViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val storageRepository = TestSandboxStorageRepository()

    private val sampleFiles = listOf(
        SandboxFile("Pictures/cat.jpg", 2048, 1_763_393_520L, SandboxFileKind.IMAGE),
        SandboxFile("Download/invoice.pdf", 8192, 1_763_390_000L, SandboxFileKind.DOCUMENT),
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun TestScope.viewModel(
        uid: Int = UID,
        packageName: String = PACKAGE,
        installId: String? = null,
        refresh: Boolean = true,
        applicationScope: CoroutineScope = backgroundScope + UnconfinedTestDispatcher(testScheduler),
    ): SandboxFilesViewModel {
        val viewModel = SandboxFilesViewModel(
            uid = uid,
            packageName = packageName,
            initialInstallId = installId,
            storageRepository = storageRepository,
            appInfoRepository = TestAppInfoRepository(),
            applicationScope = applicationScope,
            currentUserId = 0,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        if (refresh) viewModel.refresh()
        return viewModel
    }

    @Test
    fun givenSavedFiles_whenLoaded_thenPopulatesListingAndBytes() = runTest {
        storageRepository.setAppFiles(UID, PACKAGE, enabled = true, files = sampleFiles, truncated = true, omitted = 1)

        val viewModel = viewModel()

        val state = viewModel.uiState.value
        assertFalse(state.loading)
        assertNull(state.failure)
        assertEquals(2, state.files.size)
        assertEquals(10_240L, state.totalBytes)
        assertTrue(state.truncated)
        assertEquals(1, state.omitted)
        assertNull(state.otherUser)
    }

    @Test
    fun givenOtherAndroidUser_whenLoaded_thenRecordsOtherUserId() = runTest {
        val workUid = 1_010_156
        storageRepository.setAppFiles(workUid, PACKAGE, enabled = true, files = sampleFiles)

        val viewModel = viewModel(uid = workUid)

        assertEquals(10, viewModel.uiState.value.otherUser)
    }

    @Test
    fun givenFiles_whenSelectingAndRefreshing_thenPrunesVanishedSelections() = runTest {
        storageRepository.setAppFiles(UID, PACKAGE, enabled = true, files = sampleFiles)
        val viewModel = viewModel()

        viewModel.toggleSelection("Pictures/cat.jpg")
        assertTrue(viewModel.uiState.value.selecting)
        assertEquals(setOf("Pictures/cat.jpg"), viewModel.uiState.value.selected)

        viewModel.selectAll()
        assertTrue(viewModel.uiState.value.allSelected)

        storageRepository.setAppFiles(UID, PACKAGE, enabled = true, files = listOf(sampleFiles[1]))
        viewModel.refresh()
        assertEquals(setOf("Download/invoice.pdf"), viewModel.uiState.value.selected)

        viewModel.clearSelection()
        assertFalse(viewModel.uiState.value.selecting)
    }

    @Test
    fun givenSelectedFile_whenExportedWithMove_thenExportsSelectedAndRefreshesList() = runTest {
        storageRepository.setAppFiles(UID, PACKAGE, enabled = true, files = sampleFiles)
        val viewModel = viewModel()
        viewModel.toggleSelection("Pictures/cat.jpg")

        viewModel.export(all = false, move = true)

        val call = storageRepository.exportCalls.single()
        assertEquals(listOf("Pictures/cat.jpg"), call.paths)
        assertTrue(call.move)
        assertEquals(listOf(sampleFiles[1]), viewModel.uiState.value.files)
        assertFalse(viewModel.uiState.value.selecting)
        assertEquals(
            StorageActionMessage.Exported(exported = 1, kept = 0, skipped = 0, truncated = false),
            viewModel.uiState.value.message,
        )
        viewModel.dismissMessage()
        assertNull(viewModel.uiState.value.message)
    }

    @Test
    fun givenKeptAndSkippedFiles_whenExportAllRuns_thenReportsFullOutcome() = runTest {
        storageRepository.setAppFiles(UID, PACKAGE, enabled = true, files = sampleFiles)
        storageRepository.exportOverride = { _, _, _, _ ->
            SandboxExportResult(exported = 2, removed = 1, kept = 1, skipped = 1, totalBytes = 4096, truncated = true)
        }
        val viewModel = viewModel()

        viewModel.export(all = true, move = true)

        assertEquals(
            StorageActionMessage.Exported(exported = 2, kept = 1, skipped = 1, truncated = true),
            viewModel.uiState.value.message,
        )
    }

    @Test
    fun givenFiles_whenCleared_thenDeletesAndShowsClearedMessage() = runTest {
        storageRepository.setAppFiles(UID, PACKAGE, enabled = false, files = sampleFiles)
        val viewModel = viewModel()

        viewModel.clear(all = true)

        assertNull(storageRepository.clearCalls.single().paths)
        assertTrue(viewModel.uiState.value.files.isEmpty())
        assertEquals(
            StorageActionMessage.Cleared(deleted = 2, freedBytes = 10_240L, truncated = false),
            viewModel.uiState.value.message,
        )
    }

    @Test
    fun givenLockedStorage_whenLoaded_thenSurfacesStorageLockedFailure() = runTest {
        storageRepository.listFailure = RecordsException.CommandFailed(LoadFailure.Operation.STORAGE_LOCKED)

        val viewModel = viewModel()

        assertEquals(LoadFailure.Operation.STORAGE_LOCKED, viewModel.uiState.value.failure)
    }

    @Test
    fun givenPostExportRefreshFailure_whenExportSucceeds_thenKeepsSuccessMessageAndDisablesActionsUntilRetried() = runTest {
        storageRepository.setAppFiles(UID, PACKAGE, enabled = true, files = sampleFiles)
        val viewModel = viewModel()
        storageRepository.listFailure = RecordsException.CommandFailed(LoadFailure.Operation.TIMED_OUT)

        viewModel.export(all = true, move = false)

        assertEquals(
            StorageActionMessage.Exported(exported = 2, kept = 0, skipped = 0, truncated = false),
            viewModel.uiState.value.message,
        )
        assertEquals(LoadFailure.Operation.TIMED_OUT, viewModel.uiState.value.failure)
        assertNull(viewModel.uiState.value.error)

        // Further destructive actions stay blocked until a fresh listing succeeds.
        viewModel.clear(all = true)
        assertTrue(storageRepository.clearCalls.isEmpty())
    }

    @Test
    fun givenPartialBatchFailure_whenExporting_thenRefreshesAndReportsBothProgressAndError() = runTest {
        storageRepository.setAppFiles(UID, PACKAGE, enabled = true, files = sampleFiles)
        storageRepository.exportOverride = { _, _, _, _ ->
            storageRepository.setAppFiles(UID, PACKAGE, enabled = true, files = listOf(sampleFiles[1]))
            SandboxExportResult(
                exported = 1,
                removed = 1,
                kept = 0,
                skipped = 0,
                totalBytes = 2048,
                partialFailure = LoadFailure.Operation.STORAGE_LOCKED,
            )
        }
        val viewModel = viewModel()

        viewModel.export(all = true, move = true)

        assertEquals(listOf(sampleFiles[1]), viewModel.uiState.value.files)
        assertEquals(
            StorageActionMessage.Exported(exported = 1, kept = 0, skipped = 0, truncated = false),
            viewModel.uiState.value.message,
        )
        assertEquals(LoadFailure.Operation.STORAGE_LOCKED, viewModel.uiState.value.error)
    }

    @Test
    fun givenReplacementInstallReusingSameUid_whenExportingOrClearing_thenPinsInstallIdAndRefuses() = runTest {
        storageRepository.setAppFiles(UID, PACKAGE, enabled = true, files = sampleFiles, installId = "install-1")
        val viewModel = viewModel()

        // App uninstalled and reinstalled reusing the exact same UID under a new install_id.
        val replacementFiles = listOf(SandboxFile("Pictures/new.jpg", 512, 1_763_400_000L, SandboxFileKind.IMAGE))
        storageRepository.setAppFiles(UID, PACKAGE, enabled = true, files = replacementFiles, installId = "install-2")

        viewModel.clear(all = true)

        assertEquals("install-1", storageRepository.clearCalls.single().installId)
        assertEquals(LoadFailure.Operation.COMMAND_FAILED, viewModel.uiState.value.failure)
        assertEquals(replacementFiles, storageRepository.listings[UID to PACKAGE]?.files)
    }

    @Test
    fun givenUnverifiedRestoredScreen_whenClearCalledBeforeRefresh_thenRefusesAction() = runTest {
        storageRepository.setAppFiles(UID, PACKAGE, enabled = true, files = sampleFiles, installId = "install-1")
        val viewModel = viewModel(refresh = false)

        viewModel.clear(all = true)
        viewModel.export(all = true, move = true)

        assertTrue(storageRepository.clearCalls.isEmpty())
        assertTrue(storageRepository.exportCalls.isEmpty())
    }

    private companion object {
        const val UID = 10156
        const val PACKAGE = "com.example.social"
    }
}
