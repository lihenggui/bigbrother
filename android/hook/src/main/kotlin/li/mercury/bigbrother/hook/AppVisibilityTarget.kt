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
    fun hidden(callingUid: Int, target: Any, exceptions: Set<String>): Boolean = hideFromSandboxed(
        callingUid,
        appId.invoke(target) as Int,
        isSystem.invoke(target) as Boolean,
        exceptions,
    ) {
        if (!visibleApps.active) return@hideFromSandboxed null
        val name = runCatching { packageName?.invoke(target) as? String }.getOrNull()
        if (name == null) visibleApps.degrade("sandbox cannot identify visible apps")
        name
    }

    companion object {
        fun resolve(type: Class<*>, visibleApps: SandboxHook.Health): AppVisibilityTarget? {
            val appId = findGetter(type, "getAppId", Int::class.javaPrimitiveType!!) ?: return null
            val isSystem = findGetter(type, "isSystem", Boolean::class.javaPrimitiveType!!) ?: return null
            // Android 12 exposes PackageSettingBase.getName() instead.
            val packageName = runCatching {
                findGetter(type, "getPackageName", String::class.java)
                    ?: findGetter(type, "getName", String::class.java)
            }.getOrNull()
            // A missing name accessor must leave the system-only filter in place.
            if (packageName == null) visibleApps.markIncompatible()
            return AppVisibilityTarget(appId, isSystem, packageName, visibleApps)
        }

        /**
         * A getter of the declared target type: an interface on Android 13 and
         * later, a class whose getters may be inherited before.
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
