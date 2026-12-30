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
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.ResultReceiver
import li.mercury.bigbrother.hook.HookThreads.finish
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Has audioserver take the answers the permission hook gives now
 * ([Audioserver.forget]), on a thread of its own.
 *
 * The worker waits up to [wait] ms for audioserver. If the update takes
 * longer, [current] stays false until it succeeds. Only the latest change is
 * retried after [retries].
 */
internal class AudioAnswers(
    private val onSettled: () -> Unit,
    private val forgetNow: () -> Boolean,
    private val wait: Long = WAIT_MS,
    private val retries: List<Long> = RETRY_MS,
    private val executor: ScheduledExecutorService = HookThreads.singleThreadScheduledExecutor("BigBrother audio"),
) {
    private val requested = AtomicLong()
    private val settled = AtomicLong()
    private val lock = Any()
    private var queued: Future<*>? = null

    // Only the executor's thread reads and writes these.
    private var attempted = 0L
    private var failures = 0

    /** Whether audioserver has taken the answers of the last [forget]. */
    val current: Boolean get() = settled.get() == requested.get()

    /** Run by the worker before it acknowledges a list. */
    fun forget() {
        val done = try {
            // With the queue: a task that starts meanwhile takes this change or leaves it a new one.
            synchronized(lock) {
                requested.incrementAndGet()
                queued ?: executor.submit(::runQueued).also { queued = it }
            }
        } catch (_: Throwable) {
            // Not current: the status says so.
            return
        }
        try {
            done.get(wait, MILLISECONDS)
        } catch (_: Throwable) {
            // Acknowledged as not taken yet; attempt() has the status written again.
        }
    }

    /** Gives up a pending retry and ends the thread. */
    fun close() {
        executor.shutdownNow()
        executor.finish()
    }

    private fun runQueued() {
        val generation = synchronized(lock) {
            queued = null
            requested.get()
        }
        attempt(generation)
    }

    /** Only for the last change: one that came since has a call of its own. */
    private fun retry(generation: Long) {
        if (requested.get() == generation) attempt(generation)
    }

    private fun attempt(generation: Long) {
        if (settled.get() >= generation) return
        if (generation != attempted) {
            attempted = generation
            failures = 0
        }
        val forgotten = try {
            forgetNow()
        } catch (e: ReflectiveOperationException) {
            // The invoked method may have failed temporarily.
            if (e !is InvocationTargetException) return
            false
        } catch (_: LinkageError) {
            return
        } catch (_: Throwable) {
            false
        }
        if (forgotten) {
            settled.accumulateAndGet(generation, ::maxOf)
            runCatching(onSettled)
        } else if (retries.isNotEmpty()) {
            // Such as AudioService, not there yet as the system starts.
            val delay = retries[minOf(failures++, retries.lastIndex)]
            runCatching { executor.schedule({ retry(generation) }, delay, MILLISECONDS) }
        }
    }

    companion object {
        const val WAIT_MS = 500L
        val RETRY_MS = listOf(1_000L, 5_000L, 30_000L, 300_000L)
    }
}

/**
 * Tracks what audioserver was last asked to take answers about, accessed only
 * on the sandbox list worker thread.
 */
internal class AudioSyncTracker {
    private var lastAudioState: Pair<String, String>? = "none" to "none"
    private var lastWithheld: Map<Int, Set<String>>? = null

    fun needsSync(
        audioState: Pair<String, String>?,
        withheldByUid: Map<Int, Set<String>>,
        needsDumpPurge: Boolean,
    ): Boolean {
        if (audioState != null) {
            val prev = lastAudioState
            lastAudioState = audioState
            lastWithheld = null
            return prev == null || audioState.first != prev.first || (needsDumpPurge && audioState.second != prev.second)
        }
        val prevHeader = lastAudioState
        val prev = lastWithheld
        lastWithheld = withheldByUid
        lastAudioState = null
        val hadRestrictedHeader = prevHeader != null && (prevHeader.first != "none" || (needsDumpPurge && prevHeader.second != "none"))
        return if (prev != null) withheldByUid != prev else hadRestrictedHeader || withheldByUid.values.any { it.isNotEmpty() }
    }
}

