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

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal enum class ScreenKind(val wireName: String) {
    CAPTURE("capture"),
    DISPLAY("display"),
    GRANT("grant"),
}

internal sealed interface ScreenChange {
    sealed class Transition(val kind: ScreenKind) : ScreenChange {
        abstract val at: Long
    }

    data class Capture(val uid: Int, val started: Boolean, override val at: Long) : Transition(ScreenKind.CAPTURE)
    data class Display(val id: Int, val owner: Int?, override val at: Long) : Transition(ScreenKind.DISPLAY)
    data class Grant(val uid: Int, override val at: Long) : Transition(ScreenKind.GRANT)
    data class Unread(val kind: ScreenKind, val failure: Throwable) : ScreenChange
    data object Overflow : ScreenChange
    data object Revalidate : ScreenChange
}

internal interface ScreenSystem {
    fun register(kind: ScreenKind, now: () -> Long, emit: (ScreenChange) -> Unit)
    fun captureUid(): Int?
    fun virtualDisplays(): Map<Int, Int>
    fun grantedUids(): Set<Int>
    fun isGranted(uid: Int): Boolean
}

/**
 * The worker owns the periods. Binder callbacks can fill the mailbox
 * while the worker reads the system, and poll can take the latest report
 * without waiting for a framework call.
 */
internal class ScreenWatcher(
    private val system: ScreenSystem,
    private val now: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    private val notify: () -> Unit,
) {
    private data class Key(val kind: ScreenKind, val id: Int = 0)
    private data class Active(val uid: Int, val start: Long)

    private val inbox = ScreenMailbox(MAX_EVENTS)
    private val inForce = mutableMapOf<Key, Active>()
    private val watching = mutableSetOf<ScreenKind>()
    private val horizons = mutableMapOf<ScreenKind, Long>()
    private val registered = mutableSetOf<ScreenKind>()
    private val disabled = mutableSetOf<ScreenKind>()
    private val pending = ScreenKind.entries.toMutableSet()
    private val warned = mutableSetOf<Pair<ScreenKind, Boolean>>()
    private val completed = ArrayDeque<String>()
    private var changed = false
    private var warnedOverflow = false
    private var warnedEnds = false
    private var retryUntil = 0L
    private var retryAt: Long? = null

    private val report = Any()
    private var coverage = "screen\twatching\t"
    private var openRows = emptyList<String>()
    private val endRows = ArrayDeque<String>()

    fun run() {
        start()
        while (true) processNext(retryAt?.let { maxOf(0L, it - elapsed()) })
    }

    internal fun start() {
        retryUntil = elapsed() + STARTUP_LIMIT_MS
        retryPending()
        publish()
    }

    internal fun processNext(waitMs: Long? = 0L) {
        retryAt?.let { if (elapsed() >= it) retryPending() }
        publish()
        val change = inbox.take(waitMs) ?: return
        apply(change)
        publish()
    }

    fun poll(emit: (String) -> Unit) {
        inbox.offer(ScreenChange.Revalidate)
        val rows = synchronized(report) {
            buildList {
                add(coverage)
                while (endRows.isNotEmpty()) add(endRows.removeFirst())
                addAll(openRows)
            }
        }
        rows.forEach(emit)
    }

    private fun retryPending() {
        for (kind in pending.toList()) {
            try {
                if (kind !in registered) {
                    system.register(kind, now, inbox::offer)
                    registered.add(kind)
                }
                refresh(kind)
                pending.remove(kind)
            } catch (e: Exception) {
                failed(kind, e)
            } catch (e: LinkageError) {
                failed(kind, e)
            }
        }
        val next = elapsed() + RETRY_MS
        retryAt = next.takeIf { pending.isNotEmpty() && next <= retryUntil }
    }

    private fun apply(change: ScreenChange) {
        // A successful readback can already include changes queued during registration or recovery.
        if (change is ScreenChange.Transition && horizons[change.kind]?.let { change.at <= it } == true) return
        when (change) {
            is ScreenChange.Capture -> {
                val key = Key(ScreenKind.CAPTURE)
                if (change.started) {
                    begin(key, change.uid, change.at)
                } else if (inForce[key]?.uid == change.uid) {
                    end(key, change.at)
                }
            }

            is ScreenChange.Display -> {
                val key = Key(ScreenKind.DISPLAY, change.id)
                if (change.owner != null) begin(key, change.owner, change.at) else end(key, change.at)
            }

            is ScreenChange.Grant -> updateGrant(change)

            ScreenChange.Revalidate -> revalidate()

            is ScreenChange.Unread -> {
                failed(change.kind, change.failure)
                recover(change.kind)
            }

            ScreenChange.Overflow -> {
                if (!warnedOverflow) {
                    warnedOverflow = true
                    System.err.println("screen event queue full, reading current state")
                }
                registered.forEach(::recover)
            }
        }
    }

    private fun revalidate() {
        if (ScreenKind.GRANT !in disabled) {
            try {
                // Uninstalling a package can remove its grant without a callback.
                val grants = inForce.keys.filter { it.kind == ScreenKind.GRANT }
                for (key in grants) readGrant(key.id)
            } catch (e: Exception) {
                failed(ScreenKind.GRANT, e)
            } catch (e: LinkageError) {
                failed(ScreenKind.GRANT, e)
            }
        }
        for (kind in registered) {
            if (kind !in watching) recover(kind)
        }
    }

    private fun readGrant(uid: Int, at: Long? = null) {
        val key = Key(ScreenKind.GRANT, uid)
        val granted = system.isGranted(uid)
        val observed = at ?: now()
        if (granted) begin(key, uid, observed) else end(key, observed)
    }

    private fun updateGrant(change: ScreenChange.Grant) {
        if (ScreenKind.GRANT in disabled) return
        if (change.uid < 0) {
            recover(ScreenKind.GRANT)
            return
        }
        try {
            readGrant(change.uid, change.at)
        } catch (e: Exception) {
            failed(ScreenKind.GRANT, e)
            recover(ScreenKind.GRANT)
        } catch (e: LinkageError) {
            failed(ScreenKind.GRANT, e)
        }
    }

    private fun recover(kind: ScreenKind) {
        if (kind in disabled) return
        try {
            refresh(kind)
            pending.remove(kind)
        } catch (e: Exception) {
            failed(kind, e)
        } catch (e: LinkageError) {
            failed(kind, e)
        }
    }

    private fun refresh(kind: ScreenKind) {
        val horizon = now()
        val current = when (kind) {
            ScreenKind.CAPTURE -> system.captureUid()?.let { mapOf(Key(kind) to it) }.orEmpty()
            ScreenKind.DISPLAY -> system.virtualDisplays().mapKeys { Key(kind, it.key) }
            ScreenKind.GRANT -> system.grantedUids().associateBy { Key(kind, it) }
        }
        val at = now()
        val start = if (horizons.put(kind, horizon) == null) UNKNOWN else at
        for (key in inForce.keys.filter { it.kind == kind && it !in current }) end(key, at)
        for ((key, uid) in current) begin(key, uid, start)
        if (watching.add(kind)) changed = true
    }

    private fun begin(key: Key, uid: Int, at: Long) {
        if (inForce[key]?.uid == uid) return
        end(key, if (at == UNKNOWN) now() else at)
        inForce[key] = Active(uid, at)
        changed = true
    }

    private fun end(key: Key, at: Long) {
        val active = inForce.remove(key) ?: return
        completed.addLast(row(key, active, at))
        changed = true
    }

    /**
     * Early in boot a service can be up but fail calls that need another
     * one, such as the display service needing the package manager: any
     * failure is tried again, unless it shows that this Android lacks the
     * interface or refuses the helper.
     */
    private fun failed(kind: ScreenKind, e: Throwable) {
        val permanent = e is ReflectiveOperationException || e is LinkageError || e is SecurityException
        if (warned.add(kind to permanent)) System.err.println("screen ${kind.wireName}: ${describeFailure(e)}")
        if (watching.remove(kind)) changed = true
        if (permanent) {
            disabled.add(kind)
            pending.remove(kind)
        } else if (elapsed() + RETRY_MS <= retryUntil) {
            pending.add(kind)
            if (retryAt == null) retryAt = elapsed() + RETRY_MS
        }
    }

    private fun publish() {
        if (!changed) return
        val names = ScreenKind.entries.filter { it in watching }.joinToString(",") { it.wireName }
        val open = inForce.map { (key, active) -> row(key, active, UNKNOWN) }
        val dropped = synchronized(report) {
            coverage = "screen\twatching\t$names"
            openRows = open
            endRows.addAll(completed)
            val excess = maxOf(0, endRows.size - MAX_ENDED)
            repeat(excess) { endRows.removeFirst() }
            excess > 0
        }
        if (dropped && !warnedEnds) {
            warnedEnds = true
            System.err.println("screen period queue full, dropping oldest ends")
        }
        completed.clear()
        changed = false
        notify()
    }

    private fun row(key: Key, active: Active, end: Long): String {
        val id = if (key.kind == ScreenKind.DISPLAY) key.id else 0
        return "screen\t${key.kind.wireName}\t${active.uid}\t$id\t${active.start}\t$end"
    }

    companion object {
        private const val UNKNOWN = -1L
        private const val RETRY_MS = 30_000L
        private const val STARTUP_LIMIT_MS = 600_000L

        const val MAX_EVENTS = 256
        const val MAX_ENDED = 256
    }
}

