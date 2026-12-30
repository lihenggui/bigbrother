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
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_FOREGROUND
import li.mercury.bigbrother.catalog.AppOpsGuardProtocol.MODE_IGNORED
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.ALL_FILES_OP_NAME
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.CAMERA
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.CONTACTS
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.FINE
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.PACKAGE
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.UID
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.USAGE
import li.mercury.bigbrother.catalog.FakeAndroid.Companion.USAGE_OP_NAME
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What is set again as soon as an op is reported changed, before any check. */
class HeldAtOnceTest {
    private var time = 0L

    /** A helper told of every change of an op's mode the moment it happens. */
    private fun helperTold(android: FakeAndroid, targets: String): AppOpsGuardHandler {
        val handler = AppOpsGuardHandler(android, now = { time })
        handler.handle(AppOpsGuardProtocol.parseCommand("set $UID $targets")!!)
        android.helperWrites.clear()
        android.onModeChanged = { handler.holdAtOnce(OpChange(UID, it, PACKAGE)) }
        return handler
    }

    @Test
    fun givenAHeldOp_whenThePermissionIsGranted_thenItIsHeldAgainWithoutACheck() {
        for (derived in listOf(false, true)) {
            for (grantedBefore in listOf(false, true)) {
                val android = FakeAndroid(permissionBackedRuntimeOps = derived)
                if (grantedBefore) android.pmGrant(CONTACTS)
                helperTold(android, "$CONTACTS_OP=1")

                android.settingsGrant(CONTACTS)

                val case = "derived=$derived, grantedBefore=$grantedBefore"
                assertEquals(MODE_IGNORED, android.mode(CONTACTS_OP), case)
                assertTrue(android.isGranted(CONTACTS), case)
                assertTrue(android.helperWrites.getOrDefault(CONTACTS_OP, 0) in 1..3, "$case: ${android.helperWrites}")
            }
        }
    }

    @Test
    fun givenAPermissionGrantedWhileHeld_whenTheAppIsGivenBack_thenTheGrantIsKept() {
        for (derived in listOf(false, true)) {
            val android = FakeAndroid(permissionBackedRuntimeOps = derived)
            val handler = helperTold(android, "$CONTACTS_OP=1")
            val saved = android.printed.last { it.startsWith("saved $UID ") }.removePrefix("saved $UID ")
            android.settingsGrant(CONTACTS)
            // What the command changes is looked at once it is done: both take the app's lock.
            val reported = mutableListOf<Int>()
            android.onModeChanged = { reported += it }

            handler.handle(AppOpsGuardProtocol.parseCommand("restore $UID $saved")!!)
            assertTrue(reported.isNotEmpty())
            reported.forEach { handler.holdAtOnce(OpChange(UID, it, PACKAGE)) }

            assertEquals(MODE_ALLOWED, android.mode(CONTACTS_OP), "derived=$derived")
            assertFalse(handler.holdsAtOnce(UID, switchOf(android, CONTACTS_OP)))
        }
    }

    @Test
    fun givenItsOwnWrite_whenReportedBack_thenNothingIsWrittenAgain() {
        val android = FakeAndroid()
        val handler = helperTold(android, "$CLIPBOARD_OP=1")
        android.userSetsMode(CLIPBOARD_OP, MODE_ALLOWED)
        assertEquals(1, android.helperWrites[CLIPBOARD_OP])

        repeat(5) { handler.holdAtOnce(OpChange(UID, switchOf(android, CLIPBOARD_OP), PACKAGE)) }

        assertEquals(1, android.helperWrites[CLIPBOARD_OP])
    }

