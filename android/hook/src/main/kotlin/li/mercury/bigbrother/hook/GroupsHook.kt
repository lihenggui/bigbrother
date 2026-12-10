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

import android.annotation.SuppressLint
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Where the activity manager works out the groups a starting process runs
 * with: `ProcessList.computeGidsForProcess`, from those the app's
 * permissions give (`READ_LOGS` gives `log`, with which logd hands out
 * every app's log), with the same shape from Android 12 to 16.
 */
@SuppressLint("PrivateApi")
internal object GroupsComputation {
    private const val PROCESS_LIST_CLASS = "com.android.server.am.ProcessList"

    /** The methods to hook, or `null` if this system has none of a known shape. */
    fun find(classLoader: ClassLoader): List<Method>? = Class.forName(PROCESS_LIST_CLASS, false, classLoader).declaredMethods
        .filter { it.name == "computeGidsForProcess" && !Modifier.isStatic(it.modifiers) }
        .takeIf { methods ->
            methods.isNotEmpty() && methods.all { isGroupsComputation(HookSignature(it.returnType.typeName, it.parameterTypes.map { type -> type.typeName })) }
        }
}

/**
 * The groups each permission gives, as the system's configuration maps
 * them (`SystemConfig`). A group given per user is offset into the user's
 * range, as the system does.
 */
internal class PermissionGroups(private val entries: Map<String, Entry>) {
    class Entry(val groups: IntArray, val perUser: Boolean)

    /**
     * The groups of [user] that only [withheld] give: one another
     * permission gives too stays, as the app may hold that one.
     */
    fun onlyFrom(withheld: Set<String>, user: Int): Set<Int> {
        val theirs = withheld.flatMapTo(HashSet()) { name -> entries[name]?.of(user).orEmpty() }
        if (theirs.isEmpty()) return theirs
        for ((name, entry) in entries) {
            if (name !in withheld) theirs.removeAll(entry.of(user).toSet())
        }
        return theirs
    }

    private fun Entry.of(user: Int): List<Int> = groups.map { if (perUser) user * PER_USER_RANGE + it % PER_USER_RANGE else it }

    companion object {
        private const val SYSTEM_CONFIG_CLASS = "com.android.server.SystemConfig"

        /** Read from `SystemConfig`, once the system has read its configuration. */
        @SuppressLint("PrivateApi")
        fun load(classLoader: ClassLoader): PermissionGroups {
            val config = Class.forName(SYSTEM_CONFIG_CLASS, false, classLoader).getMethod("getInstance").invoke(null)
            val permissions = config.javaClass.getMethod("getPermissions").invoke(config) as Map<*, *>
            return PermissionGroups(
                permissions.entries.mapNotNull { (name, entry) ->
                    entry ?: return@mapNotNull null
                    val groups = entry.javaClass.getField("gids").get(entry) as IntArray? ?: return@mapNotNull null
                    (name as String) to Entry(groups, entry.javaClass.getField("perUser").getBoolean(entry))
                }.toMap(),
            )
        }
    }
}

/**
 * Leaves out of the groups of a starting process those that only the
 * permissions withheld from its uid give. The process is the app's while it
 * runs: one that started before keeps its groups until it ends.
 */
internal class GroupsHooker(
    private val health: SandboxHook.Health,
    private val list: SandboxList,
    groups: () -> PermissionGroups,
) : XposedInterface.Hooker {
    private val groups by lazy(groups)

    override fun intercept(chain: XposedInterface.Chain): Any? {
        val result = chain.proceed()
        if (!health.active) return result
        return try {
            without(chain.getArg(1) as Int, result as IntArray)
        } catch (_: Throwable) {
            health.degrade("sandbox groups hook failed; passing calls through")
            result
        }
    }

    private fun without(uid: Int, given: IntArray): IntArray {
        val withheld = list.snapshot.withheldFrom(uid)
        if (withheld.isEmpty()) return given
        val left = groups.onlyFrom(withheld, uid / PER_USER_RANGE)
        if (left.isEmpty() || given.none { it in left }) return given
        return given.filterNot { it in left }.toIntArray()
    }
}
