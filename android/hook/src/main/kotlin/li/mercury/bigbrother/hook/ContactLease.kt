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

import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock

internal const val CONTACT_LEASE_MS = 30_000L

/** BinderProxy can cache isBinderAlive until a death recipient is registered. */
internal class ContactLease(private val policies: ContactPolicies) {
    private val timer by lazy { Handler(Looper.getMainLooper()) }
    private var watch: Watch? = null
    private var closed = false

    private inner class Watch(val owner: IBinder) :
        IBinder.DeathRecipient,
        Runnable {
        var deadline = 0L

        override fun binderDied() {
            synchronized(this@ContactLease) {
                if (watch === this) stop()
            }
        }

        override fun run() {
            synchronized(this@ContactLease) {
                if (watch === this && SystemClock.uptimeMillis() >= deadline) stop()
            }
        }
    }

    private fun stop() {
        val old = watch ?: return
        watch = null
        timer.removeCallbacks(old)
        policies.end(old.owner)
        try {
            old.owner.unlinkToDeath(old, 0)
        } catch (_: NoSuchElementException) {
            // Binder may already have removed the death recipient.
        }
    }

    /** Also refuses a policy that is on its way: the daemon has to send it to the next hook. */
    @Synchronized
    fun close() {
        closed = true
        stop()
    }

    @Synchronized
    fun exchange(action: String, rules: String, sent: Long, owner: IBinder): String {
        check(!closed)
        val result = policies.exchange(action, rules, sent, owner, owner::isBinderAlive)
        if (action != "apply") return result
        if (rules.isEmpty()) {
            stop()
            return result
        }
        try {
            val current = watch?.takeIf { it.owner === owner } ?: run {
                stop()
                Watch(owner).also {
                    owner.linkToDeath(it, 0)
                    watch = it
                }
            }
            timer.removeCallbacks(current)
            current.deadline = sent + CONTACT_LEASE_MS
            check(timer.postAtTime(current, current.deadline))
        } catch (error: Throwable) {
            policies.end(owner)
            throw error
        }
        return result
    }
}