    @Test
    fun givenAnotherManagerKeepsChangingAnOp_whenReported_thenItIsLeftToTheCheckUntilThingsAreQuiet() {
        val android = FakeAndroid()
        val handler = helperTold(android, "$CLIPBOARD_OP=1")
        repeat(HeldAtOnce.LIMIT + 5) { android.userSetsMode(CLIPBOARD_OP, MODE_ALLOWED) }
        assertEquals(HeldAtOnce.LIMIT, android.helperWrites[CLIPBOARD_OP])
        assertEquals(MODE_ALLOWED, android.mode(CLIPBOARD_OP))

        handler.checkAll()
        assertEquals(MODE_IGNORED, android.mode(CLIPBOARD_OP))

        time += HeldAtOnce.WINDOW
        android.userSetsMode(CLIPBOARD_OP, MODE_ALLOWED)
        assertEquals(MODE_IGNORED, android.mode(CLIPBOARD_OP))
    }

    @Test
    fun givenChangesThatCanEndTheApp_whenReported_thenTheyAreLeftToTheCheck() {
        val android = FakeAndroid()
        android.requestsAllFiles = true
        val handler = helperTold(android, "$ALL_FILES_OP_NAME=1,$FINE=revoked")

        android.userSetsMode(ALL_FILES_OP_NAME, MODE_ALLOWED)
        android.settingsGrant(FINE)

        assertEquals(MODE_ALLOWED, android.mode(ALL_FILES_OP_NAME))
        assertTrue(android.isGranted(FINE))
        assertTrue(android.helperWrites.isEmpty())
        handler.checkAll()
        assertEquals(MODE_IGNORED, android.mode(ALL_FILES_OP_NAME))
        assertFalse(android.isGranted(FINE))
    }

    @Test
    fun givenADeniedPermissionHeldToTheForeground_whenThePolicyIgnoresItsOp_thenItIsNotWrittenAtOnce() {
        val android = FakeAndroid()
        helperTold(android, "$CAMERA_OP=4")

        android.userSetsMode(CAMERA_OP, MODE_FOREGROUND)

        assertEquals(MODE_IGNORED, android.mode(CAMERA_OP))
        assertTrue(android.helperWrites.isEmpty())
    }

    @Test
    fun givenADeniedPermissionHeldToTheForeground_whenChecked_thenItIsInEffectAndNotWritten() {
        for (derived in listOf(false, true)) {
            val android = FakeAndroid(permissionBackedRuntimeOps = derived)
            val handler = helperTold(android, "$CAMERA_OP=4")
            android.printed.clear()

            repeat(20) { handler.checkAll() }

            assertTrue(android.helperWrites.isEmpty(), "derived=$derived: ${android.helperWrites}")
            assertTrue(android.printed.none { CAMERA_OP in it }, "derived=$derived: ${android.printed}")

            android.settingsGrant(CAMERA)
            handler.checkAll()
            assertEquals(MODE_FOREGROUND, android.mode(CAMERA_OP), "derived=$derived")
        }
    }

    @Test
    fun givenAReadThatFails_whenAnOpIsReported_thenItsAnnouncementIsEnded() {
        val lines = mutableListOf<String>()
        val android = FakeAndroid()
        val system = object : AppOpsSystem by android {
            var failing = false

            override fun emit(line: String) {
                lines += line
            }

            override fun rawOperationMode(code: Int, uid: Int, packageName: String): Int? = if (failing) error("no answer") else android.rawOperationMode(code, uid, packageName)
        }
        val handler = AppOpsGuardHandler(system, supervised = true)
        handler.handle(AppOpsGuardProtocol.parseCommand("set $UID $CLIPBOARD_OP=1")!!)
        android.userSetsMode(CLIPBOARD_OP, MODE_ALLOWED)
        val change = OpChange(UID, switchOf(android, CLIPBOARD_OP), PACKAGE)

        lines.clear()
        system.failing = true
        assertFailsWith<IllegalStateException> { handler.holdAtOnce(change) }
        assertEquals(listOf("checking $UID", "checked $UID"), lines)

        lines.clear()
        system.failing = false
        handler.holdAtOnce(change)
        assertEquals(listOf("checking $UID", AppOpsGuardProtocol.revertedLine(UID, CLIPBOARD_OP), "checked $UID"), lines)
    }

