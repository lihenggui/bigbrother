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

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Short-lived, bounded `(userId, packageName) -> uid` cache for
 * `PermissionManagerService.checkPermission` in `system_server`.
 *
 * Cleared whenever the sandbox list revision changes and bounded by both
 * entry count and a short monotonic TTL so package reinstalls never leave
 * stale UIDs for long while repeated bursts (e.g. Play services AD_ID checks)
 * avoid redundant reflective PackageManager calls.
 */
internal class PackageUidCache(
    private val resolveUid: (packageName: String, userId: Int) -> Int,
    private val clock: () -> Long = SystemClock::uptimeMillis,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val onSweepStep: (() -> Unit)? = null,
) {
    private data class Key(val userId: Int, val packageName: String)
    private data class Entry(val uid: Int, val expiresAt: Long)
    private class Bucket(val revision: String) {
        val entries = ConcurrentHashMap<Key, Entry>()
        val nextSweepAt = AtomicLong(Long.MAX_VALUE)
        val insertSeq = AtomicLong(0L)
    }

    @Volatile
    private var bucket = Bucket("none")

    fun lookup(revision: String, packageName: String, userId: Int): Int {
        var current = bucket
        if (current.revision != revision) {
            current = Bucket(revision)
            bucket = current
        }
        val key = Key(userId, packageName)
        val now = clock()
        current.entries[key]?.let { cached ->
            if (now < cached.expiresAt) return cached.uid
            current.entries.remove(key, cached)
        }
        val uid = resolveUid(packageName, userId)
        if (uid >= 0) {
            if (current.entries.size >= maxEntries && !current.entries.containsKey(key)) {
                sweepExpired(current, now)
            }
            if (current.entries.containsKey(key) || current.entries.size < maxEntries) {
                val expiresAt = now + ttlMs
                current.entries[key] = Entry(uid, expiresAt)
                current.insertSeq.incrementAndGet()
                publishExpiry(current, expiresAt)
            }
        }
        return uid
    }

    private fun sweepExpired(current: Bucket, now: Long) {
        if (now < current.nextSweepAt.get()) return
        synchronized(current) {
            if (now < current.nextSweepAt.get()) return
            // Reset before reading insertSeq: any concurrent insert either ordered
            // before insertSeq.get() (visible to the scan) or publishes its expiry
            // after this reset (preserved by publishExpiry's minOf).
            current.nextSweepAt.set(Long.MAX_VALUE)
            current.insertSeq.get()
            var earliest = Long.MAX_VALUE
            val iterator = current.entries.entries.iterator()
            while (iterator.hasNext()) {
                val mapEntry = iterator.next()
                onSweepStep?.invoke()
                val entry = mapEntry.value
                if (now >= entry.expiresAt) {
                    if (!current.entries.remove(mapEntry.key, entry)) {
                        current.entries[mapEntry.key]?.let { replacement ->
                            if (replacement.expiresAt < earliest) earliest = replacement.expiresAt
                        }
                    }
                } else if (entry.expiresAt < earliest) {
                    earliest = entry.expiresAt
                }
            }
            if (earliest != Long.MAX_VALUE) publishExpiry(current, earliest)
        }
    }

    private fun publishExpiry(current: Bucket, expiresAt: Long) {
        current.nextSweepAt.accumulateAndGet(expiresAt, ::minOf)
    }

    private companion object {
        const val DEFAULT_TTL_MS = 2_000L
        const val MAX_ENTRIES = 256
    }
}
