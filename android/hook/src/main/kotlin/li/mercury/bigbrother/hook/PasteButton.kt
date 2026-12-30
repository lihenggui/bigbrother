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
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.SystemClock
import android.text.TextUtils
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.Button
import li.mercury.bigbrother.hook.HookThreads.awaitEnd
import li.mercury.bigbrother.hook.PasteOffers.Offer

/** The button that pastes into an app, drawn by system_server on a looper of its own. */
internal class PasteButton(private val offers: PasteOffers, private val screen: Screen, private val module: String, private val failed: () -> Unit) {
    /** What the button needs of system_server. */
    interface Screen {
        fun ui(): Context

        /** Whether [recipient] is still the app the user looks at. */
        fun inFront(recipient: ClipboardPolicy): Boolean

        /** From the bottom of the screen, 0 without a keyboard. */
        fun keyboardHeight(): Int

        /** Tells the app that the clipboard changed. */
        fun announce(uid: Int)

        /** Has the focused text field of [uid] paste. */
        fun pressPaste(uid: Int)
    }

    // Guards the two below.
    private val lifecycle = Any()
    private var started: Handler? = null
    private var closed = false

    // Only the looper uses what is on the screen.
    private var shown: Offer? = null
    private var view: View? = null

    fun show(offer: Offer) {
        val posted = after(0, offer) {
            val ui = screen.ui()
            val app = checkNotNull(offer.recipient.owner).packageName
            // Many apps read the clipboard as they open, when nobody asked for a paste.
            if (cameForward(ui, app) || !offers.live(offer) || !screen.inFront(offer.recipient)) return@after offers.drop(offer)
            display(offer, ui, texts(ui).get("clipboard_paste", appLabel(ui, app))) { tapped(offer, ui) }
            watch(offer, SystemClock.uptimeMillis() + PasteOffers.SHOWN_MS)
        }
        if (!posted) offers.drop(offer)
    }

    /** Takes the button away and ends the looper. */
    fun close() {
        val handler = synchronized(lifecycle) {
            closed = true
            started
        } ?: return
        handler.post {
            try {
                remove()
            } finally {
                handler.looper.quit()
            }
        }
        handler.looper.thread.awaitEnd()
    }

    /** The looper starts with the first button. Null once closed. */
    private fun handler(): Handler? = synchronized(lifecycle) {
        if (closed) return null
        started ?: HookThreads.handlerThread("BigBrother paste") { failed() }.run {
            start()
            Handler(looper).also { started = it }
        }
    }

    private fun after(delay: Long, offer: Offer, block: () -> Unit): Boolean = handler()?.postDelayed({ protect(offer, block) }, delay) == true

