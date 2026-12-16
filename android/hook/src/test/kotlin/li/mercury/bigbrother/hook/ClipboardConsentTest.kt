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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClipboardConsentTest {
    private var now = 100L
    private val gate = ClipboardConsent { now }

    private val key = ClipboardKey(10100, "a".repeat(32))

    private val policy = policy(key)

    private fun policy(key: ClipboardKey) = ClipboardPolicy(key.uid, SandboxOwner("com.example.reader", 1, 2), key)

    private fun snapshot(vararg recipients: ClipboardPolicy) = SandboxList.Snapshot(
        recipients.associate { it.uid to SandboxedUid("id", clipboard = it) },
        revision = "1",
        readable = true,
    )

    private fun shown(operation: ClipboardOperation = ClipboardOperation.READ): ClipboardConsent.Request = checkNotNull(gate.reserve(policy, operation = operation)).also { assertTrue(gate.shown(it)) }

    @Test
    fun givenSlowDisplay_whenShown_thenAllowFifteenSecondsFromDisplayAndForgetTimeout() {
        val pending = checkNotNull(gate.reserve(policy))
        now += 900
        assertTrue(gate.shown(pending))
        assertEquals(15_000L, gate.remaining(pending))
        now += 14_999
        assertTrue(gate.live(pending))
        now++
        gate.answer(pending, true, Remember.ALWAYS)
        assertFalse(gate.await(pending))
        assertFalse(gate.release(pending))
        assertNull(gate.decision(key))
    }

    @Test
    fun givenTimedApproval_whenAnotherClipIsRead_thenReuseOnlyForTheSameKeyUntilExpiry() {
        val first = shown()
        gate.answer(first, true, Remember.FIVE)
        assertNull(gate.decision(key))
        assertTrue(first.commit())
        assertTrue(gate.release(first, delivered = true))
        gate.changed()
        assertNull(gate.decision(key.copy(uid = 10101)))
        assertNull(gate.decision(key.copy(token = "b".repeat(32))))
        now += 299_999
        assertEquals(true, gate.decision(key)?.allowed)
        val reuse = checkNotNull(gate.reserve(policy))
        now++
        assertFalse(reuse.commit())
        assertFalse(gate.release(reuse))
        assertNull(gate.decision(key))
    }

    @Test
    fun givenApproval_whenAnotherRecipientIsWaiting_thenCachedReadsCanProceedIndependently() {
        val other = key.copy(uid = 10101)
        gate.replace(snapshot(policy, policy(other)), mapOf(ClipboardDecisionKey(other, ClipboardOperation.READ) to ClipboardChoice(true, 0L)))
        val waiting = shown()
        val cached = checkNotNull(gate.reserve(policy(other)))
        val second = checkNotNull(gate.reserve(policy(other)))
        assertTrue(cached.commit())
        assertFalse(gate.release(cached, delivered = true))
        assertTrue(gate.live(waiting))
        val old = gate.generation()
        gate.changed()
        assertFalse(second.commit())
        assertFalse(gate.live(waiting))
        assertNull(gate.reserve(policy(other), expected = old))
    }

    @Test
    fun givenUnreadableChoices_whenSavingAndRetrying_thenNeverOverwriteUnloadedDecisions() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val file = dir.resolve("clipboard")
            file.writeText("incomplete")
            val store = ClipboardStore(dir)
            var failures = 0
            val persistence = ClipboardPersistence(gate, store) { failures++ }
            val other = key.copy(uid = 10101)
            val policy = snapshot(policy, policy(other))
            persistence.reload(policy)
            val r = shown()
            gate.answer(r, false, Remember.ALWAYS)
            assertTrue(gate.release(r))
            persistence.save()
            assertEquals(1, failures)
            assertEquals("incomplete", file.readText())
            val saved = ClipboardChoice(true, 0L)
            store.write(
                mapOf(
                    ClipboardDecisionKey(other, ClipboardOperation.READ) to saved,
                    ClipboardDecisionKey(key, ClipboardOperation.READ) to saved,
                ),
            )
            persistence.reload(policy)
            assertEquals(saved, gate.decision(other))
            assertEquals(false, gate.decision(key)?.allowed)
            assertEquals(gate.choices(), store.read())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun givenTimedDenial_whenExpired_thenAskAgainWithoutExtendingTheDenial() {
        val r = shown()
        gate.answer(r, false, Remember.FIVE)
        assertFalse(gate.await(r))
        assertTrue(gate.release(r))
        now += 299_999
        assertEquals(false, gate.decision(key)?.allowed)
        now++
        assertNull(gate.decision(key))
    }

    @Test
    fun givenApproval_whenReadIsCancelledOrDeliveryFails_thenForgetEvenAnAlwaysChoice() {
        val r = shown()
        gate.answer(r, true, Remember.ALWAYS)
        gate.changed()
        assertFalse(gate.release(r))
        assertNull(gate.decision(key))
        val next = shown()
        gate.answer(next, true, Remember.ALWAYS)
        assertTrue(next.commit())
        assertFalse(gate.release(next, delivered = false))
        assertNull(gate.decision(key))
    }

    @Test
    fun givenRememberedDenial_whenRestartedOrReset_thenRestoreOnlyTheCurrentPolicy() {
        val file = kotlin.io.path.createTempDirectory().toFile()
        try {
            val store = ClipboardStore(file)
            val r = shown()
            gate.answer(r, false, Remember.ALWAYS)
            assertTrue(gate.release(r))
            store.write(gate.choices())
            assertEquals("clipboard_choice=10100 read deny 0\n", gate.choiceStatus())
            val next = ClipboardConsent { now }
            next.replace(snapshot(policy), store.read())
            assertEquals(false, next.decision(key)?.allowed)
            next.replace(snapshot(policy(key.copy(token = "b".repeat(32)))))
            assertTrue(next.choices().isEmpty())
            next.replace(snapshot(policy))
            assertNull(next.decision(key))
            store.write(next.choices())
            assertTrue(store.read().isEmpty())
        } finally {
            file.deleteRecursively()
        }
    }

    @Test
    fun givenVisibleQuestion_whenBackInterrupts_thenCancelOnlyTheWaitAndNeverRememberIt() {
        val request = shown()
        gate.interruptWait(checkNotNull(gate.current()))
        gate.answer(request, true, Remember.ALWAYS)
        assertFalse(gate.await(request))
        assertFalse(gate.release(request))
        val second = shown()
        gate.answer(second, true, Remember.ONCE)
        gate.interruptWait(checkNotNull(gate.current()))
        assertTrue(second.commit())
    }

    @Test
    fun givenBackNavigation_whenItFinishesAfterTheReaderChanges_thenLeaveTheNewQuestionAlone() {
        val first = shown()
        val pending = checkNotNull(gate.current())
        assertEquals(first, pending)
        gate.interruptWait(pending)
        assertFalse(gate.await(first))
        assertFalse(gate.release(first))
        val next = shown()
        gate.interruptWait(pending)
        assertTrue(gate.live(next))
        gate.answer(next, true, Remember.ONCE)
        gate.interruptWait(next)
        assertTrue(next.commit())
        assertFalse(gate.release(next, true))
        assertNull(gate.decision(key))
    }

    @Test
    fun givenPendingRead_whenAnotherReadOrLateTapArrives_thenNoAdditionalGrant() {
        val first = shown()
        assertNull(gate.reserve(policy))
        gate.cancel(first)
        gate.answer(first, true, Remember.ONCE)
        assertFalse(gate.await(first))
        gate.release(first)
        val next = shown()
        gate.answer(first, true, Remember.ONCE)
        assertFalse(next.commit())
        gate.answer(next, true, Remember.ONCE)
        assertTrue(gate.await(next))
        assertTrue(next.commit())
        assertFalse(next.commit())
    }

    @Test
    fun givenUserApproval_whenClipboardChanges_thenCannotCommit() {
        val first = shown()
        gate.answer(first, true, Remember.ONCE)
        gate.changed()
        assertFalse(first.commit())
        assertFalse(gate.release(first))
    }

    @Test
    fun givenApprovalJustBeforeDeadline_whenDeliveryTakesLongerThanTheUiDeadline_thenHonorOnlyTheOnTimeClick() {
        val first = shown()
        now += 14_999
        gate.answer(first, true, Remember.ONCE)
        now += 500
        assertTrue(gate.await(first))
        assertTrue(first.commit())
        gate.release(first)
        val next = shown()
        now += 15_000
        gate.answer(next, true, Remember.ONCE)
        assertFalse(next.commit())
    }

    @Test
    fun givenRememberedRead_whenRevokedDuringDelivery_thenCannotCommitTheOldDecision() {
        gate.replace(snapshot(policy), mapOf(ClipboardDecisionKey(key, ClipboardOperation.READ) to ClipboardChoice(true, 0L)))
        val cached = checkNotNull(gate.reserve(policy))
        gate.replace(snapshot())
        assertFalse(cached.commit())
        assertNull(gate.decision(key))
    }

    @Test
    fun givenOpenQuestion_whenAnotherUidChanges_thenOnlyReplacingThisInstallationOrItsKeyInterrupts() {
        val other = policy(key.copy(uid = 10101))
        val first = shown()
        gate.replace(snapshot(policy, other).copy(revision = "2"))
        assertTrue(gate.live(first))
        gate.replace(snapshot(policy.copy(owner = SandboxOwner("com.example.reader", 1, 3))))
        assertFalse(gate.await(first))
        assertFalse(gate.release(first))
        val second = shown()
        gate.answer(second, true, Remember.ALWAYS)
        gate.replace(snapshot(policy(key.copy(token = "b".repeat(32)))))
        assertFalse(second.commit())
        assertFalse(gate.release(second, true))
        assertTrue(gate.choices().isEmpty())
    }

    @Test
    fun givenQuestionWithoutKey_whenUnrelatedPolicyIsReloaded_thenDoNotCancelOrRemember() {
        val once = policy.copy(key = null)
        val r = checkNotNull(gate.reserve(once))
        assertTrue(gate.shown(r))
        gate.replace(snapshot(once).copy(revision = "2"))
        gate.answer(r, true, Remember.ALWAYS)
        assertTrue(r.commit())
        assertFalse(gate.release(r, true))
        assertTrue(gate.choices().isEmpty())
    }

    @Test
    fun givenDismissedQuestion_whenItsCallbacksArriveAfterANewRequest_thenDoNotAffectTheNewReader() {
        val first = shown()
        gate.cancel(first)
        gate.release(first)
        val second = shown()
        gate.answer(first, false, Remember.ALWAYS)
        gate.cancel(first)
        assertTrue(gate.live(second))
        gate.answer(second, false, Remember.ONCE)
        assertFalse(gate.release(second))
        assertTrue(gate.choices().isEmpty())
    }

    @Test
    fun givenNewAnswer_whenAnOppositeDecisionLoadsBeforeRelease_thenPreferTheNewExplicitAnswer() {
        for (allow in listOf(false, true)) {
            val r = shown()
            gate.answer(r, allow, Remember.ALWAYS)
            if (allow) assertTrue(r.commit())
            gate.replace(snapshot(policy), mapOf(ClipboardDecisionKey(key, ClipboardOperation.READ) to ClipboardChoice(!allow, 0L)))
            assertNull(gate.reserve(policy))
            assertTrue(gate.release(r, delivered = allow))
            assertEquals(allow, gate.decision(key)?.allowed)
            gate.replace(snapshot())
        }
    }

    @Test
    fun givenCommittedApproval_whenAskIsRevokedBeforeRelease_thenNeverRestoreTheRevokedChoice() {
        val r = shown()
        gate.answer(r, true, Remember.ALWAYS)
        assertTrue(r.commit())
        gate.replace(snapshot())
        assertFalse(gate.release(r, delivered = true))
        assertNull(gate.decision(key))
    }

    @Test
    fun givenTemporaryDenial_whenAnOlderDiskApprovalLoadsAfterExpiry_thenAskAgain() {
        val r = shown()
        gate.answer(r, false, Remember.FIVE)
        assertTrue(gate.release(r))
        now += 300_000
        gate.replace(snapshot(policy), mapOf(ClipboardDecisionKey(key, ClipboardOperation.READ) to ClipboardChoice(true, 0L)))
        assertNull(gate.decision(key))
        assertTrue(gate.live(shown()))
    }

    @Test
    fun givenInterruptedCaller_whenThePanelAnswersLater_thenDoNotDeliverOrRemember() {
        val r = shown()
        Thread.currentThread().interrupt()
        try {
            assertFalse(gate.await(r))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        gate.answer(r, true, Remember.ALWAYS)
        assertFalse(r.commit())
        assertFalse(gate.release(r))
        assertTrue(gate.choices().isEmpty())
    }

    @Test
    fun givenText_whenNotSafeForPlainPreview_thenNeverOfferIt() {
        assertNull(previewText("a\u202eb"))
        assertNull(previewText("a\u0000b"))
        assertNull(previewText(StringBuilder("styled")))
        assertNull(previewText("x".repeat(513)))
        assertEquals("中文\nhello", previewText("中文\nhello"))
    }

    @Test
    fun givenAppLabel_whenSanitized_thenRemoveFormatControlCharsAndFallbackWhenBlank() {
        assertEquals("Shop App", sanitizeAppLabel("  Shop\n\u202eApp\t ", "com.example.shop"))
        assertEquals("com.example.shop", sanitizeAppLabel("\u202e\n\t ", "com.example.shop"))
        assertEquals("com.example.shop", sanitizeAppLabel(null, "com.example.shop"))
        assertEquals(64, sanitizeAppLabel("a".repeat(100), "com.example.shop").length)
        // Must not split a UTF-16 surrogate pair at the 64-char boundary.
        val withEmojiAtBoundary = "a".repeat(63) + "\uD83D\uDE00"
        val truncated = sanitizeAppLabel(withEmojiAtBoundary, "com.example.shop")
        assertEquals("a".repeat(63), truncated)
    }

    @Test
    fun givenReadAndWriteDecisions_whenRemembered_thenKeepOperationsIndependentAndPersistBoth() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val store = ClipboardStore(dir)
            val writeReq = shown(ClipboardOperation.WRITE)
            gate.answer(writeReq, true, Remember.ALWAYS)
            assertTrue(writeReq.commit())
            assertTrue(gate.release(writeReq, delivered = true))
            assertEquals(true, gate.decision(key, ClipboardOperation.WRITE)?.allowed)
            assertNull(gate.decision(key, ClipboardOperation.READ))

            val readReq = shown(ClipboardOperation.READ)
            gate.answer(readReq, false, Remember.FIVE)
            assertTrue(gate.release(readReq))
            assertEquals(false, gate.decision(key, ClipboardOperation.READ)?.allowed)
            assertEquals(true, gate.decision(key, ClipboardOperation.WRITE)?.allowed)

            val expectedStatus = "clipboard_choice=10100 read deny ${now + 300_000L}\nclipboard_choice=10100 write allow 0\n"
            assertEquals(expectedStatus, gate.choiceStatus())

            store.write(gate.choices())
            val restored = ClipboardConsent { now }
            restored.replace(snapshot(policy), store.read())
            assertNull(restored.decision(key, ClipboardOperation.READ))
            assertEquals(true, restored.decision(key, ClipboardOperation.WRITE)?.allowed)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun givenLegacyThreeFieldStoreFile_whenRead_thenRestoresAsReadOperation() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            dir.resolve("clipboard").writeText("${key.uid} ${key.token} deny\n")
            val loaded = ClipboardStore(dir).read()
            assertEquals(
                mapOf(ClipboardDecisionKey(key, ClipboardOperation.READ) to ClipboardChoice(false, 0L)),
                loaded,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun givenActiveWritePrompt_whenClipboardChanges_thenWriteSurvivesButCancelActiveStopsIt() {
        val writeReq = shown(ClipboardOperation.WRITE)
        gate.changed()
        assertTrue(gate.live(writeReq))
        gate.answer(writeReq, true, Remember.ONCE)
        gate.changed()
        assertTrue(writeReq.commit())
        assertFalse(gate.release(writeReq, delivered = true))

        val second = shown(ClipboardOperation.WRITE)
        gate.cancelActive()
        assertFalse(gate.live(second))
        assertFalse(gate.await(second))
        assertFalse(gate.release(second))
    }

    @Test
    fun givenWritePreviewText_whenSanitized_thenStripControlCharsAndTruncateSafely() {
        assertNull(writePreviewText(null))
        assertNull(writePreviewText("\u202e\u0000"))
        assertEquals("hello\nworld", writePreviewText("hello\u202e\nworld"))
        assertEquals("a".repeat(512) + "…", writePreviewText("a".repeat(600)))
        val boundaryEmoji = "a".repeat(511) + "\uD83D\uDE00" + "z"
        assertEquals("a".repeat(511) + "…", writePreviewText(boundaryEmoji))
        assertEquals("ab", writePreviewText("a\uDB40\uDC41b"))
        assertNull(writePreviewText("\u202e".repeat(5000) + "hidden"))
    }
}
