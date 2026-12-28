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
import android.app.SyncNotedAppOp
import android.os.Binder
import android.os.Parcel
import android.os.Parcelable
import io.github.libxposed.api.XposedInterface
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Method

/** How a check of `IAppOpsService` names whom it is about, and whether it notes the op. */
internal data class OpCheck(val bySource: Boolean, val notes: Boolean)

/** The checks of app ops as apps call them, and the parcels they come and go in. */
@SuppressLint("PrivateApi", "BlockedPrivateApi")
internal class OpChecks private constructor(val transact: Method, private val checks: Map<Int, OpCheck>) {
    private val int = Int::class.javaPrimitiveType
    private val opToSwitch = AppOpsManager::class.java.getMethod("opToSwitch", int)
    private val opToPublicName = AppOpsManager::class.java.getMethod("opToPublicName", int)
    private val opToPermission = AppOpsManager::class.java.getMethod("opToPermission", int)

    // `AttributionSource` is written as its state, and checks its caller as it is read.
    private val sourceState = Class.forName("android.content.AttributionSourceState")
    private val stateCreator = sourceState.getField("CREATOR").get(null) as Parcelable.Creator<*>
    private val stateUid = sourceState.getField("uid")
    private val stateNext = sourceState.getField("next")
    private val notedMode = SyncNotedAppOp::class.java.getDeclaredField("mOpMode").apply { isAccessible = true }

    fun find(transaction: Int): OpCheck? = checks[transaction]

    /** The op [uid] asked about, or `null` if it asked about another app. */
    fun opAskedOfItself(check: OpCheck, data: Parcel, uid: Int): Int? {
        data.setDataPosition(0)
        data.enforceInterface(SERVICE)
        val op = data.readInt()
        val subject = if (check.bySource) {
            val source = data.readTypedObject(stateCreator) ?: return null
            if (stateUid.getInt(source) != uid) return null
            (stateNext.get(source) as Array<*>?)?.firstOrNull()?.let(stateUid::getInt)
        } else {
            data.readInt()
        }
        return op.takeIf { subject == uid }
    }

    /** The op whose mode decides over [op], by its public name. */
    fun switchName(op: Int): String = opToPublicName.invoke(null, opToSwitch.invoke(null, op)) as String

    /** The permission [op]'s mode follows, if any. */
    fun permissionOf(op: Int): String? = opToPermission.invoke(null, opToSwitch.invoke(null, op)) as String?

    /** Turns an answer of ignored into allowed, once [permitted] says so. */
    fun allow(check: OpCheck, reply: Parcel, permitted: () -> Boolean) {
        reply.setDataPosition(0)
        if (reply.readInt() != 0) return
        val start = reply.dataPosition()
        if (check.notes) {
            val noted = reply.readTypedObject(SyncNotedAppOp.CREATOR) ?: return
            if (notedMode.getInt(noted) != AppOpsManager.MODE_IGNORED || !permitted()) return
            notedMode.setInt(noted, AppOpsManager.MODE_ALLOWED)
            reply.setDataPosition(start)
            reply.writeTypedObject(noted, 0)
        } else {
            if (reply.readInt() != AppOpsManager.MODE_IGNORED || !permitted()) return
            reply.setDataPosition(start)
            reply.writeInt(AppOpsManager.MODE_ALLOWED)
        }
    }

    companion object {
        private const val SERVICE = "com.android.internal.app.IAppOpsService"
        private val ALWAYS_THERE = setOf("checkOperation", "checkOperationRaw", "noteOperation", "noteProxyOperation")

        /** Android 15 and later. */
        private val PER_DEVICE = setOf("checkOperationForDevice", "checkOperationRawForDevice", "noteOperationForDevice", "noteProxyOperationWithState")

        /** `null` if this system's checks are not of a known shape. */
        fun find(classLoader: ClassLoader): OpChecks? {
            val stub = Class.forName("$SERVICE\$Stub", false, classLoader)
            val methods = Class.forName(SERVICE, false, classLoader).declaredMethods.filter { it.name in ALWAYS_THERE || it.name in PER_DEVICE }
            if (!methods.map { it.name }.containsAll(ALWAYS_THERE)) return null
            val checks = methods.associate { method ->
                val check = locateOpCheck(HookSignature(method.returnType.typeName, method.parameterTypes.map { it.typeName })) ?: return null
                stub.getDeclaredField("TRANSACTION_${method.name}").apply { isAccessible = true }.getInt(null) to check
            }
            val int = Int::class.javaPrimitiveType
            return OpChecks(stub.getDeclaredMethod("onTransact", int, Parcel::class.java, Parcel::class.java, int), checks)
        }

        /** From Android 16 every process keeps the modes it was told. */
        fun forgetAnswers() {
            val invalidate = "invalidateAppOpModeCache"
            if (AppOpsManager::class.java.declaredMethods.any { it.name == invalidate }) HiddenApiBypass.invoke(AppOpsManager::class.java, null, invalidate)
        }
    }
}

/**
 * Tells an app that asks about its own held app op what its permission
 * says. Hooked where the app's call arrives: the services that hand out
 * the data, in system_server or not, still get the mode held.
 */
internal class SelfOpHooker(
    private val health: SandboxHook.Health,
    private val list: SandboxList,
    private val checks: OpChecks,
    private val holdsPermission: (Int, String) -> Boolean,
) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val handled = chain.proceed()
        if (handled != true || !health.active) return handled
        val uid = Binder.getCallingUid()
        val held = list.snapshot.selfOpsOf(uid)
        if (held.isEmpty()) return handled
        try {
            val check = checks.find(chain.getArg(0) as Int) ?: return handled
            val reply = chain.getArg(2) as Parcel? ?: return handled
            val op = checks.opAskedOfItself(check, chain.getArg(1) as Parcel, uid) ?: return handled
            checks.allow(check, reply) {
                checks.switchName(op) in held && checks.permissionOf(op)?.let { holdsPermission(uid, it) } == true
            }
        } catch (_: Throwable) {
            health.degrade("sandbox self-check hook failed; passing calls through")
        }
        return handled
    }
}
