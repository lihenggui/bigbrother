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

import android.os.Binder
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue
import kotlin.system.exitProcess

/** Assemble one atomic replacement on the input thread. Only the worker enters Binder. */
internal class ContactFrames(
    private val frames: HelperFrames,
    private val now: () -> Long = SystemClock::uptimeMillis,
    private val owns: (Int, Installation) -> Boolean = { uid, installation ->
        Framework.packagesOf(uid).singleOrNull() == installation.packageName && installation.matches(uid)
    },
    private val exchange: (String, Long, String) -> String? = ContactProviderClient { frames.emit("contacts lost") }::exchange,
) {
    private class Request(val id: Long, val action: String, val sent: Long, val rows: List<String>)
    private val queue = ArrayBlockingQueue<Request>(2)
    private var current = -1L
    private var rows = mutableListOf<String>()

    fun route(body: String) {
        val id = body.substringBefore(' ').toLongOrNull() ?: return
        if (current != id) {
            current = id
            rows = mutableListOf()
        }
        val command = body.substringAfter(' ', "")
        if (command.startsWith("row ")) {
            if (rows.size < MAX_APPS) rows.add(command.removePrefix("row "))
            return
        }
        val parts = command.split(' ')
        val snapshot = rows
        rows = mutableListOf()
        val sent = parts.getOrNull(2)?.toLongOrNull()
        if (parts.size != 3 || parts[0] !in listOf("apply", "check") || parts[1].toIntOrNull() != snapshot.size ||
            sent == null || !fresh(sent) || !queue.offer(Request(id, parts[0], sent, snapshot))
        ) {
            frames.emit("contacts $id err")
        }
    }

    private fun fresh(sent: Long) = now() - sent in 0L..3000L

    fun answerNext() {
        val request = queue.take()
        val prefix = "contacts ${request.id}"
        try {
            check(fresh(request.sent))
            val rules = request.rows.mapNotNull(::verify).joinToString("\n")
            check(fresh(request.sent))
            val active = exchange(request.action, request.sent, rules)
            if (active == null) {
                frames.emit("$prefix missing")
            } else {
                require(active.length <= MAX_APPS * 6 && active.all { it in '0'..'9' || it == ',' || it == '-' })
                frames.emit("$prefix ok $active")
            }
        } catch (_: Throwable) {
            // Never include the input, a package name or Android's exception message.
            frames.emit("$prefix err")
        }
    }

    private fun verify(row: String): String? {
        val (id, name, token, selection) = row.split(' ', limit = 4)
        val uid = id.toInt()
        require(userOf(uid) == 0 && uid >= 10000)
        try {
            if (!owns(uid, Installation(name, token))) return null
        } catch (_: Exception) {
            // One installation being replaced must not discard the other apps' policies.
            return null
        }
        return "$uid $token $selection"
    }

    private companion object {
        const val MAX_APPS = 128
    }
}

/** Retain an external reference only while the provider is enforcing a nonempty snapshot. */
private class ContactProviderClient(onLost: () -> Unit) {
    private val authority = "com.android.contacts"
    private val lifetime by lazy { Binder() }
    private val client get() = FrameworkSettingsClient
    private val death = android.os.IBinder.DeathRecipient { onLost() }
    private var retained: Connection? = null

    private inner class Connection(val token: Any, val holder: Any) {
        val remote = client.binder(holder)
        fun close() {
            try {
                remote.unlinkToDeath(death, 0)
            } catch (_: NoSuchElementException) {
                // A dead provider is already unlinked.
            } finally {
                client.release(authority, 0, token)
            }
        }
    }

    private fun acquire(): Connection {
        retained?.let { connection ->
            if (connection.remote.isBinderAlive) return connection
            retained = null
            runCatching { connection.close() }
        }
        val token = client.newToken()
        val holder = checkNotNull(client.acquire(authority, 0, token))
        try {
            return Connection(token, holder).also { it.remote.linkToDeath(death, 0) }
        } catch (error: Throwable) {
            try {
                client.release(authority, 0, token)
            } catch (suppressed: Throwable) {
                error.addSuppressed(suppressed)
            }
            throw error
        }
    }

    fun exchange(action: String, sent: Long, rules: String): String? {
        val connection = acquire()
        var keep = retained != null && !(action == "apply" && rules.isEmpty())
        var primary: Throwable? = null
        try {
            val extras = mapOf("owner" to lifetime, "sent" to sent, "rules" to rules)
            val result = client.call(connection.holder, authority, "big_brother.contacts.v1", action, extras)
            if (action == "apply") keep = rules.isNotEmpty() && result != null && result != "error"
            return result
        } catch (error: Throwable) {
            primary = error
            throw error
        } finally {
            retained = connection.takeIf { keep }
            if (!keep) {
                if (primary != null) {
                    try {
                        connection.close()
                    } catch (suppressed: Throwable) {
                        primary.addSuppressed(suppressed)
                    }
                } else {
                    connection.close()
                }
            }
        }
    }
}

/** Check the provider without reading a contact or publishing a policy. */
object ContactProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            check(Process.myUid() == 0)
            val client = ContactProviderClient { /* A one-shot check retains no connection. */ }
            when (client.exchange("check", SystemClock.uptimeMillis(), "")) {
                "-" -> println("ready")
                null -> println("missing")
                else -> exitProcess(1)
            }
        } catch (_: Throwable) {
            // Provider errors can contain private data.
            exitProcess(1)
        }
    }
}
