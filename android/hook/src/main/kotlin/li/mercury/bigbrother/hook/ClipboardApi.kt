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
import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.hardware.input.InputManager
import android.os.Build
import android.os.RemoteCallbackList
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal class ClipboardPreview(val service: Any, val clip: ClipData, val text: String)

/** The clip there is, and the uid that copied it if this system tells. */
internal class CurrentClip(val data: ClipData, val uid: Int?)

@SuppressLint("PrivateApi")
internal class ClipboardApi(private val loader: ClassLoader) {
    private val base = "com.android.server.clipboard.ClipboardService"
    private val service = loader.loadClass(base)
    private val impl = loader.loadClass("$base\$ClipboardImpl")
    private val intType = Integer.TYPE
    private val textType = String::class.java

    val read = reader("getPrimaryClip", ClipData::class.java)

    // Android 13 added the attribution tag in a quarterly update, before device IDs.
    private val userIndex = when (read.parameterTypes.toList()) {
        listOf(textType, intType) -> 1

        listOf(textType, textType, intType),
        listOf(textType, textType, intType, intType),
        -> 2

        else -> error("Unknown clipboard reader")
    }
    private val perDevice = read.parameterCount == 4
    private val slot = loader.loadClass(if (perDevice) "$base\$Clipboard" else "$base\$PerUserClipboard")
    private val outer = impl.declaredFields.single { it.type == service && !Modifier.isStatic(it.modifiers) }.apply { isAccessible = true }
    private val lock = service.getDeclaredField("mLock").apply { isAccessible = true }
    private val data = slot.getDeclaredField("primaryClip").apply { isAccessible = true }
    private val find = if (perDevice) {
        service.getDeclaredMethod("getClipboardLocked", intType, intType)
    } else {
        service.getDeclaredMethod("getClipboardLocked", intType)
    }.apply { isAccessible = true }
    private val device = if (perDevice) {
        service.getDeclaredMethod("getIntendingDeviceId", intType, intType).apply { isAccessible = true }
    } else {
        null
    }
    private val thread = loader.loadClass("android.app.ActivityThread")
    private val current = thread.getMethod("currentActivityThread")
    private val context = thread.getMethod("getSystemUiContext")
    private val wm = loader.loadClass("com.android.server.wm.WindowManagerInternal")
    private val focus = wm.getMethod("isUidFocused", intType)
    private val setTimestamp by lazy { ClipDescription::class.java.getMethod("setTimestamp", java.lang.Long.TYPE) }
    private val listenersOf by lazy { slot.getDeclaredField("primaryClipListeners").apply { isAccessible = true } }
    private val listenerUid by lazy { loader.loadClass("$base\$ListenerInfo").getDeclaredField("mUid").apply { isAccessible = true } }
    private val changed by lazy { loader.loadClass("android.content.IOnPrimaryClipChangedListener").getMethod("dispatchPrimaryClipChanged") }

    // system_server has one clipboard service.
    @Volatile private var running: Any? = null
    private val keyboard = runCatching { wm.getMethod("getInputMethodWindowVisibleHeight", intType) }.getOrNull()
    private val local = loader.loadClass("com.android.server.LocalServices").getMethod("getService", Class::class.java)

    private val userId = slot.getDeclaredField("userId").apply { isAccessible = true }
    private val sourceUid = slot.declaredFields.firstOrNull { it.name == "primaryClipUid" && it.type == intType }?.apply { isAccessible = true }
    private val deviceId = if (perDevice) slot.getDeclaredField("deviceId").apply { isAccessible = true } else null
    private val has = reader("hasPrimaryClip", java.lang.Boolean.TYPE)
    private val hasText = reader("hasClipboardText", java.lang.Boolean.TYPE)
    private val description = reader("getPrimaryClipDescription", ClipDescription::class.java)
    val probes = listOf(has, hasText, description)
    val setClip: Method = impl.declaredMethods.single { it.name == "setPrimaryClip" }.apply { isAccessible = true }
    val clearClip: Method = impl.declaredMethods.single { it.name == "clearPrimaryClip" }.apply { isAccessible = true }
    val write = writer()
    val owner: Method = if (perDevice) {
        service.getDeclaredMethod("addActiveOwnerLocked", intType, intType, textType)
    } else {
        service.getDeclaredMethod("addActiveOwnerLocked", intType, textType)
    }

    init {
        check(userId.type == intType && (!perDevice || (deviceId?.type == intType && device?.returnType == intType)))
        check(find.returnType == slot && data.type == ClipData::class.java)
        check(probes.all { it.parameterTypes.contentEquals(read.parameterTypes) })
        check(setClip.returnType == Void.TYPE && !Modifier.isStatic(setClip.modifiers))
        check(setClip.parameterTypes.contentEquals(arrayOf(ClipData::class.java, *read.parameterTypes)))
        check(clearClip.returnType == Void.TYPE && !Modifier.isStatic(clearClip.modifiers))
        check(clearClip.parameterTypes.contentEquals(read.parameterTypes))
        check(write.returnType == Void.TYPE && owner.returnType == Void.TYPE)
        check(listOfNotNull(find, device, write, owner).none { Modifier.isStatic(it.modifiers) })
        check(listOfNotNull(lock, userId, deviceId, data).none { Modifier.isStatic(it.modifiers) })
    }

