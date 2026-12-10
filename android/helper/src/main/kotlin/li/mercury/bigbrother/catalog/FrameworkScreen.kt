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

package li.mercury.bigbrother.catalog

import android.annotation.SuppressLint
import android.os.Build
import android.os.Parcel
import android.os.Parcelable

private const val TYPE_VIRTUAL = 5
private const val PROJECTION_CALLBACK = "android.media.projection.IMediaProjectionWatcherCallback"
private const val DISPLAY_CALLBACK = "android.hardware.display.IDisplayManagerCallback"
private const val WINDOW_LISTENER = "android.view.IDisplayWindowListener"
private const val MODE_CALLBACK = "com.android.internal.app.IAppOpsCallback"

@SuppressLint("PrivateApi")
internal class FrameworkScreen(private val appOps: Any) : ScreenSystem {
    private val projectionType by lazy { Class.forName("android.media.projection.IMediaProjectionManager") }
    private val projections by lazy { Framework.serviceInterface("media_projection", projectionType, waitMs = 0) }
    private val projectionInfo by lazy { Class.forName("android.media.projection.MediaProjectionInfo") }
    private val projectionPackage by lazy { projectionInfo.getMethod("getPackageName") }
    private val projectionUser by lazy { projectionInfo.getMethod("getUserHandle") }
    private val userIdentifier by lazy { projectionUser.returnType.getMethod("getIdentifier") }
    private val packages by lazy { Framework.serviceInterface("package", packageManagerType, waitMs = 0) }
    private val packageUid by lazy {
        packageManagerType.optionalMethod("getPackageUid", STRING, LONG, INT)
            ?: packageManagerType.getMethod("getPackageUid", STRING, INT, INT)
    }
    private val displayType by lazy { Class.forName("android.hardware.display.IDisplayManager") }
    private val displays by lazy { Framework.serviceInterface("display", displayType, waitMs = 0) }
    private val displayInfo by lazy { Class.forName("android.view.DisplayInfo") }
    private val displayOwner by lazy { displayInfo.getField("ownerUid") }
    private val displayKind by lazy { displayInfo.getField("type") }
    private val getDisplayInfo by lazy { displayType.getMethod("getDisplayInfo", INT) }
    private val displayEvents by lazy { DisplayEvents.framework() }
    private val windowType by lazy { Class.forName("android.view.IWindowManager") }
    private val windows by lazy { Framework.serviceInterface("window", windowType, waitMs = 0) }
    private val grants by lazy { FrameworkScreenGrants(appOps, packages) }

    /**
     * Made once per kind: a service can take a listener and then fail, as
     * window manager does early in boot, and registering the same listener
     * on the next attempt leaves one in place rather than two.
     */
    private val listeners = mutableMapOf<ScreenKind, Any>()

    override fun register(kind: ScreenKind, now: () -> Long, emit: (ScreenChange) -> Unit) {
        when (kind) {
            ScreenKind.CAPTURE -> watchCapture(now, emit)
            ScreenKind.DISPLAY -> watchDisplays(now, emit)
            ScreenKind.GRANT -> watchGrants(now, emit)
        }
    }

    override fun captureUid(): Int? {
        val info = projectionType.getMethod("getActiveProjectionInfo").call(projections) ?: return null
        return requireNotNull(uidOfProjection(info))
    }

    override fun virtualDisplays(): Map<Int, Int> = buildMap {
        // Android 12 had no includeDisabled argument.
        val withDisabled = displayType.optionalMethod("getDisplayIds", BOOLEAN)
        val ids = if (withDisabled != null) {
            withDisabled.call(displays, true)
        } else {
            displayType.getMethod("getDisplayIds").call(displays)
        }
        for (id in ids as IntArray) {
            virtualOwner(id)?.let { put(id, it) }
        }
    }

    override fun grantedUids(): Set<Int> = grants.state.all()

    override fun isGranted(uid: Int): Boolean = grants.state.forUid(uid)

    private fun watchCapture(now: () -> Long, emit: (ScreenChange) -> Unit) {
        val callback = BinderCallback(PROJECTION_CALLBACK)
        val start = callback.code("onStart")
        val stop = callback.code("onStop")
        val creator = projectionInfo.getField("CREATOR").get(null) as Parcelable.Creator<*>
        val binder = callback.listener(ScreenKind.CAPTURE) { code, data ->
            if (code == start || code == stop) {
                val at = now()
                readChange(ScreenKind.CAPTURE, emit) {
                    val info = requireNotNull(data.readTypedObject(creator))
                    emit(ScreenChange.Capture(requireNotNull(uidOfProjection(info)), code == start, at))
                }
            }
        }
        projectionType.getMethod("addCallback", callback.type).call(projections, binder)
    }

