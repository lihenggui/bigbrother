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

import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException

/** Binder threads read only this snapshot; the reload worker owns all installation checks. */
internal class SandboxList(
    private val file: File,
    private val onError: () -> Unit,
    private val verifyOwners: (String, Set<Int>) -> Unit,
) {
    data class Snapshot(
        val entries: Map<Int, SandboxedUid> = emptyMap(),
        val revision: String = "none",
        val readable: Boolean = false,
        val audioState: Pair<String, String>? = null,
    ) {
        /**
         * Every permission withheld from a uid of [entries]: a check of any
         * other, which is nearly every check, needs no further look.
         */
        val withheld: Set<String> = entries.values.flatMapTo(HashSet()) { it.withheldPermissions }

        /** The permissions withheld from each uid of [entries]. */
        val withheldByUid: Map<Int, Set<String>> get() = entries.mapValues { it.value.withheldPermissions }

        fun clipboard(uid: Int): ClipboardPolicy? = if (readable) entries[uid]?.clipboard else null

        fun withholds(uid: Int, permission: String): Boolean = entries[uid]?.withheldPermissions?.contains(permission) == true

        /** The app ops each uid of [entries] is told its permissions allow. */
        val selfOpsByUid: Map<Int, Set<String>> get() = entries.mapValues { it.value.selfOps }.filterValues { it.isNotEmpty() }

        /** The app ops [uid] is told its permissions allow. */
        fun selfOpsOf(uid: Int): Set<String> = entries[uid]?.selfOps.orEmpty()

        /** The uids debugging is hidden from. */
        val debuggingHiddenFrom: Set<Int> get() = entries.filterValues { it.hidesDebugging }.keys

        /** The uids other apps are hidden from, each with the exceptions made for it. */
        val appsHiddenFrom: Map<Int, Set<String>> get() = entries.filterValues { it.hidesApps }.mapValues { it.value.visiblePackages }

        /** The permissions withheld from [uid]. */
        fun withheldFrom(uid: Int): Set<String> = entries[uid]?.withheldPermissions.orEmpty()
    }

    @Volatile
    var snapshot = Snapshot()
        private set

    fun withholdsAdIdFrom(uid: Int): Boolean = snapshot.entries[uid]?.ownAndroidId == true

    /** Null leaves Android in charge. An empty set still hides every other user app. */
    fun visibleExceptions(uid: Int): Set<String>? = snapshot.entries[uid]?.takeIf { it.hidesApps }?.visiblePackages

    /** How to answer [uid] about the settings, or null to leave them as they are. */
    fun settingsPolicyOf(uid: Int): SettingsPolicy? = snapshot.entries[uid]?.settingsPolicy

    fun hidesAppsFrom(uid: Int): Boolean = snapshot.entries[uid]?.hidesApps == true
    fun hidesDebuggingFrom(uid: Int): Boolean = snapshot.entries[uid]?.hidesDebugging == true
    fun hidesAccessibilityFrom(uid: Int): Boolean = snapshot.entries[uid]?.hidesAccessibility == true
    fun isolatesStorageOf(uid: Int): Boolean = snapshot.entries[uid]?.isolatesStorage == true
    fun foldersSharedWith(uid: Int): Set<String> = snapshot.entries[uid]?.sharedFolders.orEmpty()

    /** Runs on the worker so a slow read never interrupts enforcement. */
    fun reload() {
        snapshot = try {
            val text = try {
                Files.readAllBytes(file.toPath()).decodeToString()
            } catch (_: NoSuchFileException) {
                null
            }
            val revision = text?.lineSequence()?.firstOrNull()?.takeIf { it.startsWith("# ") }?.removePrefix("# ") ?: "none"
            val audioState = if (text == null) "none" to "none" else parseAudioHeader(text)
            val entries = parseSandboxList(text.orEmpty())
            // The daemon removes the file when there is no policy to apply.
            check(text == null || entries.isNotEmpty())
            verifyOwners(text.orEmpty(), entries.keys)
            Snapshot(entries, revision, readable = true, audioState = audioState)
        } catch (_: Throwable) {
            onError()
            snapshot.copy(readable = false)
        }
    }
}
