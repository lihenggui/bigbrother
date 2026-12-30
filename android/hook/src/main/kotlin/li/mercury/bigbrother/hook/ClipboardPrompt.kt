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
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.Window
import android.view.WindowManager
import li.mercury.bigbrother.hook.ClipboardConsent.Request
import li.mercury.bigbrother.hook.HookThreads.awaitEnd

/** Own the window exclusively on a separate looper. A blocked reader may be its app's UI thread. */
internal class ClipboardPrompt(private val gate: ClipboardConsent, private val module: String, private val failed: () -> Unit) {
    private val started = lazy {
        val thread = HookThreads.handlerThread("BigBrother clipboard") { teardownOnCrash() }
        thread.start()
        Handler(thread.looper)
    }
    private val handler by started

    @Volatile
    private var closed = false
    private var consecutiveErrors = 0
    private var owner: Request? = null
    private var dialog: Dialog? = null
    private var activePanel: ClipboardPanel? = null
    private var unregister: (() -> Unit)? = null

    // RECEIVER_NOT_EXPORTED was added in API 33.
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun listen(r: Request, ui: Context) {
        // A broadcast already queued for a closed window must not affect its replacement.
        val leave = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                try {
                    if (owner === r) {
                        gate.cancel(r)
                        close(r)
                    }
                } catch (_: Throwable) {
                    failed()
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS).apply { addAction(Intent.ACTION_SCREEN_OFF) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ui.registerReceiver(leave, filter, null, handler, Context.RECEIVER_NOT_EXPORTED)
        } else {
            ui.registerReceiver(leave, filter, null, handler)
        }
        unregister = { ui.unregisterReceiver(leave) }
    }

    /** Closes an open question and ends the looper. */
    fun close() {
        closed = true
        if (!started.isInitialized()) return
        val looper = handler.looper
        // Quitting on the looper leaves no moment in which another question could open and stay.
        handler.post {
            try {
                owner?.let(::close)
            } finally {
                looper.quit()
            }
        }
        looper.thread.awaitEnd()
    }

    fun open(r: Request, ui: Context, recipient: String, content: ClipboardPromptContent, foreground: () -> Boolean) {
        if (closed) return gate.cancel(r)
        if (!handler.postAtTime({
                protect(r) {
                    if (gate.live(r) && foreground()) show(r, ui, recipient, content, foreground) else gate.cancel(r)
                }
            }, r, SystemClock.uptimeMillis())
        ) {
            gate.cancel(r)
            failed()
        }
    }

    fun dismiss(r: Request) {
        if (closed) return
        try {
            handler.removeCallbacksAndMessages(r)
            if (!handler.post {
                    try {
                        close(r)
                    } catch (_: Throwable) {
                        failed()
                    }
                }
            ) {
                failed()
            }
        } catch (_: Throwable) {
            failed()
        }
    }

