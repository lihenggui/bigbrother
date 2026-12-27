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

package li.mercury.bigbrother.core.testing.data

import li.mercury.bigbrother.core.model.HookManager
import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.model.HookTarget
import li.mercury.bigbrother.core.model.ScopeEntry

fun sampleScopes(contacts: HookScope = HookScope.EXCLUDED): HookScopes = HookScopes(
    entries = HookTarget.entries.map { target ->
        val state = when (target) {
            HookTarget.CONTACTS -> contacts
            HookTarget.MEDIA, HookTarget.CALENDAR -> HookScope.EXCLUDED
            else -> HookScope.SELECTED
        }
        ScopeEntry(target, "com.example.${target.name.lowercase()}", state, canRequest = state == HookScope.EXCLUDED)
    },
    manager = HookManager.VECTOR,
    connected = true,
)