    private fun protect(offer: Offer, block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            offers.drop(offer)
            // The window may be the part that failed.
            runCatching(::remove)
            failed()
        }
    }

    @SuppressLint("MissingPermission") // system_server has it.
    private fun cameForward(ui: Context, app: String): Boolean {
        val now = System.currentTimeMillis()
        val events = checkNotNull(ui.getSystemService(UsageStatsManager::class.java)).queryEvents(now - SETTLED_MS, now + 1) ?: return false
        val event = UsageEvents.Event()
        while (events.getNextEvent(event)) if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED && event.packageName == app) return true
        return false
    }

    private fun watch(offer: Offer, until: Long) {
        after(TICK_MS, offer) {
            if (shown !== offer || offer.granted) return@after
            if (SystemClock.uptimeMillis() < until && offers.live(offer) && screen.inFront(offer.recipient)) watch(offer, until) else ignored(offer)
        }
    }

    private fun ignored(offer: Offer) {
        remove()
        offers.ignore(offer)
    }

    private fun tapped(offer: Offer, ui: Context) {
        remove()
        if (!screen.inFront(offer.recipient) || !offers.grant(offer)) return offers.drop(offer)
        screen.announce(offer.recipient.uid)
        after(ANNOUNCED_MS, offer) { press(offer, ui) }
    }

    private fun press(offer: Offer, ui: Context) {
        if (!offers.live(offer) || !screen.inFront(offer.recipient)) return
        screen.pressPaste(offer.recipient.uid)
        // An app's own paste button is no text field and takes no key, but may read the text now.
        after(KEY_MS, offer) {
            if (offers.used(offer) || !offers.live(offer) || !screen.inFront(offer.recipient)) return@after
            display(offer, ui, texts(ui).get("clipboard_paste_again"), onTap = null)
            watchGranted(offer)
        }
    }

    private fun watchGranted(offer: Offer) {
        after(TICK_MS, offer) {
            if (shown !== offer) return@after
            if (offers.used(offer) || !offers.live(offer) || !screen.inFront(offer.recipient)) remove() else watchGranted(offer)
        }
    }

    private fun display(offer: Offer, ui: Context, label: String, onTap: (() -> Unit)?) {
        remove()
        val button = PasteButtonView(ContextThemeWrapper(ui, android.R.style.Theme_DeviceDefault_DayNight), label) {
            // Typing or scrolling on is an answer too.
            if (onTap != null && shown === offer) protect(offer) { ignored(offer) }
        }
        if (onTap != null) button.setOnClickListener { if (shown === offer) protect(offer, onTap) }
        val windows = checkNotNull(ui.getSystemService(WindowManager::class.java))
        windows.addView(button, layout(windows, button.margin))
        view = button
        shown = offer
    }

    private fun texts(ui: Context) = ModuleTexts(ui.createPackageContext(module, 0))

    private fun appLabel(ui: Context, app: String): String {
        val label = runCatching { ui.packageManager.run { getApplicationLabel(getApplicationInfo(app, 0)) } }.getOrNull()
        return sanitizeAppLabel(label, app)
    }

    @SuppressLint("NewApi")
    private fun layout(windows: WindowManager, margin: Int): LayoutParams {
        val bars = windows.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars()).bottom

        // Above the keyboard, and above every window an app can put on top of others.
        @Suppress("DEPRECATION")
        val type = LayoutParams.TYPE_SYSTEM_ERROR
        val flags = LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL or LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        return LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, type, flags, PixelFormat.TRANSLUCENT).apply {
            title = "BigBrother paste"
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            fitInsetsTypes = 0
            y = maxOf(bars, screen.keyboardHeight()) + margin
            windowAnimations = android.R.style.Animation_Toast
        }
    }

    private fun remove() {
        val old = view ?: return
        view = null
        shown = null
        checkNotNull(old.context.getSystemService(WindowManager::class.java)).removeViewImmediate(old)
    }

    private companion object {
        /** An app that reads the clipboard this soon after it opened was not asked to paste. */
        const val SETTLED_MS = 1_000L
        const val TICK_MS = 250L

        /** The app hears of the clip on another path than of the key, and has to hear of the clip first. */
        const val ANNOUNCED_MS = 100L

        /** Within this time a text field has read the clipboard for the key. */
        const val KEY_MS = 700L
    }
}

/** Takes no touch meant for what was there before it, and none through another window. */
@SuppressLint("ViewConstructor")
internal class PasteButtonView(context: Context, label: String, private val onOutside: () -> Unit) : Button(context, null, 0) {
    private val made = SystemClock.uptimeMillis()

    /** Room for the text field right above the keyboard. */
    val margin = dp(72)

    init {
        val palette = ClipboardPalette.resolve(context)
        text = label
        isAllCaps = false
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        maxLines = 1
        maxWidth = dp(320)
        minHeight = dp(48)
        minimumHeight = dp(48)
        ellipsize = TextUtils.TruncateAt.MIDDLE
        setPadding(dp(24), dp(12), dp(24), dp(12))
        setTextColor(palette.onPrimary)
        stateListAnimator = null
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        background = RippleDrawable(ColorStateList.valueOf(palette.ripple), pill(palette.primary), pill(Color.WHITE))
    }

    override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean {
        val covered = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
        return event.flags and covered == 0 && event.eventTime - made >= GRACE_MS
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_OUTSIDE) return super.dispatchTouchEvent(event)
        onOutside()
        return true
    }

    private fun pill(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(24).toFloat()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        const val GRACE_MS = 400L
    }
}
