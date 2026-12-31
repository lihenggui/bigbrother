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
import java.lang.reflect.Modifier

/** Only use argument positions whose meaning is known for the whole declaration. */
internal data class HookSignature(val returns: String, val parameters: List<String>) {
    fun matches(returns: String, vararg parameters: String): Boolean = this.returns == returns && this.parameters == parameters.asList()
}

internal fun Method.signature() = HookSignature(returnType.typeName, parameterTypes.map { it.typeName })

internal data class FilterArguments(val callingUid: Int, val target: Int, val userId: Int)

internal fun locateFilterArguments(signature: HookSignature): FilterArguments? = when {
    signature.matches("boolean", "int", "com.android.server.pm.SettingBase", "com.android.server.pm.PackageSetting", "int") ||
        signature.matches("boolean", "int", "com.android.server.pm.PackageSetting", "com.android.server.pm.PackageSetting", "int") -> FilterArguments(0, 2, 3)

    signature.matches("boolean", "com.android.server.pm.snapshot.PackageDataSnapshot", "int", "java.lang.Object", "com.android.server.pm.pkg.PackageStateInternal", "int") -> FilterArguments(1, 3, 4)

    else -> null
}

internal fun isSettingsCall(signature: HookSignature): Boolean = signature.matches("android.os.Bundle", "android.content.AttributionSource", "java.lang.String", "java.lang.String", "java.lang.String", "android.os.Bundle")

internal fun isSettingsQuery(signature: HookSignature): Boolean = signature.matches("android.database.Cursor", "android.content.AttributionSource", "android.net.Uri", "java.lang.String[]", "android.os.Bundle", "android.os.ICancellationSignal")

internal data class PermissionArguments(val permission: Int, val subject: Int, val user: Int = -1)

internal fun locatePackagePermission(signature: HookSignature): PermissionArguments? = when {
    signature.matches("int", "java.lang.String", "java.lang.String", "int") -> PermissionArguments(1, 0, 2)

    signature.matches("int", "java.lang.String", "java.lang.String", "int", "int") ||
        signature.matches("int", "java.lang.String", "java.lang.String", "java.lang.String", "int") -> PermissionArguments(1, 0, 3)

    else -> null
}

internal fun locateUidPermission(signature: HookSignature): PermissionArguments? = when {
    signature.matches("int", "java.lang.String", "int") -> PermissionArguments(0, 1)

    signature.matches("int", "int", "java.lang.String") ||
        signature.matches("int", "int", "java.lang.String", "int") -> PermissionArguments(1, 0)

    else -> null
}

/** `hasProjectionPermission(int uid, String packageName)`. */
internal fun isProjectionPermissionCheck(signature: HookSignature): Boolean = signature.matches("boolean", "int", "java.lang.String")

/** `LegacyPermissionManagerService.check…Access(packageName, message, callingFeatureId, pid, uid)`. */
internal fun isLegacyAccessCheck(signature: HookSignature): Boolean = signature.matches("int", "java.lang.String", "java.lang.String", "java.lang.String", "int", "int")

/** `IPermissionController.checkPermission(permission, pid, uid)`. */
internal fun isNativePermissionCheck(signature: HookSignature): Boolean = signature.matches("boolean", "java.lang.String", "int", "int")

/** `ProcessList.computeGidsForProcess(mountExternal, uid, permGids, externalStorageAccess)`. */
internal fun isGroupsComputation(signature: HookSignature): Boolean = signature.matches("int[]", "int", "int", "int[]", "boolean")

/** `registerReceiverWithFeature`, which answers with the sticky broadcast the receiver is for. */
internal fun isReceiverRegistration(signature: HookSignature): Boolean = signature.matches(
    INTENT,
    "android.app.IApplicationThread",
    "java.lang.String",
    "java.lang.String",
    "java.lang.String",
    INTENT_RECEIVER,
    "android.content.IntentFilter",
    "java.lang.String",
    "int",
    "int",
)

