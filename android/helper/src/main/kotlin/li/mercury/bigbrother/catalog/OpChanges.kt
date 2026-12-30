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

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A change of the mode of the op [code] the system reported for [uid], with one of its packages. */
internal data class OpChange(val uid: Int, val code: Int, val packageName: String)

/** The changes reported and not looked at yet, each once. */
internal class OpChanges {
    private val queue = LinkedBlockingQueue<OpChange>()
    private val waiting = ConcurrentHashMap.newKeySet<OpChange>()

    fun offer(change: OpChange) {
        if (waiting.add(change)) queue.put(change)
    }

    /** The next change. Reported again from here on, it is looked at again. */
    fun take(): OpChange = queue.take().also(waiting::remove)
}

/**
 * The [ops] of a uid to set again as soon as the system reports them
 * changed, and how often that was done: when something else keeps
 * changing one, it is left to the check that follows a second later.
 */
internal class HeldAtOnce {
    @Volatile
    var ops: List<GuardedOp> = emptyList()

    private val writes = mutableMapOf<Int, ArrayDeque<Long>>()

    fun mayWrite(switchCode: Int, now: Long): Boolean {
        val recent = writes.getOrPut(switchCode, ::ArrayDeque)
        while (recent.firstOrNull()?.let { now - it >= WINDOW } == true) recent.removeFirst()
        if (recent.size == LIMIT) return false
        recent.addLast(now)
        return true
    }

    companion object {
        /** A grant from the dialog changes the op up to three times. */
        const val LIMIT = 10
        val WINDOW: Long = TimeUnit.SECONDS.toNanos(10)
    }
}
