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

package li.mercury.bigbrother.core.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.IOException
import javax.inject.Inject

/** Remembers which hook came with the last few versions of this app that ran on the device. */
class HookVersionsDataSource @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) {
    /**
     * Records that [versionCode] carries the hook with [fingerprint] and returns the other versions known to carry the
     * same hook. Throws [IOException] if the record cannot be read or saved.
     */
    suspend fun remember(versionCode: Long, fingerprint: String): Set<Long> {
        var same = emptySet<Long>()
        dataStore.edit { preferences ->
            val known = parse(preferences[HOOK_VERSIONS])
            // Two builds with the same version code but different hooks cannot be told apart later.
            val recorded = known.remove(versionCode)
            known[versionCode] = if (recorded == null || recorded == fingerprint) fingerprint else AMBIGUOUS
            val latest = known.entries.toList().takeLast(MAX_VERSIONS)
            same = latest.filter { (code, hook) -> code != versionCode && hook == fingerprint }.mapTo(mutableSetOf()) { it.key }
            preferences[HOOK_VERSIONS] = latest.joinToString(" ") { (code, hook) -> "$code:$hook" }
        }
        return same
    }

    /** Oldest first. */
    private fun parse(value: String?): LinkedHashMap<Long, String> = value.orEmpty().split(' ').mapNotNull { entry ->
        entry.substringBefore(':').toLongOrNull()?.let { it to entry.substringAfter(':') }
    }.toMap(LinkedHashMap())

    private companion object {
        val HOOK_VERSIONS = stringPreferencesKey("hook_versions")
        const val MAX_VERSIONS = 8
        const val AMBIGUOUS = "ambiguous"
    }
}
