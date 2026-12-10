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

import li.mercury.bigbrother.catalog.ScreenKind.CAPTURE
import li.mercury.bigbrother.catalog.ScreenKind.DISPLAY
import li.mercury.bigbrother.catalog.ScreenKind.GRANT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenWatcherTest {
    private class FakeScreen : ScreenSystem {
        var capture: Int? = null
        var displays = mapOf<Int, Int>()
        var granted = setOf<Int>()
        var displaysFail = false
        var afterRegister: (ScreenKind) -> Unit = {}
        var grantReads = 0
        val missing = mutableSetOf<ScreenKind>()
        val failing = mutableSetOf<ScreenKind>()
        val unsupported = mutableSetOf<ScreenKind>()
        val registrations = mutableListOf<ScreenKind>()
        private val callbacks = mutableMapOf<ScreenKind, (ScreenChange) -> Unit>()
        private lateinit var now: () -> Long

        override fun register(kind: ScreenKind, now: () -> Long, emit: (ScreenChange) -> Unit) {
            registrations.add(kind)
            if (kind in missing) throw ServiceUnavailable()
            // How the display service answers before the package manager is up.
            if (kind in failing) throw NullPointerException()
            if (kind in unsupported) throw NoSuchMethodException()
            callbacks[kind] = emit
            this.now = now
            afterRegister(kind)
        }

        override fun captureUid(): Int? = capture

        override fun virtualDisplays(): Map<Int, Int> {
            check(!displaysFail)
            return displays
        }

        override fun grantedUids(): Set<Int> = granted

        override fun isGranted(uid: Int): Boolean {
            grantReads++
            return uid in granted
        }

        fun capture(uid: Int, started: Boolean) {
            capture = uid.takeIf { started }
            callbacks.getValue(CAPTURE)(ScreenChange.Capture(uid, started, now()))
        }

        fun display(id: Int, owner: Int?) {
            displays = if (owner == null) displays - id else displays + (id to owner)
            callbacks.getValue(DISPLAY)(ScreenChange.Display(id, owner, now()))
        }

        fun grant(uid: Int, allowed: Boolean) {
            granted = if (allowed) granted + uid else granted - uid
            callbacks.getValue(GRANT)(ScreenChange.Grant(uid, now()))
        }
    }

    private var time = 1_000L
    private val system = FakeScreen()
    private val watcher = ScreenWatcher(system, now = { time }, elapsed = { time }) {}

    private fun polled(): List<String> = buildList { watcher.poll(::add) }

    @Test
    fun givenExistingState_whenStarted_thenItHasUnknownStarts() {
        system.capture = 10100
        system.granted = setOf(10200)
        watcher.start()
        assertEquals(
            listOf(
                "screen\twatching\tcapture,display,grant",
                "screen\tcapture\t10100\t0\t-1\t-1",
                "screen\tgrant\t10200\t0\t-1\t-1",
            ),
            polled(),
        )
    }

    @Test
    fun givenActiveCapture_whenSameUidReplacesIt_thenTheOldCaptureEnds() {
        watcher.start()
        time = 1_500
        system.capture(10100, started = true)
        watcher.processNext()
        time = 2_000
        system.capture(10100, started = false)
        system.capture(10100, started = true)
        time = 3_000
        repeat(2) { watcher.processNext() }
        assertEquals(
            listOf(
                "screen\tcapture\t10100\t0\t1500\t2000",
                "screen\tcapture\t10100\t0\t2000\t-1",
            ),
            polled().drop(1),
        )
    }

    @Test
    fun givenCaptureStartedDuringRegistration_whenSeeding_thenItHasOnePeriod() {
        system.afterRegister = { kind ->
            if (kind == CAPTURE) system.capture(10100, started = true)
        }
        watcher.start()
        watcher.processNext()
        assertEquals(listOf("screen\tcapture\t10100\t0\t-1\t-1"), polled().drop(1))
    }

    @Test
    fun givenCaptureReplacedDuringRegistration_whenSeeding_thenOlderCallbacksDoNotEndTheReplacement() {
        system.afterRegister = { kind ->
            if (kind == CAPTURE) {
                system.capture(10100, started = true)
                system.capture(10100, started = false)
                system.capture(10200, started = true)
            }
        }
        watcher.start()
        repeat(3) { watcher.processNext() }
        assertEquals(listOf("screen\tcapture\t10200\t0\t-1\t-1"), polled().drop(1))
    }

    @Test
    fun givenDisplayAddedAndRemovedBeforeWorkerRuns_whenPolled_thenThePeriodIsKeptOnce() {
        watcher.start()
        time = 2_000
        system.display(7, 10100)
        time = 2_500
        system.display(7, null)
        time = 3_000
        repeat(2) { watcher.processNext() }
        assertEquals(listOf("screen\tdisplay\t10100\t7\t2000\t2500"), polled().drop(1))
        assertEquals(emptyList<String>(), polled().drop(1))
    }

    @Test
    fun givenFullEventQueue_whenWorkerRuns_thenItReconcilesByReadback() {
        system.displays = mapOf(7 to 10100)
        watcher.start()
        overflow()
        system.displays = mapOf(9 to 10200)
        time = 3_000
        watcher.processNext()
        assertEquals(
            listOf(
                "screen\tdisplay\t10100\t7\t-1\t3000",
                "screen\tdisplay\t10200\t9\t3000\t-1",
            ),
            polled().drop(1),
        )
    }

    @Test
    fun givenGrantChanges_whenWorkerReadsEffectiveMode_thenItUsesCallbackTimes() {
        watcher.start()
        time = 1_500
        system.grant(10100, allowed = true)
        time = 2_000
        watcher.processNext()
        assertEquals(listOf("screen\tgrant\t10100\t0\t1500\t-1"), polled().drop(1))
        time = 2_500
        system.grant(10100, allowed = false)
        time = 3_000
        watcher.processNext()
        assertEquals(listOf("screen\tgrant\t10100\t0\t1500\t2500"), polled().drop(1))
    }

    @Test
    fun givenGrantRemovedWithoutCallback_whenPolled_thenItEndsAtReadback() {
        system.granted = setOf(10100)
        watcher.start()
        system.granted = emptySet()
        time = 2_000
        assertEquals(listOf("screen\tgrant\t10100\t0\t-1\t-1"), polled().drop(1))
        time = 2_500
        watcher.processNext()
        assertEquals(listOf("screen\tgrant\t10100\t0\t-1\t2500"), polled().drop(1))
    }

    @Test
    fun givenRepeatedPollsBeforeWorkerRuns_whenRevalidating_thenItReadsTheGrantOnce() {
        system.granted = setOf(10100)
        watcher.start()
        repeat(3) { polled() }
        repeat(3) { watcher.processNext() }
        assertEquals(1, system.grantReads)
    }

    @Test
    fun givenReadbackFailsAfterStartupWindow_whenLaterPolled_thenTheKindRecovers() {
        system.displays = mapOf(7 to 10100)
        watcher.start()
        time += 601_000
        overflow()
        system.displays = mapOf(7 to 10100)
        system.displaysFail = true
        watcher.processNext()
        assertEquals("screen\twatching\tcapture,grant", polled().first())

        // Consume the scheduled revalidation while the system still cannot be read.
        watcher.processNext()
        system.displaysFail = false
        time += 30_000
        watcher.processNext()
        assertEquals("screen\twatching\tcapture,grant", polled().first())
        watcher.processNext()
        assertEquals(
            listOf("screen\twatching\tcapture,display,grant", "screen\tdisplay\t10100\t7\t-1\t-1"),
            polled(),
        )
        assertEquals(listOf(CAPTURE, DISPLAY, GRANT), system.registrations)
    }

    @Test
    fun givenReadbackFailure_whenRecovering_thenTheKindKeepsItsPreviousPeriod() {
        system.displays = mapOf(7 to 10100)
        watcher.start()
        overflow()
        system.displaysFail = true
        watcher.processNext()
        assertEquals(
            listOf("screen\twatching\tcapture,grant", "screen\tdisplay\t10100\t7\t-1\t-1"),
            polled(),
        )
        system.displaysFail = false
        system.displays = mapOf(7 to 10100)
        time += 30_000
        watcher.processNext()
        assertEquals(
            listOf("screen\twatching\tcapture,display,grant", "screen\tdisplay\t10100\t7\t-1\t-1"),
            polled(),
        )
    }

    @Test
    fun givenMissingServiceAndFailedFirstRead_whenRetried_thenCoverageWaitsForBoth() {
        system.missing.add(CAPTURE)
        system.displaysFail = true
        watcher.start()
        assertEquals(listOf("screen\twatching\tgrant"), polled())
        system.missing.clear()
        system.displaysFail = false
        time += 30_000
        watcher.processNext()
        assertEquals(listOf("screen\twatching\tcapture,display,grant"), polled())
        assertEquals(listOf(CAPTURE, DISPLAY, GRANT, CAPTURE), system.registrations)
    }

    @Test
    fun givenServiceFailingDuringBoot_whenStartupRetryIsDue_thenItIsRegisteredAgain() {
        system.failing.add(DISPLAY)
        watcher.start()
        assertEquals(listOf("screen\twatching\tcapture,grant"), polled())
        system.failing.clear()
        time += 30_000
        watcher.processNext()
        assertEquals(listOf("screen\twatching\tcapture,display,grant"), polled())
        assertEquals(listOf(CAPTURE, DISPLAY, GRANT, DISPLAY), system.registrations)
    }

    @Test
    fun givenUnsupportedSignature_whenStartupRetryIsDue_thenItIsNotRegisteredAgain() {
        system.unsupported.add(CAPTURE)
        watcher.start()
        time += 30_000
        watcher.processNext()
        assertEquals(listOf("screen\twatching\tdisplay,grant"), polled())
        assertEquals(listOf(CAPTURE, DISPLAY, GRANT), system.registrations)
    }

    @Test
    fun givenMoreEndsThanKept_whenPolled_thenTheLatestAreKept() {
        watcher.start()
        time = 2_000
        repeat(ScreenWatcher.MAX_ENDED + 1) { id ->
            system.display(id, 10100)
            watcher.processNext()
            system.display(id, null)
            watcher.processNext()
        }
        val ended = polled().drop(1)
        assertEquals(ScreenWatcher.MAX_ENDED, ended.size)
        assertEquals("screen\tdisplay\t10100\t1\t2000\t2000", ended.first())
    }

    @Test
    fun givenLegacyEventNumbers_whenRemoving_thenOnlyRemovalMatches() {
        val events = DisplayEvents(added = 1, removed = 3, registration = 3)
        assertFalse(events.wasAdded(3))
        assertTrue(events.wasRemoved(3))
    }

    @Test
    fun givenDisplayEventMask_whenRemovingWithAnotherEvent_thenRemovalMatches() {
        val events = DisplayEvents(added = 1 shl 1, removed = 1 shl 8, registration = 516)
        val removedAndChanged = (1 shl 8) or (1 shl 2)
        assertFalse(events.wasAdded(removedAndChanged))
        assertTrue(events.wasRemoved(removedAndChanged))
    }

    private fun overflow() {
        repeat(ScreenWatcher.MAX_EVENTS + 1) { system.display(it, 10300) }
    }
}
