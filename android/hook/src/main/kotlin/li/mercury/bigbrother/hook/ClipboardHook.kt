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

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.os.Binder
import android.os.SystemClock
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Chain
import li.mercury.bigbrother.hook.ClipboardConsent.Request
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/** Resolve the whole contract before activating any interception. */
internal class ClipboardHook(
    private val health: SandboxHook.Health,
    private val list: SandboxList,
    private val gate: ClipboardConsent,
    private val onChoice: () -> Unit,
    private val watching: () -> Boolean,
) {
    private val checkingPresence = ThreadLocal<Boolean>()
    private val pending = ThreadLocal<Delivery>()
    private val writeApplied = ThreadLocal<Boolean>()
    private lateinit var api: ClipboardApi

    @Volatile private var prompt: ClipboardPrompt? = null
    private lateinit var paste: ClipboardPaste
    private lateinit var pasteButton: PasteButton
    private val pasteFailed = AtomicBoolean()

    fun install(module: XposedInterface, loader: ClassLoader): Boolean {
        api = ClipboardApi(loader)
        installPaste(module)
        module.hook(api.write).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(Callback(::changed))
        // An exception before the framework grants URIs must reach our own synchronous caller.
        module.hook(api.owner).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept(Callback(::owner))
        for (method in api.probes) module.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(Callback { probe(it, method) })
        module.hook(api.read).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept(Callback(::read))
        module.hook(api.setClip).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept(Callback(::writeClip))
        module.hook(api.clearClip).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept(Callback(::clearClip))
        installBack(module) { module.hook(api.backNavigation()).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(Callback { back(it) }) }
        installBack(module) {
            // Only observe actions Android has already classified as Back.
            val (method, gesture) = api.backKey()
            module.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(Callback { back(it, gesture) })
        }
        prompt = ClipboardPrompt(gate, module.moduleApplicationInfo.packageName) { fail() }
        return true
    }

    private fun installPaste(module: XposedInterface) {
        // If pasting breaks, its apps keep an empty clipboard, and Ask goes on working.
        val failed = {
            if (pasteFailed.compareAndSet(false, true)) runCatching { module.log(Log.ERROR, "BigBrother", "could not offer a paste") }
        }
        val offers = PasteOffers(SystemClock::elapsedRealtime)
        val screen = object : PasteButton.Screen {
            override fun ui() = api.ui()
            override fun inFront(recipient: ClipboardPolicy) = this@ClipboardHook.inFront(recipient)
            override fun keyboardHeight() = api.keyboardHeight()
            override fun announce(uid: Int) = api.announce(uid)
            override fun pressPaste(uid: Int) = api.pressPaste(uid)
        }
        pasteButton = PasteButton(offers, screen, module.moduleApplicationInfo.packageName, failed)
        paste = ClipboardPaste(api, offers, eligible = { chain, recipient -> eligible(chain, recipient, api.ui()) }, pasteButton::show, failed)
    }

    fun close() {
        gate.cancelActive()
        prompt?.close()
        if (::pasteButton.isInitialized) pasteButton.close()
    }

    private class Callback(private val call: (Chain) -> Any?) : XposedInterface.Hooker {
        override fun intercept(chain: Chain): Any? = call(chain)
    }

    private fun fail() {
        health.degrade("sandbox clipboard hook stopped")
        gate.cancelActive()
    }

    private inline fun installBack(module: XposedInterface, install: () -> Unit) {
        try {
            install()
        } catch (_: Throwable) {
            // Edge gestures and the timeout remain available on an incompatible build.
            runCatching { module.log(Log.WARN, "BigBrother", "clipboard Back callback unavailable") }
        }
    }

    // Let Android handle Back first. A late callback may only cancel its original question.
    private fun back(chain: Chain, gesture: Int? = null): Any? {
        val request = try {
            val current = gate.current()
            if (current != null && (gesture == null || chain.getArg(1) == gesture)) current else null
        } catch (_: Throwable) {
            fail()
            null
        }
        val result = chain.proceed()
        if (request != null) {
            try {
                gate.interruptWait(request)
            } catch (_: Throwable) {
                fail()
            }
        }
        return result
    }

    private fun changed(chain: Chain): Any? {
        if (prompt != null && health.active) {
            try {
                if (api.primary(chain.getArg(0))) {
                    gate.changed()
                    if (writeApplied.get() == false) writeApplied.set(true)
                }
            } catch (_: Throwable) {
                fail()
            }
        }
        return chain.proceed()
    }

    private fun policy(uid: Int): ClipboardPolicy? {
        if (prompt == null || !health.active || !watching()) return null
        return list.snapshot.clipboard(uid)
    }

    /** What an app writes is asked about only if its reads are. */
    private fun asked(uid: Int): ClipboardPolicy? = policy(uid)?.takeUnless { it.pasteOnly }

    private fun inFront(recipient: ClipboardPolicy): Boolean = api.focused(recipient.uid) &&
        !checkNotNull(api.ui().getSystemService(KeyguardManager::class.java)).isKeyguardLocked && policy(recipient.uid) == recipient

    private fun eligible(
        chain: Chain,
        recipient: ClipboardPolicy,
        ui: Context,
        pkgIndex: Int = 0,
        primary: Boolean = api.primaryRequest(chain),
    ): Boolean {
        val uid = recipient.uid
        val pkg = recipient.owner?.packageName ?: return false
        return uid in FIRST_APPLICATION_UID until PER_USER_RANGE &&
            chain.getArg(pkgIndex) == pkg && primary &&
            !checkNotNull(ui.getSystemService(KeyguardManager::class.java)).isKeyguardLocked &&
            ui.packageManager.getPackagesForUid(uid)?.singleOrNull() == pkg &&
            api.focused(uid) && api.defaultDevice(chain, uid) && policy(uid) == recipient
    }

    /** Preserve native permission and presence checks, but never return labels, extras or classifications. */
    private fun probe(chain: Chain, method: Method): Any? {
        val recipient = policy(Binder.getCallingUid()) ?: return chain.proceed()
        if (recipient.pasteOnly) return paste.probe(chain, method, recipient)
        val answer = chain.proceed()
        if (answer == null || answer == false || checkingPresence.get() == true) return answer
        return try {
            val supported = gate.decision(recipient.key, ClipboardOperation.READ)?.allowed != false &&
                eligible(chain, recipient, api.ui()) && api.preview(chain) != null
            if (answer is ClipDescription) {
                if (supported) ClipDescription("", arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN)) else null
            } else {
                supported
            }
        } catch (_: Throwable) {
            fail()
            answer
        }
    }

    private fun read(chain: Chain): Any? {
        val recipient = policy(Binder.getCallingUid()) ?: return chain.proceed()
        if (recipient.pasteOnly) return paste.read(chain, recipient)
        val window = prompt ?: return chain.proceed()
        if (gate.decision(recipient.key, ClipboardOperation.READ)?.allowed == false) return null
        val generation = gate.generation()
        val preview = try {
            preview(chain, recipient) ?: return null
        } catch (_: Throwable) {
            fail()
            return chain.proceed()
        }
        val request = gate.reserve(recipient, ClipboardOperation.READ, generation) ?: return null
        var delivered = false
        try {
            if (!gate.live(request) || policy(recipient.uid) != recipient) return null
            if (request.cached == null && !ask(chain, request, window, ClipboardPromptContent.Read(preview.text))) return null
            return deliver(chain, Delivery(request, preview)).also { delivered = it != null }
        } finally {
            val changed = gate.release(request, delivered)
            if (request.cached == null) window.dismiss(request)
            if (changed) runCatching { onChoice() }.onFailure { fail() }
        }
    }

    private fun writeClip(chain: Chain): Any? {
        val recipient = asked(Binder.getCallingUid()) ?: return chain.proceed()
        val window = prompt ?: return chain.proceed()
        // Let Android handle malformed null or empty ClipData with its standard exception.
        val clip = (chain.getArg(0) as? ClipData)?.takeIf { runCatching { it.itemCount }.getOrDefault(0) > 0 }
            ?: return chain.proceed()
        return handleWrite(chain, recipient, window, { writeContent(clip) }, pkgIndex = 1) {
            api.primaryWriteRequest(chain)
        }
    }

    private fun clearClip(chain: Chain): Any? {
        val recipient = asked(Binder.getCallingUid()) ?: return chain.proceed()
        val window = prompt ?: return chain.proceed()
        return handleWrite(chain, recipient, window, { ClipboardPromptContent.Clear }, pkgIndex = 0) {
            api.primaryRequest(chain)
        }
    }

    private fun handleWrite(
        chain: Chain,
        recipient: ClipboardPolicy,
        window: ClipboardPrompt,
        content: () -> ClipboardPromptContent,
        pkgIndex: Int,
        primaryCheck: () -> Boolean,
    ): Any? {
        if (gate.decision(recipient.key, ClipboardOperation.WRITE)?.allowed == false) return null
        val allowedToAsk = try {
            !api.holdsLock(chain) && eligible(chain, recipient, api.ui(), pkgIndex, primaryCheck())
        } catch (_: Throwable) {
            fail()
            return chain.proceed()
        }
        if (!allowedToAsk) return null
        val request = gate.reserve(recipient, ClipboardOperation.WRITE) ?: return null
        var delivered = false
        try {
            if (!gate.live(request) || policy(recipient.uid) != recipient) return null
            if (request.cached == null && !ask(chain, request, window, content(), pkgIndex, primaryCheck)) return null
            if (!request.commit()) return null
            val previous = writeApplied.get()
            writeApplied.set(false)
            try {
                chain.proceed()
                delivered = writeApplied.get() == true
            } finally {
                if (previous == null) writeApplied.remove() else writeApplied.set(previous)
            }
            return null
        } finally {
            val changed = gate.release(request, delivered)
            if (request.cached == null) window.dismiss(request)
            if (changed) runCatching { onChoice() }.onFailure { fail() }
        }
    }

    private fun preview(chain: Chain, recipient: ClipboardPolicy): ClipboardPreview? {
        if (!eligible(chain, recipient, api.ui())) return null
        checkingPresence.set(true)
        try {
            if (!api.present(chain)) return null
        } finally {
            checkingPresence.remove()
        }
        return api.preview(chain)
    }

    private fun ask(
        chain: Chain,
        r: Request,
        window: ClipboardPrompt,
        content: ClipboardPromptContent,
        pkgIndex: Int = 0,
        primaryCheck: () -> Boolean = { api.primaryRequest(chain) },
    ): Boolean = try {
        val recipient = r.policy
        val ui = api.ui()
        window.open(r, ui, checkNotNull(recipient.owner).packageName, content) { inFront(recipient) }
        gate.await(r) && eligible(chain, recipient, ui, pkgIndex, primaryCheck())
    } catch (_: Throwable) {
        // Once a question has started, never retry this request as an ordinary Android call.
        fail()
        false
    }

    private fun deliver(chain: Chain, delivery: Delivery): ClipData? {
        val previous = pending.get()
        pending.set(delivery)
        try {
            val answer = chain.proceed() ?: return null
            if (!delivery.request.committed || answer !== delivery.preview.clip) {
                fail()
                return null
            }
            return ClipData.newPlainText("", delivery.preview.text)
        } catch (_: Rejected) {
            return null
        } finally {
            if (previous == null) pending.remove() else pending.set(previous)
        }
    }

    /** Runs with mLock held. Never wait for UI, call another service or read files here. */
    private fun owner(chain: Chain): Any? {
        val d = pending.get() ?: return chain.proceed()
        val recipient = d.request.policy
        val permit = try {
            recipient.uid == Binder.getCallingUid() && api.matchesOwner(chain, recipient.uid, recipient.owner?.packageName) &&
                policy(recipient.uid) == recipient && api.unchanged(chain, d.preview) && d.request.commit()
        } catch (_: Throwable) {
            fail()
            false
        }
        if (!permit) throw Rejected()
        return chain.proceed()
    }

    // ClipboardService clears the clipboard on SecurityException. Only deliver catches this signal.
    private class Rejected : RuntimeException(null, null, false, false)

    private class Delivery(val request: Request, val preview: ClipboardPreview)
}
