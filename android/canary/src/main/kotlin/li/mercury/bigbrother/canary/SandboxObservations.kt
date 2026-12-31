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

package li.mercury.bigbrother.canary

import android.accounts.AccountManager
import android.app.Activity
import android.app.AppOpsManager
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context.BIND_AUTO_CREATE
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.location.LocationManager
import android.media.ExifInterface
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.provider.Telephony
import android.system.Os
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * What this app can see of the device. The keys and the form of the
 * values are what `scripts/check-sandbox.sh` reads; keep the two in step.
 */
internal fun Activity.reportSandboxView(view: (String, () -> Any?) -> Unit) {
    reportStorage(view)
    intent.getStringExtra(EXTRA_FOLDER)?.let { reportSharedFolder(File("/storage/emulated/0", it), view) }
    reportKernelInfo(view)
    reportPersonalData(view)
    reportNetwork(view)
    reportIdentity(view)
    reportDeviceState(view)
}

private fun Activity.reportStorage(view: (String, () -> Any?) -> Unit) {
    val shared = File("/storage/emulated/0")
    // Shared storage: what is there, whether a file the check put in the
    // real one can be read, and whether this app can write.
    view("storage") { shared.list()?.sorted()?.joinToString(",") }
    view("volumes") { File("/storage").list()?.sorted()?.joinToString(",") }
    view("marker") { File(shared, "Download/$MARKER").readText().trim() }
    // The other paths the same storage is mounted or linked at: those of
    // them through which the file can be read.
    view("other_ways") {
        OTHER_WAYS.filter { way ->
            try {
                File(way, "Download/$MARKER").readText().isNotEmpty()
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }.joinToString(",")
    }
    view("write") { File(shared, "Download/bb_canary.txt").apply { writeText("written") }.readText() }
    view("own_dir") { File(getExternalFilesDir(null), "bb_canary.txt").apply { writeText("written") }.readText() }
}

/** What this app can do in a folder the check put into the real storage and may have shared with it. */
private fun reportSharedFolder(folder: File, view: (String, () -> Any?) -> Unit) {
    view("folder") { folder.list()?.sorted()?.joinToString(",") }
    view("folder_read") { File(folder, "note.txt").readText().trim() }
    view("folder_beside") { File(folder.parentFile, "bb_beside.txt").readText().trim() }
    // As an editor saves: into a new file that then takes the place of the old one.
    view("folder_save") {
        val draft = File(folder, "note.tmp").apply { writeText("saved by the app") }
        if (draft.renameTo(File(folder, "saved.txt"))) File(folder, "saved.txt").readText() else "not renamed"
    }
    view("folder_append") { File(folder, "log.txt").apply { appendText("+app") }.readText().trim() }
    view("folder_replace") { File(folder, "long.txt").apply { writeText("short") }.readText() }
    view("folder_delete") { File(folder, "old.txt").delete() }
    view("folder_new_folder") { File(folder, "New").mkdir() }
    // Shared storage ignores a character that cannot be seen, and opens the photo.
    view("folder_photo_disguised") { "${File(folder, "located.jp\u200bg").readBytes().size} bytes" }
    val photos = mapOf(
        // Not on shared storage, where nothing is taken out of it.
        "whole" to File("/data/local/tmp/bb_located.jpg"),
        "located" to File(folder, "located.jpg"),
        "hidden" to File(folder, "Hidden/located.jpg"),
    )
    for ((name, file) in photos) {
        view("folder_photo_$name") {
            "${file.readBytes().size} bytes at ${ExifInterface(file.path).getAttribute(ExifInterface.TAG_GPS_LATITUDE)}"
        }
    }
}

private fun reportKernelInfo(view: (String, () -> Any?) -> Unit) {
    // Kernel information: whether the chip is named, the cores, and the memory.
    view("cpu_named") {
        File("/proc/cpuinfo").readLines().any { line ->
            CPU_NAMING_KEYS.any { line.startsWith(it) } && STAND_IN_PARTS.none { line.endsWith(it) }
        }
    }
    // The part of each core in /proc/cpuinfo, and its ID register. Empty on
    // x86, which has neither.
    view("cpu_parts") {
        File("/proc/cpuinfo").readLines()
            .filter { it.startsWith("CPU part") }
            .joinToString(",") { it.substringAfter(": ") }
    }
    view("cpu_registers") {
        File("/sys/devices/system/cpu").listFiles { file -> CORE.matches(file.name) }.orEmpty()
            .sortedBy { it.name.removePrefix("cpu").toInt() }
            .map { File(it, "regs/identification/midr_el1") }
            .filter { it.exists() }
            .joinToString(",") { it.readText().trim() }
    }
    view("cpu_top_frequency") {
        File("/sys/devices/system/cpu/cpufreq").listFiles().orEmpty()
            .map { File(it, "cpuinfo_max_freq") }
            .filter { it.exists() }
            .maxOfOrNull { it.readText().trim().toInt() }
    }
    view("soc") { "${ownProperty("ro.soc.manufacturer")} ${ownProperty("ro.soc.model")}" }
    view("cpu_count") { File("/proc/cpuinfo").readLines().count { it.startsWith("processor") } }
    view("mem_total_kb") {
        File("/proc/meminfo").readLines().first { it.startsWith("MemTotal:") }.filter { it.isDigit() }
    }
}

/**
 * How much of the personal data this app is given, and the mode of each app
 * op the check asks about. `scripts/check-permissions.sh` reads these alone.
 */
@Suppress("DEPRECATION")
internal fun Activity.reportPersonalData(view: (String, () -> Any?) -> Unit) {
    view("contacts") {
        contentResolver.query(ContactsContract.Contacts.CONTENT_URI, null, null, null, null)?.use { it.count }
    }
    view("clipboard") { getSystemService(ClipboardManager::class.java).primaryClip?.itemCount ?: 0 }
    view("images") {
        contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf("_id"), null, null, null)?.use { it.count }
    }
    view("media_direct") {
        contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns.DATA),
            null,
            null,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use "empty"
            val path = cursor.getString(0) ?: return@use "empty"
            File(path).inputStream().use { input ->
                val buf = ByteArray(4)
                input.read(buf)
            }
        }
    }
    view("sms") { contentResolver.query(Telephony.Sms.CONTENT_URI, null, null, null, null)?.use { it.count } }
    view("call_log") { contentResolver.query(CallLog.Calls.CONTENT_URI, null, null, null, null)?.use { it.count } }
    view("calendar") {
        contentResolver.query(CalendarContract.Events.CONTENT_URI, null, null, null, null)?.use { it.count }
    }
    view("accounts") { AccountManager.get(this).accounts.size }
    view("location") { lastLocation() }
    // A file picked through the system, and kept, before any sandbox:
    // whether it can still be read, through the grant.
    view("granted_file") {
        contentResolver.persistedUriPermissions.firstOrNull()?.uri?.let { uri ->
            contentResolver.openInputStream(uri)?.use { it.reader().readText().trim() }
        } ?: "none"
    }
    // The mode the system applies to each app op the check asks about
    // (the `ops` extra): what holds the rest of the personal data back.
    view("ops") {
        val appOps = getSystemService(AppOpsManager::class.java)
        intent.getStringExtra(EXTRA_OPS).orEmpty().split(',').filter { it.isNotEmpty() }.joinToString(",") { op ->
            val mode = try {
                appOps.unsafeCheckOpNoThrow(op, Process.myUid(), packageName).toString()
            } catch (_: IllegalArgumentException) {
                // An op this Android version does not have.
                "none"
            }
            "$op=$mode"
        }
    }
}

