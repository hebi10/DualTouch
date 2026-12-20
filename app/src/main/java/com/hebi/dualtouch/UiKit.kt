package com.hebi.dualtouch

import android.content.Context
import android.app.Activity
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.FrameLayout
import android.widget.TextView

class UiPalette(context: Context) {
    private val dark =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    val background = if (dark) 0xFF101216.toInt() else 0xFFF4F5F8.toInt()
    val surface = if (dark) 0xFF1C1F25.toInt() else Color.WHITE
    val inset = if (dark) 0xFF2A2E36.toInt() else 0xFFEBEEF3.toInt()
    val text = if (dark) 0xFFF5F6FA.toInt() else 0xFF151B29.toInt()
    val secondary = if (dark) 0xFFBEC5D1.toInt() else 0xFF545E70.toInt()
    val line = if (dark) 0xFF3D424D.toInt() else 0xFFD9DEE6.toInt()
    val actionLine = if (dark) 0xFF727A8B.toInt() else 0xFFB5BDCB.toInt()
    val button = if (dark) 0xFFF0F3F9.toInt() else 0xFF141A28.toInt()
    val buttonText = if (dark) 0xFF111622.toInt() else Color.WHITE
    val success = if (dark) 0xFF77E3AC.toInt() else 0xFF08673F.toInt()
    val warning = if (dark) 0xFFFFBA72.toInt() else 0xFFA23E00.toInt()
    val danger = if (dark) 0xFFFFA2A2.toInt() else 0xFFB5202C.toInt()
    val stopFill = 0xFFBD2031.toInt()

    /** Opaque so that the same status stays readable over other apps. */
    fun tint(color: Int): Int {
        val percent = if (dark) 14 else 8
        fun blend(base: Int, accent: Int) = base + (accent - base) * percent / 100
        return Color.rgb(blend(Color.red(surface), Color.red(color)),
            blend(Color.green(surface), Color.green(color)), blend(Color.blue(surface), Color.blue(color)))
    }
}

object UiKit {
    data class PanePair(
        val row: LinearLayout,
        val primary: LinearLayout,
        val secondary: LinearLayout,
    )

