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

import java.net.InetAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

internal enum class NetworkKind(val wireName: String) {
    WIFI("wifi"),
    ETHERNET("ethernet"),
    CELLULAR("cellular"),
    VPN("vpn"),
    OTHER("other"),
}

internal data class NetworkProxy(val address: String, val port: Int) : Comparable<NetworkProxy> {
    init {
        require(port in 1..65535)
        require(address.isNotEmpty() && address.none(Char::isWhitespace))
    }

    override fun compareTo(other: NetworkProxy): Int = compareValuesBy(this, other, NetworkProxy::address, NetworkProxy::port)
}

internal data class NetworkSnapshot(
    val available: Boolean,
    val interfaces: Map<String, NetworkKind> = emptyMap(),
    val proxies: Set<NetworkProxy> = emptySet(),
) {
    fun toWireRows(): List<String> = buildList {
        add(formatStatusRow(available))
        for ((iface, kind) in interfaces.entries.sortedBy { it.key }) {
            if (isValidInterfaceName(iface)) add(formatInterfaceRow(iface, kind))
        }
        for (proxy in proxies.sorted()) {
            add(formatProxyRow(proxy))
        }
    }
}

internal fun formatStatusRow(available: Boolean): String = "status\t${if (available) "ok" else "unavailable"}"

internal fun formatInterfaceRow(iface: String, kind: NetworkKind): String = "if\t$iface\t${kind.wireName}"

internal fun formatProxyRow(proxy: NetworkProxy): String = "proxy\t${proxy.address}\t${proxy.port}"

internal fun isValidInterfaceName(name: String): Boolean = name.isNotEmpty() && name.length <= 64 && name.all { it in '!'..'~' }

/**
 * Parse a direct proxy endpoint without invoking DNS resolution.
 * Accepts numeric IPv4/IPv6 addresses (with optional brackets or zone) and "localhost".
 */
internal fun parseProxyHost(host: String?, port: Int): List<NetworkProxy> {
    if (host.isNullOrBlank() || port !in 1..65535) return emptyList()
    val trimmed = host.trim()
    if (trimmed.equals("localhost", ignoreCase = true)) {
        return listOf(NetworkProxy("127.0.0.1", port), NetworkProxy("::1", port))
    }
    val unbracketed = if (trimmed.startsWith('[') && trimmed.endsWith(']')) {
        trimmed.substring(1, trimmed.length - 1)
    } else {
        trimmed
    }
    val bare = unbracketed.substringBefore('%')
    if (!isNumericLiteral(bare)) return emptyList()
    val normalized = runCatching { InetAddress.getByName(bare).hostAddress }.getOrNull() ?: return emptyList()
    return listOf(NetworkProxy(normalized, port))
}

private fun isNumericLiteral(host: String): Boolean {
    if (host.isEmpty()) return false
    if (':' in host) {
        return host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
    }
    val parts = host.split('.')
    return parts.size == 4 && parts.all { part ->
        part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } && part.toInt() in 0..255
    }
}

internal interface NetworkSystem {
    fun snapshot(): NetworkSnapshot
    fun startWatching(onDirty: () -> Unit): Boolean
    fun stopWatching()
}

/**
 * Handle `networks` requests on a dedicated worker thread so Binder calls never block
 * stdin routing or guard responses.
 */
internal class NetworkFrames(
    private val frames: HelperFrames,
    private val system: NetworkSystem,
) {
    private sealed interface Command {
        data class Watch(val enabled: Boolean) : Command
        data class Poll(val id: String) : Command
    }

    private val queue = ArrayBlockingQueue<Command>(16)
    private val dirtyPending = AtomicBoolean(false)
    private var watching = false

    fun route(body: String) {
        if (body == "watch 1") {
            queue.offer(Command.Watch(true))
            return
        }
        if (body == "watch 0") {
            queue.offer(Command.Watch(false))
            return
        }
        val id = body.substringBefore(' ')
        val action = body.substringAfter(' ', "")
        if (id.isEmpty() || id.length > 20 || id.any { it !in '0'..'9' } || action != "poll") return
        if (!queue.offer(Command.Poll(id))) {
            frames.emit("networks $id err Busy")
        }
    }

    fun answerNext() {
        when (val command = queue.take()) {
            is Command.Watch -> applyWatch(command.enabled)
            is Command.Poll -> answerPoll(command.id)
        }
    }

    private fun applyWatch(enabled: Boolean) {
        if (enabled == watching) return
        if (enabled) {
            dirtyPending.set(false)
            watching = runCatching { system.startWatching(::markDirty) }.getOrDefault(false)
            // Always wake the daemon once so it captures the current state after arming.
            markDirty()
        } else {
            watching = false
            dirtyPending.set(false)
            runCatching { system.stopWatching() }
        }
    }

    private fun answerPoll(id: String) {
        dirtyPending.set(false)
        val prefix = "networks $id"
        try {
            val snapshot = system.snapshot()
            for (row in snapshot.toWireRows()) {
                frames.emit("$prefix row $row")
            }
            frames.emit("$prefix end")
        } catch (e: Throwable) {
            frames.emit("$prefix err ${describeFailure(e)}")
        }
    }

    private fun markDirty() {
        if (dirtyPending.compareAndSet(false, true)) {
            frames.emit("networks dirty")
        }
    }
}