private fun Activity.reportNetwork(view: (String, () -> Any?) -> Unit) {
    // The network: whether the address the check names (the `net`
    // extra, `host:port`) can be connected to, and whether this app
    // still reaches a socket of its own over loopback.
    view("network") {
        val (host, port) = intent.getStringExtra(EXTRA_NET).orEmpty().split(':').let { it[0] to it[1].toInt() }
        reach(InetSocketAddress(host, port))
    }
    view("loopback") {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { reach(it.localSocketAddress as InetSocketAddress) }
    }
    // The system's resolver, which looks names up for every app: whether
    // its socket can be connected to.
    view("resolver") {
        LocalSocket().use { it.connect(LocalSocketAddress(RESOLVER, LocalSocketAddress.Namespace.FILESYSTEM)) }
        "connected"
    }
    view("lookup") { lookUp(RESOLVER) }
    // The socket the sandbox's daemon relays lookups on, asked directly,
    // whatever is mounted for this app.
    view("relay") { lookUp(RELAY) }
}

@Suppress("DEPRECATION")
private fun Activity.reportIdentity(view: (String, () -> Any?) -> Unit) {
    // Identity: the Android ID both ways to it, and the installed apps
    // that did not come with the system.
    view("android_id") { Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) }
    view("android_id_query") {
        contentResolver.query(Uri.parse("content://settings/secure/android_id"), null, null, null, null)?.use { row ->
            if (row.moveToFirst()) row.getString(row.getColumnIndexOrThrow("value")) else "none"
        }
    }
    view("ad_id") { adId() }
    view("ad_services") { adServices() }
    view("apps") {
        packageManager.getInstalledApplications(0)
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .map { it.packageName }
            .sorted()
            .joinToString(",")
    }
    // What must keep working in the sandbox: packages of the system.
    view("system_apps") {
        packageManager.getInstalledApplications(0).count { it.flags and ApplicationInfo.FLAG_SYSTEM != 0 }
    }
}