    private fun reader(name: String, result: Class<*>): Method = impl.declaredMethods.single { it.name == name }.apply {
        check(returnType == result && !Modifier.isStatic(modifiers))
        isAccessible = true
    }

    private fun writer(): Method {
        // Android 12 writes directly in this overload. From 13 the outer method can be skipped.
        val types = arrayOf(slot, ClipData::class.java, intType, textType)
        return try {
            service.getDeclaredMethod("setPrimaryClipInternalNoClassifyLocked", *types)
        } catch (missing: NoSuchMethodException) {
            if (perDevice) throw missing
            service.getDeclaredMethod("setPrimaryClipInternalLocked", *types)
        }
    }

    // Back integrates with navigation only. Platform variations must not disable clipboard policy.
    fun backNavigation(): Method {
        val manager = loader.loadClass("com.android.server.wm.ActivityTaskManagerService")
        return manager.declaredMethods.single { method ->
            method.name == "startBackNavigation" && method.parameterTypes.map { it.name } in listOf(
                listOf("boolean"),
                listOf("android.os.RemoteCallback", "android.window.BackAnimationAdapter"),
            )
        }
    }

    fun backKey(): Pair<Method, Int?> {
        val policy = loader.loadClass("com.android.server.policy.PhoneWindowManager")
        val gesture = try {
            policy.getDeclaredMethod("notifyKeyGestureCompletedOnActionUp", KeyEvent::class.java, intType)
        } catch (_: NoSuchMethodException) {
            // Android 12–15 signal the completed Back key press directly.
            return policy.getDeclaredMethod("backKeyPress").apply { check(returnType == java.lang.Boolean.TYPE) } to null
        }
        check(gesture.returnType == Void.TYPE)
        return gesture to loader.loadClass("android.hardware.input.KeyGestureEvent").getField("KEY_GESTURE_TYPE_BACK").getInt(null)
    }

    fun primary(clipboard: Any?): Boolean = userId.getInt(clipboard) == 0 && (deviceId == null || deviceId.getInt(clipboard) == 0)

    fun primaryRequest(chain: Chain): Boolean = chain.getArg(userIndex) == 0 && (!perDevice || chain.getArg(3) == 0)

    fun primaryWriteRequest(chain: Chain): Boolean = chain.getArg(userIndex + 1) == 0 && (!perDevice || chain.getArg(4) == 0)

    fun holdsLock(chain: Chain): Boolean = Thread.holdsLock(checkNotNull(lock.get(checkNotNull(outer.get(chain.thisObject)))))

    fun matchesOwner(chain: Chain, uid: Int, pkg: String?): Boolean = pkg != null && chain.getArg(0) == uid &&
        if (perDevice) chain.getArg(1) == 0 && chain.getArg(2) == pkg else chain.getArg(1) == pkg

    fun ui(): Context = context.invoke(current.invoke(null)) as Context

    fun focused(uid: Int): Boolean = local.invoke(null, wm)?.let { focus.invoke(it, uid) } == true

    fun keyboardHeight(): Int = keyboard?.invoke(local.invoke(null, wm), Display.DEFAULT_DISPLAY) as? Int ?: 0