    private fun watchDisplays(now: () -> Long, emit: (ScreenChange) -> Unit) {
        // Android 14 takes uid 0 for a cached app and holds its display events for good.
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            watchDisplayWindows(now, emit)
            return
        }
        val callback = BinderCallback(DISPLAY_CALLBACK)
        val displayEvent = callback.code("onDisplayEvent")
        val events = displayEvents
        val binder = callback.listener(ScreenKind.DISPLAY) { code, data ->
            if (code == displayEvent) {
                val at = now()
                readChange(ScreenKind.DISPLAY, emit) { displayChanged(data, at, events, emit) }
            }
        }
        displayType.getMethod("registerCallbackWithEventMask", callback.type, LONG).call(displays, binder, events.registration)
    }

    /** Window manager's notices of displays, which it sends at once. */
    private fun watchDisplayWindows(now: () -> Long, emit: (ScreenChange) -> Unit) {
        val callback = BinderCallback(WINDOW_LISTENER)
        val added = callback.code("onDisplayAdded")
        val removed = callback.code("onDisplayRemoved")
        val binder = callback.listener(ScreenKind.DISPLAY) { code, data ->
            if (code == added || code == removed) {
                val at = now()
                readChange(ScreenKind.DISPLAY, emit) {
                    displayChanged(data.readInt(), code == added, code == removed, at, emit)
                }
            }
        }
        // The displays it returns are read back with the others.
        windowType.getMethod("registerDisplayWindowListener", callback.type).call(windows, binder)
    }

    private fun displayChanged(data: Parcel, at: Long, events: DisplayEvents, emit: (ScreenChange) -> Unit) {
        val id = data.readInt()
        val event = data.readInt()
        displayChanged(id, events.wasAdded(event), events.wasRemoved(event), at, emit)
    }

    private fun displayChanged(id: Int, added: Boolean, removed: Boolean, at: Long, emit: (ScreenChange) -> Unit) {
        if (removed) emit(ScreenChange.Display(id, null, at))
        if (added) {
            // A later lookup could find the display already gone.
            virtualOwner(id)?.let { emit(ScreenChange.Display(id, it, at)) }
        }
    }

    private fun watchGrants(now: () -> Long, emit: (ScreenChange) -> Unit) {
        val callback = BinderCallback(MODE_CALLBACK)
        val changed = callback.code("opChanged")
        val projectMedia = grants.code
        val binder = callback.listener(ScreenKind.GRANT) { code, data ->
            if (code == changed) {
                val at = now()
                readChange(ScreenKind.GRANT, emit) {
                    val op = data.readInt()
                    val uid = data.readInt()
                    data.readString() // The effective state is read across all packages of the uid.
                    if (op == projectMedia) emit(ScreenChange.Grant(uid, at))
                }
            }
        }
        appOpsServiceType.getMethod("startWatchingMode", INT, STRING, callback.type).call(appOps, projectMedia, null, binder)
    }

    private fun BinderCallback.listener(kind: ScreenKind, receive: (Int, Parcel) -> Unit): Any = listeners.getOrPut(kind) { read(receive) }

    private fun uidOfProjection(info: Any): Int? {
        val name = projectionPackage.call(info) as String
        val user = requireNotNull(projectionUser.call(info))
        val userId = userIdentifier.call(user) as Int
        val uid = if (packageUid.parameterTypes[1] == LONG) {
            packageUid.call(packages, name, 0L, userId)
        } else {
            packageUid.call(packages, name, 0, userId)
        }
        return (uid as Int).takeIf { it >= 0 }
    }

    private fun virtualOwner(id: Int): Int? {
        val info = getDisplayInfo.call(displays, id) ?: return null
        return if (displayKind.getInt(info) == TYPE_VIRTUAL) displayOwner.getInt(info).takeIf { it >= 0 } else null
    }

    private inline fun readChange(kind: ScreenKind, emit: (ScreenChange) -> Unit, decode: () -> Unit) {
        try {
            decode()
        } catch (e: Exception) {
            emit(ScreenChange.Unread(kind, e))
        } catch (e: LinkageError) {
            emit(ScreenChange.Unread(kind, e))
        }
    }
}

@SuppressLint("PrivateApi")
internal class DisplayEvents(private val added: Int, private val removed: Int, val registration: Long) {
    // The old removed value was 3. Android 17 uses separate bits for events.
    private val isMask = removed and (removed - 1) == 0

    fun wasAdded(event: Int): Boolean = includes(event, added)
    fun wasRemoved(event: Int): Boolean = includes(event, removed)

    private fun includes(event: Int, value: Int): Boolean = if (isMask) event and value != 0 else event == value

    companion object {
        private const val GLOBAL = "android.hardware.display.DisplayManagerGlobal"
        private const val MANAGER = "android.hardware.display.DisplayManager"

        fun framework(): DisplayEvents {
            val global = Class.forName(GLOBAL)
            val added = global.eventValue("ADDED", legacy = 1, mask = 1 shl 1)
            val removed = global.eventValue("REMOVED", legacy = 3, mask = 1 shl 8)
            val registration = eventFlags(global, "INTERNAL_EVENT_FLAG_DISPLAY")
                ?: eventFlags(Class.forName(MANAGER), "EVENT_FLAG_DISPLAY")
                ?: error("missing display registration flags")
            return DisplayEvents(added, removed, registration)
        }

        private fun Class<*>.eventValue(name: String, legacy: Int, mask: Int): Int = try {
            getField("EVENT_DISPLAY_$name").getInt(null)
        } catch (_: NoSuchFieldException) {
            // The callback numbers are fixed for each AOSP wire format.
            if (Build.VERSION.SDK_INT >= 37) mask else legacy
        }

        private fun eventFlags(type: Class<*>, prefix: String): Long? = try {
            type.getField("${prefix}_ADDED").getLong(null) or type.getField("${prefix}_REMOVED").getLong(null)
        } catch (_: NoSuchFieldException) {
            // Android 12-15 keep the registration flags on DisplayManager.
            null
        }
    }
}
