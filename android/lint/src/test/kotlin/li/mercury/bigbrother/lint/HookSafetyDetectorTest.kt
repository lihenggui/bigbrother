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

package li.mercury.bigbrother.lint

import com.android.tools.lint.checks.infrastructure.TestFiles.kotlin
import com.android.tools.lint.checks.infrastructure.TestLintTask.lint
import com.android.tools.lint.checks.infrastructure.TestMode
import org.junit.Test

class HookSafetyDetectorTest {
    @Test
    fun givenUnsafeHookConstructs_whenLintChecksHookPackage_thenAllViolationsAreReported() {
        lint().issues(HookSafetyDetector.ISSUE)
            .files(
                handlerThreadStub,
                kotlinThreadStub,
                kotlin(
                    "src/li/mercury/bigbrother/hook/UnsafeHook.kt",
                    """package li.mercury.bigbrother.hook

import android.os.HandlerThread
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.concurrent.thread as bgThread

class Builder {
    fun setExceptionMode(mode: Int): Builder = this
    fun intercept(block: () -> Unit) = Unit
}

class Module {
    fun hook(name: String): Builder = Builder()
    fun install(value: String?) {
        val required = value!!
        Thread { println(required) }.start()
        java.lang.Thread { println(required) }.start()
        HandlerThread("bad").start()
        android.os.HandlerThread("qualified").start()
        thread { println(required) }
        bgThread { println(required) }
        kotlin.concurrent.thread { println(required) }
        Executors.newSingleThreadExecutor()
        hook("target").intercept { }
    }
}
""",
                ),
            )
            .allowMissingSdk()
            .testModes(TestMode.DEFAULT)
            .run()
            .expectErrorCount(10)
            .expectContains("Avoid non-null assertion (!!) in hook code")
            .expectContains("Use HookThreads to create background threads in hook code")
            .expectContains("Explicitly call setExceptionMode(...) before intercept(...) in hook code")
    }

    @Test
    fun givenSafeHookConstructsAndHookThreadsFile_whenLintChecksHookPackage_thenClean() {
        lint().issues(HookSafetyDetector.ISSUE)
            .files(
                handlerThreadStub,
                kotlin(
                    "src/li/mercury/bigbrother/hook/HookThreads.kt",
                    """package li.mercury.bigbrother.hook

import android.os.HandlerThread
import java.util.concurrent.Executors

object HookThreads {
    fun thread(name: String, block: () -> Unit): Thread = Thread(block, name)
    fun make() {
        Thread { }.start()
        HandlerThread("ok").start()
        Executors.newSingleThreadExecutor()
    }
}
""",
                ),
                kotlin(
                    "src/li/mercury/bigbrother/hook/SafeHook.kt",
                    """package li.mercury.bigbrother.hook

import li.mercury.bigbrother.hook.HookThreads.thread

class Builder {
    fun setExceptionMode(mode: Int): Builder = this
    fun intercept(block: () -> Unit) = Unit
}

class Module {
    fun hook(name: String): Builder = Builder()
    fun install(value: String?) {
        val safe = value ?: return
        HookThreads.thread("safe") { }.start()
        thread("imported-safe") { }.start()
        hook(safe).setExceptionMode(1).intercept { }
    }
}
""",
                ),
            )
            .allowMissingSdk()
            .testModes(TestMode.DEFAULT)
            .run()
            .expectClean()
    }

    @Test
    fun givenMixedWildcardAndSafeThreadImport_whenLintChecksHookPackage_thenFlagsOnlyKotlinConcurrentOverload() {
        lint().issues(HookSafetyDetector.ISSUE)
            .files(
                kotlinThreadStub,
                kotlin(
                    "src/li/mercury/bigbrother/hook/HookThreads.kt",
                    """package li.mercury.bigbrother.hook

object HookThreads {
    fun thread(name: String, block: () -> Unit): Thread = Thread(block, name)
}
""",
                ),
                kotlin(
                    "src/li/mercury/bigbrother/hook/MixedImportHook.kt",
                    """package li.mercury.bigbrother.hook

import kotlin.concurrent.*
import li.mercury.bigbrother.hook.HookThreads.thread

class MixedImportHook {
    fun run() {
        thread("safe") { }
        thread { }
    }
}
""",
                ),
            )
            .allowMissingSdk()
            .testModes(TestMode.DEFAULT)
            .run()
            .expectErrorCount(1)
            .expectContains("MixedImportHook.kt:9: Error: Use HookThreads to create background threads in hook code")
    }

    @Test
    fun givenNonHookPackageOrTests_whenLintChecksHookSafety_thenIgnored() {
        lint().issues(HookSafetyDetector.ISSUE)
            .files(
                kotlin(
                    "src/li/mercury/bigbrother/other/Other.kt",
                    """package li.mercury.bigbrother.other
fun example(value: String?) {
    Thread { println(value!!) }.start()
}
""",
                ),
                kotlin(
                    "test/li/mercury/bigbrother/hook/HookTest.kt",
                    """package li.mercury.bigbrother.hook
fun testHelper(value: String?) {
    Thread { println(value!!) }.start()
}
""",
                ),
            )
            .allowMissingSdk()
            .testModes(TestMode.DEFAULT)
            .run()
            .expectClean()
    }

    private companion object {
        val handlerThreadStub = kotlin(
            "src/android/os/HandlerThread.kt",
            """package android.os
open class HandlerThread(name: String) : Thread(name)
""",
        )

        val kotlinThreadStub = kotlin(
            "src/kotlin/concurrent/Threads.kt",
            """package kotlin.concurrent
fun thread(block: () -> Unit): Thread = Thread(block)
""",
        )
    }
}
