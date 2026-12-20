package com.hebi.dualtouch.core

import kotlin.math.abs
import kotlin.math.max

internal enum class Contact { POSSIBLE, TAP, HELD, DRAG, INVALID }

/** A one-finger trace lives only until UP/CANCEL. Keep turns even on return to the origin. */
internal class GestureTracker(val origin: TapPoint, val downAt: Long, private val slop: Int) {
    private val points = arrayListOf(origin)
    private val sampleTimes = arrayListOf(downAt)
    private val pauses = arrayListOf(0L)
    private var lastAt = downAt
    private var lastMotion = downAt
    private var movingAt: Long? = null
    val route = DragDispatcher()
    val durationMs: Long get() = (lastMotion - (movingAt ?: downAt)).coerceAtLeast(40L)
    val latest: TapPoint get() = points.last()
    fun path(): List<TapPoint> = points.toList()

    fun replayPlan(replica: List<TapPoint>?): ReplayPlan? =
        ReplayPlan.create(path(), replica, sampleTimes, pauses, slop)

    fun record(point: TapPoint, time: Long, up: Boolean): Contact {
        if (!point.x.isFinite() || !point.y.isFinite() || time < lastAt) return Contact.INVALID
        if (movingAt == null && (abs(point.x - origin.x) > slop || abs(point.y - origin.y) > slop)) {
            // Initial stationary time must not open a context menu when the path is replayed.
            movingAt = max(lastAt, time - 80)
        }
        if (point != latest) {
            if (points.size > 1) {
                val a = points[points.lastIndex - 1]
                val b = points.last()
                val dx = b.x - a.x
                val dy = b.y - a.y
                val nx = point.x - b.x
                val ny = point.y - b.y
                if (time - sampleTimes[points.lastIndex - 1] < 64L &&
                    dx * ny == dy * nx && dx * nx + dy * ny > 0f) {
                    points.removeAt(points.lastIndex)
                    sampleTimes.removeAt(sampleTimes.lastIndex)
                    pauses.removeAt(pauses.lastIndex)
                }
            }
            // Bound memory without shortening a session or replacing an unsafe turn with a chord.
            if (points.size >= 8192) return Contact.INVALID
            val gap = time - lastMotion
            val pause = if (gap > 160L) max(lastAt - lastMotion, gap - 80L) else 0L
            pauses.add(pause.coerceAtMost((gap - 1L).coerceAtLeast(0L)))
            points.add(point)
            sampleTimes.add(time)
            lastMotion = time
        }
        lastAt = time
        return when {
            movingAt != null -> Contact.DRAG
            !up -> Contact.POSSIBLE
            time - downAt > 500L -> Contact.HELD
            else -> Contact.TAP
        }
    }
}

internal fun List<TapPoint>.mappedPath(from: ScreenRect, to: ScreenRect, inset: Float,
                                      offset: CalibrationOffset): List<TapPoint>? =
    map { CoordinateMapper.map(from, to, it.x, it.y, inset, offset) ?: return null }

/** Validate the pixels between samples too, including short crossings over excluded controls. */
internal inline fun List<TapPoint>.clearSegments(clear: (TapPoint) -> Boolean): Boolean {
    var last = firstOrNull()?.gesturePixel() ?: return false
    if (!clear(last)) return false
    for (i in 1..lastIndex) {
        val end = this[i].gesturePixel()
        val x = end.x - last.x
        val y = end.y - last.y
        val steps = max(abs(x), abs(y)).toInt()
        for (k in 1..steps) {
            val p = TapPoint(last.x + x * k / steps, last.y + y * k / steps)
            if (!clear(p.gesturePixel())) return false
        }
        last = end
    }
    return true
}
