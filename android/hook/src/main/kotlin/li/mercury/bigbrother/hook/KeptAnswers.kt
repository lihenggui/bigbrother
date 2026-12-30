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
import android.os.Binder
import android.os.Process
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.io.IOException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.concurrent.atomic.AtomicLong

/**
 * The permissions native services ask about through the permission
 * controller and keep the answer to until they restart (libbinder's
 * `PermissionCache`): SurfaceFlinger to dump itself or capture the
 * screen, audioserver and sensorservice to dump themselves.
 */
internal val KEPT_PERMISSIONS = setOf("android.permission.DUMP", "android.permission.READ_FRAME_BUFFER")

/**
 * Where native services ask whether an app holds a permission:
 * `IPermissionController.checkPermission`, which libbinder calls and
 * ActivityManagerService answers, with the same shape from Android 5 to 16.
 */
@SuppressLint("PrivateApi")
internal object NativePermissionChecks {
    private const val CONTROLLER_CLASS = "com.android.server.am.ActivityManagerService\$PermissionController"

    /** The checks to hook, or `null` if this system has none of a known shape. */
    fun find(classLoader: ClassLoader): List<Method>? = Class.forName(CONTROLLER_CLASS, false, classLoader).declaredMethods
        .filter { it.name == "checkPermission" && !Modifier.isStatic(it.modifiers) }
        .takeIf { methods ->
            methods.isNotEmpty() && methods.all { isNativePermissionCheck(it.signature()) }
        }
}

/** That the process [pid], which started at [start], was told [uid] holds [permission]. */
internal data class KeptAnswer(val uid: Int, val permission: String, val pid: Int, val start: Long) {
    /** The status line (`bbd/src/sandbox/identity.rs`). */
    val line: String get() = "$uid $permission $pid $start"

    companion object {
        fun parse(line: String): KeptAnswer? {
            val fields = line.split(' ')
            if (fields.size != 4) return null
            return KeptAnswer(
                uid = fields[0].toIntOrNull() ?: return null,
                permission = fields[1],
                pid = fields[2].toIntOrNull() ?: return null,
                start = fields[3].toLongOrNull() ?: return null,
            )
        }
    }
}

/**
 * The answers granting [KEPT_PERMISSIONS] to an app that native services
 * still keep, as far as the hook saw them given. Each stays until its
 * service ends or forgets its answers ([purged]): a refusal it is given
 * later may be one of two questions asked at once, of which it keeps the
 * first answer.
 */
internal class KeptAnswers(
    private val record: Record = Record(),
    private val startOf: (Int) -> Long? = ::processStart,
    private val commandOf: (Int) -> String? = ::processCommand,
) {
    /**
     * [KeptAnswer.line]s with the generation each was noted in, also the lock. The hook that replaces this one goes on
     * with the same record, so that it has the answers to calls that end in this one: only classes of the platform.
     */
    class Record(val answers: MutableMap<String, Long> = LinkedHashMap(), val generation: AtomicLong = AtomicLong())

    private val answers = record.answers
    private val generationCounter = record.generation

    /** Current observation generation, captured before a cache purge begins. */
    fun generation(): Long = generationCounter.get()

    /** Those whose service still runs, for the status: one that restarted keeps none. */
    val current: List<KeptAnswer>
        get() {
            // /proc is read without the lock, which the checks wait for.
            val ended = noted { true }.filter { answer ->
                val running = try {
                    startOf(answer.pid)
                } catch (_: Throwable) {
                    // Keep the entry if we cannot confirm the process ended.
                    return@filter false
                }
                running != answer.start
            }
            synchronized(answers) { ended.forEach { answers.remove(it.line) } }
            return noted { true }
        }

    private fun noted(during: (Long) -> Boolean): List<KeptAnswer> = synchronized(answers) {
        answers.entries.filter { during(it.value) }.mapNotNull { KeptAnswer.parse(it.key) }
    }

    /** Notes that [caller] was told [uid] holds [permission]; whether that is new. */
    fun granted(uid: Int, permission: String, caller: Int): Boolean {
        // Read before the answer is noted: one whose caller ended is not kept.
        val start = startOf(caller) ?: return false
        val line = KeptAnswer(uid, permission, caller, start).line
        // Always bump the generation so a concurrent purge captured earlier cannot erase this grant.
        return synchronized(answers) { answers.put(line, generationCounter.incrementAndGet()) == null }
    }

    /**
     * Forgets the answers kept by processes of [command] recorded at or before
     * [throughGeneration], leaving any fresh grant observed after the purge started.
     */
    fun purged(command: String, throughGeneration: Long = Long.MAX_VALUE): Boolean {
        val theirs = noted { it <= throughGeneration }.filter { commandOf(it.pid) == command }
        return synchronized(answers) {
            var removed = false
            for (answer in theirs) {
                if ((answers[answer.line] ?: Long.MAX_VALUE) <= throughGeneration) {
                    answers.remove(answer.line)
                    removed = true
                }
            }
            removed
        }
    }

    private companion object {
        /**
         * When [pid] started, as `/proc/<pid>/stat`'s 22nd field has it, or
         * `null` if the process has ended. Throws if `/proc` cannot be read
         * for a live process (such as under SELinux), so the hook degrades
         * instead of silently dropping cached answers.
         */
        fun processStart(pid: Int): Long? {
            val text = try {
                Files.readAllBytes(File("/proc/$pid/stat").toPath()).decodeToString()
            } catch (_: NoSuchFileException) {
                return null
            } catch (e: AccessDeniedException) {
                throw e
            } catch (e: IOException) {
                // Files.notExists returns false when access is denied, unlike File.exists.
                if (Files.notExists(File("/proc/$pid").toPath())) return null
                throw e
            }
            return text.substringAfterLast(')').trim().split(' ')[22 - 3].toLong()
        }

        fun processCommand(pid: Int): String? = runCatching { File("/proc/$pid/comm").readText().trim() }.getOrNull()
    }
}

/**
 * Notes the answers about [KEPT_PERMISSIONS] native services are given
 * for apps. The service that asked is the caller, or system_server itself
 * when the caller is the app: a service of system_server's own, such as
 * sensorservice, asks on the app's binder thread.
 */
internal class KeptAnswerHooker(
    private val health: SandboxHook.Health,
    private val answers: KeptAnswers,
    private val onChanged: () -> Unit,
) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val result = chain.proceed()
        if (!health.active) return result
        try {
            val permission = chain.getArg(0) as String?
            val uid = chain.getArg(2) as Int
            if (permission != null && permission in KEPT_PERMISSIONS && uid % PER_USER_RANGE >= Process.FIRST_APPLICATION_UID) {
                val calling = Binder.getCallingPid()
                val caller = if (calling == chain.getArg(1) as Int) Process.myPid() else calling
                if (result == true && answers.granted(uid, permission, caller)) onChanged()
            }
        } catch (_: Throwable) {
            health.degrade("sandbox kept answers hook failed; passing calls through")
        }
        return result
    }
}
