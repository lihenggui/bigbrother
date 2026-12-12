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
import android.app.ActivityManager
import android.app.usage.NetworkStatsManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.DocumentsContract
import android.provider.Settings
import android.provider.Telephony
import android.system.Os
import android.telephony.CellInfo
import android.telephony.SignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** The tag of what the canary reports, which the check scripts read from the log. */
internal const val LOG_TAG = "BigBrotherCanary"

/**
 * Does, once each, the things Big Brother is meant to notice.
 *
 * Every probe runs whether or not the system lets it succeed: what is being
 * tested is that the attempt is recorded. `scripts/check-canary.sh` starts
 * this activity and compares the records with the list of probes; keep the
 * two in step.
 *
 * It then reports what it can see of the device, one `sandbox <key>=<value>`
 * line each, for `scripts/check-sandbox.sh`, which runs it in the sandbox
 * and outside and checks each value against what the sandbox promises.
 */
class MainActivity : Activity() {
    private lateinit var output: TextView

    private var started = false
    private val observations = mutableListOf<String>()
    private val screen = ScreenProbes(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra("keepalive", false)) {
            // A first frame is enough when the check only needs a foreground process.
            started = true
            setContentView(View(this))
            return
        }
        output = TextView(this).apply { setPadding(32, 96, 32, 32) }
        setContentView(ScrollView(this).apply { addView(output) })
        if (intent.getBooleanExtra(EXTRA_PICK, false)) {
            // Asked for a file instead of the probes: the check picks the
            // marker, and the app keeps the grant to it.
            started = true
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/plain")
                    .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DOWNLOADS),
                PICK,
            )
        }
    }

    @Deprecated("The probes need nothing newer.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == ScreenProbes.REQUEST) {
            screen.onConsent(resultCode, data)
            return
        }
        val uri = data?.data
        if (requestCode == PICK && uri != null) {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // Read at once, through the grant of the moment.
            view("picked_file") { contentResolver.openInputStream(uri)?.use { it.reader().readText().trim() } }
        } else {
            report("not picked")
        }
        publishResult("done")
        finish()
    }

    // Only an app with focus may read the clipboard, so the probes start
    // once the window has it.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !started) {
            started = true
            if (intent.getBooleanExtra(EXTRA_PERSONAL_DATA, false)) {
                thread(name = "personal data") { reportPersonalDataOnly() }
            } else {
                thread(name = "probes") { runProbes() }
            }
        }
    }

    @Suppress("DEPRECATION", "MissingPermission")
    private fun runProbes() {
        // Files and kernel information.
        probe("read /proc/cpuinfo") { File("/proc/cpuinfo").readText().length }
        probe("read the Wi-Fi hardware address") { File("/sys/class/net/wlan0/address").readText() }
        probe("list shared storage") { File("/storage/emulated/0/Download").list()?.size }
        probe("look at a shared folder") { File("/storage/emulated/0/DCIM").exists() }
        // Not recorded: every volume has it, so it says nothing about the user's files.
        probe("look at the root of shared storage") { File("/storage/emulated/0").exists() }

        // Commands.
        probe("run getprop") { run("getprop", "ro.serialno") }
        probe("run su") { run("su", "-c", "id") }

        probeNetwork()

        // System services.
        probe("list installed apps") { packageManager.getInstalledPackages(0).size }
        // One app every device has and one none has, whatever apps the image comes with.
        probe("look for an installed app") { packageManager.getPackageInfo("com.android.settings", 0).versionName }
        probe("look for an app that is not installed") { packageManager.getPackageInfo("com.example.absent", 0) }
        val clipboard = getSystemService(ClipboardManager::class.java)
        val clipListener = ClipboardManager.OnPrimaryClipChangedListener { }
        probe("listen to the clipboard") { clipboard.addPrimaryClipChangedListener(clipListener) }
        probe("write the clipboard") { clipboard.setPrimaryClip(ClipData.newPlainText("canary", "canary")) }
        probe("read the clipboard") { clipboard.primaryClip?.itemCount }
        clipboard.removePrimaryClipChangedListener(clipListener)
        probe("read the Android ID") { Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) }
        probe("read the last location") {
            getSystemService(LocationManager::class.java).getLastKnownLocation(LocationManager.GPS_PROVIDER)
        }
        probe("read the Wi-Fi connection") { getSystemService(WifiManager::class.java).connectionInfo.ssid }
        probe("list accounts") { AccountManager.get(this).accounts.size }
        probe("list running apps") { getSystemService(ActivityManager::class.java).runningAppProcesses.size }
        probeTelephony()
        probe("listen to sensors for ${SENSORS_ON_MS / 1000} s") {
            // One listener each, so each sensor has a connection of its own.
            val sensors = getSystemService(SensorManager::class.java)
            val accelerometer = sensorListener()
            val gyroscope = sensorListener()
            sensors.registerListener(accelerometer, sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER), SensorManager.SENSOR_DELAY_NORMAL)
            sensors.registerListener(gyroscope, sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE), SensorManager.SENSOR_DELAY_FASTEST)
            Thread.sleep(SENSORS_ON_MS)
            sensors.unregisterListener(accelerometer)
            sensors.unregisterListener(gyroscope)
        }

        // The screen.
        probe("run screencap") { run("screencap", "-p", File(cacheDir, "screen.png").path) }
        probe("show a display of its own for ${ScreenProbes.OWN_DISPLAY_MS / 1000} s") { screen.showOwnDisplay() }
        probe("capture the screen for ${ScreenProbes.CAPTURE_MS / 1000} s") { screen.capture() }

        // Personal data.
        probe("query contacts") {
            contentResolver.query(ContactsContract.Contacts.CONTENT_URI, null, null, null, null)?.use { it.count }
        }
        probe("query the calendar") {
            contentResolver.query(CalendarContract.Events.CONTENT_URI, null, null, null, null)?.use { it.count }
        }
        probe("query text messages") {
            contentResolver.query(Telephony.Sms.CONTENT_URI, null, null, null, null)?.use { it.count }
        }
        reportSandboxView(::view)
        completeAfterIsolatedProbe()
    }

    // Without the probes, the sensors' ten seconds and the network's
    // timeouts: the permission check starts the app for each of its cases.
    private fun reportPersonalDataOnly() {
        reportPersonalData(::view)
        publishResult("done")
    }

    private fun completeAfterIsolatedProbe() {
        val result = CompletableFuture<Bundle>()
        val receiver = Messenger(
            Handler(mainLooper) { message ->
                result.complete(message.data)
                true
            },
        )
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                try {
                    Messenger(service).send(Message.obtain().apply { replyTo = receiver })
                } catch (e: RemoteException) {
                    result.completeExceptionally(IOException("could not request the isolated observations", e))
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                result.completeExceptionally(IOException("the isolated probe disconnected before replying"))
            }

            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)

            override fun onNullBinding(name: ComponentName) {
                result.completeExceptionally(IOException("the isolated probe returned no binder"))
            }
        }
        val bound = bindService(Intent(this, IsolatedProbe::class.java), connection, BIND_AUTO_CREATE)
        if (!bound) {
            publishResult("probe failed: could not bind the isolated probe")
            return
        }
        try {
            val observed = result.get(ISOLATED_WAIT_S, TimeUnit.SECONDS)
            for (key in observed.keySet()) {
                observe(key, observed.getString(key).orEmpty())
            }
            publishResult("done")
        } catch (e: ExecutionException) {
            publishResult("probe failed: ${e.cause?.message}")
        } catch (_: TimeoutException) {
            publishResult("probe failed: the isolated probe did not reply")
        } finally {
            unbindService(connection)
        }
    }

    private fun publishResult(status: String) {
        // The script needs the outcome and its observations together, including
        // when logcat drops a line or Android takes time to unbind the service.
        val temp = File(filesDir, "probe-result.tmp")
        temp.writeText((listOf(status) + observations).joinToString("\n", postfix = "\n"))
        Os.rename(temp.path, File(filesDir, "probe-result").path)
        report(status)
    }

    /** Reports one thing this app sees; `refused` if it may not look. */
    private fun view(key: String, value: () -> Any?) {
        val seen = try {
            value().toString()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Throwable) {
            "refused:${e.javaClass.simpleName}"
        }
        observe(key, seen)
    }

    private fun observe(key: String, value: String) {
        val line = "$key=$value"
        observations += line
        report("sandbox $line")
    }

    /** Runs [action], reporting what came of it. A probe that fails has still probed. */
    private fun probe(name: String, action: () -> Any?) {
        val outcome = try {
            "ok: ${action()}"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Throwable) {
            "refused: ${e.javaClass.simpleName}"
        }
        report("$name -> $outcome")
    }

    private fun probeNetwork() {
        probe("connect to a local port") { connect("127.0.0.1", 5555) }
        // Only an address on a network the device is on counts as a device
        // nearby, and one on none of them is not recorded; check-canary reads
        // which ones were tried.
        val networks = privateNetworks()
        val nearby = networks.firstOrNull { it.prefix in 8..30 }?.let { ipv4(it.lastHost) }
        val far = FAR_PEERS.map { ipv4(it) }.firstOrNull { peer -> networks.none { peer.toInt() in it } }
        observe("nearby_address", nearby?.hostAddress ?: "none")
        observe("far_address", far?.hostAddress ?: "none")
        if (nearby != null) {
            probe("connect to the local network") { connect(nearby.hostAddress!!, 9) }
            // Not recorded: a name lookup.
            probe("look up a name on the local network") {
                DatagramSocket().use { socket ->
                    socket.send(DatagramPacket(ByteArray(DNS_HEADER_BYTES), DNS_HEADER_BYTES, nearby, 53))
                }
            }
        }
        if (far != null) {
            probe("connect to a peer on another network") { connect(far.hostAddress!!, 9) }
        }
        // Not recorded: a name a blocker answered with 0.0.0.0, which Java
        // connects to as localhost.
        probe("reach a blocked name") { connect("0.0.0.0", 443) }
        probe("send a discovery datagram") {
            DatagramSocket().use { socket ->
                val message = "M-SEARCH * HTTP/1.1\r\n\r\n".toByteArray()
                socket.send(DatagramPacket(message, message.size, InetAddress.getByName("239.255.255.250"), 1900))
            }
        }
        probe("list network interfaces") { NetworkInterface.getNetworkInterfaces().toList().size }
    }

    @Suppress("MissingPermission")
    private fun probeTelephony() {
        probe("read the SIM cards") { getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList?.size }
        val telephony = getSystemService(TelephonyManager::class.java)
        probe("listen to the cell towers") {
            val towers = CellTowers()
            try {
                telephony.registerTelephonyCallback(DROP_CALLBACKS, towers)
            } finally {
                telephony.unregisterTelephonyCallback(towers)
            }
        }
        // Allowed without any permission, and neither call is recorded:
        // check-canary counts on both having been made.
        view("signal_listened") {
            val signal = Signal()
            telephony.registerTelephonyCallback(DROP_CALLBACKS, signal)
            telephony.unregisterTelephonyCallback(signal)
            true
        }
        probe("query network use by app") {
            getSystemService(NetworkStatsManager::class.java)
                .querySummary(ConnectivityManager.TYPE_WIFI, null, 0L, System.currentTimeMillis())
                .use { it.hasNextBucket() }
        }
    }

    private fun sensorListener() = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) = Unit
        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    private class CellTowers :
        TelephonyCallback(),
        TelephonyCallback.CellInfoListener {
        override fun onCellInfoChanged(cellInfo: List<CellInfo>) = Unit
    }

    private class Signal :
        TelephonyCallback(),
        TelephonyCallback.SignalStrengthsListener {
        override fun onSignalStrengthsChanged(signalStrength: SignalStrength) = Unit
    }

    private fun report(line: String) {
        Log.i(LOG_TAG, line)
        runOnUiThread { output.append(line + "\n") }
    }

    private fun run(vararg command: String): String {
        val process = Runtime.getRuntime().exec(command)
        return process.inputStream.bufferedReader().readText().trim().also { process.waitFor() }
    }

    private fun connect(host: String, port: Int) {
        Socket().use { it.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS) }
    }

    /** The private IPv4 networks the device is on; none if they cannot be listed. */
    private fun privateNetworks(): List<Network> = try {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .flatMap { it.interfaceAddresses.asSequence() }
            .filter { it.address is Inet4Address && it.address.isSiteLocalAddress }
            .map { Network(it.address.toInt(), it.networkPrefixLength.toInt()) }
            .toList()
    } catch (e: SocketException) {
        report("list networks -> refused: ${e.javaClass.simpleName}")
        emptyList()
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 500
        const val DNS_HEADER_BYTES = 12

        /** Private, and on none of the networks an emulator or a home has, one at least. */
        val FAR_PEERS = listOf(0xAC1FFFFE.toInt(), 0x0AFFFFFE, 0xC0A8FFFE.toInt())

        /** Set by `scripts/check-sandbox.sh` to have a file picked rather than the probes run. */
        const val EXTRA_PICK = "pick"

        /**
         * Set by `scripts/check-permissions.sh` to have only the personal
         * data reported, without the probes.
         */
        const val EXTRA_PERSONAL_DATA = "personal_data"
        const val PICK = 1
        val DOWNLOADS: Uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download")

        const val ISOLATED_WAIT_S = 10L

        /** How long the sensors stay on: a known length for the recorded sessions. */
        const val SENSORS_ON_MS = 10_000L

        /**
         * Runs none of the telephony callbacks: the probes make the calls and
         * need no answer. Android calls them with null though it declares
         * them non-null, as Android 13 does for the cell towers, and Kotlin's
         * check of the parameter would end the canary on the main thread.
         */
        val DROP_CALLBACKS = Executor { }
    }
}

/** An IPv4 network: an address on it and the length of its prefix. */
private class Network(private val address: Int, val prefix: Int) {
    private val mask = if (prefix == 0) 0 else -1 shl (Int.SIZE_BITS - prefix)

    /** The last host address: on the network, yet rarely given to a device. */
    val lastHost: Int get() = (address or mask.inv()) - 1

    operator fun contains(other: Int) = other and mask == address and mask
}

private fun InetAddress.toInt(): Int = ByteBuffer.wrap(address).int

private fun ipv4(address: Int): InetAddress = InetAddress.getByAddress(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(address).array())
