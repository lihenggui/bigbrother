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

@file:SuppressLint("PrivateApi") // The helper reads connectivity state directly via Binder.

package li.mercury.bigbrother.catalog

import android.annotation.SuppressLint
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.ProxyInfo
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Messenger

/** Read active network transports and explicit proxy settings from IConnectivityManager. */
internal class FrameworkNetworks : NetworkSystem {
    private val managerType by lazy { Class.forName("android.net.IConnectivityManager") }
    private val getAllNetworks by lazy { managerType.getMethod("getAllNetworks") }
    private val getLinkProperties by lazy { managerType.getMethod("getLinkProperties", Network::class.java) }
    private val getCapabilities3 by lazy {
        managerType.optionalMethod("getNetworkCapabilities", Network::class.java, STRING, STRING)
    }
    private val getCapabilities1 by lazy {
        managerType.optionalMethod("getNetworkCapabilities", Network::class.java)
    }
    private val getGlobalProxy by lazy { managerType.optionalMethod("getGlobalProxy") }
    private val getProxyForNetwork by lazy { managerType.optionalMethod("getProxyForNetwork", Network::class.java) }
    private val releaseRequest by lazy { managerType.optionalMethod("releaseNetworkRequest", NetworkRequest::class.java) }

    private var callbackThread: HandlerThread? = null
    private var activeRequest: NetworkRequest? = null
    private var warnedWatch = false

    private fun service(): Any = Framework.serviceInterface("connectivity", managerType, waitMs = 0)

    override fun snapshot(): NetworkSnapshot {
        val manager = try {
            service()
        } catch (_: Throwable) {
            return NetworkSnapshot(available = false)
        }
        return try {
            readSnapshot(manager)
        } catch (e: Throwable) {
            System.err.println("networks snapshot: ${describeFailure(e)}")
            NetworkSnapshot(available = false)
        }
    }

    private fun readSnapshot(manager: Any): NetworkSnapshot {
        val networks = (getAllNetworks.call(manager) as Array<*>?)?.filterIsInstance<Network>().orEmpty()
        val interfaces = mutableMapOf<String, NetworkKind>()
        val proxies = mutableSetOf<NetworkProxy>()
        for (network in networks) {
            val caps = readCapabilities(manager, network) ?: continue
            val kind = classifyCapabilities(caps)
            val props = getLinkProperties.call(manager, network) as LinkProperties?
            if (props != null) {
                collectInterfaces(props, kind, interfaces)
                collectProxy(props.httpProxy, proxies)
            }
            val netProxy = getProxyForNetwork?.call(manager, network) as ProxyInfo?
            collectProxy(netProxy, proxies)
        }
        val globalProxy = getGlobalProxy?.call(manager) as ProxyInfo?
        collectProxy(globalProxy, proxies)
        return NetworkSnapshot(available = true, interfaces = interfaces, proxies = proxies)
    }

    private fun readCapabilities(manager: Any, network: Network): NetworkCapabilities? = when {
        getCapabilities3 != null -> getCapabilities3!!.call(manager, network, "root", null) as NetworkCapabilities?
        getCapabilities1 != null -> getCapabilities1!!.call(manager, network) as NetworkCapabilities?
        else -> null
    }

    override fun startWatching(onDirty: () -> Unit): Boolean {
        stopWatching()
        return try {
            val manager = service()
            val thread = HandlerThread("networks-cb").apply {
                isDaemon = true
                start()
            }
            val messenger = Messenger(
                Handler(thread.looper) {
                    onDirty()
                    true
                },
            )
            val request = listenForAllNetworks(manager, messenger, Binder())
            if (request == null) {
                thread.quitSafely()
                return false
            }
            callbackThread = thread
            activeRequest = request
            true
        } catch (e: Throwable) {
            if (!warnedWatch) {
                warnedWatch = true
                System.err.println("networks watch: ${describeFailure(e)}")
            }
            stopWatching()
            false
        }
    }

    override fun stopWatching() {
        val request = activeRequest
        activeRequest = null
        if (request != null) {
            runCatching {
                val manager = service()
                releaseRequest?.call(manager, request)
            }
        }
        callbackThread?.quitSafely()
        callbackThread = null
    }

    private fun listenForAllNetworks(manager: Any, messenger: Messenger, binder: IBinder): NetworkRequest? {
        val capabilities = NetworkCapabilities()
        val listen7 = managerType.optionalMethod(
            "listenForNetwork",
            NetworkCapabilities::class.java,
            Messenger::class.java,
            IBinder::class.java,
            INT,
            STRING,
            STRING,
            INT,
        )
        if (listen7 != null) {
            return listen7.call(manager, capabilities, messenger, binder, 0, "root", null, 0) as NetworkRequest?
        }
        val listen6 = managerType.optionalMethod(
            "listenForNetwork",
            NetworkCapabilities::class.java,
            Messenger::class.java,
            IBinder::class.java,
            INT,
            STRING,
            STRING,
        )
        if (listen6 != null) {
            return listen6.call(manager, capabilities, messenger, binder, 0, "root", null) as NetworkRequest?
        }
        val listen3 = managerType.optionalMethod(
            "listenForNetwork",
            NetworkCapabilities::class.java,
            Messenger::class.java,
            IBinder::class.java,
        )
        return listen3?.call(manager, capabilities, messenger, binder) as NetworkRequest?
    }
}

internal fun classifyCapabilities(caps: NetworkCapabilities): NetworkKind = when {
    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> NetworkKind.VPN
    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.WIFI
    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkKind.ETHERNET
    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.CELLULAR
    else -> NetworkKind.OTHER
}

private val getAllInterfaceNames by lazy { LinkProperties::class.java.optionalMethod("getAllInterfaceNames") }

internal fun collectInterfaces(
    props: LinkProperties,
    kind: NetworkKind,
    target: MutableMap<String, NetworkKind>,
) {
    val names = mutableListOf<String>()
    props.interfaceName?.let(names::add)
    val all = runCatching { getAllInterfaceNames?.call(props) as List<*>? }.getOrNull()
    if (all != null) {
        for (entry in all) {
            if (entry is String) names.add(entry)
        }
    }
    for (name in names) {
        if (!isValidInterfaceName(name)) continue
        // Never downgrade a VPN interface to a physical transport.
        if (target[name] == NetworkKind.VPN) continue
        target[name] = kind
    }
}

internal fun collectProxy(info: ProxyInfo?, target: MutableSet<NetworkProxy>) {
    if (info == null) return
    target.addAll(parseProxyHost(info.host, info.port))
}