    fun panePair(context: Context, gapDp: Int = 24, primaryWeight: Float = 0.46f): PanePair {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBaselineAligned(false)
        }
        val primary = column(context)
        val secondary = column(context)
        row.addView(primary, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, primaryWeight,
        ).apply { marginEnd = dp(context, gapDp) })
        row.addView(secondary, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f - primaryWeight,
        ))
        return PanePair(row, primary, secondary)
    }

    fun applySystemBarAppearance(activity: Activity) {
        val dark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        activity.window.insetsController?.setSystemBarsAppearance(if (dark) 0 else mask, mask)
    }

    fun applyWindowInsets(scroll: ScrollView) {
        // Keep scrolling text and controls out of transparent system bars.
        scroll.clipToPadding = true
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            val systemBars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(
                systemBars.left, systemBars.top, systemBars.right, systemBars.bottom
            )
            insets
        }
    }

    fun centeredScrollContent(
        activity: Activity,
        scroll: ScrollView,
        spec: AdaptiveSpec,
        maxReadingWidth: Boolean = false,
    ): LinearLayout {
        val content = column(activity, spec.innerPaddingDp)
        val frame = FrameLayout(activity)
        val width = if (maxReadingWidth) {
            spec.contentWidthForReadingDp
        } else {
            spec.contentWidthDp
        }
        frame.addView(content, FrameLayout.LayoutParams(
            dp(activity, width),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ))
        scroll.addView(frame, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        return content
    }

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun shape(fill: Int, stroke: Int? = null, radius: Float = 0f) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = radius
            if (stroke != null) setStroke(1, stroke)
        }

    fun rounded(context: Context, fill: Int, radiusDp: Int = 12, stroke: Int? = null) =
        shape(fill, radius = dp(context, radiusDp).toFloat()).apply {
            if (stroke != null) setStroke(dp(context, 1).coerceAtLeast(1), stroke)
        }

    private fun rippleColor(foreground: Int) =
        ColorStateList.valueOf((foreground and 0x00FFFFFF) or 0x28000000)

    fun rowFeedback(context: Context, palette: UiPalette) =
        RippleDrawable(rippleColor(palette.text), null, rounded(context, Color.WHITE))

    fun column(context: Context, padding: Int = 0) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val d = dp(context, padding)
        setPadding(d, d, d, d)
    }

    fun text(
        context: Context,
        palette: UiPalette,
        value: String,
        sp: Float = 15f,
        bold: Boolean = false,
        secondary: Boolean = false,
    ) = TextView(context).apply {
        text = value
        textSize = sp
        setTextColor(if (secondary) palette.secondary else palette.text)
        setLineSpacing(dp(context, 3).toFloat(), 1f)
        if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
    }

    fun action(context: Context, palette: UiPalette, label: String, primary: Boolean = true, radiusDp: Int = 12) =
        Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            minHeight = dp(context, 52)
            setPadding(dp(context, 12), dp(context, 8),
                dp(context, 12), dp(context, 8))
            styleAction(this, palette, primary, radiusDp = radiusDp)
        }

    fun styleAction(button: Button, palette: UiPalette, primary: Boolean, danger: Boolean = false, radiusDp: Int = 12) {
        val context = button.context
        val normal = if (danger) palette.stopFill else if (primary) palette.button else palette.surface
        val foreground = if (danger) Color.WHITE else if (primary) palette.buttonText else palette.text
        val stroke = if (primary || danger) null else palette.actionLine
        val disabled = intArrayOf(-android.R.attr.state_enabled)
        val default = intArrayOf()
        button.background = StateListDrawable().apply {
            addState(disabled, rounded(context, palette.inset, radiusDp))
            addState(default, RippleDrawable(rippleColor(foreground),
                rounded(context, normal, radiusDp, stroke), null))
        }
        button.setTextColor(ColorStateList(arrayOf(disabled, default), intArrayOf(palette.secondary, foreground)))
        button.stateListAnimator = null
    }

    fun toolbar(context: Context, palette: UiPalette, title: String, back: (() -> Unit)? = null, trailing: String? = null, onTrailing: (() -> Unit)? = null, trailingIcon: LineIcon? = null, stackTrailing: Boolean = false): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 48)
        }
        if (back != null) {
            val button = android.widget.ImageButton(context).apply {
                contentDescription = "뒤로가기"
                setImageDrawable(icon(context, LineIcon.BACK, palette.text))
                scaleType = android.widget.ImageView.ScaleType.CENTER
                background = rowFeedback(context, palette)
                stateListAnimator = null
                setOnClickListener { back() }
            }
            row.addView(button, LinearLayout.LayoutParams(dp(context, 48), dp(context, 48)).apply { marginEnd = dp(context, 4) })
        }
        row.addView(text(context, palette, title, 24f, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (trailing != null && onTrailing != null) {
            val button = action(context, palette, trailing, primary = false, radiusDp = 24).apply {
                textSize = 13f
                minHeight = dp(context, 48)
                minimumHeight = dp(context, 48)
                minimumWidth = dp(context, 48)
                if (trailingIcon != null) {
                    setCompoundDrawablesRelativeWithIntrinsicBounds(icon(context, trailingIcon, palette.text, 18), null, null, null)
                    compoundDrawablePadding = dp(context, 6)
                }
                setOnClickListener { onTrailing() }
            }
            if (stackTrailing) {
                return column(context).apply {
                    add(this, row)
                    add(this, button, topDp = 8)
                }
            }
            row.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(context, 8) })
        }
        return row
    }

    fun icon(context: Context, kind: LineIcon, color: Int, sizeDp: Int = 24) =
        UiLineIcon(kind, color, dp(context, sizeDp))

    fun iconView(context: Context, kind: LineIcon, color: Int, sizeDp: Int = 24) =
        android.widget.ImageView(context).apply {
            setImageDrawable(icon(context, kind, color, sizeDp))
            scaleType = android.widget.ImageView.ScaleType.CENTER
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

    fun add(
        parent: LinearLayout,
        child: android.view.View,
        topDp: Int = 0,
        bottomDp: Int = 0,
    ) {
        parent.addView(child, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(parent.context, topDp)
            bottomMargin = dp(parent.context, bottomDp)
        })
    }

    fun sectionHeader(context: Context, palette: UiPalette, heading: String) =
        text(context, palette, heading, 18f, true).apply { isAccessibilityHeading = true }

    fun card(context: Context, palette: UiPalette, padding: Int = 16) =
        column(context, padding).apply { background = rounded(context, palette.surface, 16, palette.line) }

    fun centeredLabel(context: Context, value: String, color: Int, sizeSp: Float = 13f) =
        TextView(context).apply {
            text = value
            textSize = sizeSp
            gravity = Gravity.CENTER
            setTextColor(color)
        }
}
