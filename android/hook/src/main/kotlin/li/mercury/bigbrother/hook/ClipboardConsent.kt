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

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The Binder caller owns the request. Only an unanswered question may block.
 * No framework calls, file access or waiting while holding this monitor.
 */
internal class ClipboardConsent(private val now: () -> Long) {
    inner class Request(
        val policy: ClipboardPolicy,
        val operation: ClipboardOperation,
        val generation: Long,
        val cached: ClipboardChoice?,
    ) {
        var committed = false
            private set

        /** An approval is consumed exactly once. */
        fun commit(): Boolean = synchronized(this@ClipboardConsent) {
            if (cached == null && question(this)?.phase != Phase.ALLOWED) return false
            if (!live(this)) return false
            committed = true
            true
        }
    }

    private enum class Phase { OPENING, WAITING, ALLOWED, DENIED, CANCELLED }

    private class Question(val request: Request, var deadline: Long) {
        val ready = CountDownLatch(1)
        val answer = CountDownLatch(1)
        var phase = Phase.OPENING
        var choice: ClipboardChoice? = null

        fun finish(phase: Phase, choice: ClipboardChoice? = null) {
            this.phase = phase
            this.choice = choice
            ready.countDown()
            answer.countDown()
        }
    }

    private var generation = 0L

    @Volatile private var active: Question? = null
    private val remembered = mutableMapOf<ClipboardDecisionKey, ClipboardChoice>()

    fun replace(snapshot: SandboxList.Snapshot, restored: Map<ClipboardDecisionKey, ClipboardChoice> = emptyMap()) {
        val keys = snapshot.entries.values.mapNotNullTo(mutableSetOf()) { it.clipboard?.key }
        synchronized(this) {
            // A newer answer supersedes a late disk read, even if the newer answer has expired.
            for ((key, choice) in restored) remembered.putIfAbsent(key, choice)
            remembered.keys.retainAll { it.key in keys }
            val question = active ?: return
            val policy = question.request.policy
            // A late restore is older than the current prompt. Only a revoked or replaced
            // policy invalidates the answer, including one waiting for delivery confirmation.
            if (snapshot.clipboard(policy.uid) != policy) question.finish(Phase.CANCELLED)
        }
    }

    @Synchronized
    fun decision(key: ClipboardKey?, operation: ClipboardOperation = ClipboardOperation.READ): ClipboardChoice? = key?.let { remembered[ClipboardDecisionKey(it, operation)]?.takeIf { choice -> choice.valid(now()) } }

    @Synchronized
    fun choices(): Map<ClipboardDecisionKey, ClipboardChoice> = remembered.filterValues { it.valid(now()) }

    @Synchronized
    fun generation(): Long = generation

    @Synchronized
    fun reserve(
        policy: ClipboardPolicy,
        operation: ClipboardOperation = ClipboardOperation.READ,
        expected: Long = generation(),
    ): Request? {
        if ((operation == ClipboardOperation.READ && generation != expected) || active?.request?.policy == policy) return null
        val cached = decision(policy.key, operation)
        if (cached?.allowed == false || (cached == null && active != null)) return null
        val request = Request(policy, operation, generation, cached)
        if (cached == null) active = Question(request, now() + SETUP_MS)
        return request
    }

    private fun question(request: Request): Question? = active?.takeIf { it.request === request }

    @Synchronized
    fun shown(r: Request): Boolean {
        val q = question(r) ?: return false
        val at = now()
        if (q.phase != Phase.OPENING || at >= q.deadline) return false
        q.deadline = at + REPLY_MS
        q.phase = Phase.WAITING
        q.ready.countDown()
        return true
    }

    @Synchronized
    fun live(r: Request): Boolean {
        if (r.committed || (r.operation == ClipboardOperation.READ && r.generation != generation)) return false
        if (r.cached != null) return decision(r.policy.key, r.operation) === r.cached
        val q = question(r) ?: return false
        return when (q.phase) {
            Phase.OPENING, Phase.WAITING -> now() < q.deadline
            Phase.ALLOWED -> q.choice?.valid(now()) != false
            Phase.DENIED, Phase.CANCELLED -> false
        }
    }

    @Synchronized
    fun answer(r: Request, allow: Boolean, duration: Remember) {
        val q = question(r) ?: return
        val at = now()
        if (q.phase != Phase.WAITING || at >= q.deadline) return
        val choice = if (r.policy.key == null) null else duration.choice(allow, at)
        q.finish(if (allow) Phase.ALLOWED else Phase.DENIED, choice)
    }

    @Synchronized
    fun cancel(r: Request) {
        val q = question(r) ?: return
        if (!r.committed && q.phase != Phase.DENIED) q.finish(Phase.CANCELLED)
    }

    // Back navigation runs for the whole system. Skip the monitor when no panel exists.
    fun current(): Request? = active?.request

    @Synchronized
    fun interruptWait(request: Request) {
        val q = question(request) ?: return
        if (q.phase == Phase.OPENING || q.phase == Phase.WAITING) q.finish(Phase.CANCELLED)
    }

    @Synchronized
    fun changed() {
        generation++
        // A clipboard change invalidates an open read preview, not a pending write prompt.
        active?.takeIf { it.request.operation == ClipboardOperation.READ }?.let { cancel(it.request) }
    }

    @Synchronized
    fun cancelActive() {
        generation++
        active?.let { cancel(it.request) }
    }

    @Synchronized
    fun release(r: Request, delivered: Boolean = false): Boolean {
        val q = question(r) ?: return false
        active = null
        val key = r.policy.key ?: return false
        val choice = q.choice ?: return false
        if (choice.allowed && (!r.committed || !delivered)) return false
        if (!choice.valid(now())) return false
        remembered[ClipboardDecisionKey(key, r.operation)] = choice
        return true
    }

    @Synchronized
    fun remaining(r: Request): Long = question(r)?.let { (it.deadline - now()).coerceAtLeast(0) } ?: 0L

    fun await(r: Request): Boolean {
        val q = question(r) ?: return false
        try {
            if (!q.ready.await(remaining(r), TimeUnit.MILLISECONDS)) return false
            q.answer.await(remaining(r), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            cancel(r)
            Thread.currentThread().interrupt()
            return false
        }
        return synchronized(this) { q.phase == Phase.ALLOWED && live(r) }
    }

    private companion object {
        const val SETUP_MS = 2_000L
        const val REPLY_MS = 15_000L
    }
}
