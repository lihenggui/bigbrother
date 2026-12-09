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

import android.app.AppOpsManager.MODE_ALLOWED
import android.app.AppOpsManager.MODE_IGNORED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenGrantsTest {
    private class FakeOps(
        private val packageModes: Map<Pair<Int, String>, Int> = emptyMap(),
        private val uidModes: Map<Int, Int>,
    ) : ScreenGrantSource {
        override fun packageEntries(): List<Pair<Int, String>> = packageModes.keys.toList()
        override fun installedUids(): Set<Int> = setOf(10100)
        override fun hasUidMode(uid: Int): Boolean = uid in uidModes
        override fun packagesOf(uid: Int): List<String> = listOf("com.example.app")
        override fun effectiveMode(uid: Int, packageName: String): Int = uidModes[uid] ?: packageModes[uid to packageName] ?: MODE_IGNORED
    }

    @Test
    fun givenPackageAllowUnderUidDeny_whenRead_thenItIsNotGranted() {
        val grants = ScreenGrants(
            FakeOps(
                packageModes = mapOf((10100 to "com.example.app") to MODE_ALLOWED),
                uidModes = mapOf(10100 to MODE_IGNORED),
            ),
        )
        assertEquals(emptySet<Int>(), grants.all())
        assertFalse(grants.forUid(10100))
    }

    @Test
    fun givenUidOnlyAllow_whenRead_thenItIsGranted() {
        val grants = ScreenGrants(FakeOps(uidModes = mapOf(10100 to MODE_ALLOWED)))
        assertEquals(setOf(10100), grants.all())
        assertTrue(grants.forUid(10100))
    }
}
