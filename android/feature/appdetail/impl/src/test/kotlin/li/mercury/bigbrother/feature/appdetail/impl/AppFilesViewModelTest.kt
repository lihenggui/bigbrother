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

package li.mercury.bigbrother.feature.appdetail.impl

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AccessRepository
import li.mercury.bigbrother.core.model.Access
import li.mercury.bigbrother.core.model.AccessPeriod
import li.mercury.bigbrother.core.model.Action
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.testing.MainDispatcherRule
import li.mercury.bigbrother.core.testing.data.testAccess
import li.mercury.bigbrother.core.testing.repository.TestAccessRepository
import li.mercury.bigbrother.core.testing.repository.TestAppInfoRepository
import li.mercury.bigbrother.core.testing.repository.TestFileAccessRepository
import org.junit.Rule
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AppFilesViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun givenFullRecordBatch_whenFilesAreBuilt_thenWorkerPreparesTreeAndKeepsTruncation() = runTest {
        val worker = QueuedDispatcher()
        val viewModel = viewModel(
            List(MAX_ACCESSES - 2) { testAccess("$FOLDER/probed-$it.txt", Action.PROBE, lastSeen = 2000) } +
                testAccess("$FOLDER/favorite.txt", lastSeen = 2000) + testAccess("media:images", Action.QUERY, Category.PROVIDER, lastSeen = 2000),
            worker,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        runCurrent()
        assertNull(viewModel.uiState.value.browser)
        worker.runNext()
        runCurrent()
        assertNull(viewModel.uiState.value.browser)
        worker.runNext()
        runCurrent()

        val reads = assertNotNull(viewModel.uiState.value.browser)
        assertTrue(reads.readOnly)
        assertEquals(listOf("favorite.txt"), reads.tree.folder(FOLDER)?.children?.map { it.name })
        assertEquals(listOf("media:images"), reads.tree.collections.map { it.path })
        assertTrue(viewModel.uiState.value.truncated)

        viewModel.showReadOnly(false)
        runCurrent()
        assertSame(reads, viewModel.uiState.value.browser)
        worker.runNext()
        runCurrent()
        val all = assertNotNull(viewModel.uiState.value.browser)
        assertFalse(all.readOnly)
        assertEquals(MAX_ACCESSES - 1, all.tree.folder(FOLDER)?.children?.size)
        assertTrue(viewModel.uiState.value.truncated)
    }

    @Test
    fun givenPendingFilters_whenChanged_thenOnlyTheLatestTreeIsPublished() = runTest {
        val worker = QueuedDispatcher()
        val viewModel = viewModel(
            listOf(testAccess("$FOLDER/read.txt", lastSeen = 2000), testAccess("$FOLDER/favorite.txt", Action.PROBE, lastSeen = 2000)),
            worker,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        runCurrent()
        worker.runNext()
        runCurrent()
        worker.runNext()
        runCurrent()
        val original = assertNotNull(viewModel.uiState.value.browser)

        viewModel.openSearch()
        viewModel.search("absent")
        runCurrent()
        viewModel.search("  FAVORITE  ")
        runCurrent()
        viewModel.showReadOnly(false)
        runCurrent()

        worker.runNext()
        runCurrent()
        assertSame(original, viewModel.uiState.value.browser)
        worker.runNext()
        runCurrent()
        assertSame(original, viewModel.uiState.value.browser)
        worker.runNext()
        runCurrent()
        val browser = assertNotNull(viewModel.uiState.value.browser)
        assertTrue(browser.filtering)
        assertFalse(browser.readOnly)
        assertNotNull(browser.tree.folder("$FOLDER/favorite.txt"))
        assertNull(browser.tree.folder("$FOLDER/read.txt"))
    }

    @Test
    fun givenRootDenied_whenOpeningFile_thenStateShowsAccessFailure() = runTest {
        val viewModel = viewModel(emptyList(), mainDispatcherRule.testDispatcher, ensureAccess = { throw RecordsException.NoRoot() })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }

        viewModel.ensureFileAccess("$FOLDER/read.txt")
        runCurrent()

        assertEquals(FileAccessResult.Failed(LoadFailure.NoRoot), viewModel.uiState.value.fileAccessResult)
    }

    @Test
    fun givenFileAccessRequested_whenCollectionStops_thenResultIsAvailableOnReturn() = runTest {
        val access = CompletableDeferred<Unit>()
        val viewModel = viewModel(emptyList(), mainDispatcherRule.testDispatcher, ensureAccess = { access.await() })
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        runCurrent()

        val path = "$FOLDER/read.txt"
        viewModel.ensureFileAccess(path)
        collector.cancel()
        advanceTimeBy(5_001)
        access.complete(Unit)
        runCurrent()

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        runCurrent()
        val result = assertNotNull(viewModel.uiState.value.fileAccessResult)
        assertEquals(FileAccessResult.Granted(path), result)

        viewModel.onFileAccessHandled(result)
        runCurrent()
        assertNull(viewModel.uiState.value.fileAccessResult)
    }

    @Test
    fun givenHistoryAtTheDaemonsLimit_whenFileDetailsShown_thenMarkedPartial() = runTest {
        val path = "$FOLDER/read.txt"
        fun details(accesses: Int): FileDetails {
            val history = List(accesses) { AccessPeriod(Action.READ, viaProvider = false, allowed = 1, denied = 0, time = 5000L - it) }
            val viewModel = viewModel(emptyList(), mainDispatcherRule.testDispatcher, history = history)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
            viewModel.showFileDetails(path)
            runCurrent()
            return assertNotNull(viewModel.uiState.value.fileDetails)
        }

        assertTrue(details(AccessRepository.HISTORY_LIMIT).partial)
        assertFalse(details(AccessRepository.HISTORY_LIMIT - 1).partial)
    }

    private fun viewModel(
        accesses: List<Access>,
        worker: CoroutineDispatcher,
        history: List<AccessPeriod> = emptyList(),
        ensureAccess: suspend () -> Unit = {},
    ) = AppFilesViewModel(
        accessRepository = TestAccessRepository(accesses = accesses, history = history),
        appInfoRepository = TestAppInfoRepository(),
        fileAccessRepository = TestFileAccessRepository(ensureAccess),
        savedState = SavedStateHandle(),
        defaultDispatcher = worker,
        uid = 10100,
        packageName = "com.example.reader",
        range = TimeRange.DAY,
    )

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val work = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            work.addLast(block)
        }

        fun runNext() = work.removeFirst().run()
    }

    companion object {
        private const val FOLDER = "/storage/emulated/0/Documents"
    }
}
