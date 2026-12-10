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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame

class GroupsHookTest {
    private val directory = Files.createTempDirectory("groups").toFile()
    private val file = File(directory, "big_brother_sandbox")
    private var loads = 0
    private val readLogs = "android.permission.READ_LOGS"

    // log, update_engine_log, inet and a group given per user.
    private val groups = PermissionGroups(
        mapOf(
            readLogs to PermissionGroups.Entry(intArrayOf(1007, 1085), perUser = false),
            "android.permission.READ_UPDATE_ENGINE_LOGS" to PermissionGroups.Entry(intArrayOf(1085), perUser = false),
            "android.permission.INTERNET" to PermissionGroups.Entry(intArrayOf(3003), perUser = false),
            "android.permission.EXAMPLE_PER_USER" to PermissionGroups.Entry(intArrayOf(1077), perUser = true),
        ),
    )

    @AfterTest
    fun tearDown() {
        directory.deleteRecursively()
    }

    private fun hooker(
        text: String,
        table: PermissionGroups = groups,
        holdsPermission: (Int, String) -> Boolean = { _, _ -> true },
    ): GroupsHooker {
        val temporary = File(directory, "big_brother_sandbox.tmp")
        temporary.writeText(text)
        check(temporary.renameTo(file))
        val list = SandboxList(file, {}, { _, _ -> })
        list.reload()
        return GroupsHooker(
            SandboxHook.Health {},
            list,
            groups = {
                loads++
                table
            },
            holdsPermission = holdsPermission,
        )
    }

    private fun start(hooker: GroupsHooker, uid: Int, given: IntArray): Any? {
        val chain = TestHookChain(listOf(0, uid, intArrayOf(), false)) { given }
        val result = hooker.intercept(chain)
        assertEquals(1, chain.originalCalls)
        return result
    }

    @Test
    fun givenAnAppWithTheLogsWithheld_whenItsProcessStarts_thenItIsLeftWithoutTheGroupOnlyTheyGive() {
        val hooker = hooker("1010205 0000000000000001\nitems 1010205 none\nwithhold 1010205 $readLogs,android.permission.DUMP\n")

        val result = start(hooker, 1_010_205, intArrayOf(1007, 1085, 3003, 9997, 1_020_205, 1_050_205))

        // update_engine_log is also another permission's: the app may hold that one.
        assertContentEquals(intArrayOf(1085, 3003, 9997, 1_020_205, 1_050_205), result as IntArray)
    }

    @Test
    fun givenAnotherAppOrNoGroupWithheld_whenItsProcessStarts_thenTheSystemGroupsStand() {
        val hooker = hooker("1010205 0000000000000001\nitems 1010205 none\nwithhold 1010205 $readLogs\n10206 0000000000000002\nwithhold 10206 android.permission.DUMP\n")
        for (uid in listOf(10_205, 10_206, 10_207)) {
            val given = intArrayOf(1007, 3003, 9997)

            assertSame(given, start(hooker, uid, given))
        }
        // Only an app with a permission withheld has the configuration read.
        assertEquals(1, loads)
    }

    @Test
    fun givenAGroupGivenPerUser_whenItsOnlyPermissionIsWithheld_thenTheUsersGroupIsLeftOut() {
        val only = groups.onlyFrom(setOf("android.permission.EXAMPLE_PER_USER"), user = 10)

        assertEquals(setOf(1_001_077), only)
        assertEquals(emptySet(), groups.onlyFrom(setOf("android.permission.DUMP"), user = 0))
    }

    @Test
    fun givenAnotherSystemPermissionSharingLogGroup_whenAppDoesNotHoldIt_thenLogGroupIsStillRemoved() {
        val oemPermission = "com.vendor.permission.READ_SYSTEM_LOGS"
        val oemGroups = PermissionGroups(
            mapOf(
                readLogs to PermissionGroups.Entry(intArrayOf(1007), perUser = false),
                oemPermission to PermissionGroups.Entry(intArrayOf(1007), perUser = false),
            ),
        )
        var held = emptySet<String>()
        val checked = mutableListOf<String>()
        val hooker = hooker(
            "10205 0000000000000001\nitems 10205 none\nwithhold 10205 $readLogs\n",
            table = oemGroups,
        ) { _, permission ->
            checked += permission
            permission in held
        }

        val stripped = start(hooker, 10_205, intArrayOf(1007, 3003)) as IntArray
        assertContentEquals(intArrayOf(3003), stripped)
        assertEquals(listOf(oemPermission), checked)

        // When the app actually holds the other non-withheld permission, the group stays.
        held = setOf(oemPermission)
        val kept = start(hooker, 10_205, intArrayOf(1007, 3003)) as IntArray
        assertContentEquals(intArrayOf(1007, 3003), kept)
    }

    @Test
    fun givenUniqueGroupMapping_whenStarting_thenNoPermissionCheckIsNeeded() {
        var checks = 0
        val hooker = hooker(
            "10205 0000000000000001\nitems 10205 none\nwithhold 10205 android.permission.EXAMPLE_PER_USER\n",
        ) { _, _ ->
            checks++
            false
        }

        val stripped = start(hooker, 10_205, intArrayOf(1077, 3003)) as IntArray
        assertContentEquals(intArrayOf(3003), stripped)
        assertEquals(0, checks)
    }

    @Test
    fun givenProcessWithoutAnyWithheldGroup_whenOverlappingPermissionExists_thenNoPermissionCheckRuns() {
        val oemGroups = PermissionGroups(
            mapOf(
                readLogs to PermissionGroups.Entry(intArrayOf(1007), perUser = false),
                "com.vendor.permission.READ_SYSTEM_LOGS" to PermissionGroups.Entry(intArrayOf(1007), perUser = false),
            ),
        )
        var checks = 0
        val hooker = hooker(
            "10205 0000000000000001\nitems 10205 none\nwithhold 10205 $readLogs\n",
            table = oemGroups,
        ) { _, _ ->
            checks++
            false
        }
        val given = intArrayOf(3003, 9997)
        assertSame(given, start(hooker, 10_205, given))
        assertEquals(0, checks)
    }
}
