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

import li.mercury.bigbrother.core.model.SandboxMode.SelectedContacts

/** Validated on the helper thread and published atomically to all provider Binder threads. */
internal class ContactPolicies(private val now: () -> Long, private val changed: () -> Unit) {
    internal class Rule(val install: String, val selection: SelectedContacts) {
        @Volatile
        var failed = false
    }

    private class Snapshot(val owner: Any, val alive: () -> Boolean, val expires: Long, val rules: Map<Int, Rule>)

    @Volatile
    private var published: Snapshot? = null

    private fun current(): Snapshot? = published?.takeIf { now() < it.expires && it.alive() }

    fun active(uid: Int): Rule? = current()?.rules?.get(uid)?.takeUnless { it.failed }

    /** Returns the leased rule even after a projection fault so reads stay fail-closed. */
    fun leased(uid: Int): Rule? = current()?.rules?.get(uid)

    @Synchronized
    fun end(owner: Any) {
        if (published?.owner === owner) {
            published = null
            changed()
        }
    }

    @Synchronized
    fun failed(uid: Int, rule: Rule) {
        if (active(uid) === rule) {
            rule.failed = true
            changed()
        }
    }

    @Synchronized
    fun exchange(action: String, text: String, sent: Long, owner: Any, alive: () -> Boolean): String {
        require(action == "apply" || action == "check")
        require(now() - sent in 0L..3000L && alive())
        val previous = current()?.takeIf { it.owner === owner }?.rules.orEmpty()
        val rules = decode(text, previous)
        if (action == "apply") {
            require(now() - sent in 0L..3000L && alive())
            published = if (rules.isEmpty()) null else Snapshot(owner, alive, sent + CONTACT_LEASE_MS, rules)
            if (previous != rules) changed()
        }
        val actual = current()?.takeIf { it.owner === owner }?.rules.orEmpty()
        return rules.keys.filter { rules[it] === actual[it] && actual[it]?.failed == false }.joinToString(",").ifEmpty { "-" }
    }

    private fun decode(text: String, previous: Map<Int, Rule>): Map<Int, Rule> {
        if (text.isEmpty()) return emptyMap()
        val result = mutableMapOf<Int, Rule>()
        for (line in text.lineSequence()) {
            val parts = line.split(' ', limit = 3)
            require(parts.size == 3 && result.size < 128)
            val uid = parts[0].toInt()
            val install = parts[1]
            require(uid in 10000 until PER_USER_RANGE && uid !in result)
            require(install.length == 32 && install.all { it in "0123456789abcdef" })
            // Keep a fault latched across heartbeats. A new grant or a new helper may retry.
            val old = previous[uid]
            result[uid] = if (old != null && old.install == install && old.selection.id == parts[2]) {
                old
            } else {
                Rule(install, requireNotNull(SelectedContacts.parse(parts[2])))
            }
        }
        return result
    }
}