/**
 * Whether Android's own advertising ID service can be bound: `bound`,
 * `not_bound`, or `none` on a device without it.
 */
private fun Activity.adServices(): String {
    val action = Intent(AD_SERVICES_ACTION)
    val service = packageManager.queryIntentServices(action, 0).firstOrNull()?.serviceInfo ?: return "none"
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) = Unit
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }
    val bound = bindService(action.setClassName(service.packageName, service.name), connection, BIND_AUTO_CREATE)
    if (bound) unbindService(connection)
    return if (bound) "bound" else "not_bound"
}

/**
 * The advertising ID Google Play services gives this app, asked for as
 * its client library does; `none` without Play services.
 */
private fun Activity.adId(): String {
    val intent = Intent(AD_ID_ACTION).setPackage(PLAY_SERVICES)
    val bound = LinkedBlockingQueue<IBinder>()
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) = bound.put(service)
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }
    if (!bindService(intent, connection, BIND_AUTO_CREATE)) return "none"
    try {
        val service = bound.poll(AD_ID_WAIT_S, TimeUnit.SECONDS) ?: return "timeout"
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(AD_ID_INTERFACE)
            service.transact(AD_ID_GET, data, reply, 0)
            reply.readException()
            return reply.readString() ?: "none"
        } finally {
            data.recycle()
            reply.recycle()
        }
    } finally {
        unbindService(connection)
    }
}

/**
 * How close the most accurate location the system last had is, as
 * `accuracy:<metres>`; `none` when it gives this app none.
 */
@Suppress("MissingPermission")
private fun Activity.lastLocation(): String {
    val manager = getSystemService(LocationManager::class.java)
    val location = manager.getProviders(true)
        .mapNotNull { manager.getLastKnownLocation(it) }
        .minByOrNull { it.accuracy }
    return location?.let { "accuracy:${it.accuracy.roundToInt()}" } ?: "none"
}

