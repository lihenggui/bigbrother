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
 * Where the system asks whether an app may capture the screen without the
 * user being asked: `IMediaProjectionManager.hasProjectionPermission`,
 * which SystemUI calls before it shows the question, and which answers
 * yes for an app holding `CAPTURE_VIDEO_OUTPUT` or allowed the app op
 * [PROJECT_MEDIA_OP], as after a grant meant to be kept.
 */
@SuppressLint("PrivateApi")
internal object ProjectionChecks {
    private const val SERVICE_CLASS = "com.android.server.media.projection.MediaProjectionManagerService"
    private const val STUB_CLASS = "android.media.projection.IMediaProjectionManager\$Stub"

    /** The checks to hook, or `null` if this system has none of a known shape. */
    fun find(classLoader: ClassLoader): List<Method>? {
        val stub = Class.forName(STUB_CLASS, false, classLoader)
        // The binder side of the service: `BinderService` from Android 10 to
        // 17. Loaded by name: an optimized services.jar keeps no list of a
        // class's nested classes.
        val binder = runCatching { Class.forName("$SERVICE_CLASS\$BinderService", false, classLoader) }.getOrNull()
            ?: Class.forName(SERVICE_CLASS, false, classLoader).declaredClasses.firstOrNull { stub.isAssignableFrom(it) && !Modifier.isAbstract(it.modifiers) }
            ?: return null
        if (!stub.isAssignableFrom(binder)) return null
        return binder.declaredMethods.filter { it.name == "hasProjectionPermission" && !Modifier.isStatic(it.modifiers) }.takeIf { methods ->
            methods.isNotEmpty() && methods.all { isProjectionPermissionCheck(HookSignature(it.returnType.typeName, it.parameterTypes.map { type -> type.typeName })) }
        }
    }
}

/**
 * Answers that an app with the screen content kept from it may not
 * capture the screen without the user being asked. The uid is the app's,
 * which SystemUI passes: the caller is SystemUI itself.
 */
internal class ProjectionPermissionHooker(
    health: SandboxHook.Health,
    private val list: SandboxList,
) : SandboxHook.FailSafeHooker(health, "media projection") {
    override fun replacement(chain: XposedInterface.Chain): Any? {
        val uid = chain.getArg(0) as Int
        return if (list.snapshot.withholds(uid, PROJECT_MEDIA_OP)) false else null
    }
}