/** An overflow replaces the queued changes with one request for a readback. */
private class ScreenMailbox(private val cap: Int) {
    private val lock = ReentrantLock()
    private val readable = lock.newCondition()
    private val queue = ArrayDeque<ScreenChange>()
    private var overflow = false
    private var revalidate = false

    fun offer(change: ScreenChange) = lock.withLock {
        // A query burst needs only one readback and does not use callback capacity.
        if (change == ScreenChange.Revalidate) {
            revalidate = true
            readable.signal()
            return@withLock
        }
        if (overflow) return@withLock
        if (queue.size < cap) {
            queue.addLast(change)
        } else {
            queue.clear()
            overflow = true
        }
        readable.signal()
    }

    fun take(waitMs: Long?): ScreenChange? = lock.withLock {
        var remaining = waitMs?.let(TimeUnit.MILLISECONDS::toNanos)
        while (!overflow && queue.isEmpty() && !revalidate) {
            if (remaining == null) {
                readable.await()
            } else {
                if (remaining <= 0) return@withLock null
                remaining = readable.awaitNanos(remaining)
            }
        }
        when {
            overflow -> {
                overflow = false
                revalidate = false
                ScreenChange.Overflow
            }

            queue.isNotEmpty() -> queue.removeFirst()

            else -> {
                revalidate = false
                ScreenChange.Revalidate
            }
        }
    }
}
