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

package li.mercury.bigbrother.core.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.bbd.BbdSandboxClearResult
import li.mercury.bigbrother.core.data.bbd.BbdSandboxExportResult
import li.mercury.bigbrother.core.data.bbd.TestBbdDataSource
import li.mercury.bigbrother.core.data.bbd.TestBbdRootShell
import li.mercury.bigbrother.core.model.LoadFailure
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RootSandboxStorageRepositoryTest {
    @Test
    fun givenExportedFiles_whenExported_thenScansTargetUserExportRootsWithoutPassingPaths() = runTest {
        val scannedUsers = mutableListOf<Int>()
        val scanner = object : MediaFileScanner {
            override suspend fun scanExportRoots(userId: Int) {
                scannedUsers += userId
            }
        }
        val bbd = object : TestBbdDataSource() {
            override suspend fun exportSandboxFiles(
                uid: Int,
                packageName: String,
                paths: List<String>?,
                move: Boolean,
                installId: String?,
            ): BbdSandboxExportResult = BbdSandboxExportResult(
                exported = 1,
                removed = 1,
                kept = 0,
                skipped = 0,
                totalBytes = 128,
                truncated = false,
                exportedPaths = listOf("/storage/emulated/10/Pictures/BigBrother/com.example.app/a.jpg"),
                partialFailure = LoadFailure.Operation.STORAGE_LOCKED,
            )
        }

        val repo = RootSandboxStorageRepository(bbd, scanner) { error("Unexpected picker") }
        assertEquals(0L, repo.revision.value)
        val result = repo.exportFiles(uid = 1_010_123, packageName = "com.example.app", paths = null, move = true, installId = "id-1")

        assertEquals(1, result.exported)
        assertEquals(LoadFailure.Operation.STORAGE_LOCKED, result.partialFailure)
        assertEquals(listOf(10), scannedUsers)
        assertEquals(1L, repo.revision.value)
    }

    @Test
    fun givenZeroExportedFiles_whenExported_thenSkipsExportRootScan() = runTest {
        val scannedUsers = mutableListOf<Int>()
        val scanner = object : MediaFileScanner {
            override suspend fun scanExportRoots(userId: Int) {
                scannedUsers += userId
            }
        }
        val bbd = object : TestBbdDataSource() {
            override suspend fun exportSandboxFiles(
                uid: Int,
                packageName: String,
                paths: List<String>?,
                move: Boolean,
                installId: String?,
            ): BbdSandboxExportResult = BbdSandboxExportResult(
                exported = 0,
                removed = 0,
                kept = 0,
                skipped = 1,
                totalBytes = 0,
                truncated = false,
                exportedPaths = emptyList(),
            )
        }

        val repo = RootSandboxStorageRepository(bbd, scanner) { error("Unexpected picker") }
        repo.exportFiles(uid = 10123, packageName = "com.example.app", paths = null, move = false)

        assertTrue(scannedUsers.isEmpty())
    }

    @Test
    fun givenRootMediaFileScanner_whenScanningExportRoots_thenTargetsProfileExportDirsOnBulkShell() = runTest {
        val shell = TestBbdRootShell("")
        RootMediaFileScanner(shell).scanExportRoots(userId = 10)

        assertEquals(listOf("media scan"), shell.labels)
        assertEquals(listOf(true), shell.bulkFlags)
        assertContains(shell.lines.single(), "Pictures DCIM Movies Music Download")
        assertContains(shell.lines.single(), "/storage/emulated/10/\$d/BigBrother")
        assertContains(shell.lines.single(), "content call --user 10 --uri content://media --method scan_file --arg")
        assertFalse(shell.lines.single().contains("com.example"))

        val failingShell = TestBbdRootShell { throw RecordsException.CommandFailed() }
        // Must swallow best-effort scan failure without failing the export.
        RootMediaFileScanner(failingShell).scanExportRoots(userId = 0)
    }

    @Test
    fun givenExportCancelledDuringMediaScan_whenExported_thenRevisionWasAlreadyIncremented() = runTest {
        val scanner = object : MediaFileScanner {
            override suspend fun scanExportRoots(userId: Int): Unit = throw CancellationException("caller cleared")
        }
        val bbd = object : TestBbdDataSource() {
            override suspend fun exportSandboxFiles(
                uid: Int,
                packageName: String,
                paths: List<String>?,
                move: Boolean,
                installId: String?,
            ): BbdSandboxExportResult = BbdSandboxExportResult(
                exported = 1,
                removed = 1,
                kept = 0,
                skipped = 0,
                totalBytes = 64,
                truncated = false,
                exportedPaths = listOf("/storage/emulated/0/Download/BigBrother/com.example.app/a.txt"),
            )
        }

        val repo = RootSandboxStorageRepository(bbd, scanner) { error("Unexpected picker") }
        assertFailsWith<CancellationException> {
            repo.exportFiles(uid = 10123, packageName = "com.example.app", paths = null, move = true)
        }
        assertEquals(1L, repo.revision.value)
    }

    @Test
    fun givenClearCancelledInFlight_whenCleared_thenRevisionStillIncrements() = runTest {
        val bbd = object : TestBbdDataSource() {
            override suspend fun clearSandboxFiles(
                uid: Int,
                packageName: String,
                paths: List<String>?,
                installId: String?,
            ): BbdSandboxClearResult = throw CancellationException("caller cleared")
        }

        val repo = RootSandboxStorageRepository(
            bbd,
            object : MediaFileScanner {
                override suspend fun scanExportRoots(userId: Int) = Unit
            },
        ) { error("Unexpected picker") }

        assertFailsWith<CancellationException> {
            repo.clearFiles(uid = 10123, packageName = "com.example.app", paths = null)
        }
        assertEquals(1L, repo.revision.value)
    }
}
