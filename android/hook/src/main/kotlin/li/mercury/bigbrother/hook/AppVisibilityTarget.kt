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

import java.lang.reflect.Method

/** Accessors resolved once for each version of the package manager's visibility check. */
internal class AppVisibilityTarget private constructor(
    private val appId: Method,
    private val isSystem: Method,
    private val packageName: Method?,
    private val visibleApps: SandboxHook.Health,
) {
    fun hidden(
        callingUid: Int,
        target: Any,
        exceptions: Set<String>,
        userId: Int = -1,
        modulePackage: String? = null,
        interacted: (callingUid: Int, targetUid: Int) -> Boolean = { _, _ -> false },
    ): Boolean {
        val targetAppId = appId.invoke(target) as Int
        val targetIsSystem = isSystem.invoke(target) as Boolean
        var cachedName: String? = null
        var nameRead = false
        val readName = {
            if (!nameRead) {
                nameRead = true
                if (visibleApps.active) {
                    cachedName = runCatching { packageName?.invoke(target) as? String }.getOrNull()
                    if (cachedName == null) visibleApps.degrade("sandbox cannot identify visible apps")
                }
            }
            cachedName
        }
        val filtered = hideFromSandboxed(callingUid, targetAppId, targetIsSystem, exceptions, readName)
        if (!filtered || userId < 0 || targetAppId < FIRST_APPLICATION_UID) return filtered
        // Without our own package identity, do not relax hiding for implicit interaction grants.
        if (modulePackage == null) return true
        val targetUid = userId * PER_USER_RANGE + targetAppId
        if (!interacted(callingUid, targetUid)) return true
        // Never leak Big Brother itself via an implicit interaction grant unless explicitly whitelisted.
        val targetName = if (nameRead) cachedName else runCatching { packageName?.invoke(target) as? String }.getOrNull()
        if (targetName == null || targetName == modulePackage) return true
        return false
    }

    companion object {
        fun resolve(type: Class<*>, visibleApps: SandboxHook.Health): AppVisibilityTarget? {
            val appId = findGetter(type, "getAppId", Integer.TYPE) ?: return null
            val isSystem = findGetter(type, "isSystem", java.lang.Boolean.TYPE) ?: return null
            // Android 12 exposes PackageSettingBase.getName() instead.
            val packageName = runCatching {
                findGetter(type, "getPackageName", String::class.java)
                    ?: findGetter(type, "getName", String::class.java)
            }.getOrNull()
            // Keep the default filter active even when exceptions are unavailable.
            if (packageName == null) visibleApps.markIncompatible()
            return AppVisibilityTarget(appId, isSystem, packageName, visibleApps)
        }

        /**
         * Android 13 and later declare the target as an interface. On earlier
         * releases, the getter may belong to a superclass of the target.
         */
        private fun findGetter(type: Class<*>, name: String, returns: Class<*>): Method? {
            try {
                return type.getMethod(name).takeIf { it.returnType == returns }
            } catch (_: NoSuchMethodException) {
            }
            return generateSequence(type) { it.superclass }
                .flatMap { it.declaredMethods.asSequence() }
                .firstOrNull { it.name == name && it.parameterCount == 0 && it.returnType == returns }
                ?.apply { isAccessible = true }
        }
    }
}
