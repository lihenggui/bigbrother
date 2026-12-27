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

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import li.mercury.bigbrother.core.datastore.HookVersionsDataSource
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class HookVersionsDataSourceTest {
    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun givenEarlierVersions_whenUpdated_thenReturnThoseWithTheSameHook() = runTest {
        val versions = dataSource()
        assertEquals(emptySet(), versions.remember(24, "a"))
        assertEquals(emptySet(), versions.remember(25, "b"))
        assertEquals(setOf(25L), versions.remember(26, "b"))
        assertEquals(setOf(25L), versions.remember(26, "b"))
        assertEquals(setOf(24L), versions.remember(27, "a"))
    }

    @Test
    fun givenRebuiltVersion_whenItsHookDiffers_thenNeverMatchThatVersion() = runTest {
        val versions = dataSource()
        versions.remember(25, "a")
        versions.remember(25, "b")
        versions.remember(25, "b")
        assertEquals(emptySet(), versions.remember(26, "a"))
        assertEquals(emptySet(), versions.remember(27, "b"))
    }

    @Test
    fun givenManyVersions_whenUpdated_thenForgetTheOldest() = runTest {
        val versions = dataSource()
        (1L..9L).forEach { versions.remember(it, "a") }
        repeat(2) { assertEquals((3L..9L).toSet(), versions.remember(10, "a")) }
    }

    private fun TestScope.dataSource() = HookVersionsDataSource(
        PreferenceDataStoreFactory.create(scope = backgroundScope) { File(directory.root, "hooks.preferences_pb") },
    )
}