    private inline fun protect(r: Request, block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            gate.cancel(r)
            close(r)
            // A transient display/configuration failure only cancels this request.
            if (++consecutiveErrors >= 3) failed()
        }
    }

    private data class AppIdentity(val label: String, val icon: Drawable?)

    private fun resolveAppIdentity(ui: Context, packageName: String): AppIdentity {
        val pm = ui.packageManager
        val appInfo = runCatching { pm.getApplicationInfo(packageName, 0) }.getOrNull()
        val label = appInfo?.let { info ->
            runCatching { pm.getApplicationLabel(info) }.getOrNull()
        }
        val icon = appInfo?.let { info ->
            rasterizeIcon(ui, info)
        }
        return AppIdentity(sanitizeAppLabel(label, packageName), icon)
    }

    /** Rasterizes an untrusted APK icon to a bounded bitmap so draw-time failures stay inside runCatching. */
    private fun rasterizeIcon(ui: Context, info: android.content.pm.ApplicationInfo): Drawable? = runCatching {
        val raw = ui.packageManager.getApplicationIcon(info)
        val size = (ICON_RASTER_DP * ui.resources.displayMetrics.density + 0.5f).toInt().coerceIn(32, 192)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        raw.setBounds(0, 0, size, size)
        raw.draw(canvas)
        BitmapDrawable(ui.resources, bitmap)
    }.getOrNull()

    @SuppressLint("NewApi", "MissingPermission")
    private fun show(r: Request, ui: Context, recipient: String, content: ClipboardPromptContent, foreground: () -> Boolean) {
        val texts = ModuleTexts(ui.createPackageContext(module, 0))
        val dark = ClipboardPalette.isDarkTheme(ui)
        val theme = if (dark) {
            android.R.style.Theme_DeviceDefault_Dialog_NoActionBar
        } else {
            android.R.style.Theme_DeviceDefault_Light_Dialog_NoActionBar
        }
        val question = Dialog(ui, theme)
        question.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val identity = resolveAppIdentity(ui, recipient)
        val (previewText, mutedPreview) = resolvePreview(texts, content)
        val panel = ClipboardPanel(
            context = question.context,
            labels = ClipboardLabels(texts, identity.label, content),
            preview = previewText,
            previewMuted = mutedPreview,
            canRemember = r.policy.key != null,
            appIcon = identity.icon,
        ) { allow, duration ->
            protect(r) {
                if (owner === r && gate.live(r) && foreground()) {
                    gate.answer(r, allow, duration)
                } else {
                    gate.cancel(r)
                }
                close(r)
            }
        }
        question.setContentView(panel.view)
        if (!gate.live(r)) return
        owner?.let(::close)
        owner = r
        dialog = question
        activePanel = panel
        question.setOnCancelListener { gate.cancel(r) }
        question.setOnDismissListener {
            if (owner === r) {
                gate.cancel(r)
                close(r)
            }
        }
        question.setCanceledOnTouchOutside(false)
        configureWindow(checkNotNull(question.window), dark)
        listen(r, ui)
        if (!gate.live(r)) return close(r)
        question.show()
        if (!gate.shown(r)) return close(r)
        panel.animateIn()
        consecutiveErrors = 0
        countdown(r, texts, panel, foreground)
    }

    @SuppressLint("NewApi", "MissingPermission")
    private fun configureWindow(window: Window, dark: Boolean) {
        window.apply {
            setType(WindowManager.LayoutParams.TYPE_SYSTEM_DIALOG)
            // An app waiting on its main thread cannot acknowledge a focus-loss event.
            // Cover the display so touches still never fall through to the waiting reader.
            addFlags(
                WindowManager.LayoutParams.FLAG_SECURE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            )
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            setDimAmount(if (dark) DARK_SCRIM_DIM else LIGHT_SCRIM_DIM)
            setHideOverlayWindows(true)
            setTitle("BigBrother clipboard")
            @Suppress("DEPRECATION")
            setDecorFitsSystemWindows(false)
            attributes = attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun countdown(r: Request, texts: ModuleTexts, panel: ClipboardPanel, foreground: () -> Boolean) {
        if (owner !== r) return
        val remaining = gate.remaining(r)
        if (remaining <= 0L || !gate.live(r) || !foreground()) {
            gate.cancel(r)
            return close(r)
        }
        val label = texts.get("clipboard_countdown", (remaining + 999L) / 1000L)
        panel.setCountdown(label)
        handler.postDelayed({ protect(r) { countdown(r, texts, panel, foreground) } }, r, minOf(250L, remaining))
    }

    /**
     * Runs synchronously on the failing looper thread before it exits so a
     * visible full-screen dialog is never left stranded after a crash.
     */
    private fun teardownOnCrash() {
        val active = owner
        if (active != null) {
            try {
                gate.cancel(active)
            } catch (_: Throwable) {
                // Continue tearing down the window even if gate cancellation throws.
            }
            try {
                close(active)
            } catch (_: Throwable) {
                // Best-effort cleanup before the looper exits.
            }
        }
        failed()
    }

    private fun close(r: Request) {
        if (owner !== r) return
        owner = null
        val stop = unregister
        unregister = null
        val panel = activePanel
        activePanel = null
        val previous = dialog
        dialog = null
        runCatching { panel?.cancelAnimations() }
        runCatching { handler.removeCallbacksAndMessages(r) }.onFailure { failed() }
        // The system may have already removed the receiver or detached the window.
        runCatching { stop?.invoke() }.onFailure { gate.cancel(r) }
        runCatching { previous?.dismiss() }.onFailure { gate.cancel(r) }
    }

    private fun resolvePreview(texts: ModuleTexts, content: ClipboardPromptContent): Pair<String?, Boolean> = when (content) {
        is ClipboardPromptContent.Read -> content.text to false

        is ClipboardPromptContent.Write -> if (content.text != null) {
            content.text to false
        } else {
            texts.get("clipboard_write_non_text") to true
        }

        ClipboardPromptContent.WriteSensitive -> texts.get("clipboard_write_sensitive") to true

        ClipboardPromptContent.Clear -> null to false
    }

    private companion object {
        const val LIGHT_SCRIM_DIM = 0.26f
        const val DARK_SCRIM_DIM = 0.40f
        const val ICON_RASTER_DP = 36
    }
}
