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

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.os.SystemClock
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class HotReloadTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val framework = TestFramework()

    private val files by lazy { files(status = "status") }

    private fun files(status: String): SandboxFiles {
        val root = temporary.root
        return SandboxFiles(File(root, "list"), File(root, status), File(root, "guard"), File(root, "boot").apply { writeText("boot-1\n") })
    }

    private fun state(): HashMap<String, Any> = hashMapOf(
        "class_loader" to javaClass.classLoader!!,
        "kept_answers" to LinkedHashMap<String, Long>(),
        "kept_generation" to AtomicLong(),
        "kept_complete" to true,
    )

    private fun waitFor(what: String, condition: () -> Boolean) {
        val until = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < until) { what }
            Thread.sleep(10)
        }
    }

    private fun allModuleThreads() = Thread.getAllStackTraces().keys.filter { it.isAlive && it.name.startsWith("big", ignoreCase = true) }

    // Other tests run in this process too.
    private val before = allModuleThreads().toSet()

    private fun moduleThreads() = (allModuleThreads() - before).map { it.name }

    /** A class of the module or of Kotlin's library would keep the old class loader, or be rejected by the framework. */
    private fun assertOfThePlatform(value: Any?) {
        value ?: return
        assertTrue(value.javaClass.name.substringBefore('.') in setOf("java", "android") || value === javaClass.classLoader, value.javaClass.name)
        when (value) {
            is Map<*, *> -> value.forEach { (key, held) -> listOf(key, held).forEach(::assertOfThePlatform) }
            is Collection<*> -> value.forEach(::assertOfThePlatform)
        }
    }

    @Test
    fun givenRunningSandboxHook_whenRetired_thenNothingOfItRunsOrWritesTheStatus() {
        val hook = SandboxHook(framework, files)
        assertTrue(hook.start(javaClass.classLoader!!))
        waitFor("no status") { files.status.exists() }
        assertTrue(moduleThreads().isNotEmpty())

        val state = hook.retire()

        assertEquals(emptyList(), moduleThreads())
        // Left to the next hook, for which the daemon waits as long as it finds one.
        assertTrue(files.status.delete())
        assertOfThePlatform(state)
        files.list.writeText("# changed\n")
        hook.onOldHooksRemoved()
        Thread.sleep(200)
        assertFalse(files.status.exists())
    }

    @Test
    fun givenAnswerNotedAsTheHookRetires_whenTheNextOneTakesOver_thenItReportsTheAnswerAndFollowsTheList() {
        assumeTrue("an answer counts while its process runs", File("/proc/self/stat").exists())
        val pid = ProcessHandle.current().pid()
        val start = File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(' ')[19]
        val kept = "10123 android.permission.DUMP $pid $start"
        val given = state()
        val first = SandboxHook(framework, files)
        first.takeOver(given)
        assertTrue(files.status.delete())

        val left = first.retire().also(::assertOfThePlatform)
        // By a check that was still in the old hook.
        @Suppress("UNCHECKED_CAST")
        KeptAnswers(KeptAnswers.Record(given["kept_answers"] as MutableMap<String, Long>)).granted(10123, "android.permission.DUMP", pid.toInt())
        val second = SandboxHook(framework, files)
        second.takeOver(left)

        val status = files.status.readText()
        assertTrue("kept=$kept" in status.lines(), status)
        assertTrue("list=1" in status.lines(), status)
        // The daemon never writes a list without an app: the hook reports that it cannot use it.
        File(temporary.root, "next").apply { writeText("# 0123456789abcdef\n") }.renameTo(files.list)
        waitFor("the new list was not read") { "list=0" in files.status.readText().lines() }
        files.list.delete()
        waitFor("the removal was not noticed") { "list=1" in files.status.readText().lines() }
        second.retire()
    }

    private fun moduleWith(files: SandboxFiles) = ProviderHook().apply { sandboxHook = { SandboxHook(framework, files) } }

    @Test
    fun givenOldHooks_whenReplaced_thenTheyAnswerUntilTheNewOnesFollowTheList() {
        val old = moduleWith(files).also(framework::attach)
        old.onHotReloaded(TestFramework.Reloaded(state(), emptyList(), systemServer = true))
        val oldHooks = framework.hooks.toList()
        val nextFiles = files(status = "next_status")
        val followed = mutableListOf<Boolean>()
        framework.beforeUnhook = { followed += "list=1" in nextFiles.status.readText().lines() }

        assertTrue(framework.reload(old, moduleWith(nextFiles), systemServer = true))

        assertEquals(oldHooks.map { true }, followed)
        assertTrue(oldHooks.isNotEmpty())
        assertTrue(framework.hooks.none { it in oldHooks })
        assertEquals(oldHooks.map { it.executable }, framework.hooks.map { it.executable })
        assertEquals(2, moduleThreads().count { it.startsWith("BigBrother sandbox") }, moduleThreads().toString())
    }

    @Test
    fun givenListThatCannotBeRead_whenReplaced_thenTheOldHooksStayAndTheStatusIsGone() {
        val old = moduleWith(files).also(framework::attach)
        old.onHotReloaded(TestFramework.Reloaded(state(), emptyList(), systemServer = true))
        val oldHooks = framework.hooks.toList()
        files.list.writeText("# 0123456789abcdef\n")
        val next = moduleWith(files)

        assertFailsWith<IllegalStateException> { framework.reload(old, next, systemServer = true) }

        assertTrue(framework.hooks.containsAll(oldHooks))
        assertEquals(emptyList(), moduleThreads())
        assertFalse(files.status.exists())
        // Nothing is left that a further replacement could take over from.
        assertFalse(framework.reload(next, moduleWith(files), systemServer = true))
    }

    @Test
    fun givenStateWithoutHooks_whenReplaced_thenFailAndRemoveTheStatus() {
        files.status.writeText("list=1\n")
        val param = TestFramework.Reloaded(hashMapOf<String, Any>(), emptyList(), systemServer = true)

        assertFailsWith<NullPointerException> { moduleWith(files).also(framework::attach).onHotReloaded(param) }

        assertFalse(files.status.exists())
    }

    @Test
    fun givenRepeatedStarts_whenTheGuardTrips_thenNothingIsInstalledToReplace() {
        val guard = StartGuard(files.guard)
        repeat(3) { assertTrue(guard.allowStart()) }
        assertFalse(SandboxHook(framework, files).start(javaClass.classLoader!!))
        assertEquals(emptyList(), framework.hooks.toList())
    }

    @Test
    fun givenProcessWithoutHooks_whenAskedToReload_thenRefuse() {
        val module = ProviderHook().also(framework::attach)
        assertFalse(framework.reload(module, ProviderHook(), systemServer = true))
    }

    @Test
    fun givenQueuedRecord_whenTheSpoolIsClosed_thenItIsWrittenAndTheWriterEnds() {
        val directory = temporary.newFolder("spool")
        val spool = EventSpool(directory)
        spool.addQuery(10123, "content://com.android.contacts/contacts/7", 3)
        spool.close()
        assertTrue(File(directory, "events.log").readText().endsWith("\t10123\tq\t\t3\tcontent://com.android.contacts/contacts\t\n"))
        assertEquals(emptyList(), moduleThreads())
    }

    @Test
    fun givenFinishedExecutor_whenWorkIsQueued_thenDropItWithoutAnError() {
        val executor = HookThreads.singleThreadExecutor("BigBrother late")
        var ran = 0
        executor.execute { ran++ }
        with(HookThreads) { executor.finish() }
        executor.execute { ran++ }
        assertEquals(1, ran)
    }

    /** The prompt's texts are in the app's resources, which this module does not have. */
    private class WithTexts(context: Context) : ContextWrapper(context) {
        @Suppress("DEPRECATION")
        private val texts = object : Resources(context.assets, context.resources.displayMetrics, context.resources.configuration) {
            override fun getIdentifier(name: String?, defType: String?, defPackage: String?) = android.R.string.ok
        }

        override fun createPackageContext(packageName: String?, flags: Int): Context = object : ContextWrapper(baseContext) {
            override fun getResources() = texts
        }
    }

    @Test
    fun givenOpenClipboardQuestion_whenThePromptIsClosed_thenItsWindowAndLooperAreGone() {
        val gate = ClipboardConsent(SystemClock::elapsedRealtime)
        var failures = 0
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        val context = WithTexts(application)
        val prompt = ClipboardPrompt(gate, context.packageName) { failures++ }
        val policy = ClipboardPolicy(10100, SandboxOwner("com.example.reader", 1, 2), null)
        val request = checkNotNull(gate.reserve(policy))
        prompt.open(request, context, "com.example.reader", ClipboardPromptContent.Clear) { true }
        waitFor("no window") { ShadowDialog.getLatestDialog()?.isShowing == true }

        gate.cancelActive()
        prompt.close()

        assertFalse(ShadowDialog.getLatestDialog().isShowing)
        assertEquals(emptyList(), moduleThreads())
        prompt.dismiss(request)
        gate.release(request)
        val late = checkNotNull(gate.reserve(policy))
        prompt.open(late, context, "com.example.reader", ClipboardPromptContent.Clear) { true }
        assertFalse(gate.live(late))
        assertEquals(0, failures)
    }
}
