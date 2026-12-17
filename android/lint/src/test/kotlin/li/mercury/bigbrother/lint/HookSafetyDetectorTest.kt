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
                kotlin(
                    "src/li/mercury/bigbrother/hook/UnsafeHook.kt",
                    """package li.mercury.bigbrother.hook

import android.os.HandlerThread
import java.util.concurrent.Executors

class Builder {
    fun setExceptionMode(mode: Int): Builder = this
    fun intercept(block: () -> Unit) = Unit
}

class Module {
    fun hook(name: String): Builder = Builder()
    fun install(value: String?) {
        val required = value!!
        Thread { println(required) }.start()
        HandlerThread("bad").start()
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
            .expectErrorCount(5)
            .expectContains("Avoid non-null assertion (!!) in hook code")
            .expectContains("Use HookThreads to create background threads in hook code")
            .expectContains("Explicitly call setExceptionMode(...) before intercept(...) in hook code")
    }

    @Test
    fun givenSafeHookConstructsAndHookThreadsFile_whenLintChecksHookPackage_thenClean() {
        lint().issues(HookSafetyDetector.ISSUE)
            .files(
                kotlin(
                    "src/li/mercury/bigbrother/hook/HookThreads.kt",
                    """package li.mercury.bigbrother.hook

import android.os.HandlerThread
import java.util.concurrent.Executors

object HookThreads {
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

class Builder {
    fun setExceptionMode(mode: Int): Builder = this
    fun intercept(block: () -> Unit) = Unit
}

class Module {
    fun hook(name: String): Builder = Builder()
    fun install(value: String?) {
        val safe = value ?: return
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
}