    /** Android passes the key only to a window of [uid]. Before Android 13 the caller's own check of the focus has to do. */
    fun pressPaste(uid: Int) {
        val input = checkNotNull(ui().getSystemService(InputManager::class.java))
        val event = InputEvent::class.java
        val now = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val key = KeyEvent(now, now, action, KeyEvent.KEYCODE_PASTE, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                InputManager::class.java.getMethod("injectInputEvent", event, intType, intType).invoke(input, key, INJECT_ASYNC, uid)
            } else {
                InputManager::class.java.getMethod("injectInputEvent", event, intType).invoke(input, key, INJECT_ASYNC)
            }
        }
    }

    fun defaultDevice(chain: Chain, uid: Int): Boolean = device == null || device.invoke(outer.get(chain.thisObject), 0, uid) == 0

    fun present(chain: Chain): Boolean = has.invoke(chain.thisObject, *chain.args.toTypedArray()) == true

    fun preview(chain: Chain): ClipboardPreview? {
        val instance = checkNotNull(outer.get(chain.thisObject))
        val monitor = checkNotNull(lock.get(instance))
        if (Thread.holdsLock(monitor)) return null
        return synchronized(monitor) {
            val clip = currentClip(instance) ?: return null
            ClipboardPreview(instance, clip, plainText(clip) ?: return null)
        }
    }

    fun current(chain: Chain): CurrentClip? {
        val instance = checkNotNull(outer.get(chain.thisObject)).also { running = it }
        return synchronized(checkNotNull(lock.get(instance))) {
            val clipboard = primarySlot(instance) ?: return null
            CurrentClip(data.get(clipboard) as? ClipData ?: return null, sourceUid?.getInt(clipboard))
        }
    }

    /** What [probe] tells an app of its own [clip]. */
    fun describeOwn(probe: Method, clip: ClipData): Any? = when (probe) {
        hasText -> carriesText(clip)
        has -> true
        else -> clip.description
    }

    /** What [probe] tells an app of a [clip] that another one copied. [time] is when the app first asked about it. */
    fun describe(probe: Method, clip: ClipData, time: Long): Any? = when (probe) {
        hasText, has -> carriesText(clip)
        else -> if (carriesText(clip)) textDescription(time) else null
    }

    fun textDescription(time: Long) = ClipDescription("", arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN)).also { setTimestamp.invoke(it, time) }

    /**
     * Tells the listeners of [uid] that the clipboard changed. Android leaves them out while the app op is ignored,
     * and a browser pastes what it read before until it hears of a change.
     */
    fun announce(uid: Int) {
        val instance = running ?: return
        synchronized(checkNotNull(lock.get(instance))) {
            val listeners = listenersOf.get(primarySlot(instance) ?: return) as RemoteCallbackList<*>
            val count = listeners.beginBroadcast()
            try {
                for (i in 0 until count) {
                    // A process of the app that has just ended must not keep the others from hearing of it.
                    if (listenerUid.getInt(listeners.getBroadcastCookie(i)) == uid) runCatching { changed.invoke(listeners.getBroadcastItem(i)) }
                }
            } finally {
                listeners.finishBroadcast()
            }
        }
    }

    fun unchanged(chain: Chain, preview: ClipboardPreview): Boolean = chain.thisObject === preview.service &&
        Thread.holdsLock(checkNotNull(lock.get(preview.service))) && currentClip(preview.service) === preview.clip && plainText(preview.clip) == preview.text

    private fun currentClip(instance: Any): ClipData? = primarySlot(instance)?.let { data.get(it) as? ClipData }

    private fun primarySlot(instance: Any): Any? {
        val clipboard = if (perDevice) find.invoke(instance, 0, 0) else find.invoke(instance, 0)
        return clipboard?.takeIf(::primary)
    }

    private companion object {
        /** `InputManager.INJECT_INPUT_EVENT_MODE_ASYNC`. */
        const val INJECT_ASYNC = 0
    }
}

private fun carriesText(clip: ClipData): Boolean = (0 until clip.itemCount).any { !clip.getItemAt(it).text.isNullOrEmpty() }

/** The text of [clip] as a text field pastes it, without its styles, links and files. */
internal fun pasteText(clip: ClipData): String = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).text }.joinToString("\n")

internal fun plainText(clip: ClipData): String? = try {
    checkedPlainText(clip)
} catch (_: RuntimeException) {
    // Malformed provider metadata is an unsupported clip, not a hook failure.
    null
}

private fun checkedPlainText(clip: ClipData): String? {
    if (clip.itemCount != 1) return null
    val description = clip.description ?: return null
    if (description.mimeTypeCount != 1 || description.getMimeType(0) != ClipDescription.MIMETYPE_TEXT_PLAIN) return null
    // Refuse sensitive or unrecognized metadata, including malformed provider extras.
    val extras = description.extras
    if (extras != null && !extras.isEmpty && (extras.keySet() != setOf("android.content.extra.IS_SENSITIVE") || extras.getBoolean("android.content.extra.IS_SENSITIVE", true))) return null
    val item = clip.getItemAt(0)
    if (item.uri != null || item.intent != null || item.htmlText != null) return null
    return previewText(item.text)
}

private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

internal fun writeContent(clip: ClipData): ClipboardPromptContent {
    // Fail closed if extras are malformed or EXTRA_IS_SENSITIVE has an unexpected type.
    val sensitive = runCatching {
        val extras = clip.description?.extras ?: return@runCatching false
        extras.containsKey(EXTRA_IS_SENSITIVE) && extras.getBoolean(EXTRA_IS_SENSITIVE, true)
    }.getOrDefault(true)
    if (sensitive) return ClipboardPromptContent.WriteSensitive
    // Show text preview only for single-item clips without hidden URIs or Intents.
    val preview = runCatching {
        if (clip.itemCount != 1) return@runCatching null
        val item = clip.getItemAt(0) ?: return@runCatching null
        if (item.uri != null || item.intent != null) return@runCatching null
        writePreviewText(item.text)
    }.getOrNull()
    return ClipboardPromptContent.Write(preview)
}
