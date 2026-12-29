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
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Binder
import io.github.libxposed.api.XposedInterface
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** `UsbManager.ACTION_USB_STATE`: sticky, and any app may read it. */
private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"

/** This extra is true while USB debugging is on, with or without a cable. */
private const val ADB = "adb"
private const val MTP = "mtp"

/** What else the port can be used for. Each has an extra of its own. */
private val OTHER_FUNCTIONS = listOf(MTP, "ptp", "rndis", "midi", "accessory", "audio_source", "ncm", "uvc")

private const val FAILED = "sandbox USB state hook failed; passing broadcasts through"

/** Whether [intent] is the state of the USB port and shows that debugging is on. */
internal fun tellsOfDebugging(intent: Intent): Boolean = intent.action == ACTION_USB_STATE && intent.getBooleanExtra(ADB, false)

/**
 * The state of the USB port as [intent] would show it with debugging off. A
 * port left without a function is reported with MTP, as the system does. The
 * intent is the system's own and is not changed.
 */
internal fun usbStateWithoutDebugging(intent: Intent): Intent = Intent(intent).apply {
    removeExtra(ADB)
    if (OTHER_FUNCTIONS.none { getBooleanExtra(it, false) }) putExtra(MTP, true)
}

/**
 * Where system_server gives an app the state of the USB port: the answer to
 * the registration of a receiver, and each delivery to one.
 *
 * From Android 14 every delivery gets the intent from the broadcast's record.
 * Older versions, and the old queue Android 14 still has, pass it to
 * `performReceiveLocked` for a registered receiver, and to a call into the
 * app's process for a receiver of the manifest.
 */
@SuppressLint("PrivateApi")
internal class UsbStateTargets private constructor(
    private val registration: Method,
    private val record: RecordMethods?,
    private val legacy: LegacyMethods?,
) {
    private class RecordMethods(val receiverIntent: Method, val receiverUid: Method, val callers: List<Method>)

    private class LegacyMethods(val deliveries: Map<Method, DeliveryArguments>, val processUid: Field, val manifest: Method)

    /** Callers the hooked method may be compiled into, which would bypass the hook. */
    val callers: List<Method> get() = record?.callers.orEmpty()

    fun hookers(health: SandboxHook.Health, list: SandboxList): Map<Method, XposedInterface.Hooker> = buildMap {
        put(registration, UsbStateAnswerHooker(health, list) { Binder.getCallingUid() })
        record?.let { record ->
            put(
                record.receiverIntent,
                UsbStateAnswerHooker(health, list) { chain -> record.receiverUid.invoke(null, chain.getArg(0)) as Int },
            )
        }
        legacy?.let { legacy ->
            for ((method, at) in legacy.deliveries) {
                put(method, UsbStateDeliveryHooker(health, list, at.intent) { chain -> chain.getArg(at.process)?.let(legacy.processUid::getInt) })
            }
            put(legacy.manifest, UsbStateDeliveryHooker(health, list, 0) { chain -> (chain.getArg(1) as ActivityInfo?)?.applicationInfo?.uid })
        }
    }

    companion object {
        private const val PACKAGE = "com.android.server.am"

        /** The callers of `getReceiverIntent` from Android 14 to 17. */
        private val RECORD_CALLERS = setOf("shouldSkipReceiver", "dispatchReceivers", "scheduleReceiverColdLocked", "scheduleReceiverWarmLocked")

        /** What to hook, or null if a method is missing or has an unknown signature. */
        fun find(classLoader: ClassLoader): UsbStateTargets? {
            fun load(name: String): Class<*>? = try {
                Class.forName(name, false, classLoader)
            } catch (_: ClassNotFoundException) {
                null
            }
            val registration = load("$PACKAGE.ActivityManagerService")
                ?.only("registerReceiverWithFeature", ::isReceiverRegistration) ?: return null
            val queues = listOf("BroadcastQueue", "BroadcastQueueImpl", "BroadcastQueueModernImpl").mapNotNull { load("$PACKAGE.$it") }
            val receiverIntent = load("$PACKAGE.BroadcastRecord")?.declared("getReceiverIntent").orEmpty()
            val record = if (receiverIntent.isEmpty()) null else recordMethods(receiverIntent, queues) ?: return null
            val deliveries = queues.flatMap { it.declared("performReceiveLocked") }
            val legacy = if (deliveries.isEmpty()) null else legacyMethods(deliveries, load("$PACKAGE.ProcessRecord")) ?: return null
            if (record == null && legacy == null) return null
            return UsbStateTargets(registration, record, legacy)
        }

        private fun recordMethods(receiverIntent: List<Method>, queues: List<Class<*>>): RecordMethods? {
            val method = receiverIntent.singleOrNull { isReceiverIntent(it.signature()) } ?: return null
            val uid = method.declaringClass.declaredMethods
                .singleOrNull { it.name == "getReceiverUid" && Modifier.isStatic(it.modifiers) && it.signature().matches("int", "java.lang.Object") }
                ?: return null
            uid.isAccessible = true
            val callers = queues.flatMap { queue -> queue.declaredMethods.filter { it.name in RECORD_CALLERS && !Modifier.isAbstract(it.modifiers) } }
            return if (callers.isEmpty()) null else RecordMethods(method, uid, callers)
        }

        private fun legacyMethods(deliveries: List<Method>, process: Class<*>?): LegacyMethods? {
            val located = deliveries.associateWith { locateBroadcastDelivery(it.signature()) ?: return null }
            val uid = process?.getDeclaredField("uid")?.takeIf { it.type == Int::class.javaPrimitiveType } ?: return null
            uid.isAccessible = true
            val proxy = Class.forName("android.app.IApplicationThread\$Stub\$Proxy")
            val manifest = HiddenApiBypass.getDeclaredMethods(proxy).filterIsInstance<Method>()
                .singleOrNull { it.name == "scheduleReceiver" && isManifestDelivery(it.signature()) } ?: return null
            return LegacyMethods(located, uid, manifest)
        }

        private fun Class<*>.declared(name: String): List<Method> = declaredMethods.filter { it.name == name && !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers) }

        private fun Class<*>.only(name: String, known: (HookSignature) -> Boolean): Method? = declared(name).singleOrNull()?.takeIf { known(it.signature()) }
    }
}

