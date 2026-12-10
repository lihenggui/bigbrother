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

import java.nio.file.AccessDeniedException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeptAnswersTest {
    private val dump = "android.permission.DUMP"
    private val frameBuffer = "android.permission.READ_FRAME_BUFFER"

    // SurfaceFlinger (556) and audioserver (731), with their start times.
    private val starts = mutableMapOf(556 to 1742L, 731 to 1810L)
    private val commands = mapOf(556 to "surfaceflinger", 731 to "audioserver")
    private val answers = KeptAnswers(startOf = { starts[it] }, commandOf = { commands[it] })

    @Test
    fun givenAServiceToldAnAppHoldsAPermission_whenTheStatusIsWritten_thenTheAnswerIsKeptOnce() {
        assertTrue(answers.granted(10_205, dump, 556))
        assertTrue(answers.granted(10_205, frameBuffer, 556))
        assertTrue(answers.granted(10_205, dump, 731))
        // Asked again, as a service that keeps no answer does: nothing new.
        assertFalse(answers.granted(10_205, dump, 556))

        assertEquals(
            listOf("10205 $dump 556 1742", "10205 $frameBuffer 556 1742", "10205 $dump 731 1810"),
            answers.current.map { it.line },
        )
    }

    @Test
    fun givenAServiceThatRestartedOrEnded_whenTheStatusIsWritten_thenOnlyTheAnswersOfTheNewOneAreKept() {
        answers.granted(10_205, dump, 556)
        answers.granted(10_205, dump, 731)
        // audioserver started again with the same pid and was told so again
        // before the status was written.
        starts[731] = 2200L
        assertTrue(answers.granted(10_205, dump, 731))
        // An answer to a caller that ended before it was noted is not kept.
        assertFalse(answers.granted(10_205, dump, 999))

        assertEquals(listOf("10205 $dump 556 1742", "10205 $dump 731 2200"), answers.current.map { it.line })
    }

    @Test
    fun givenAudioserverForgotItsAnswers_whenTheStatusIsWritten_thenOnlyItsAreGone() {
        answers.granted(10_205, dump, 556)
        answers.granted(10_205, dump, 731)

        assertTrue(answers.purged("audioserver"))
        assertFalse(answers.purged("audioserver"))

        assertEquals(listOf("10205 $dump 556 1742"), answers.current.map { it.line })
    }

    @Test
    fun givenUnreadableProcStat_whenRecordingOrChecking_thenRecordingFailsAndExistingEntriesStay() {
        var denied = false
        val guarded = KeptAnswers(
            startOf = { pid ->
                if (denied) throw AccessDeniedException("/proc/$pid/stat")
                starts[pid]
            },
            commandOf = { commands[it] },
        )
        assertTrue(guarded.granted(10_205, dump, 556))
        denied = true

        assertFailsWith<AccessDeniedException> { guarded.granted(10_206, dump, 556) }
        // Conservative: an unreadable stat never drops a tracked entry.
        assertEquals(listOf("10205 $dump 556 1742"), guarded.current.map { it.line })
    }

    @Test
    fun givenGrantRecordedAfterPurgeStarted_whenPurgeCompletes_thenFreshGrantIsRetained() {
        assertTrue(answers.granted(10_205, dump, 731))
        val beforePurge = answers.generation()
        // Fresh grant observed after purge began (same or another uid).
        assertTrue(answers.granted(10_206, dump, 731))
        assertFalse(answers.granted(10_205, dump, 731))

        assertFalse(answers.purged("audioserver", beforePurge))
        assertEquals(
            listOf("10205 $dump 731 1810", "10206 $dump 731 1810"),
            answers.current.map { it.line },
        )
    }
}
