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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkFramesTest {
    private class FakeNetworkSystem(var current: NetworkSnapshot = NetworkSnapshot(available = true)) : NetworkSystem {
        var watchStarts = 0
        var watchStops = 0
        var callback: (() -> Unit)? = null

        override fun snapshot(): NetworkSnapshot = current

        override fun startWatching(onDirty: () -> Unit): Boolean {
            watchStarts += 1
            callback = onDirty
            return true
        }

        override fun stopWatching() {
            watchStops += 1
            callback = null
        }
    }

    @Test
    fun givenProtocolCases_whenFormattingRows_thenOutputMatchesSharedFixtures() {
        val cases = protocolCases(
            "networks.txt",
            types = setOf("row", "row-bad"),
            keys = setOf("status", "iface", "kind", "proxy"),
        )
        for (case in cases.ofType("row")) {
            val formatted = when {
                case.get("status") != null -> formatStatusRow(case.get("status") == "ok")

                case.get("iface") != null -> {
                    val kind = NetworkKind.entries.first { it.wireName == case.get("kind") }
                    formatInterfaceRow(case.get("iface")!!, kind)
                }

                case.get("proxy") != null -> {
                    val value = case.get("proxy")!!
                    val (host, port) = if (value.startsWith('[')) {
                        val split = value.indexOf("]:")
                        value.substring(1, split) to value.substring(split + 2).toInt()
                    } else {
                        val split = value.lastIndexOf(':')
                        value.substring(0, split) to value.substring(split + 1).toInt()
                    }
                    formatProxyRow(NetworkProxy(host, port))
                }

                else -> error("unexpected case ${case.line}")
            }
            assertEquals(case.line, formatted)
        }
    }

    @Test
    fun givenProxyHosts_whenParsingWithoutDns_thenNumericAndLocalhostEndpointsAreNormalized() {
        assertEquals(listOf(NetworkProxy("127.0.0.1", 7890)), parseProxyHost("127.0.0.1", 7890))
        assertEquals(
            listOf(NetworkProxy("127.0.0.1", 7890), NetworkProxy("::1", 7890)),
            parseProxyHost("localhost", 7890),
        )
        assertEquals(listOf(NetworkProxy("0:0:0:0:0:0:0:1", 7890)), parseProxyHost("[::1]", 7890))
        assertEquals(listOf(NetworkProxy("fe80:0:0:0:0:0:0:1", 3128)), parseProxyHost("fe80::1%wlan0", 3128))
        assertEquals(emptyList(), parseProxyHost("proxy.example.com", 8080))
        assertEquals(emptyList(), parseProxyHost("127.0.0.1", 0))
        assertEquals(emptyList(), parseProxyHost("127.0.0.1", 65536))
        assertEquals(emptyList(), parseProxyHost(null, 8080))
    }

    @Test
    fun givenNetworkWatcher_whenTogglingWatchAndPolling_thenCallbacksCoalesceAndUnregisterCleanly() {
        val output = mutableListOf<String>()
        val system = FakeNetworkSystem(
            NetworkSnapshot(
                available = true,
                interfaces = mapOf("wlan0" to NetworkKind.WIFI, "tun0" to NetworkKind.VPN),
                proxies = setOf(NetworkProxy("192.168.1.5", 8080)),
            ),
        )
        val frames = NetworkFrames(HelperFrames(output::add), system)

        frames.route("watch 1")
        frames.answerNext()
        assertEquals(1, system.watchStarts)
        assertEquals(listOf("networks dirty"), output)

        // Repeated callbacks coalesce until the daemon polls.
        system.callback?.invoke()
        system.callback?.invoke()
        assertEquals(listOf("networks dirty"), output)

        frames.route("7 poll")
        frames.answerNext()
        assertEquals(
            listOf(
                "networks dirty",
                "networks 7 row status\tok",
                "networks 7 row if\ttun0\tvpn",
                "networks 7 row if\twlan0\twifi",
                "networks 7 row proxy\t192.168.1.5\t8080",
                "networks 7 end",
            ),
            output,
        )

        // After polling, a new network change notifies again.
        system.callback?.invoke()
        assertEquals("networks dirty", output.last())

        frames.route("watch 0")
        frames.answerNext()
        assertEquals(1, system.watchStops)
        assertTrue(system.callback == null)
        assertFalse(output.isEmpty())
    }
}