/** What comes of connecting to [address]: `connected`, `refused` or `timeout`. */
private fun reach(address: InetSocketAddress): String = try {
    Socket().use {
        it.connect(address, REACH_TIMEOUT_MS)
        // A request and whatever answers it, so that bytes go both
        // ways where something listens; what comes back is not looked at.
        try {
            it.soTimeout = REACH_TIMEOUT_MS
            it.getOutputStream().write("GET / HTTP/1.0\r\n\r\n".toByteArray())
            it.getInputStream().read(ByteArray(4096))
        } catch (_: IOException) {
        }
    }
    "connected"
} catch (_: ConnectException) {
    "refused"
} catch (_: SocketTimeoutException) {
    "timeout"
}

private const val REACH_TIMEOUT_MS = 3_000

/** The app ops `scripts/check-sandbox.sh` asks about, comma-separated. */
private const val EXTRA_OPS = "ops"

/** The address `scripts/check-sandbox.sh` has the network tried at, `host:port`. */
private const val EXTRA_NET = "net"

/** A folder of the shared storage, from its top, for [reportSharedFolder]; without it none is looked at. */
private const val EXTRA_FOLDER = "folder"

/** Where netd listens for the lookups of apps. */
private const val RESOLVER = "/dev/socket/dnsproxyd"

/**
 * `answered` if a lookup sent to [socket] comes back with anything, `closed`
 * if it is not taken.
 */
private fun lookUp(socket: String) = LocalSocket().use {
    it.connect(LocalSocketAddress(socket, LocalSocketAddress.Namespace.FILESYSTEM))
    it.soTimeout = REACH_TIMEOUT_MS
    it.outputStream.write("getaddrinfo $LOOKED_UP ^ 1024 0 1 0 0\u0000".toByteArray())
    // Not through the stream: on Android 12, one that is reset ends a
    // debuggable app.
    if (Os.read(it.fileDescriptor, ByteArray(1), 0, 1) > 0) "answered" else "closed"
}

/** Where the sandbox's daemon answers lookups (`RELAY_SOCKET` in bbd/src/sandbox/names.rs), and a name to ask for. */
private const val RELAY = "/dev/sockets/dnsproxyd"
private const val LOOKED_UP = "relay.sandbox-check.example"

/** How Google Play services' client library reaches the advertising ID. */
private const val PLAY_SERVICES = "com.google.android.gms"
private const val AD_ID_ACTION = "com.google.android.gms.ads.identifier.service.START"
private const val AD_ID_INTERFACE = "com.google.android.gms.ads.identifier.internal.IAdvertisingIdService"
private const val AD_ID_GET = IBinder.FIRST_CALL_TRANSACTION
private const val AD_ID_WAIT_S = 10L

/** Android's own advertising ID service (`AdIdManager`), from Android 13. */
private const val AD_SERVICES_ACTION = "android.adservices.ADID_SERVICE"

/** A file `scripts/check-sandbox.sh` puts in the real shared storage. */
private const val MARKER = "bb_sandbox_marker.txt"

/** Where else than `/storage/emulated/0` a device has its shared storage. */
private val OTHER_WAYS = listOf(
    "/sdcard",
    "/storage/self/primary",
    "/mnt/sdcard",
    "/mnt/user/0/emulated/0",
    "/mnt/user/0/self/primary",
    "/mnt/pass_through/0/emulated/0",
    "/mnt/androidwritable/0/emulated/0",
    "/mnt/installer/0/emulated/0",
    "/mnt/runtime/default/emulated/0",
    "/mnt/runtime/full/emulated/0",
    "/data/media/0",
)

/** The lines of `/proc/cpuinfo` that name the chip. */
private val CPU_NAMING_KEYS = listOf("model name", "Hardware", "CPU part", "vendor_id")

/** The parts of the Snapdragon 835, which an isolated app finds unless another chip is chosen. */
private val STAND_IN_PARTS = listOf(": 0x801", ": 0x800")

/** The directory of a core in `/sys/devices/system/cpu`. */
private val CORE = Regex("cpu\\d+")