/**
 * Clears the USB state cached in every process, as the system does when it
 * changes. Processes cache it since Android 16.
 */
@SuppressLint("PrivateApi")
internal fun forgetUsbStateAnswers() {
    val cache = try {
        Class.forName("android.app.BroadcastStickyCache")
    } catch (_: ClassNotFoundException) {
        return
    }
    HiddenApiBypass.invoke(cache, null, "invalidateCache", ACTION_USB_STATE)
}

/**
 * Removes debugging from the intent the method returns, if the receiver is an
 * app that must not see it. Named class, not a lambda: see
 * `ProviderHook.RecordingHooker`.
 */
internal class UsbStateAnswerHooker(
    private val health: SandboxHook.Health,
    private val list: SandboxList,
    private val receiverUid: (XposedInterface.Chain) -> Int,
) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val answer = chain.proceed()
        if (!health.active || answer !is Intent) return answer
        return try {
            if (tellsOfDebugging(answer) && list.hidesDebuggingFrom(receiverUid(chain))) usbStateWithoutDebugging(answer) else answer
        } catch (_: Throwable) {
            health.degrade(FAILED)
            answer
        }
    }
}

/**
 * Removes debugging from the intent passed to the method at [intentAt], if the
 * receiver is an app that must not see it. Named class, not a lambda: see
 * `ProviderHook.RecordingHooker`.
 */
internal class UsbStateDeliveryHooker(
    private val health: SandboxHook.Health,
    private val list: SandboxList,
    private val intentAt: Int,
    private val receiverUid: (XposedInterface.Chain) -> Int?,
) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        if (!health.active) return chain.proceed()
        val arguments = try {
            rewritten(chain)
        } catch (_: Throwable) {
            health.degrade(FAILED)
            null
        }
        return if (arguments == null) chain.proceed() else chain.proceed(arguments)
    }

    private fun rewritten(chain: XposedInterface.Chain): Array<Any?>? {
        val state = (chain.getArg(intentAt) as Intent?)?.takeIf(::tellsOfDebugging) ?: return null
        val uid = receiverUid(chain) ?: return null
        if (!list.hidesDebuggingFrom(uid)) return null
        return chain.args.toTypedArray().also { it[intentAt] = usbStateWithoutDebugging(state) }
    }
}