/**
 * The calls into audioserver and AudioService, in system_server. audioserver
 * keeps the answers it was given about some of the microphone's permissions:
 * until it restarts, in libbinder's `PermissionCache`, or, where AudioService
 * gives it the uids that hold each permission (Android 16, and 15 QPR2 with
 * the `audioserver_permissions` flag), until AudioService builds those again.
 */
@SuppressLint("PrivateApi")
internal class Audioserver(
    private val classLoader: ClassLoader,
    private val currentGeneration: () -> Long,
    private val onPurged: (Long) -> Unit,
) {
    /** AudioService's provider of those uids: from 15 QPR2, null with the flag off. */
    private val provider: Field? by lazy {
        runCatching { Class.forName(AUDIO_SERVICE, false, classLoader).getDeclaredField("mPermissionProvider").apply { isAccessible = true } }.getOrNull()
    }

    private val usesProvider = AtomicReference<Boolean?>(null)

    /**
     * Whether this build clears audioserver via libbinder's `purge_permission-cache`
     * (which also clears cached `DUMP` answers), rather than AudioService pushing
     * only microphone permission UIDs. Defaults to true until [forget] observes
     * AudioService's permission provider on the audio thread so the list worker
     * never blocks on Binder IPC or reflection.
     */
    val needsDumpPurge: Boolean get() = usesProvider.get() != true

    fun forget(): Boolean {
        val field = provider
        if (field != null) {
            val audio = service("audio") ?: return false
            val providerInstance = field.get(audio)
            if (providerInstance != null) {
                usesProvider.set(true)
                val type = providerInstance.javaClass
                val destination = type.getDeclaredField("mDest").apply { isAccessible = true }
                // AudioService holds this lock while connecting to audioserver.
                val providerLock = checkNotNull(type.getDeclaredField("mLock").apply { isAccessible = true }.get(providerInstance))
                val onChanged = type.getMethod("onPermissionStateChanged")
                synchronized(providerLock) {
                    // Builds the uids from the answers of now and gives them to audioserver.
                    try {
                        onChanged.invoke(providerInstance)
                    } catch (e: InvocationTargetException) {
                        throw e.targetException ?: e
                    }
                    // Without a destination it gave them nothing: audioserver is
                    // given all of them when it starts, but one still there was not.
                    return destination.get(providerInstance) != null || service("media.audio_policy")?.isBinderAlive != true
                }
            }
        }
        usesProvider.set(false)
        // Before the permission service is there, audioserver has asked nothing about an app.
        service("permission") ?: return true
        val policy = service("media.audio_policy") ?: return true
        // A check answered before the hook took the list can be cached just after the first.
        if (!purge(policy)) return false
        Thread.sleep(PURGE_AGAIN_MS)
        val beforeSecondPurge = currentGeneration()
        if (!purge(policy)) return false
        // It forgot every answer it kept before this purge started, the dumps' too.
        onPurged(beforeSecondPurge)
        return true
    }

    private fun service(name: String): IBinder? = HiddenApiBypass.invoke(Class.forName("android.os.ServiceManager"), null, "checkService", name) as IBinder?

    /** `cmd media.audio_policy purge_permission-cache`, whose status is 0 once done. */
    private fun purge(policy: IBinder): Boolean {
        val status = CompletableFuture<Int>()
        val receiver = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                status.complete(resultCode)
            }
        }
        ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_READ_WRITE).use { nothing ->
            val fd = nothing.fileDescriptor
            try {
                HiddenApiBypass.invoke(IBinder::class.java, policy, "shellCommand", fd, fd, fd, arrayOf("purge_permission-cache"), null, receiver)
            } catch (e: InvocationTargetException) {
                // An audioserver that died keeps no answers; a full buffer looks the same.
                if (e.targetException is DeadObjectException && !policy.isBinderAlive) return true
                throw e
            }
        }
        return status.get(1, SECONDS) == 0
    }

    private companion object {
        const val AUDIO_SERVICE = "com.android.server.audio.AudioService"
        const val PURGE_AGAIN_MS = 100L
    }
}