/** `BroadcastRecord.getReceiverIntent(receiver)`. */
internal fun isReceiverIntent(signature: HookSignature): Boolean = signature.matches(INTENT, "java.lang.Object")

/** The positions of the receiver's process and the intent in a delivery to a registered receiver. */
internal data class DeliveryArguments(val process: Int, val intent: Int)

/** `performReceiveLocked`, on Android 14 with the record of the broadcast first. */
internal fun locateBroadcastDelivery(signature: HookSignature): DeliveryArguments? {
    val process = if (signature.parameters.firstOrNull() == "com.android.server.am.BroadcastRecord") 1 else 0
    val known = listOf("com.android.server.am.ProcessRecord", INTENT_RECEIVER, INTENT) + BROADCAST_RESULT
    if (signature.returns != "void" || signature.parameters.drop(process).take(known.size) != known) return null
    return DeliveryArguments(process, process + known.indexOf(INTENT))
}

/** `IApplicationThread.scheduleReceiver`, which gives a receiver of the manifest its broadcast. */
internal fun isManifestDelivery(signature: HookSignature): Boolean {
    val known = listOf(INTENT, "android.content.pm.ActivityInfo", "android.content.res.CompatibilityInfo") + BROADCAST_RESULT
    return signature.returns == "void" && signature.parameters.take(known.size) == known
}

private const val INTENT = "android.content.Intent"
private const val INTENT_RECEIVER = "android.content.IIntentReceiver"

/** The result code, data and extras of a broadcast. */
private val BROADCAST_RESULT = listOf("int", "java.lang.String", "android.os.Bundle")

/** A check of `IAppOpsService`: the op first, then the uid and its package, or the attribution source. */
internal fun locateOpCheck(signature: HookSignature): OpCheck? {
    val notes = when (signature.returns) {
        "int" -> false
        "android.app.SyncNotedAppOp" -> true
        else -> return null
    }
    val (code, subject) = signature.parameters.takeIf { it.size >= 3 } ?: return null
    return when {
        code != "int" -> null
        subject == "int" && signature.parameters[2] == "java.lang.String" -> OpCheck(bySource = false, notes)
        subject == "android.content.AttributionSource" || subject == "android.content.AttributionSourceState" -> OpCheck(bySource = true, notes)
        else -> null
    }
}

internal fun isIdentifierBind(signature: HookSignature): Boolean {
    val prefix = listOf("android.app.IApplicationThread", "android.os.IBinder", "android.content.Intent", "java.lang.String", "android.app.IServiceConnection")
    val suffix = BIND_SUFFIXES.firstOrNull { signature.parameters.takeLast(it.size) == it } ?: return false
    val middle = signature.parameters.drop(prefix.size).dropLast(suffix.size)
    return signature.returns == "int" &&
        signature.parameters.take(prefix.size) == prefix &&
        middle in BIND_VARIANTS
}

private val BIND_SUFFIXES = listOf(
    listOf("java.lang.String", "int"),
    // OxygenOS 16 adds an overload that the binder entry point calls, and
    // has the first one pass through to it. The hook reads the intent
    // alone, which both have in the same place.
    listOf("java.lang.String", "int", "long"),
)

private val BIND_VARIANTS = setOf(
    listOf("int", "java.lang.String"),
    listOf("int", "java.lang.String", "boolean", "int", "java.lang.String"),
    listOf("long", "java.lang.String", "boolean", "int", "java.lang.String", "android.app.IApplicationThread"),
)

internal fun isIdentifierProvider(signature: HookSignature): Boolean = signature.matches("android.app.ContentProviderHolder", "android.app.IApplicationThread", "java.lang.String", "java.lang.String", "int", "boolean")

/** A recognized overload cannot establish coverage of a different one. */
internal fun List<Method>.targets(name: String, supported: (HookSignature) -> Boolean): List<Method>? = filter { it.name == name && !Modifier.isStatic(it.modifiers) }.takeIf { methods ->
    methods.isNotEmpty() && methods.all { supported(it.signature()) }
}
