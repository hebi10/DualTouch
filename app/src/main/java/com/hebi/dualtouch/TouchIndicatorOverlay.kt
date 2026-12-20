package com.hebi.dualtouch

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.os.SystemClock
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.os.Handler
import android.view.Display
import android.view.Surface
import android.view.SurfaceControl
import com.hebi.dualtouch.core.TapPoint
import com.hebi.dualtouch.core.TouchIndicator
import kotlin.math.ceil

/**
 * A small display layer, not a WindowManager window. It has no input channel or
 * accessibility nodes and cannot hide a real blocker from window inspection.
 */
internal class TouchIndicatorOverlay(
    private val service: AccessibilityService,
    private val handler: Handler,
) {
    private val state = TouchIndicator()
    private val density get() = service.resources.displayMetrics.density
    private var radius = 0
    private var layer: SurfaceControl? = null
    private var surface: Surface? = null
    private var ticket = 0L
    private var lastStyle: Boolean? = null
    private var hide: Runnable? = null
    private var playback: Runnable? = null
    private var enabled = false

    fun prepare(show: Boolean) {
        if (show != enabled || (show && layer == null)) start(show)
    }

    fun start(show: Boolean) {
        enabled = show
        clear()
        if (!show || layer != null) return
        try {
            radius = ceil(16 * density).toInt().coerceAtLeast(16)
            val sc = SurfaceControl.Builder().setName("DualTouch position")
                .setHidden(true).setOpaque(false).setFormat(PixelFormat.RGBA_8888)
                .setBufferSize(2 * radius, 2 * radius).build()
            layer = sc
            val output = Surface(sc)
            surface = output
            service.attachAccessibilityOverlayToDisplay(Display.DEFAULT_DISPLAY, sc)
            SurfaceControl.Transaction().use { it.setLayer(sc, 1).apply() }
            // Allocate the first buffer while hidden. A cold lockCanvas on the first
            // DOWN would delay the queued UP and spend its dispatch deadline.
            drawIndicator(output, confirmed = false)
        } catch (_: RuntimeException) {
            release()
        } catch (_: Surface.OutOfResourcesException) {
            release()
        }
    }

    fun begin() {
        clear()
        if (enabled) ticket = state.begin()
    }

    fun replay(path: Path, duration: Long) {
        if (!enabled || layer == null) return
        val id = ticket
        val startTime = SystemClock.uptimeMillis()
        val measure = PathMeasure(path, false)
        val pos = FloatArray(2)
        playback = object : Runnable {
            override fun run() {
                if (ticket != id || playback !== this) return
                val progress = ((SystemClock.uptimeMillis() - startTime).toFloat() / duration).coerceAtMost(1f)
                if (measure.getPosTan(progress * measure.length, pos, null)) show(TapPoint(pos[0], pos[1]))
                if (progress < 1f && playback === this) handler.postDelayed(this, 16L)
            }
        }.also { handler.post(it) }
    }

    private fun stopPlayback() {
        playback?.let(handler::removeCallbacks)
        playback = null
    }

    private fun drawIndicator(output: Surface, confirmed: Boolean) {
        val canvas = output.lockCanvas(null)
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                if (!confirmed) pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
            }
            val mid = radius.toFloat()
            paint.strokeWidth = 5f * density
            paint.color = 0xE61C2230.toInt()
            canvas.drawCircle(mid, mid, mid - 3f * density, paint)
            paint.strokeWidth = 2.5f * density
            paint.color = Color.WHITE
            canvas.drawCircle(mid, mid, mid - 3f * density, paint)
        } finally {
            output.unlockCanvasAndPost(canvas)
        }
        lastStyle = confirmed
    }

    fun show(point: TapPoint, confirmed: Boolean = false, finished: Boolean = false) {
        if (finished) stopPlayback()
        val sc = layer ?: return
        val id = ticket
        val frame = state.update(id, point, confirmed) ?: return
        try {
            if (lastStyle != confirmed) drawIndicator(surface ?: return, confirmed)
            SurfaceControl.Transaction().use {
                it.setPosition(sc, frame.point.x - radius, frame.point.y - radius)
                    .setVisibility(sc, true).apply()
            }
            if (finished) {
                hide?.let(handler::removeCallbacks)
                hide = Runnable { if (ticket == id) clear() }.also { handler.postDelayed(it, 600L) }
            }
        } catch (_: RuntimeException) {
            release()
        } catch (_: Surface.OutOfResourcesException) {
            release()
        }
    }

    fun clear() {
        stopPlayback()
        hide?.let(handler::removeCallbacks)
        hide = null
        if (!state.clear(ticket)) return
        val sc = layer ?: return
        runCatching { SurfaceControl.Transaction().use { it.setVisibility(sc, false).apply() } }
    }

    fun release() {
        clear()
        enabled = false
        lastStyle = null
        surface?.release()
        surface = null
        layer?.let { sc ->
            runCatching { SurfaceControl.Transaction().use { it.reparent(sc, null).apply() } }
            sc.release()
        }
        layer = null
    }
}
