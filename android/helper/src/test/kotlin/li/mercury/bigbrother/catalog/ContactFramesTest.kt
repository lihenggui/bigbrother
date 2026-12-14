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

package li.mercury.bigbrother.catalog

import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_ALLOWED
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_IGNORED
import org.junit.Test
import kotlin.test.assertEquals

class ContactFramesTest {
    @Test fun givenAnOriginalDenial_whenSwitchingToSelection_thenNoAccessIsGranted() {
        val op = "android:read_contacts"
        for (initial in listOf(MODE_ALLOWED, MODE_IGNORED)) {
            val android = FakeAndroid()
            android.pmGrant(FakeAndroid.CONTACTS)
            android.userSetsMode(op, initial)
            val daemon = DaemonDouble(android)
            daemon.enable()
            daemon.check()
            assertEquals(MODE_IGNORED, android.mode(op))
            daemon.set("contacts", "selected:")
            repeat(3) { daemon.check() }
            assertEquals(initial, android.mode(op))
            assertEquals(if (initial == MODE_ALLOWED) 2 else 0, android.helperWrites.getOrDefault(op, 0))
        }
    }

    @Test fun givenOneUnreadableInstallation_whenApplyingAndClearing_thenOtherAppsAndTheClearStillReachTheProvider() {
        val calls = mutableListOf<String>()
        val replies = mutableListOf<String>()
        val receiver = ContactFrames(HelperFrames(replies::add), { 2500L }, { uid, _ ->
            check(uid != 10101)
            true
        }, { _, _, rows ->
            calls += rows
            "-"
        })
        receiver.route("1 row 10100 com.example.app abc selected:")
        receiver.route("1 row 10101 com.example.other def selected:")
        receiver.route("1 apply 2 0")
        receiver.route("2 apply 0 1")
        repeat(2) { receiver.answerNext() }
        assertEquals(listOf("10100 abc selected:", ""), calls)
        assertEquals(listOf("contacts 1 ok -", "contacts 2 ok -"), replies)
    }

    @Test fun givenMissingAndStaleRows_whenCommitting_thenOnlyCompleteCurrentSnapshotsReachTheProvider() {
        val calls = mutableListOf<String>()
        val replies = mutableListOf<String>()
        val receiver = ContactFrames(HelperFrames(replies::add), { 1000L }, { uid, _ -> uid == 10100 }, { _, _, rows ->
            calls += rows
            "10100"
        })
        receiver.route("1 row 10100 com.example.app abc selected:")
        receiver.route("1 apply 2 900")
        receiver.route("2 apply 0 -3000")
        receiver.route("3 row 10100 com.example.app abc selected:")
        receiver.route("3 row 10101 com.example.other def selected:")
        receiver.route("3 apply 2 900")
        receiver.answerNext()
        assertEquals(listOf("10100 abc selected:"), calls)
        assertEquals(listOf("contacts 1 err", "contacts 2 err", "contacts 3 ok 10100"), replies)
    }
}
