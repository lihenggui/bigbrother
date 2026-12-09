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

import android.annotation.SuppressLint
import android.app.AppOpsManager.MODE_ALLOWED
import android.content.pm.ApplicationInfo

internal interface ScreenGrantSource {
    fun packageEntries(): List<Pair<Int, String>>
    fun installedUids(): Set<Int>
    fun hasUidMode(uid: Int): Boolean
    fun packagesOf(uid: Int): List<String>
    fun effectiveMode(uid: Int, packageName: String): Int
}

internal class ScreenGrants(private val source: ScreenGrantSource) {
    fun all(): Set<Int> {
        val candidates = mutableMapOf<Int, MutableSet<String>>()
        for ((uid, name) in source.packageEntries()) {
            candidates.getOrPut(uid) { mutableSetOf() }.add(name)
        }
        // An override can exist before any package has used the op.
        for (uid in source.installedUids()) {
            if (source.hasUidMode(uid)) {
                candidates.getOrPut(uid) { mutableSetOf() }.addAll(source.packagesOf(uid))
            }
        }
        return candidates.filter { (uid, names) -> allowed(uid, names) }.keys
    }

    fun forUid(uid: Int): Boolean = allowed(uid, source.packagesOf(uid))

    private fun allowed(uid: Int, names: Iterable<String>): Boolean = names.any { source.effectiveMode(uid, it) == MODE_ALLOWED }
}

@SuppressLint("PrivateApi")
internal class FrameworkScreenGrants(private val appOps: Any, private val packages: Any) : ScreenGrantSource {
    val code = AppOpsDumpReader.resolveCodes(listOf("android:project_media")).single()
    private val codes = intArrayOf(code)
    private val entries by lazy { AppOpsPackages(appOps) }
    private val getInstalled by lazy {
        packageManagerType.optionalMethod("getInstalledApplications", LONG, INT)
            ?: packageManagerType.getMethod("getInstalledApplications", INT, INT)
    }
    private val getList by lazy {
        getInstalled.returnType.getMethod("getList").apply { isAccessible = true }
    }
    private val checkOperation by lazy { appOpsServiceType.getMethod("checkOperation", INT, INT, STRING) }
    val state = ScreenGrants(this)

    override fun packageEntries(): List<Pair<Int, String>> = buildList {
        entries.forEach(codes) { uid, name, _ -> add(uid to name) }
    }

    override fun installedUids(): Set<Int> = buildSet {
        for (user in Framework.userIds(includeIncomplete = false)) {
            val slice = if (getInstalled.parameterTypes[0] == LONG) {
                getInstalled.call(packages, 0L, user)
            } else {
                getInstalled.call(packages, 0, user)
            }
            val apps = getList.call(requireNotNull(slice)) as List<*>
            for (app in apps) add((app as ApplicationInfo).uid)
        }
    }

    override fun hasUidMode(uid: Int): Boolean = code in Framework.uidModes(appOps, uid, codes)

    override fun packagesOf(uid: Int): List<String> = packagesForUid(packages, uid).orEmpty()

    override fun effectiveMode(uid: Int, packageName: String): Int = checkOperation.call(appOps, code, uid, packageName) as Int
}
