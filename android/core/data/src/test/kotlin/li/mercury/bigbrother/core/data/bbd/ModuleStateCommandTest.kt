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
import li.mercury.bigbrother.core.data.root.CommandResult
import li.mercury.bigbrother.core.data.root.shellQuoted
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModuleStateCommandTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class Run(val output: String, val error: String, val code: Int) {
        val lines = output.lines()
    }

    /**
     * Runs the command the data source sends for the module's state against
     * [data], with the programs in [bin] ahead of the system's.
     */
    private suspend fun runState(data: File, bin: File): Run {
        val shell = TestBbdRootShell { CommandResult(isSuccess = true, code = 0, output = "", error = "") }
        RootShellBbdDataSource(shell, Dispatchers.Unconfined).getDiagnostics()
        val command = shell.lines[shell.labels.indexOf("module state")]
            .replace("d=/data/adb/big_brother;", "d=${data.path.shellQuoted()};")
        // The root shell is shared: the command must leave no variables behind.
        val errors = folder.newFile()
        val process = ProcessBuilder("sh", "-c", "$command; echo \"[\${d-}\${f-}\${p-}]\"")
            .redirectError(errors)
            .apply { environment()["PATH"] = "${bin.path}:${System.getenv("PATH")}" }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val code = process.waitFor()
        return Run(output, errors.readText(), code)
    }

    private fun program(bin: File, name: String, script: String) = File(bin, name).apply {
        writeText("#!/bin/sh\n$script\n")
        setExecutable(true)
    }

    @Test
    fun givenModuleFiles_whenStateCommandRuns_thenPrintsOnlyThoseFilesAndThePidBytes() = runTest {
        val data = folder.newFolder("big brother")
        File(data, "supervisor.pid").writeBytes(ByteArray(6))
        File(data, "bbd.pid").writeBytes(ByteArray(0))
        File(data, "bbd.log").writeText("log")
        File(data, "unrelated.db").writeText("other")
        val bin = folder.newFolder("bin")
        program(bin, "getprop", "[ \"\$1\" != sys.boot.reason ] || echo reboot,test")

        val run = runState(data, bin)

        assertEquals(0, run.code)
        assertEquals("", run.error)
        val supervisor = run.lines.single { it.startsWith("supervisor.pid:") }
        assertEquals(List(6) { "\\0" }, supervisor.removePrefix("supervisor.pid:").trim().split(Regex("\\s+")))
        assertContains(run.lines, "bbd.pid:")
        assertEquals(1, run.lines.count { it.endsWith("/big brother/bbd.log") })
        assertFalse(run.output.contains("unrelated.db"))
        assertContains(run.lines, "sys.boot.reason: reboot,test")
        assertContains(run.lines, "ro.boot.bootreason: ")
        assertContains(run.lines, "persist.sys.boot.reason.history: ")
        assertEquals("[]", run.lines.last { it.isNotEmpty() })
    }

    @Test
    fun givenFilesAndPropertiesThatCannotBeRead_whenStateCommandRuns_thenPrintsTheErrors() = runTest {
        val data = folder.newFolder("big_brother")
        File(data, "supervisor.pid").writeText("4242\n")
        val bin = folder.newFolder("bin")
        program(bin, "od", "echo \"od: read error\" >&2; exit 1")
        program(bin, "getprop", "echo \"getprop: \$1: unavailable\" >&2; exit 1")

        val run = runState(data, bin)

        assertEquals(0, run.code)
        assertEquals("", run.error)
        assertContains(run.lines, "od: read error")
        assertContains(run.lines, "supervisor.pid:")
        assertContains(run.lines, "getprop: sys.boot.reason: unavailable")
        // A missing file is named rather than left out.
        assertTrue(run.lines.any { it.contains("boot_pending") })
    }
}
