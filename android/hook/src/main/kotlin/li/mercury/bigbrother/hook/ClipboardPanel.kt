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

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Bottom-anchored floating consent sheet rendered inside `system_server` with pure framework views.
 * Kept as a single touch surface so no popup or dropdown can steal focus from the waiting reader.
 */
internal class ClipboardPanel(
    private val context: Context,
    private val labels: ClipboardLabels,
    preview: String?,
    canRemember: Boolean,
    appIcon: Drawable? = null,
    previewMuted: Boolean = false,
    private val decide: (Boolean, Remember) -> Unit,
) {
    private val density = context.resources.displayMetrics.density
    private val palette = ClipboardPalette.resolve(context)
    private val segments = mutableMapOf<Remember, Pair<TextView, GradientDrawable>>()
    private var duration = Remember.ONCE
    private val denyButton: Button

    private fun dp(value: Int) = (value * density + 0.5f).toInt()

    private val card: LinearLayout

    init {
        denyButton = actionButton(labels.deny, allow = false)
        card = buildCard(preview, previewMuted, canRemember, appIcon)
    }

    val view: FrameLayout = buildRootContainer()

    fun setCountdown(label: String) {
        if (denyButton.text != label) denyButton.text = label
    }

    fun animateIn() {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        card.translationY = dp(24).toFloat()
        card.alpha = 0f
        card.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(ENTRANCE_MS)
            .setInterpolator(DecelerateInterpolator(2f))
            .start()
    }

    fun cancelAnimations() {
        card.animate().cancel()
    }

    private fun buildRootContainer(): FrameLayout = object : FrameLayout(context) {
        private var edge = false

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            // Predictive Back takes the touch stream away from this non-focusable window.
            // Only a gesture starting in the outer margin can dismiss the question.
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val left = maxOf(paddingLeft, dp(EDGE_MARGIN_DP))
                    val right = maxOf(paddingRight, dp(EDGE_MARGIN_DP))
                    edge = event.x < left || event.x >= width - right
                }

                MotionEvent.ACTION_UP -> edge = false
            }
            val handled = super.dispatchTouchEvent(event)
            if (edge && event.actionMasked == MotionEvent.ACTION_CANCEL) {
                edge = false
                decide(false, Remember.ONCE)
            }
            return handled
        }
    }.apply {
        filterTouchesWhenObscured = true
        isClickable = true
        val side = dp(OUTER_MARGIN_DP)
        setPadding(side, dp(TOP_MARGIN_DP), side, side)
        setOnApplyWindowInsetsListener { v, insets ->
            applySystemInsets(v, insets)
            insets
        }
        val scrollWrapper = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(card, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
        }
        addView(
            scrollWrapper,
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL),
        )
    }

    @SuppressLint("NewApi")
    private fun applySystemInsets(view: View, insets: WindowInsets) {
        val side = dp(OUTER_MARGIN_DP)
        val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        view.setPadding(
            side + bars.left,
            dp(TOP_MARGIN_DP) + bars.top,
            side + bars.right,
            side + bars.bottom,
        )
    }

    private fun buildCard(preview: String?, previewMuted: Boolean, canRemember: Boolean, appIcon: Drawable?): LinearLayout = MaxWidthLinearLayout(context, dp(MAX_SHEET_WIDTH_DP)).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(16))
        background = rounded(
            color = palette.surface,
            radius = 28,
            strokeWidth = if (palette.isDark) dp(1) else 0,
            strokeColor = palette.outlineVariant,
        )
        elevation = dp(8).toFloat()
        isClickable = true
        addView(buildHeader(appIcon), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        if (preview != null) {
            addView(
                buildPreviewBox(preview, previewMuted),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) },
            )
        }
        if (canRemember) {
            addView(
                buildDurationBar(),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) },
            )
        }
        addView(
            buildActionRow(),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) },
        )
    }

    private fun buildHeader(appIcon: Drawable?): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(buildIconView(appIcon), LinearLayout.LayoutParams(dp(ICON_SIZE_DP), dp(ICON_SIZE_DP)))
        addView(
            textView(labels.title, 16f, palette.onSurface).apply {
                typeface = MEDIUM_TYPEFACE
                maxLines = 4
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(dp(2).toFloat(), 1f)
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12) },
        )
    }

    private fun buildIconView(appIcon: Drawable?): View {
        val radius = dp(10).toFloat()
        if (appIcon != null) {
            return ImageView(context).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageDrawable(appIcon)
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, radius)
                    }
                }
            }
        }
        val initial = labels.appName.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"
        return textView(initial, 16f, palette.segmentSelectedText).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            gravity = Gravity.CENTER
            typeface = MEDIUM_TYPEFACE
            background = rounded(palette.segmentSelected, 10)
        }
    }

    private fun buildPreviewBox(preview: String, muted: Boolean): View {
        val textColor = if (muted) palette.onSurfaceVariant else palette.onSurface
        val previewText = textView(preview, 14f, textColor).apply {
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            setLineSpacing(dp(3).toFloat(), 1f)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveEnabled = false
        }
        val scroller = MaxHeightScrollView(context, dp(MAX_PREVIEW_HEIGHT_DP)).apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = true
            isFillViewport = false
            addView(previewText, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        return FrameLayout(context).apply {
            background = rounded(palette.surfaceHigh, 16)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            addView(scroller, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun buildDurationBar(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(palette.surfaceHigh, 24)
        val inset = dp(3)
        setPadding(inset, inset, inset, inset)
        for (choice in Remember.entries) {
            val fill = rounded(Color.TRANSPARENT, 21)
            val segment = buildSegment(choice, fill)
            segments[choice] = segment to fill
            addView(segment, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        updateDurationSelection()
    }

    @SuppressLint("NewApi")
    private fun buildSegment(choice: Remember, fill: GradientDrawable): TextView = TextView(context).apply {
        text = labels.duration(choice)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        minHeight = dp(48)
        setPadding(dp(4), dp(6), dp(4), dp(6))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, TypedValue.COMPLEX_UNIT_SP)
        background = RippleDrawable(ColorStateList.valueOf(palette.ripple), fill, rounded(Color.WHITE, 21))
        isClickable = true
        filterTouchesWhenObscured = true
        isSaveEnabled = false
        setOnClickListener {
            if (duration != choice) {
                duration = choice
                updateDurationSelection()
            }
        }
    }

    private fun updateDurationSelection() {
        for ((choice, pair) in segments) {
            val (segment, fill) = pair
            val selected = choice == duration
            segment.isSelected = selected
            segment.typeface = if (selected) MEDIUM_TYPEFACE else Typeface.DEFAULT
            segment.setTextColor(if (selected) palette.segmentSelectedText else palette.onSurfaceVariant)
            fill.setColor(if (selected) palette.segmentSelected else Color.TRANSPARENT)
        }
    }

    private fun buildActionRow(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val allowButton = actionButton(labels.allow, allow = true)
        addView(denyButton, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
        addView(allowButton, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(5) })
    }

    @SuppressLint("NewApi")
    private fun actionButton(label: String, allow: Boolean): Button = Button(context, null, 0).apply {
        text = label
        isAllCaps = false
        typeface = MEDIUM_TYPEFACE
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setAutoSizeTextTypeUniformWithConfiguration(11, 14, 1, TypedValue.COMPLEX_UNIT_SP)
        stateListAnimator = null
        filterTouchesWhenObscured = true
        isSaveEnabled = false
        val fill = if (allow) palette.primary else palette.denyContainer
        val content = if (allow) palette.onPrimary else palette.onDenyContainer
        background = rippleRounded(fill, palette.ripple, 24)
        setTextColor(content)
        setOnClickListener { decide(allow, duration) }
    }

    private fun textView(value: String, sizeSp: Float, color: Int) = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
    }

    private fun rounded(color: Int, radius: Int, strokeWidth: Int = 0, strokeColor: Int = Color.TRANSPARENT) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (strokeWidth > 0) setStroke(strokeWidth, strokeColor)
    }

    private fun rippleRounded(fill: Int, rippleColor: Int, radius: Int): Drawable {
        val content = rounded(fill, radius)
        val mask = rounded(Color.WHITE, radius)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    private class MaxWidthLinearLayout(context: Context, private val maxWidthPx: Int) : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val mode = MeasureSpec.getMode(widthMeasureSpec)
            val size = MeasureSpec.getSize(widthMeasureSpec)
            val constrained = if (mode != MeasureSpec.UNSPECIFIED && size > maxWidthPx) {
                MeasureSpec.makeMeasureSpec(maxWidthPx, mode)
            } else {
                widthMeasureSpec
            }
            super.onMeasure(constrained, heightMeasureSpec)
        }
    }

    private class MaxHeightScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val size = MeasureSpec.getSize(heightMeasureSpec)
            val capped = if (mode == MeasureSpec.UNSPECIFIED) maxHeightPx else minOf(size, maxHeightPx)
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST))
        }
    }

    private companion object {
        const val OUTER_MARGIN_DP = 12
        const val TOP_MARGIN_DP = 16
        const val EDGE_MARGIN_DP = 16
        const val MAX_SHEET_WIDTH_DP = 420
        const val ICON_SIZE_DP = 36
        const val MAX_PREVIEW_HEIGHT_DP = 112
        const val ENTRANCE_MS = 220L
        val MEDIUM_TYPEFACE: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
}

