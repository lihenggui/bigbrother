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

package li.mercury.bigbrother.core.data.bbd

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.root.CommandResult
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxFileKind
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class BbdSandboxStorageTest {
    @Test
    fun givenStorageSummaryJson_whenRead_thenParsesAppsAndLockedUsers() = runTest {
        val json = """
            {
              "apps": [
                {"uid": 10123, "package": "com.example.social", "install_id": "aaaa", "enabled": true, "file_count": 3, "total_bytes": 4096, "truncated": true, "omitted": 1},
                {"uid": 1010124, "package": "com.example.work", "install_id": "bbbb", "enabled": false, "file_count": 1, "total_bytes": 512, "truncated": false, "omitted": 0}
              ],
              "locked_users": [10]
            }
        """.trimIndent()
        val shell = TestBbdRootShell(json)

        val summary = RootShellBbdDataSource(shell, Dispatchers.Unconfined).getSandboxStorageSummary(userId = 0)

        assertContains(shell.lines.single(), "sandbox storage summary --user 0 --json")
        assertEquals(listOf("bbd sandbox storage"), shell.labels)
        assertEquals(listOf(true), shell.bulkFlags)
        assertEquals(2, summary.apps.size)
        assertEquals("com.example.social", summary.apps[0].packageName)
        assertEquals("aaaa", summary.apps[0].installId)
        assertEquals(3, summary.apps[0].fileCount)
        assertEquals(4096L, summary.apps[0].totalBytes)
        assertTrue(summary.apps[0].truncated)
        assertEquals(1, summary.apps[0].omitted)
        assertEquals(setOf(10), summary.lockedUsers)
    }

    @Test
    fun givenStorageListJson_whenRead_thenPassesExactUidAndInstallIdAndParsesFiles() = runTest {
        val json = """
            {
              "uid": 10123,
              "package": "com.example.social",
              "install_id": "1111",
              "enabled": true,
              "total_bytes": 1536,
              "truncated": false,
              "omitted": 0,
              "files": [
                {"path": "Pictures/cat.jpg", "size": 1024, "modified_ts": 1763393520, "kind": "image"},
                {"path": "Download/note.bin", "size": 512, "modified_ts": 1763390000, "kind": "future_kind"}
              ]
            }
        """.trimIndent()
        val shell = TestBbdRootShell(json)

        val listing = RootShellBbdDataSource(shell, Dispatchers.Unconfined).listSandboxFiles(
            uid = 10123,
            packageName = "com.example.social",
            installId = "1111",
        )

        assertContains(shell.lines.single(), "sandbox storage list 'com.example.social' --user 0 --uid 10123 --install-id '1111' --json")
        assertEquals(listOf("bbd sandbox storage"), shell.labels)
        assertEquals(listOf(true), shell.bulkFlags)
        assertEquals("1111", listing.installId)
        assertEquals(2, listing.files.size)
        assertEquals(SandboxFileKind.IMAGE, listing.files[0].kind)
        assertEquals(SandboxFileKind.OTHER, listing.files[1].kind)
        assertEquals(1536L, listing.totalBytes)
    }

    @Test
    fun givenSelectedPaths_whenExported_thenStreamsPathsViaHeredocWithoutTimeoutOrPathLogging() = runTest {
        val json = """
            {
              "exported": 2,
              "removed": 2,
              "kept": 0,
              "skipped": 0,
              "total_bytes": 2048,
              "truncated": false,
              "exported_paths": ["/storage/emulated/0/Pictures/BigBrother/com.example.social/a'b.jpg"]
            }
        """.trimIndent()
        val shell = TestBbdRootShell(json)

        val result = RootShellBbdDataSource(shell, Dispatchers.Unconfined).exportSandboxFiles(
            uid = 10123,
            packageName = "com.example.social",
            paths = listOf("Pictures/a'b.jpg", "Download/note\r.txt"),
            move = true,
            installId = "1111",
        )

        val cmd = shell.lines.single()
        assertFalse(cmd.contains("printf"))
        assertContains(cmd, "sandbox storage export 'com.example.social' --user 0 --uid 10123 --install-id '1111' --paths-json --move --json <<'__BB_STDIN__'")
        assertContains(cmd, "\n__BB_STDIN__\n")
        assertEquals(listOf("bbd sandbox storage"), shell.labels)
        assertEquals(listOf<Long?>(null), shell.timeouts)
        assertEquals(listOf(true), shell.bulkFlags)
        assertEquals(2, result.exported)
        assertEquals(2, result.removed)
        assertNull(result.partialFailure)
        assertEquals(listOf("/storage/emulated/0/Pictures/BigBrother/com.example.social/a'b.jpg"), result.exportedPaths)
    }

    @Test
    fun givenPartialErrorInsideSingleExport_whenParsed_thenPreservesCountsAndPartialFailure() = runTest {
        val shell = TestBbdRootShell(
            """{"exported":3,"removed":3,"kept":0,"skipped":0,"total_bytes":300,"truncated":false,"exported_paths":[],"partial_error":"No space left on device"}""",
        )

        val result = RootShellBbdDataSource(shell, Dispatchers.Unconfined).exportSandboxFiles(
            uid = 10123,
            packageName = "com.example.app",
            paths = null,
            move = true,
        )

        assertEquals(3, result.exported)
        assertEquals(LoadFailure.Operation.COMMAND_FAILED, result.partialFailure)
        assertEquals(listOf(true), shell.bulkFlags)
    }

    @Test
    fun givenDisableGuards_whenDisablingSandbox_thenPassesUidAndInstallId() = runTest {
        val shell = TestBbdRootShell("""{"was_enabled":true}""")

        RootShellBbdDataSource(shell, Dispatchers.Unconfined).disableSandbox(
            packageName = "com.example.app",
            userId = 0,
            uid = 10123,
            installId = "abcd",
        )

        assertContains(shell.lines.single(), "sandbox disable 'com.example.app' --user 0 --uid 10123 --install-id 'abcd' --json")
        assertEquals(listOf(false), shell.bulkFlags)
    }

    @Test
    fun givenLongPaths_whenExported_thenSplitsBatchesByUtf8ByteBudget() = runTest {
        val shell = TestBbdRootShell(
            """{"exported":1,"removed":0,"kept":0,"skipped":0,"total_bytes":10,"truncated":false,"exported_paths":[]}""",
        )
        // 50 paths of ~1000 bytes each exceed the 32 KiB per-batch limit while staying below 200 items.
        val longPaths = List(50) { index -> "Download/${"a".repeat(980)}_$index.txt" }

        RootShellBbdDataSource(shell, Dispatchers.Unconfined).exportSandboxFiles(
            uid = 10123,
            packageName = "com.example.app",
            paths = longPaths,
            move = false,
        )

        assertTrue(shell.lines.size >= 2)
        assertTrue(shell.timeouts.all { it == null })
    }

    @Test
    fun givenSecondBatchFailure_whenExportingManyPaths_thenPreservesFirstBatchAndPartialFailure() = runTest {
        var calls = 0
        val shell = TestBbdRootShell {
            calls++
            if (calls == 1) {
                CommandResult(
                    isSuccess = true,
                    code = 0,
                    output = """{"exported":200,"removed":200,"kept":0,"skipped":0,"total_bytes":2000,"truncated":false,"exported_paths":["/storage/emulated/0/Download/BigBrother/com.example.app/f0.txt"]}""",
                    error = "",
                )
            } else {
                CommandResult(
                    isSuccess = false,
                    code = 1,
                    output = "",
                    error = "Error: isolated storage is unavailable until the user unlocks the device",
                )
            }
        }
        val paths = List(205) { "Download/f$it.txt" }

        val result = RootShellBbdDataSource(shell, Dispatchers.Unconfined).exportSandboxFiles(
            uid = 10123,
            packageName = "com.example.app",
            paths = paths,
            move = true,
        )

        assertEquals(2, calls)
        assertEquals(200, result.exported)
        assertEquals(200, result.removed)
        assertEquals(listOf("/storage/emulated/0/Download/BigBrother/com.example.app/f0.txt"), result.exportedPaths)
        assertEquals(LoadFailure.Operation.STORAGE_LOCKED, result.partialFailure)
    }

    @Test
    fun givenAllSelection_whenExportedOrCleared_thenUsesAllFlagAndUid() = runTest {
        val exportShell = TestBbdRootShell("""{"exported":1,"removed":0,"kept":0,"skipped":0,"total_bytes":10,"truncated":true,"exported_paths":[]}""")
        val exported = RootShellBbdDataSource(exportShell, Dispatchers.Unconfined).exportSandboxFiles(10123, "com.example.app", paths = null, move = false)
        assertContains(exportShell.lines.single(), "sandbox storage export 'com.example.app' --user 0 --uid 10123 --all --json")
        assertTrue(exported.truncated)

        val clearShell = TestBbdRootShell("""{"deleted":3,"freed_bytes":99,"truncated":false}""")
        val cleared = RootShellBbdDataSource(clearShell, Dispatchers.Unconfined).clearSandboxFiles(1_010_123, "com.example.app", paths = null)
        assertContains(clearShell.lines.single(), "sandbox storage clear 'com.example.app' --user 10 --uid 1010123 --all --json")
        assertEquals(3, cleared.deleted)
        assertEquals(99L, cleared.freedBytes)
        assertFalse(cleared.truncated)
    }

    @Test
    fun givenEmptySelection_whenExportedOrCleared_thenSkipsShellInvocation() = runTest {
        val shell = TestBbdRootShell("{}")
        val source = RootShellBbdDataSource(shell, Dispatchers.Unconfined)

        val exported = source.exportSandboxFiles(10123, "com.example.app", paths = emptyList(), move = true)
        val cleared = source.clearSandboxFiles(10123, "com.example.app", paths = emptyList())

        assertTrue(shell.lines.isEmpty())
        assertEquals(0, exported.exported)
        assertEquals(0, cleared.deleted)
    }

    @Test
    fun givenMalformedJson_whenListingStorage_thenThrowsBadResponse() = runTest {
        val shell = TestBbdRootShell("not-json")

        assertFailsWith<RecordsException.BadResponse> {
            RootShellBbdDataSource(shell, Dispatchers.Unconfined).listSandboxFiles(10123, "com.example.app")
        }
    }
}
