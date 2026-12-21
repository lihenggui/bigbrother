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

/**
 * Thread-safe per-user content provider holder cache with exact token accounting.
 *
 * Every acquired token is released outside the lock exactly once, whether displaced
 * by a concurrent acquisition, invalidated on death, or cleared during shutdown.
 * No new holder can be retained once [releaseAll] begins.
 */
internal class ProviderHolderCache<T : Any, H : Any>(
    private val acquire: (Int) -> Pair<T, H>,
    private val isAlive: (H) -> Boolean,
    private val release: (Int, T) -> Unit,
) {
    private val lock = Any()
    private val holders = HashMap<Int, Entry<T, H>>()
    private var closed = false

    private class Entry<T, H>(val token: T, val holder: H)

    fun get(userId: Int): H {
        var toRelease: Entry<T, H>? = null
        synchronized(lock) {
            check(!closed) { "media provider cache closed" }
            val existing = holders[userId]
            if (existing != null) {
                if (isAlive(existing.holder)) return existing.holder
                holders.remove(userId)
                toRelease = existing
            }
        }
        if (toRelease != null) releaseQuietly(userId, toRelease.token)

        val (token, holder) = acquire(userId)
        val displaced = mutableListOf<Entry<T, H>>()
        val chosen: H? = synchronized(lock) {
            if (closed) {
                displaced += Entry(token, holder)
                null
            } else {
                val current = holders[userId]
                if (current != null && isAlive(current.holder)) {
                    displaced += Entry(token, holder)
                    current.holder
                } else {
                    if (current != null) displaced += current
                    holders[userId] = Entry(token, holder)
                    holder
                }
            }
        }
        for (entry in displaced) releaseQuietly(userId, entry.token)
        return chosen ?: error("media provider cache closed")
    }

    fun invalidate(userId: Int, staleHolder: H) {
        val removed = synchronized(lock) {
            val current = holders[userId]
            if (current != null && current.holder === staleHolder) holders.remove(userId) else null
        }
        if (removed != null) releaseQuietly(userId, removed.token)
    }

    fun releaseAll() {
        val snapshot = synchronized(lock) {
            closed = true
            holders.entries.map { it.key to it.value }.also { holders.clear() }
        }
        for ((userId, entry) in snapshot) releaseQuietly(userId, entry.token)
    }

    private fun releaseQuietly(userId: Int, token: T) {
        try {
            release(userId, token)
        } catch (_: Throwable) {
            // Releasing a dead or replaced provider token cannot be retried meaningfully.
        }
    }
}
