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

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkInfo
import android.os.Binder
import android.os.Build
import android.os.Parcel
import android.os.Parcelable
import android.view.inputmethod.InputMethodInfo
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

private const val FAILED = "sandbox app names hook failed; passing answers through"

/** What a VPN's `NetworkInfo` has as its extra information: this and the app's package name. */
private const val VPN = "VPN:"

/** A system call that lists apps to whoever asks, and how to tell the package of one listed. */
@SuppressLint("PrivateApi")
internal class AppListing(val method: Method, val packageOf: (Any) -> String) {
    companion object {
        private const val ACCESSIBILITY_CLASS = "com.android.server.accessibility.AccessibilityManagerService"
        private const val DEVICE_POLICY_CLASS = "com.android.server.devicepolicy.DevicePolicyManagerService"
        private const val INPUT_METHODS_CLASS = "com.android.server.inputmethod.InputMethodManagerService"

        /** The calls to hook, or null if one has an unknown signature. */
        fun find(classLoader: ClassLoader, api: Int = Build.VERSION.SDK_INT): List<AppListing>? {
            val services = accessibilityServices(classLoader) ?: return null
            val admins = Class.forName(DEVICE_POLICY_CLASS, false, classLoader).declaredMethods
                .filter { it.name == "getActiveAdmins" }
                .singleOrNull { it.signature().matches("java.util.List", "int") } ?: return null
            // Later releases ask the package manager themselves.
            val inputMethods = if (api >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) emptyList() else inputMethods(classLoader) ?: return null
            return listOf(
                services,
                AppListing(admins) { (it as ComponentName).packageName },
            ) + inputMethods
        }

        /** The accessibility services that are on. */
        fun accessibilityServices(classLoader: ClassLoader): AppListing? {
            val method = Class.forName(ACCESSIBILITY_CLASS, false, classLoader).declaredMethods
                .filter { it.name == "getEnabledAccessibilityServiceList" }
                .singleOrNull { it.signature().matches("java.util.List", "int", "int") } ?: return null
            return AppListing(method) { (it as AccessibilityServiceInfo).id.substringBefore('/') }
        }

        private fun inputMethods(classLoader: ClassLoader): List<AppListing>? {
            val methods = Class.forName(INPUT_METHODS_CLASS, false, classLoader).declaredMethods
            val all = methods.singleOrNull { it.name == "getInputMethodList" && it.returnType == List::class.java } ?: return null
            val enabled = methods.singleOrNull { it.name == "getEnabledInputMethodList" && it.returnType == List::class.java } ?: return null
            return listOf(all, enabled).map { method -> AppListing(method) { (it as InputMethodInfo).packageName } }
        }
    }
}

/**
 * Leaves the apps [filter] tells out of the list the method returns.
 * Named class, not a lambda: see `ProviderHook.RecordingHooker`.
 */
internal class AppListingHooker(
    private val health: SandboxHook.Health,
    private val filter: AppFilter,
    private val packageOf: (Any) -> String,
) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val listed = chain.proceed()
        if (!health.active || listed !is List<*>) return listed
        return try {
            val uid = Binder.getCallingUid()
            if (!filter.concerns(uid)) return listed
            val shown = listed.filterNotTo(ArrayList()) { it != null && filter.leavesOut(packageOf(it), uid) }
            if (shown.size == listed.size) listed else shown
        } catch (_: Throwable) {
            health.degrade(FAILED)
            listed
        }
    }
}

/** A copy of this without the name of the VPN's app, or null if that app is not hidden from [uid]. */
private fun NetworkInfo.withoutHiddenVpn(uid: Int, hidden: AppFilter): NetworkInfo? {
    if (!namesHiddenVpn(extraInfo, uid, hidden)) return null
    return copied().also { it.setDetailedState(detailedState, reason, null) }
}

private fun NetworkInfo.copied(): NetworkInfo {
    val parcel = Parcel.obtain()
    try {
        writeToParcel(parcel, 0)
        parcel.setDataPosition(0)
        return NetworkInfo.CREATOR.createFromParcel(parcel)
    } finally {
        parcel.recycle()
    }
}

private fun namesHiddenVpn(extraInfo: String?, uid: Int, hidden: AppFilter): Boolean = extraInfo != null && extraInfo.startsWith(VPN) && hidden.leavesOut(extraInfo.removePrefix(VPN), uid)

/**
 * Leaves the name of a hidden VPN app out of a `NetworkInfo` as it is written
 * for the caller. The service that returns it is in a module of its own, which
 * is loaded after the hook. Named class, not a lambda: see
 * `ProviderHook.RecordingHooker`.
 */
internal class NetworkInfoHooker(private val health: SandboxHook.Health, private val hidden: AppFilter) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val flags = chain.getArg(1) as Int
        if (!health.active || flags and Parcelable.PARCELABLE_WRITE_RETURN_VALUE == 0) return chain.proceed()
        val shown = try {
            (chain.thisObject as NetworkInfo).withoutHiddenVpn(Binder.getCallingUid(), hidden)
        } catch (_: Throwable) {
            health.degrade(FAILED)
            null
        }
        if (shown == null) return chain.proceed()
        shown.writeToParcel(chain.getArg(0) as Parcel, flags)
        return null
    }

    companion object {
        fun target(): Method = NetworkInfo::class.java.getMethod("writeToParcel", Parcel::class.java, Int::class.javaPrimitiveType)
    }
}

/** Leaves the name of a hidden VPN app out of the broadcasts about connections. */
@Suppress("DEPRECATION")
internal class ConnectionRule(private val hidden: AppFilter) : BroadcastRule {
    override val name = "app names"

    override fun concerns(intent: Intent): Boolean = intent.action in ACTIONS && intent.getStringExtra(ConnectivityManager.EXTRA_EXTRA_INFO)?.startsWith(VPN) == true

    override fun shown(intent: Intent, uid: Int): Intent? {
        if (!namesHiddenVpn(intent.getStringExtra(ConnectivityManager.EXTRA_EXTRA_INFO), uid, hidden)) return null
        return Intent(intent).apply {
            removeExtra(ConnectivityManager.EXTRA_EXTRA_INFO)
            val network = getParcelableExtra<NetworkInfo>(ConnectivityManager.EXTRA_NETWORK_INFO)?.withoutHiddenVpn(uid, hidden)
            if (network != null) putExtra(ConnectivityManager.EXTRA_NETWORK_INFO, network)
        }
    }

    companion object {
        /** The second is `ConnectivityManager.INET_CONDITION_ACTION`. Both are sticky. */
        val ACTIONS = setOf(ConnectivityManager.CONNECTIVITY_ACTION, "android.net.conn.INET_CONDITION_ACTION")
    }
}
