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

import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AudioAnswersTest {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val asked = AtomicInteger()
    private val settled = AtomicInteger()

    @AfterTest
    fun tearDown() {
        executor.shutdownNow()
    }

    private fun answers(wait: Long = 5_000, retries: List<Long> = emptyList(), forgetNow: () -> Boolean) = AudioAnswers(
        onSettled = { settled.incrementAndGet() },
        forgetNow = {
            asked.incrementAndGet()
            forgetNow()
        },
        wait = wait,
        retries = retries,
        executor = executor,
    )

    /** Runs what the executor has due by now, then the retries due within [ms]. */
    private fun drain(ms: Long = 0) {
        if (ms > 0) executor.schedule({}, ms, MILLISECONDS).get(5, SECONDS)
        executor.submit {}.get(5, SECONDS)
    }

    @Test
    fun givenAudioserverThatTakesTheAnswers_whenForgotten_thenCurrentAndAskedOnce() {
        val answers = answers { true }
        assertTrue(answers.current)

        answers.forget()

        assertTrue(answers.current)
        assertEquals(1, asked.get())
        assertEquals(1, settled.get())
    }

    @Test
    fun givenAudioserverThatFailsOnce_whenForgotten_thenTriedAgainAndReportedOnceTaken() {
        val results = ArrayDeque(listOf(false, true))
        val answers = answers(retries = listOf(20)) { results.removeFirst() }

        answers.forget()
        assertFalse(answers.current)
        assertEquals(0, settled.get())

        drain(50)
        assertTrue(answers.current)
        assertEquals(2, asked.get())
        assertEquals(1, settled.get())
    }

    @Test
    fun givenAudioserverThatKeepsFailing_whenForgotten_thenTriedAgainAfterTheLastRetryAndNotCurrent() {
        val answers = answers(retries = listOf(10, 40)) { error("audioserver refused") }

        answers.forget()
        drain(120)

        assertFalse(answers.current)
        assertTrue(asked.get() >= 4, "asked ${asked.get()} times")
        assertEquals(0, settled.get())
    }

    @Test
    fun givenPermanentReflectionFailure_whenForgotten_thenDoesNotRetryIndefinitely() {
        val answers = answers(retries = listOf(10, 20)) { throw NoSuchFieldException("mDest") }

        answers.forget()
        drain(80)

        assertFalse(answers.current)
        assertEquals(1, asked.get())
        assertEquals(0, settled.get())
    }

    @Test
    fun givenTransientReflectionAndTargetFailures_whenForgotten_thenRetriesUntilAudioserverSucceeds() {
        val allowFinalAttempt = CountDownLatch(1)
        val finalAttemptStarted = CountDownLatch(1)
        val settledDone = CountDownLatch(1)
        val attempts = AtomicInteger()
        val answers = AudioAnswers(
            onSettled = {
                settled.incrementAndGet()
                settledDone.countDown()
            },
            forgetNow = {
                asked.incrementAndGet()
                when (attempts.incrementAndGet()) {
                    1 -> throw InvocationTargetException(IOException("wrapped transient"))

                    2 -> throw IOException("unwrapped transient")

                    else -> {
                        finalAttemptStarted.countDown()
                        assertTrue(allowFinalAttempt.await(5, SECONDS))
                        true
                    }
                }
            },
            wait = 50,
            retries = listOf(10),
            executor = executor,
        )

        answers.forget()
        assertTrue(finalAttemptStarted.await(5, SECONDS))
        assertFalse(answers.current)
        assertEquals(0, settled.get())

        allowFinalAttempt.countDown()
        assertTrue(settledDone.await(5, SECONDS))

        assertTrue(answers.current)
        assertEquals(3, asked.get())
        assertEquals(1, settled.get())
    }

    @Test
    fun givenARetryDueAfterALaterChange_whenItComes_thenOnlyTheLaterChangeIsTried() {
        val results = ArrayDeque(listOf(false, true))
        val answers = answers(retries = listOf(30)) { results.removeFirst() }

        answers.forget()
        answers.forget()
        drain(60)

        assertTrue(answers.current)
        assertEquals(2, asked.get())
        assertEquals(1, settled.get())
    }

    @Test
    fun givenSlowAudioserver_whenForgotten_thenAcknowledgedAfterTheWaitAndReportedOnceTaken() {
        val release = CountDownLatch(1)
        val answers = answers(wait = 50) { release.await(5, SECONDS) }

        answers.forget()
        assertFalse(answers.current)
        assertEquals(0, settled.get())

        release.countDown()
        drain()
        assertTrue(answers.current)
        assertEquals(1, settled.get())
    }

    @Test
    fun givenChangesWhileAudioserverIsSlow_whenForgotten_thenOneMoreCallForTheLastOnly() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val answers = answers(wait = 10) {
            entered.countDown()
            release.await(5, SECONDS)
        }

        answers.forget()
        assertTrue(entered.await(5, SECONDS))
        repeat(3) { answers.forget() }
        release.countDown()
        drain()

        assertTrue(answers.current)
        assertEquals(2, asked.get())
        assertEquals(2, settled.get())
    }

    @Test
    fun givenAudioSyncTracker_whenProviderObserved_thenSubsequentDumpOnlyChangesAreSkipped() {
        val tracker = AudioSyncTracker()
        // Initial none/none needs no sync.
        assertFalse(tracker.needsSync("none" to "none", emptyMap(), needsDumpPurge = true))
        // Before provider is observed (needsDumpPurge = true), a dump digest change triggers sync.
        assertTrue(tracker.needsSync("none" to "dump1", emptyMap(), needsDumpPurge = true))
        // Once provider is observed (needsDumpPurge = false), dump-only changes are skipped.
        assertFalse(tracker.needsSync("none" to "dump2", emptyMap(), needsDumpPurge = false))
        // Microphone digest changes still trigger sync.
        assertTrue(tracker.needsSync("mic1" to "dump2", emptyMap(), needsDumpPurge = false))
        assertFalse(tracker.needsSync("mic1" to "dump3", emptyMap(), needsDumpPurge = false))
    }

    @Test
    fun givenAudioSyncTracker_whenNativePurgeBackend_thenDumpChangesTriggerSync() {
        val tracker = AudioSyncTracker()
        assertTrue(tracker.needsSync("none" to "dump1", emptyMap(), needsDumpPurge = true))
        assertFalse(tracker.needsSync("none" to "dump1", emptyMap(), needsDumpPurge = true))
        assertTrue(tracker.needsSync("none" to "dump2", emptyMap(), needsDumpPurge = true))
        assertTrue(tracker.needsSync("none" to "none", emptyMap(), needsDumpPurge = true))
    }

    @Test
    fun givenAudioSyncTracker_whenLegacyListHasNoHeader_thenFallsBackToWithheldMap() {
        val tracker = AudioSyncTracker()
        val first = mapOf(10100 to setOf("android.permission.DUMP"))
        assertTrue(tracker.needsSync(null, first, needsDumpPurge = true))
        assertFalse(tracker.needsSync(null, first, needsDumpPurge = true))
        val second = mapOf(10100 to setOf("android.permission.DUMP", "android.permission.RECORD_AUDIO"))
        assertTrue(tracker.needsSync(null, second, needsDumpPurge = true))
    }

    @Test
    fun givenAudioSyncTracker_whenHeaderDisappearsAfterRestriction_thenStillSyncs() {
        val tracker = AudioSyncTracker()
        assertTrue(tracker.needsSync("mic1" to "none", mapOf(10100 to setOf("android.permission.RECORD_AUDIO")), needsDumpPurge = false))
        // Restriction removed, but list arrives without a valid # audio header: must still refresh audioserver.
        assertTrue(tracker.needsSync(null, mapOf(10100 to emptySet()), needsDumpPurge = false))
        assertFalse(tracker.needsSync(null, mapOf(10100 to emptySet()), needsDumpPurge = false))
    }
}
