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

import android.os.HandlerThread
import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS

/**
 * Creates background threads for hook processes (`system_server` and system
 * providers) with an uncaught-exception handler. Without one, an escaped
 * Throwable terminates `system_server` and triggers a soft reboot.
 */
internal object HookThreads {
    fun handler(name: String, onUncaught: (Throwable) -> Unit = {}): Thread.UncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
        try {
            onUncaught(error)
        } catch (_: Throwable) {
            // Diagnostics must never escape into system_server's default crash handler.
        }
        try {
            // Never log exception messages or causes, which can contain paths or package names.
            val kind = error.javaClass.simpleName.ifEmpty { "Throwable" }
            Log.e(TAG, "uncaught $kind on $name")
        } catch (_: Throwable) {
            // Logging can be unavailable in JVM unit tests or degraded runtimes.
        }
    }

    fun thread(
        name: String,
        daemon: Boolean = false,
        onUncaught: (Throwable) -> Unit = {},
        block: () -> Unit,
    ): Thread = Thread(block, name).apply {
        isDaemon = daemon
        uncaughtExceptionHandler = handler(name, onUncaught)
    }

    fun handlerThread(
        name: String,
        onUncaught: (Throwable) -> Unit = {},
    ): HandlerThread = HandlerThread(name).apply {
        uncaughtExceptionHandler = handler(name, onUncaught)
    }

    /** Drops tasks once it is shut down: calls still in the hooks of an old module must not fail for them. */
    fun singleThreadExecutor(
        name: String,
        onUncaught: (Throwable) -> Unit = {},
    ): ExecutorService = ThreadPoolExecutor(
        1,
        1,
        0L,
        MILLISECONDS,
        LinkedBlockingQueue(),
        factory(name, onUncaught),
        ThreadPoolExecutor.DiscardPolicy(),
    )

    fun singleThreadScheduledExecutor(
        name: String,
        onUncaught: (Throwable) -> Unit = {},
    ): ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(factory(name, onUncaught))

    /** Runs the tasks already queued and waits for the thread to end. */
    fun ExecutorService.finish() {
        shutdown()
        if (!awaitTermination(STOP_MS, MILLISECONDS)) reportRunning("an executor")
    }

    fun Thread.awaitEnd() {
        join(STOP_MS)
        if (isAlive) reportRunning(name)
    }

    /** The next hook does not wait for it: the thread ends with the task it is in. */
    private fun reportRunning(what: String) {
        Log.w(TAG, "$what still runs while its hook is replaced")
    }

    private fun factory(name: String, onUncaught: (Throwable) -> Unit): ThreadFactory = ThreadFactory { task ->
        thread(name, onUncaught = onUncaught) { task.run() }
    }

    /** How long a hook that is being replaced waits for each of its threads. */
    const val STOP_MS = 2_000L

    private const val TAG = "BigBrother"
}