    @Test
    fun givenAnOpNoPackageRequestsAnyMore_whenReported_thenItIsLeftAlone() {
        val android = FakeAndroid()
        val requests = object : AppOpsSystem by android {
            var gone = false
            override val permissions = object : RuntimePermissions by android {
                override fun requesting(uid: Int, permission: String) = if (permission == USAGE && !gone) {
                    RuntimePermissions.Requests(listOf(PACKAGE), complete = true)
                } else {
                    android.requesting(uid, permission)
                }
            }
        }
        val handler = AppOpsGuardHandler(requests)
        handler.handle(AppOpsGuardProtocol.parseCommand("set $UID $USAGE_OP_NAME=1")!!)
        android.userSetsMode(USAGE_OP_NAME, MODE_ALLOWED)
        android.helperWrites.clear()
        val change = OpChange(UID, switchOf(android, USAGE_OP_NAME), PACKAGE)

        requests.gone = true
        handler.holdAtOnce(change)
        assertTrue(android.helperWrites.isEmpty())

        requests.gone = false
        handler.holdAtOnce(change)
        assertEquals(1, android.helperWrites[USAGE_OP_NAME])
    }

    @Test
    fun givenACommandOnTheApp_whenAnOpIsReported_thenItWaitsForTheCommand() {
        val android = FakeAndroid()
        val restoring = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val system = object : AppOpsSystem by android {
            override fun restoreItem(name: String, change: () -> Unit) {
                restoring.countDown()
                check(resume.await(5, SECONDS))
                change()
            }
        }
        val token = "a".repeat(32)
        val guard = AppOpsGuard(system, resolveOwner = { owner, _ -> owner }, printLine = {})
        guard.handleLine("bound $PACKAGE $token verify $UID $CLIPBOARD_OP=1")
        val executor = Executors.newFixedThreadPool(2)
        try {
            val restore = executor.submit { guard.handleLine("bound $PACKAGE $token restore $UID $CLIPBOARD_OP=default") }
            assertTrue(restoring.await(5, SECONDS))
            // Reported while the app is given back, and still held then.
            assertTrue(guard.holdsAtOnce(UID, switchOf(android, CLIPBOARD_OP)))
            android.userSetsMode(CLIPBOARD_OP, MODE_ALLOWED)
            val hold = executor.submit { guard.holdAtOnce(OpChange(UID, switchOf(android, CLIPBOARD_OP), PACKAGE)) }
            assertFailsWith<TimeoutException> { hold.get(200, MILLISECONDS) }

            resume.countDown()
            restore.get(5, SECONDS)
            hold.get(5, SECONDS)

            assertEquals(MODE_ALLOWED, android.mode(CLIPBOARD_OP))
        } finally {
            resume.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun givenAChangeBeingMade_whenAnOpIsReported_thenItIsNotWritten() {
        val android = FakeAndroid()
        val handler = helperTold(android, "$CLIPBOARD_OP=1")
        handler.handle(AppOpsGuardProtocol.parseCommand("capture $UID 1 $CLIPBOARD_OP=1")!!, transaction = true)

        android.userSetsMode(CLIPBOARD_OP, MODE_ALLOWED)

        assertTrue(android.helperWrites.isEmpty())
    }

    @Test
    fun givenAChangeReportedTwice_whenTaken_thenItIsLookedAtOnceUntilReportedAgain() {
        val changes = OpChanges()
        val contacts = OpChange(UID, 4, PACKAGE)
        val camera = OpChange(UID, 26, PACKAGE)
        changes.offer(contacts)
        changes.offer(contacts)
        changes.offer(camera)

        assertEquals(contacts, changes.take())
        changes.offer(contacts)

        assertEquals(listOf(camera, contacts), listOf(changes.take(), changes.take()))
    }

    private fun switchOf(android: FakeAndroid, op: String) = android.ops.first { it.name == op }.switchCode

    private companion object {
        const val CONTACTS_OP = "android:read_contacts"
        const val CAMERA_OP = "android:camera"
        const val CLIPBOARD_OP = FakeAndroid.CLIPBOARD_OP_NAME
    }
}
