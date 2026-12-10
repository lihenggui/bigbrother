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

package li.mercury.bigbrother.hook

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProjectionHookTest {
    private val directory = Files.createTempDirectory("projection").toFile()
    private val file = File(directory, "big_brother_sandbox")

    @AfterTest
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun hooker(text: String): ProjectionPermissionHooker {
        val temporary = File(directory, "big_brother_sandbox.tmp")
        temporary.writeText(text)
        assertTrue(temporary.renameTo(file))
        val list = SandboxList(file, {}, { _, _ -> })
        list.reload()
        return ProjectionPermissionHooker(SandboxHook.Health {}, list)
    }

    @Test
    fun givenAnAppWithTheScreenContentKeptFromIt_whenSystemUiAsks_thenItMayNotSkipTheQuestion() {
        val hooker = hooker("1010205 0000000000000001\nitems 1010205 none\nwithhold 1010205 android.permission.CAPTURE_VIDEO_OUTPUT,$PROJECT_MEDIA_OP\n")
        val chain = TestHookChain(listOf(1_010_205, "com.example.capture")) { true }

        assertEquals(false, hooker.intercept(chain))
        assertEquals(0, chain.originalCalls)
    }

    @Test
    fun givenAnotherAppOrUser_whenSystemUiAsks_thenTheSystemAnswers() {
        val hooker = hooker("1010205 0000000000000001\nitems 1010205 none\nwithhold 1010205 $PROJECT_MEDIA_OP\n10206 0000000000000002\nwithhold 10206 android.permission.GET_ACCOUNTS_PRIVILEGED\n")
        for (uid in listOf(10_205, 10_206, 10_207)) {
            val chain = TestHookChain(listOf(uid, "com.example.capture")) { true }

            assertEquals(true, hooker.intercept(chain))
            assertEquals(1, chain.originalCalls)
        }
    }
}
