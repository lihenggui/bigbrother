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
import android.app.AppOpsManager
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Process
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** The permission that gives the device's identifiers and phone number. */
internal const val READ_PRIVILEGED_PHONE_STATE = "android.permission.READ_PRIVILEGED_PHONE_STATE"

private const val READ_PHONE_NUMBERS = "android.permission.READ_PHONE_NUMBERS"

/**
 * Whether the check of [permission] for [uid] by [caller] is the phone's
 * before it gives an app with [READ_PRIVILEGED_PHONE_STATE] withheld its
 * number: `SubscriptionManager.getPhoneNumber` asks only whether the app
 * holds [READ_PHONE_NUMBERS], not its app op. The app's own checks and the
 * system's are answered as before.
 */
internal fun refusesNumberToPhone(snapshot: SandboxList.Snapshot, permission: String, uid: Int, caller: Int): Boolean = permission == READ_PHONE_NUMBERS && caller == Process.PHONE_UID && snapshot.withholds(uid, READ_PRIVILEGED_PHONE_STATE)

/**
 * Where telephony asks whether an app may read the device's identifiers
 * or its phone number: `LegacyPermissionManagerService`, from Android 12
 * to 16. Besides [READ_PRIVILEGED_PHONE_STATE], which the permission hook
 * answers, it lets through an app allowed the app op
 * `READ_DEVICE_IDENTIFIERS` or a device or profile owner to the
 * identifiers, and one granted `READ_SMS` or allowed the app op
 * `WRITE_SMS` to the phone number. Each check is mapped to the answer
 * that refuses it.
 */
@SuppressLint("PrivateApi")
internal object LegacyAccessChecks {
    private const val SERVICE_CLASS = "com.android.server.pm.permission.LegacyPermissionManagerService"

    // An app op not allowed: the phone number is read as empty rather than
    // refused with an exception, as for an app whose op the sandbox holds.
    private val ANSWERS = mapOf(
        "checkDeviceIdentifierAccess" to PackageManager.PERMISSION_DENIED,
        "checkPhoneNumberAccess" to AppOpsManager.MODE_IGNORED,
    )

    /** The answer that refuses the check [name], `null` for another method. */
    fun refusal(name: String): Int? = ANSWERS[name]

    /** The checks to hook with their answers, or `null` if this system lacks one of a known shape. */
    fun find(classLoader: ClassLoader): Map<Method, Int>? {
        val methods = Class.forName(SERVICE_CLASS, false, classLoader).declaredMethods.filter { it.name in ANSWERS && !Modifier.isStatic(it.modifiers) }
        if (methods.map { it.name }.toSet() != ANSWERS.keys) return null
        if (!methods.all { isLegacyAccessCheck(HookSignature(it.returnType.typeName, it.parameterTypes.map { type -> type.typeName })) }) return null
        return methods.associateWith { ANSWERS.getValue(it.name) }
    }
}

/**
 * Refuses an app with [READ_PRIVILEGED_PHONE_STATE] withheld what the
 * check would let it read by other means. The uid is the app's: telephony
 * passes it. An app that asks of another is left to the service, which
 * refuses it with an exception whatever the other's items.
 */
internal class LegacyAccessHooker(
    health: SandboxHook.Health,
    private val list: SandboxList,
    private val refusal: Int,
) : SandboxHook.FailSafeHooker(health, "legacy access") {
    override fun replacement(chain: XposedInterface.Chain): Any? {
        val uid = chain.getArg(4) as Int
        if (!list.snapshot.withholds(uid, READ_PRIVILEGED_PHONE_STATE)) return null
        val caller = Binder.getCallingUid()
        if (caller % PER_USER_RANGE >= Process.FIRST_APPLICATION_UID && (caller != uid || Binder.getCallingPid() != chain.getArg(3) as Int)) return null
        return refusal
    }
}
