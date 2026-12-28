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
import li.mercury.bigbrother.core.model.AppTimelineEntry
import li.mercury.bigbrother.core.model.Category
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.TimelineGranularity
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
    fun givenFileOlderThanABatchOfOtherRecords_whenOpened_thenItIsListed() = runTest {
        val others = List(MAX_ACCESSES) { testAccess("/proc/$it", Action.READ, Category.SYSTEM, lastSeen = 3000) }
        val viewModel = viewModel(others + testAccess("$FOLDER/favorite.txt", lastSeen = 2000), mainDispatcherRule.testDispatcher)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        runCurrent()

        val browser = assertNotNull(viewModel.uiState.value.browser)
        assertEquals(listOf("favorite.txt"), browser.tree.folder(FOLDER)?.children?.map { it.name })
        assertFalse(viewModel.uiState.value.truncated)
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

    @Test
    fun givenLookupOnlyInitialFolderAlongsideReads_whenOpened_thenSwitchesToAllAccessSoFolderIsReachable() = runTest {
        val viewModel = viewModel(
            accesses = listOf(
                testAccess("/storage/emulated/0/DCIM/photo.jpg", Action.READ, lastSeen = 2000),
                testAccess("$FOLDER/secret.pdf", Action.PROBE, lastSeen = 2100),
            ),
            worker = mainDispatcherRule.testDispatcher,
            initialLocation = FOLDER,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.uiState.collect {} }
        runCurrent()

        val browser = assertNotNull(viewModel.uiState.value.browser)
        assertFalse(browser.readOnly)
        assertEquals(FOLDER, browser.tree.resolve(FOLDER))
    }

    @Test
    fun givenCollapsedFolderDirectoryOnlyAndMixedFolder_whenOpened_thenEvidenceRemainsReachable() = runTest {
        // 1. Collapsed single-child folder DCIM -> DCIM/Camera resolves to DCIM/Camera.
        val collapsedVm = viewModel(
            accesses = listOf(testAccess("/storage/emulated/0/DCIM/Camera/a.jpg", Action.READ, lastSeen = 2000)),
            worker = mainDispatcherRule.testDispatcher,
            initialLocation = "/storage/emulated/0/DCIM",
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { collapsedVm.uiState.collect {} }
        runCurrent()
        val collapsedBrowser = assertNotNull(collapsedVm.uiState.value.browser)
        assertEquals("/storage/emulated/0/DCIM/Camera", collapsedBrowser.tree.resolve("/storage/emulated/0/DCIM"))

        // 2. Directory-only record on DCIM alone stays in parent (root) with readOnly = false so the DCIM row is visible.
        val dirOnlyVm = viewModel(
            accesses = listOf(
                testAccess("/storage/emulated/0/Pictures/b.jpg", Action.READ, lastSeen = 2000),
                testAccess("/storage/emulated/0/DCIM", Action.LIST, lastSeen = 2100),
            ),
            worker = mainDispatcherRule.testDispatcher,
            initialLocation = "/storage/emulated/0/DCIM",
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { dirOnlyVm.uiState.collect {} }
        runCurrent()
        val dirOnlyBrowser = assertNotNull(dirOnlyVm.uiState.value.browser)
        assertFalse(dirOnlyBrowser.readOnly)
        assertEquals(Location.ROOT, dirOnlyBrowser.tree.resolve("/storage/emulated/0/DCIM"))
        assertTrue(dirOnlyBrowser.tree.rootEntries.any { it.path == "/storage/emulated/0/DCIM" })

        // 3. Mixed read + probe burst drives showAllAccess via prefersAllFiles() and shows both files.
        val mixedBurst = AppTimelineEntry(
            id = "b:mix",
            granularity = TimelineGranularity.BURST,
            hourStart = null,
            firstSeen = 2100L,
            lastSeen = 2100L,
            category = Category.STORAGE,
            topic = null,
            paths = 2L,
            filesRead = 1L,
            allowed = 2L,
            denied = 0L,
            modes = 1 or 8,
            items = null,
            folder = "DCIM",
            samplePath = "/storage/emulated/0/DCIM/a.jpg",
        )
        val mixedVm = viewModel(
            accesses = listOf(
                testAccess("/storage/emulated/0/DCIM/a.jpg", Action.READ, lastSeen = 2000),
                testAccess("/storage/emulated/0/DCIM/probe.jpg", Action.PROBE, lastSeen = 2100),
            ),
            worker = mainDispatcherRule.testDispatcher,
            initialLocation = coveringFolder(mixedBurst),
            showAllAccess = prefersAllFiles(mixedBurst),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { mixedVm.uiState.collect {} }
        runCurrent()
        val mixedBrowser = assertNotNull(mixedVm.uiState.value.browser)
        assertFalse(mixedBrowser.readOnly)
        assertEquals(2, mixedBrowser.tree.folder("/storage/emulated/0/DCIM")?.children?.size)
    }

    @Test
    fun givenTargetFilePastFiveThousandAccessesWithNewerFileInSameFolder_whenOpened_thenPaginatesToFindTargetPath() = runTest {
        val accesses = buildList {
            add(testAccess("$FOLDER/recent.pdf", Action.READ, lastSeen = 20_000L))
            repeat(MAX_ACCESSES - 1) { i ->
                add(testAccess("/storage/emulated/0/Cache/f$i.tmp", Action.READ, lastSeen = 10_000L - i))
            }
            add(testAccess("$FOLDER/old.pdf", Action.READ, lastSeen = 100L))
        }
        val vm = viewModel(
            accesses = accesses,
            worker = mainDispatcherRule.testDispatcher,
            initialLocation = FOLDER,
            targetPath = "$FOLDER/old.pdf",
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        runCurrent()

        val browser = assertNotNull(vm.uiState.value.browser)
        assertEquals(FOLDER, browser.tree.resolve(FOLDER))
        assertTrue(browser.tree.folder(FOLDER)?.children?.any { it.path == "$FOLDER/old.pdf" } == true)
    }

    @Test
    fun givenSamePathOperationAndSplitBurstAcrossFiveThousandBoundary_whenOpenedWithTargetTimestamp_thenLoadsAllOperations() = runTest {
        val accesses = buildList {
            add(testAccess("$FOLDER/same.pdf", Action.READ, lastSeen = 20_000L))
            repeat(MAX_ACCESSES - 2) { i ->
                add(testAccess("/storage/emulated/0/Cache/f$i.tmp", Action.READ, lastSeen = 10_000L - i))
            }
            // Split burst + timestamp tie at positions 5,000 and 5,001.
            add(testAccess("$FOLDER/split_a.pdf", Action.READ, lastSeen = 500L))
            add(testAccess("$FOLDER/same.pdf", Action.PROBE, lastSeen = 500L))
        }
        val vm = viewModel(
            accesses = accesses,
            worker = mainDispatcherRule.testDispatcher,
            initialLocation = FOLDER,
            showAllAccess = true,
            targetPath = "$FOLDER/same.pdf",
            targetTimestamp = 500L,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        runCurrent()

        val browser = assertNotNull(vm.uiState.value.browser)
        val sameNode = assertNotNull(browser.tree.folder(FOLDER)?.children?.firstOrNull { it.path == "$FOLDER/same.pdf" })
        assertEquals(setOf(Action.READ, Action.PROBE), sameNode.accesses.mapTo(HashSet()) { it.action })
    }

    @Test
    fun givenCategoryFolderWithReadAndWrite_whenOpenedWithSummaryWriteFlag_thenShowsBothFiles() = runTest {
        val accesses = listOf(
            testAccess("/storage/emulated/0/DCIM/read.jpg", Action.READ, lastSeen = 2000L),
            testAccess("/storage/emulated/0/DCIM/written.jpg", Action.WRITE, lastSeen = 2100L),
        )
        val summary = assertNotNull(filesSummary(accesses))
        assertEquals(2, summary.mainFolder?.files)
        assertTrue(summary.hasWrite)

        val vm = viewModel(
            accesses = accesses,
            worker = mainDispatcherRule.testDispatcher,
            initialLocation = "/storage/emulated/0/DCIM",
            showAllAccess = summary.hasWrite,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        runCurrent()

        val browser = assertNotNull(vm.uiState.value.browser)
        assertFalse(browser.readOnly)
        assertEquals(2, browser.tree.folder("/storage/emulated/0/DCIM")?.children?.size)
    }

    @Test
    fun givenTwoHistoricalObservationsOfSameFile_whenOpenedWithTargetMetadata_thenOpensDetailsAndHighlightsEachTimestamp() = runTest {
        val filePath = "$FOLDER/report.pdf"
        val accesses = listOf(testAccess(filePath, Action.READ, lastSeen = 5_400L))
        val history = listOf(
            AccessPeriod(time = 5_400L, action = Action.READ, viaProvider = false, allowed = 1, denied = 0, subject = null),
            AccessPeriod(time = 4_000L, action = Action.READ, viaProvider = false, allowed = 1, denied = 0, subject = null),
        )

        val newer = viewModel(
            accesses = accesses,
            worker = mainDispatcherRule.testDispatcher,
            history = history,
            initialLocation = FOLDER,
            targetPath = filePath,
            targetTimestamp = 5_400L,
        )
        val older = viewModel(
            accesses = accesses,
            worker = mainDispatcherRule.testDispatcher,
            history = history,
            initialLocation = FOLDER,
            targetPath = filePath,
            targetTimestamp = 4_000L,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { newer.uiState.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { older.uiState.collect {} }
        runCurrent()

        val newerDetails = assertNotNull(newer.uiState.value.fileDetails)
        assertEquals(filePath, newerDetails.path)
        assertEquals(0, newerDetails.highlightedRunIndex)
        assertEquals(5_400L, newerDetails.highlightedTimestamp)

        val olderDetails = assertNotNull(older.uiState.value.fileDetails)
        assertEquals(filePath, olderDetails.path)
        assertEquals(1, olderDetails.highlightedRunIndex)
        assertEquals(4_000L, olderDetails.highlightedTimestamp)

        // Dismissing the auto-opened details stays dismissed across filter changes.
        older.dismissFileDetails()
        older.showReadOnly(false)
        runCurrent()
        assertNull(older.uiState.value.fileDetails)
    }

    @Test
    fun givenMultiFileBurstInterval_whenOpenedWithStartAndEnd_thenHighlightsRepresentativeWithinBurstOnly() = runTest {
        val repFile = "$FOLDER/second.jpg"
        val accesses = listOf(testAccess(repFile, Action.READ, lastSeen = 4_100L))

        // Case 1: burst [200, 205] where representative file was touched at 205.
        val vm1 = viewModel(
            accesses = listOf(testAccess(repFile, Action.READ, lastSeen = 205L)),
            worker = mainDispatcherRule.testDispatcher,
            history = listOf(AccessPeriod(Action.READ, false, 1, 0, 205L)),
            initialLocation = FOLDER,
            targetPath = repFile,
            targetTimestamp = 200L,
            targetEndTimestamp = 205L,
        )
        // Case 2: burst [4000, 4100] with history [4100, 3939] -> highlights 4100, not 3939.
        val vm2 = viewModel(
            accesses = accesses,
            worker = mainDispatcherRule.testDispatcher,
            history = listOf(
                AccessPeriod(Action.READ, false, 1, 0, 4_100L),
                AccessPeriod(Action.READ, false, 1, 0, 3_939L),
            ),
            initialLocation = FOLDER,
            targetPath = repFile,
            targetTimestamp = 4_000L,
            targetEndTimestamp = 4_100L,
        )
        // Case 3: burst [4000, 4050] with history [4100, 3939] -> no match inside burst, never bleeds to 3939.
        val vm3 = viewModel(
            accesses = accesses,
            worker = mainDispatcherRule.testDispatcher,
            history = listOf(
                AccessPeriod(Action.READ, false, 1, 0, 4_100L),
                AccessPeriod(Action.READ, false, 1, 0, 3_939L),
            ),
            initialLocation = FOLDER,
            targetPath = repFile,
            targetTimestamp = 4_000L,
            targetEndTimestamp = 4_050L,
        )
        // Case 4: earlier burst [3939, 3939] with history [4100, 3939] -> highlights 3939.
        val vm4 = viewModel(
            accesses = accesses,
            worker = mainDispatcherRule.testDispatcher,
            history = listOf(
                AccessPeriod(Action.READ, false, 1, 0, 4_100L),
                AccessPeriod(Action.READ, false, 1, 0, 3_939L),
            ),
            initialLocation = FOLDER,
            targetPath = repFile,
            targetTimestamp = 3_939L,
            targetEndTimestamp = 3_939L,
        )
        for (vm in listOf(vm1, vm2, vm3, vm4)) {
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        }
        runCurrent()

        assertEquals(205L, assertNotNull(vm1.uiState.value.fileDetails).highlightedTimestamp)
        assertEquals(4_100L, assertNotNull(vm2.uiState.value.fileDetails).highlightedTimestamp)
        assertNull(assertNotNull(vm3.uiState.value.fileDetails).highlightedTimestamp)
        assertEquals(3_939L, assertNotNull(vm4.uiState.value.fileDetails).highlightedTimestamp)
    }

    @Test
    fun givenProviderMediaCollection_whenDetailsLoaded_thenHighlightsHistoryAndRefusesFileOpen() = runTest {
        val collectionUri = "content://media/external/images/media"
        val queryAccess = Access(
            category = Category.PROVIDER,
            path = collectionUri,
            action = Action.QUERY,
            viaProvider = true,
            items = 12,
            allowed = 1,
            denied = 0,
            lastSeen = 5_000L,
            topic = null,
        )
        val periods = listOf(AccessPeriod(Action.QUERY, viaProvider = true, allowed = 1, denied = 0, time = 5_000L))
        var accessRequested = false
        val vm = viewModel(
            accesses = listOf(queryAccess),
            worker = mainDispatcherRule.testDispatcher,
            history = periods,
            ensureAccess = { accessRequested = true },
            initialLocation = Location.MEDIA,
            targetPath = collectionUri,
            targetTimestamp = 5_000L,
            targetEndTimestamp = 5_000L,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        runCurrent()

        val details = assertNotNull(vm.uiState.value.fileDetails)
        assertEquals(5_000L, details.highlightedTimestamp)
        assertFalse(isViewableFilePath(details.path, details.periods.orEmpty()))

        vm.ensureFileAccess(collectionUri)
        runCurrent()
        assertFalse(accessRequested)
        assertNull(vm.uiState.value.fileAccessResult)
    }

    private fun viewModel(
        accesses: List<Access>,
        worker: CoroutineDispatcher,
        history: List<AccessPeriod> = emptyList(),
        ensureAccess: suspend () -> Unit = {},
        initialLocation: String? = null,
        showAllAccess: Boolean = false,
        targetPath: String? = null,
        targetTimestamp: Long? = null,
        targetEndTimestamp: Long? = null,
    ) = AppFilesViewModel(
        accessRepository = TestAccessRepository(accesses = accesses, history = history),
        appInfoRepository = TestAppInfoRepository(),
        fileAccessRepository = TestFileAccessRepository(ensureAccess),
        savedState = SavedStateHandle(),
        defaultDispatcher = worker,
        uid = 10100,
        packageName = "com.example.reader",
        range = TimeRange.DAY,
        initialLocation = initialLocation,
        showAllAccess = showAllAccess,
        targetPath = targetPath,
        targetTimestamp = targetTimestamp,
        targetEndTimestamp = targetEndTimestamp,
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
