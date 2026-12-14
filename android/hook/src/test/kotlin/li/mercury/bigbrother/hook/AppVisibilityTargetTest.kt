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
import kotlin.test.assertTrue

class AppVisibilityTargetTest {
    open class BasicTarget(val appId: Int = 10_150, val isSystem: Boolean = false)
    class LegacyTarget(val name: String) : BasicTarget()
    class ModernTarget(val packageName: String?) : BasicTarget()
    class BrokenTarget : BasicTarget() {
        val packageName: String get() = error("unavailable")
    }

    private val exceptions = setOf("com.example.one")
    private val messages = mutableListOf<String>()
    private val health = SandboxHook.Health { messages.add(it) }

    private fun hidden(target: BasicTarget, allowed: Set<String> = exceptions): Boolean {
        val access = requireNotNull(AppVisibilityTarget.resolve(target.javaClass, health))
        return access.hidden(10_205, target, allowed)
    }

    @Test
    fun givenBothPackageNameAccessors_whenChecked_thenOnlyTheMatchingPackagePasses() {
        assertFalse(hidden(LegacyTarget("com.example.one")))
        assertFalse(hidden(ModernTarget("com.example.one")))
        assertTrue(hidden(ModernTarget("com.example.other")))
        assertTrue(health.active)
    }

    @Test
    fun givenNoPackageNameGetter_whenChecked_thenSystemAndSelfFilteringSurvives() {
        assertTrue(hidden(BasicTarget()))
        assertFalse(hidden(BasicTarget(isSystem = true)))
        assertFalse(hidden(BasicTarget(appId = 10_205)))
        assertEquals(HookState.INCOMPATIBLE, health.state)
    }

    @Test
    fun givenThrowingGetter_whenChecked_thenOnlyExceptionsDegradeAndOnlyOnce() {
        assertTrue(hidden(BrokenTarget(), emptySet()))
        assertTrue(health.active)
        assertTrue(hidden(BrokenTarget()))
        assertTrue(hidden(BrokenTarget()))
        assertEquals(HookState.DEGRADED, health.state)
        assertEquals(1, messages.size)
    }

    @Test
    fun givenNullPackageName_whenChecked_thenTheTargetStaysHidden() {
        assertTrue(hidden(ModernTarget(null)))
        assertEquals(HookState.DEGRADED, health.state)
    }
}
