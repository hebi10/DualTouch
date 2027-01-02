package com.hebi.dualtouch

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.widget.ImageButton
import com.hebi.dualtouch.core.ThumbStatus
import com.hebi.dualtouch.core.ThumbUiState

internal val ThumbStatus.icon: LineIcon
    get() = when (this) {
        ThumbStatus.CONNECT -> LineIcon.LINK
        ThumbStatus.READY -> LineIcon.CHECK
        ThumbStatus.RUNNING -> LineIcon.SYNC
        ThumbStatus.PROCESSING -> LineIcon.SYNC_BUSY
        ThumbStatus.PAUSED, ThumbStatus.RETRY -> LineIcon.PAUSE
        ThumbStatus.EXPIRED -> LineIcon.CLOCK
        ThumbStatus.ERROR -> LineIcon.WARNING
        ThumbStatus.CALIBRATING -> LineIcon.TARGET
        ThumbStatus.SEARCHING -> LineIcon.SEARCH
        ThumbStatus.APPROVING, ThumbStatus.PREPARING, ThumbStatus.WAITING -> LineIcon.MORE
        ThumbStatus.DRAG_FURTHER -> LineIcon.EXPAND
        ThumbStatus.MOVE_INWARD -> LineIcon.INSET
    }

/** One square touch target. The icon and timer rim are drawn inside that same window. */
internal class ThumbButton(context: Context, appearance: TouchAppearance, initial: ThumbStatus) :
    ImageButton(context, null, 0) {
    constructor(context: Context) : this(context, TouchAppearance(), ThumbStatus.CONNECT)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val density = resources.displayMetrics.density
    private var fill = appearance.thumbColor
    private var ink = AppearanceRules.readableTextColor(fill)
    private var icon = initial.icon
    private var remaining: Float? = null
    private var blockedLabel: String? = null

    init {
        scaleType = ScaleType.FIT_CENTER
        applyAppearance(appearance)
    }

    fun applyAppearance(appearance: TouchAppearance) {
        fill = appearance.thumbColor
        ink = AppearanceRules.readableTextColor(fill)
        alpha = appearance.thumbOpacityPercent / 100f
        val inset = UiKit.dp(context, appearance.thumbSizeDp) * 22 / 100
        setPadding(inset, inset, inset, inset)
        setImageDrawable(UiKit.icon(context, icon, ink))
    }

    fun showState(state: ThumbUiState) {
        if (blockedLabel != state.blockedSide?.label) {
            blockedLabel = state.blockedSide?.label
            invalidate()
        }
        if (stateDescription != state.label) stateDescription = state.label
        if (icon != state.status.icon) {
            icon = state.status.icon
            setImageDrawable(UiKit.icon(context, icon, ink))
        }
        if (remaining != state.remainingFraction) {
            remaining = state.remainingFraction
            invalidate()
        }
    }

    // The fill is painted here, so ImageView cannot infer the overlap from a background.
    override fun hasOverlappingRendering() = true

    override fun onDraw(canvas: Canvas) {
        val radius = minOf(width, height) / 2f
        val cx = width / 2f
        val cy = height / 2f
        paint.color = fill
        paint.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, radius, paint)
        paint.color = ink
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = if (remaining == null) density else 2.5f * density
        val rim = radius - paint.strokeWidth / 2f
        paint.alpha = if (remaining == null) 135 else 56
        canvas.drawCircle(cx, cy, rim, paint)
        remaining?.let { fraction ->
            paint.alpha = 255
            canvas.drawArc(cx - rim, cy - rim, cx + rim, cy + rim, -90f, 360f * fraction, false, paint)
        }
        val label = blockedLabel
        if (label == null) {
            super.onDraw(canvas)
        } else {
            // Keep the same footprint, hit target and countdown ring.
            paint.alpha = 255
            paint.style = Paint.Style.FILL
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = radius * 0.44f
            val baseline = cy - (paint.ascent() + paint.descent()) / 2f
            canvas.drawText(label, cx, baseline - radius * 0.26f, paint)
            canvas.drawText("차단", cx, baseline + radius * 0.26f, paint)
        }
    }
}