/** Material 3 color tokens resolved from dynamic system colors on Android 12+ with tonal fallbacks. */
internal data class ClipboardPalette(
    val isDark: Boolean,
    val surface: Int,
    val surfaceHigh: Int,
    val onSurface: Int,
    val onSurfaceVariant: Int,
    val outlineVariant: Int,
    val primary: Int,
    val onPrimary: Int,
    val segmentSelected: Int,
    val segmentSelectedText: Int,
    val denyContainer: Int,
    val onDenyContainer: Int,
    val ripple: Int,
) {
    companion object {
        fun isDarkTheme(context: Context): Boolean = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

        fun resolve(context: Context): ClipboardPalette {
            val dark = isDarkTheme(context)
            return if (dark) resolveDark(context) else resolveLight(context)
        }

        private fun resolveLight(context: Context): ClipboardPalette = ClipboardPalette(
            isDark = false,
            surface = dynamic(context, android.R.color.system_neutral1_10, 0xFFF8F9FD.toInt()),
            surfaceHigh = dynamic(context, android.R.color.system_neutral1_50, 0xFFECEFF6.toInt()),
            onSurface = dynamic(context, android.R.color.system_neutral1_900, 0xFF191C22.toInt()),
            onSurfaceVariant = dynamic(context, android.R.color.system_neutral2_700, 0xFF454952.toInt()),
            outlineVariant = dynamic(context, android.R.color.system_neutral2_200, 0xFFC5C8D3.toInt()),
            primary = dynamic(context, android.R.color.system_accent1_600, 0xFF2858B8.toInt()),
            onPrimary = dynamic(context, android.R.color.system_accent1_0, Color.WHITE),
            segmentSelected = dynamic(context, android.R.color.system_accent2_100, 0xFFD9E3F8.toInt()),
            segmentSelectedText = dynamic(context, android.R.color.system_accent2_900, 0xFF131D30.toInt()),
            denyContainer = dynamic(context, android.R.color.system_accent2_100, 0xFFE2E8F4.toInt()),
            onDenyContainer = dynamic(context, android.R.color.system_accent2_900, 0xFF182235.toInt()),
            ripple = 0x1F000000,
        )

        private fun resolveDark(context: Context): ClipboardPalette = ClipboardPalette(
            isDark = true,
            surface = dynamic(context, android.R.color.system_neutral1_900, 0xFF1A1C22.toInt()),
            surfaceHigh = dynamic(context, android.R.color.system_neutral1_800, 0xFF262A33.toInt()),
            onSurface = dynamic(context, android.R.color.system_neutral1_100, 0xFFE3E6EE.toInt()),
            onSurfaceVariant = dynamic(context, android.R.color.system_neutral2_200, 0xFFC2C6D2.toInt()),
            outlineVariant = dynamic(context, android.R.color.system_neutral2_700, 0xFF424652.toInt()),
            primary = dynamic(context, android.R.color.system_accent1_200, 0xFFAFC6FF.toInt()),
            onPrimary = dynamic(context, android.R.color.system_accent1_800, 0xFF002D6F.toInt()),
            segmentSelected = dynamic(context, android.R.color.system_accent2_700, 0xFF39465D.toInt()),
            segmentSelectedText = dynamic(context, android.R.color.system_accent2_100, 0xFFD9E3F8.toInt()),
            denyContainer = dynamic(context, android.R.color.system_accent2_700, 0xFF323A4B.toInt()),
            onDenyContainer = dynamic(context, android.R.color.system_accent2_100, 0xFFDBE2F2.toInt()),
            ripple = 0x29FFFFFF,
        )

        @SuppressLint("NewApi")
        private fun dynamic(context: Context, resId: Int, fallback: Int): Int = runCatching { context.getColor(resId) }.getOrDefault(fallback)
    }
}

/** Resolve strings in the module context while the system supplies the window theme. */
internal class ClipboardLabels(
    val appName: String,
    val title: String,
    val allow: String,
    val deny: String,
    val duration: (Remember) -> String,
) {
    constructor(
        strings: Context,
        appName: String,
        content: ClipboardPromptContent = ClipboardPromptContent.Read(""),
    ) : this(
        appName = appName,
        title = strings.getString(
            when (content) {
                is ClipboardPromptContent.Read -> R.string.clipboard_request
                is ClipboardPromptContent.Write, ClipboardPromptContent.WriteSensitive -> R.string.clipboard_write_request
                ClipboardPromptContent.Clear -> R.string.clipboard_clear_request
            },
            appName,
        ),
        allow = strings.getString(R.string.clipboard_allow),
        deny = strings.getString(R.string.clipboard_deny),
        duration = { choice ->
            when (choice) {
                Remember.ONCE -> strings.getString(R.string.clipboard_once)
                Remember.HOUR -> strings.getString(R.string.clipboard_hour)
                Remember.ALWAYS -> strings.getString(R.string.clipboard_always)
                Remember.FIVE -> strings.getString(R.string.clipboard_minutes, choice.minutes)
            }
        },
    )
}
