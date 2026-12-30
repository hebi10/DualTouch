package com.hebi.dualtouch

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import kotlin.math.cos
import kotlin.math.sin

enum class LineIcon {
    BACK, CHEVRON, GEAR, ACCESSIBILITY, FLOATING, SPLIT, BOOK, INFO, WARNING, SHIELD, WARNING_BADGE, CHECK_BADGE,
    LINK, CHECK, SYNC, SYNC_BUSY, PAUSE, SEARCH, MORE, CLOCK, TARGET, EXPAND, INSET,
}

class UiLineIcon(private val kind: LineIcon, private val color: Int, private val size: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.8f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private var opacity = 255
    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size
    override fun setAlpha(alpha: Int) { opacity = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Suppress("DEPRECATION")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    private fun path(canvas: Canvas, vararg coordinates: Float, close: Boolean = false) {
        val outline = Path()
        outline.moveTo(coordinates[0], coordinates[1])
        var i = 2
        while (i < coordinates.size) {
            outline.lineTo(coordinates[i], coordinates[i + 1])
            i += 2
        }
        if (close) outline.close()
        canvas.drawPath(outline, paint)
    }

    override fun draw(canvas: Canvas) {
        canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
        paint.color = color
        paint.alpha = opacity
        paint.style = Paint.Style.STROKE
        when (kind) {
            LineIcon.BACK -> {
                path(canvas, 11f, 5f, 4f, 12f, 11f, 19f)
                canvas.drawLine(4f, 12f, 20f, 12f, paint)
            }
            LineIcon.CHEVRON -> path(canvas, 9f, 6f, 15f, 12f, 9f, 18f)
            LineIcon.LINK -> {
                canvas.rotate(-45f, 12f, 12f)
                repeat(2) {
                    canvas.drawArc(1f, 7.5f, 10f, 16.5f, 90f, 180f, false, paint)
                    canvas.drawLine(5.5f, 7.5f, 10f, 7.5f, paint)
                    canvas.drawLine(5.5f, 16.5f, 10f, 16.5f, paint)
                    canvas.rotate(180f, 12f, 12f)
                }
                canvas.drawLine(7.5f, 12f, 16.5f, 12f, paint)
            }
            LineIcon.CHECK -> path(canvas, 4f, 12.5f, 9.5f, 18f, 20f, 6.5f)
            LineIcon.SYNC, LineIcon.SYNC_BUSY -> {
                repeat(2) {
                    canvas.drawArc(3.5f, 3.5f, 20.5f, 20.5f, 202f, 136f, false, paint)
                    path(canvas, 14.8f, 8.8f, 20f, 8.8f, 20f, 3.6f)
                    canvas.rotate(180f, 12f, 12f)
                }
                if (kind == LineIcon.SYNC_BUSY) {
                    paint.style = Paint.Style.FILL
                    canvas.drawCircle(12f, 12f, 2.2f, paint)
                }
            }
            LineIcon.PAUSE -> {
                paint.style = Paint.Style.FILL
                canvas.drawRoundRect(5.5f, 4f, 10f, 20f, 1.5f, 1.5f, paint)
                canvas.drawRoundRect(14f, 4f, 18.5f, 20f, 1.5f, 1.5f, paint)
            }
            LineIcon.SEARCH -> {
                canvas.drawCircle(10f, 10f, 7f, paint)
                canvas.drawLine(15f, 15f, 21f, 21f, paint)
            }
            LineIcon.MORE -> {
                paint.style = Paint.Style.FILL
                repeat(3) { canvas.drawCircle(5f + it * 7f, 12f, 1.8f, paint) }
            }
            LineIcon.CLOCK -> {
                canvas.drawCircle(12f, 12f, 9f, paint)
                path(canvas, 12f, 7f, 12f, 12f, 16f, 14f)
            }
            LineIcon.TARGET -> {
                canvas.drawCircle(12f, 12f, 7f, paint)
                canvas.drawCircle(12f, 12f, 2f, paint)
                repeat(4) {
                    canvas.drawLine(12f, 2f, 12f, 5f, paint)
                    canvas.rotate(90f, 12f, 12f)
                }
            }
            LineIcon.EXPAND -> {
                path(canvas, 8f, 7f, 3f, 12f, 8f, 17f)
                canvas.drawLine(3f, 12f, 21f, 12f, paint)
                path(canvas, 16f, 7f, 21f, 12f, 16f, 17f)
            }
            LineIcon.INSET -> {
                path(canvas, 3f, 7f, 8f, 12f, 3f, 17f)
                canvas.drawPoint(12f, 12f, paint)
                path(canvas, 21f, 7f, 16f, 12f, 21f, 17f)
            }
            LineIcon.GEAR -> {
                val teeth = Path()
                for (i in 0 until 32) {
                    val radius = if (i % 4 == 1 || i % 4 == 2) 10f else 8f
                    val angle = i * Math.PI / 16.0
                    val x = 12f + radius * cos(angle).toFloat()
                    val y = 12f + radius * sin(angle).toFloat()
                    if (i == 0) teeth.moveTo(x, y) else teeth.lineTo(x, y)
                }
                teeth.close()
                canvas.drawPath(teeth, paint)
                canvas.drawCircle(12f, 12f, 3.3f, paint)
            }
            LineIcon.ACCESSIBILITY -> {
                canvas.drawCircle(12f, 4.5f, 2.1f, paint)
                path(canvas, 3f, 9f, 12f, 10f, 21f, 9f)
                path(canvas, 12f, 10f, 12f, 15f, 8f, 21f)
                path(canvas, 12f, 15f, 16f, 21f)
            }
            LineIcon.FLOATING -> {
                path(canvas, 8f, 3f, 20f, 3f, 20f, 16f)
                canvas.drawRoundRect(3f, 8f, 16f, 21f, 1f, 1f, paint)
            }
            LineIcon.SPLIT -> {
                canvas.drawRoundRect(3f, 4f, 21f, 20f, 1f, 1f, paint)
                canvas.drawLine(12f, 4f, 12f, 20f, paint)
            }
            LineIcon.BOOK -> {
                path(canvas, 3f, 5f, 7f, 4f, 12f, 6f, 17f, 4f, 21f, 5f, 21f, 19f, 17f, 18f, 12f, 20f, 7f, 18f, 3f, 19f, close = true)
                canvas.drawLine(12f, 6f, 12f, 20f, paint)
            }
            LineIcon.INFO -> {
                canvas.drawCircle(12f, 12f, 9f, paint)
                canvas.drawLine(12f, 11f, 12f, 17f, paint)
                canvas.drawPoint(12f, 7.5f, paint)
            }
            LineIcon.WARNING -> {
                path(canvas, 12f, 3f, 22f, 21f, 2f, 21f, close = true)
                canvas.drawLine(12f, 9f, 12f, 14f, paint)
                canvas.drawPoint(12f, 17.5f, paint)
            }
            LineIcon.SHIELD -> {
                path(canvas, 12f, 3f, 21f, 7f, 19.5f, 15.5f, 16f, 19f, 12f, 22f, 8f, 19f, 4.5f, 15.5f, 3f, 7f, close = true)
            }
            LineIcon.WARNING_BADGE, LineIcon.CHECK_BADGE -> {
                paint.style = Paint.Style.FILL
                canvas.drawCircle(12f, 12f, 11f, paint)
                paint.color = AppearanceRules.readableTextColor(color)
                paint.alpha = opacity
                paint.style = Paint.Style.STROKE
                if (kind == LineIcon.WARNING_BADGE) {
                    canvas.drawLine(12f, 6f, 12f, 13f, paint)
                    canvas.drawPoint(12f, 17f, paint)
                } else {
                    path(canvas, 6.5f, 12f, 10.5f, 16f, 18f, 8f)
                }
            }
        }
        canvas.restore()
    }
}
