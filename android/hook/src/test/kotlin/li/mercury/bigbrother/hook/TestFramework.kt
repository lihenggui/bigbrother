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

import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.ParcelFileDescriptor
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method

/** The parts of an Xposed framework the hook uses, and the order in which API 102 replaces a module. */
internal class TestFramework : XposedInterface {
    inner class Hook(private val origin: Executable, val hooker: XposedInterface.Hooker) : XposedInterface.HookHandle {
        override fun getExecutable() = origin
        override fun unhook() {
            beforeUnhook()
            hooks -= this
        }

        override fun getId(): String? = null
        override fun replaceHook(hooker: XposedInterface.Hooker): XposedInterface.HookHandle = error("not used")
    }

    class Reloaded(
        private val state: Any?,
        private val left: List<XposedInterface.HookHandle>,
        private val systemServer: Boolean,
    ) : HotReloadedParam {
        override fun isSystemServer() = systemServer
        override fun getProcessName() = "test"
        override fun getExtras(): Bundle? = null
        override fun getSavedInstanceState() = state
        override fun getOldHookHandles() = left
    }

    /** The hooks in place. */
    val hooks = mutableListOf<Hook>()

    var beforeUnhook: () -> Unit = {}

    fun attach(module: XposedModule) = module.attachFramework(this) {}

    /** Whether [old] agreed. Errors of either module reach the caller, as they reach the app through the framework. */
    fun reload(old: XposedModule, new: XposedModule, systemServer: Boolean): Boolean {
        var state: Any? = null
        val accepted = old.onHotReloading(object : HotReloadingParam {
            override fun getExtras(): Bundle? = null
            override fun setSavedInstanceState(outState: Any?) {
                state = outState
            }
        })
        if (!accepted) return false
        attach(new)
        val left = hooks.toList()
        new.onHotReloaded(Reloaded(state, left, systemServer))
        return true
    }

    override fun hook(origin: Executable) = object : XposedInterface.HookBuilder {
        override fun setPriority(priority: Int) = this
        override fun setExceptionMode(mode: XposedInterface.ExceptionMode) = this
        override fun setId(id: String?) = this
        override fun intercept(hooker: XposedInterface.Hooker) = Hook(origin, hooker).also { hooks += it }
    }

    override fun getModuleApplicationInfo() = ApplicationInfo().apply { packageName = "com.example.module" }
    override fun deoptimize(executable: Executable) = true
    override fun log(priority: Int, tag: String?, msg: String) = Unit
    override fun log(priority: Int, tag: String?, msg: String, tr: Throwable?) = Unit
    override fun getFrameworkName() = "test"
    override fun getFrameworkVersion() = "1"
    override fun getFrameworkVersionCode() = 1L
    override fun getFrameworkProperties() = 0L
    override fun hookClassInitializer(origin: Class<*>): XposedInterface.HookBuilder = error("not used")
    override fun getInvoker(method: Method): XposedInterface.Invoker<*, Method> = error("not used")
    override fun <T : Any?> getInvoker(constructor: Constructor<T>): XposedInterface.CtorInvoker<T> = error("not used")
    override fun getRemotePreferences(name: String): SharedPreferences = error("not used")
    override fun listRemoteFiles(): Array<String> = error("not used")
    override fun openRemoteFile(name: String): ParcelFileDescriptor = error("not used")
}
