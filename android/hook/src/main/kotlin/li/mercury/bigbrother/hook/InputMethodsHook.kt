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
import android.os.Binder
import android.os.Build
import android.os.Parcel
import android.os.Parcelable
import android.view.inputmethod.InputMethodInfo
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier

private const val IME_FAILED = "sandbox input method hook failed; passing answers through"

/** Copies and rebuilds `InputMethodInfoSafeList` without mutating the original list. */
internal interface InputMethodSafeListAdapter {
    fun filter(safeList: Any, keep: (InputMethodInfo) -> Boolean): Any
}

/** Reflective adapter for Android 15+ `InputMethodInfoSafeList`. */
@SuppressLint("PrivateApi")
internal class ReflectiveSafeListAdapter(
    private val type: Class<*>,
    private val creator: Parcelable.Creator<*>,
    private val extractFrom: Method,
    private val create: Method,
) : InputMethodSafeListAdapter {
    override fun filter(safeList: Any, keep: (InputMethodInfo) -> Boolean): Any {
        if (!type.isInstance(safeList) || safeList !is Parcelable) return safeList
        // Copy via Parcel first because extractFrom() clears the internal buffer.
        val copy = copyParcelable(safeList, creator)
        val extracted = extractFrom.invoke(null, copy) as? List<*> ?: return safeList
        val shown = extracted.filterIsInstance<InputMethodInfo>().filterTo(ArrayList(), keep)
        return if (shown.size == extracted.size) safeList else create.invoke(null, shown) ?: safeList
    }

    companion object {
        private const val SAFE_LIST_CLASS = "com.android.internal.inputmethod.InputMethodInfoSafeList"

        fun find(classLoader: ClassLoader): ReflectiveSafeListAdapter? {
            val type = try {
                Class.forName(SAFE_LIST_CLASS, false, classLoader)
            } catch (_: ClassNotFoundException) {
                return null
            }
            if (!Parcelable::class.java.isAssignableFrom(type)) return null
            val creator = type.getField("CREATOR").get(null) as? Parcelable.Creator<*> ?: return null
            val extractFrom = type.getMethod("extractFrom", type)
                .takeIf { Modifier.isStatic(it.modifiers) && it.returnType == List::class.java } ?: return null
            val create = type.getMethod("create", List::class.java)
                .takeIf { Modifier.isStatic(it.modifiers) && it.returnType == type } ?: return null
            return ReflectiveSafeListAdapter(type, creator, extractFrom, create)
        }

        private fun copyParcelable(value: Parcelable, creator: Parcelable.Creator<*>): Any {
            val parcel = Parcel.obtain()
            try {
                value.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                return checkNotNull(creator.createFromParcel(parcel))
            } finally {
                parcel.recycle()
            }
        }
    }
}

/** Resolved `InputMethodManagerService` entry points for the running Android release. */
@SuppressLint("PrivateApi")
internal class InputMethodTargets(
    val listMethods: List<Method>,
    val safeListMethods: List<Method>,
    val currentMethod: Method?,
    val safeList: InputMethodSafeListAdapter?,
) {
    companion object {
        private const val SERVICE_CLASS = "com.android.server.inputmethod.InputMethodManagerService"
        private const val SAFE_LIST_CLASS = "com.android.internal.inputmethod.InputMethodInfoSafeList"
        private val REQUIRED_LISTS = listOf("getInputMethodList", "getEnabledInputMethodList")
        private val OPTIONAL_LISTS = listOf("getInputMethodListLegacy", "getEnabledInputMethodListLegacy")

        fun find(classLoader: ClassLoader, api: Int = Build.VERSION.SDK_INT): InputMethodTargets? {
            val methods = Class.forName(SERVICE_CLASS, false, classLoader).declaredMethods
            val listMethods = mutableListOf<Method>()
            val safeListMethods = mutableListOf<Method>()
            for (name in REQUIRED_LISTS) {
                val matched = methods.filter { it.name == name && !Modifier.isStatic(it.modifiers) }
                val target = matched.singleOrNull { it.returnType == List::class.java || it.returnType.name == SAFE_LIST_CLASS } ?: return null
                if (target.returnType == List::class.java) listMethods += target else safeListMethods += target
            }
            for (name in OPTIONAL_LISTS) {
                val matched = methods.filter { it.name == name && !Modifier.isStatic(it.modifiers) }
                if (matched.isEmpty()) continue
                val target = matched.singleOrNull { it.returnType == List::class.java } ?: return null
                listMethods += target
            }
            val currentMatched = methods.filter { it.name == "getCurrentInputMethodInfoAsUser" && !Modifier.isStatic(it.modifiers) }
            val current = currentMatched.singleOrNull { it.returnType == InputMethodInfo::class.java }
            if (api >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && current == null) return null
            val safeList = if (safeListMethods.isNotEmpty()) ReflectiveSafeListAdapter.find(classLoader) ?: return null else null
            return InputMethodTargets(listMethods, safeListMethods, current, safeList)
        }
    }
}

/** Hides the current input method when its package is hidden from the caller. */
internal class CurrentInputMethodHooker(
    private val health: SandboxHook.Health,
    private val filter: AppFilter,
) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val current = chain.proceed()
        if (!health.active || current !is InputMethodInfo) return current
        return try {
            val uid = Binder.getCallingUid()
            if (filter.leavesOut(current.packageName, uid)) null else current
        } catch (_: Throwable) {
            health.degrade(IME_FAILED)
            current
        }
    }
}

/** Leaves hidden input methods out of an `InputMethodInfoSafeList`. */
internal class InputMethodSafeListHooker(
    private val health: SandboxHook.Health,
    private val filter: AppFilter,
    private val safeList: InputMethodSafeListAdapter,
) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val listed = chain.proceed()
        if (!health.active || listed == null) return listed
        return try {
            val uid = Binder.getCallingUid()
            if (!filter.concerns(uid)) return listed
            safeList.filter(listed) { !filter.leavesOut(it.packageName, uid) }
        } catch (_: Throwable) {
            health.degrade(IME_FAILED)
            listed
        }
    }
}
