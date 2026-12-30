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

/** How a system broadcast looks to an app that must not see all of it. */
internal interface BroadcastRule {
    /** Names the rule in the log. */
    val name: String

    /** Whether [intent] shows what some app must not see. Asked of every broadcast. */
    fun concerns(intent: Intent): Boolean

    /**
     * A copy of [intent] for [uid], or null to give it the intent itself,
     * which is the system's own and is not changed.
     */
    fun shown(intent: Intent, uid: Int): Intent?
}

/**
 * Where system_server gives an app a broadcast: the answer to the
 * registration of a receiver, which is the last sticky one, and each delivery
 * to one.
 *
 * From Android 14 every delivery gets the intent from the broadcast's record.
 * Older versions, and the old queue Android 14 still has, pass it to
 * `performReceiveLocked` for a registered receiver, and to a call into the
 * app's process for a receiver of the manifest.
 */
@SuppressLint("PrivateApi")
internal class BroadcastTargets private constructor(
    private val registration: Method,
    private val record: RecordMethods?,
    private val legacy: LegacyMethods?,
) {
    private class RecordMethods(val receiverIntent: Method, val receiverUid: Method, val callers: List<Method>)

    private class LegacyMethods(val deliveries: Map<Method, DeliveryArguments>, val processUid: Field, val manifest: Method)

    /** Callers the hooked method may be compiled into, which would bypass the hook. */
    val callers: List<Method> get() = record?.callers.orEmpty()

    fun hookers(health: SandboxHook.Health, rule: BroadcastRule): Map<Method, XposedInterface.Hooker> = buildMap {
        put(registration, BroadcastAnswerHooker(health, rule) { Binder.getCallingUid() })
        record?.let { record ->
            put(
                record.receiverIntent,
                BroadcastAnswerHooker(health, rule) { chain -> record.receiverUid.invoke(null, chain.getArg(0)) as Int },
            )
        }
        legacy?.let { legacy ->
            for ((method, at) in legacy.deliveries) {
                put(method, BroadcastDeliveryHooker(health, rule, at.intent) { chain -> chain.getArg(at.process)?.let(legacy.processUid::getInt) })
            }
            put(legacy.manifest, BroadcastDeliveryHooker(health, rule, 0) { chain -> (chain.getArg(1) as ActivityInfo?)?.applicationInfo?.uid })
        }
    }

    companion object {
        private const val PACKAGE = "com.android.server.am"

        /** The callers of `getReceiverIntent` from Android 14 to 17. */
        private val RECORD_CALLERS = setOf("shouldSkipReceiver", "dispatchReceivers", "scheduleReceiverColdLocked", "scheduleReceiverWarmLocked")

        /** What to hook, or null if a method is missing or has an unknown signature. */
        fun find(classLoader: ClassLoader): BroadcastTargets? {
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
            return BroadcastTargets(registration, record, legacy)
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
 * Clears the sticky broadcast of [action] cached in every process, as the
 * system does when it changes. Processes cache it since Android 16.
 */
@SuppressLint("PrivateApi")
internal fun forgetBroadcast(action: String) {
    val cache = try {
        Class.forName("android.app.BroadcastStickyCache")
    } catch (_: ClassNotFoundException) {
        return
    }
    HiddenApiBypass.invoke(cache, null, "invalidateCache", action)
}

/**
 * Gives a receiver the intent the method returns as [rule] shows it. Named
 * class, not a lambda: see `ProviderHook.RecordingHooker`.
 */
internal class BroadcastAnswerHooker(
    private val health: SandboxHook.Health,
    private val rule: BroadcastRule,
    private val receiverUid: (XposedInterface.Chain) -> Int,
) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val answer = chain.proceed()
        if (!health.active || answer !is Intent) return answer
        return try {
            if (rule.concerns(answer)) rule.shown(answer, receiverUid(chain)) ?: answer else answer
        } catch (_: Throwable) {
            health.degrade(rule.failure)
            answer
        }
    }
}

/**
 * Gives a receiver the intent passed to the method at [intentAt] as [rule]
 * shows it. Named class, not a lambda: see `ProviderHook.RecordingHooker`.
 */
internal class BroadcastDeliveryHooker(
    private val health: SandboxHook.Health,
    private val rule: BroadcastRule,
    private val intentAt: Int,
    private val receiverUid: (XposedInterface.Chain) -> Int?,
) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        if (!health.active) return chain.proceed()
        val arguments = try {
            rewritten(chain)
        } catch (_: Throwable) {
            health.degrade(rule.failure)
            null
        }
        return if (arguments == null) chain.proceed() else chain.proceed(arguments)
    }

    private fun rewritten(chain: XposedInterface.Chain): Array<Any?>? {
        val intent = (chain.getArg(intentAt) as Intent?)?.takeIf(rule::concerns) ?: return null
        val uid = receiverUid(chain) ?: return null
        val shown = rule.shown(intent, uid) ?: return null
        return chain.args.toTypedArray().also { it[intentAt] = shown }
    }
}

private val BroadcastRule.failure: String get() = "sandbox $name hook failed; passing broadcasts through"
