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

package li.mercury.bigbrother.core.data.repository

import li.mercury.bigbrother.core.model.HookScope
import li.mercury.bigbrother.core.model.HookScopes
import kotlin.test.Test
import kotlin.test.assertEquals

class HookStatusRepositoryTest {
    @Test
    fun givenVendorProvider_whenReadingScope_thenMatchTheResolvedPackageSeparatelyFromSystem() {
        val provider = "com.example.storage"
        val selected = listOf(provider, "com.example.other")
        assertEquals(HookScopes(HookScope.EXCLUDED, HookScope.SELECTED), scopeSnapshot(selected, provider, loaded = false))
        assertEquals(HookScopes(HookScope.EXCLUDED, HookScope.LOADED), scopeSnapshot(selected, provider, loaded = true))
        assertEquals(HookScopes(HookScope.SELECTED, HookScope.EXCLUDED), scopeSnapshot(listOf("system"), provider, loaded = false))
        assertEquals(HookScopes(HookScope.EXCLUDED, HookScope.UNKNOWN), scopeSnapshot(selected, null, loaded = false))
    }
}
