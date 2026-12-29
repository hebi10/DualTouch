package com.hebi.dualtouch.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal fun List<TapPoint>.mappedPath(from: ScreenRect, to: ScreenRect, inset: Float,
                                      offset: CalibrationOffset): List<TapPoint>? =
    map { CoordinateMapper.map(from, to, it.x, it.y, inset, offset) ?: return null }

// Android joins the integer vertices of a drag with straight lines. A diagonal
// can clip a corner between two consecutive samples even if both pixels are clear.
private fun ScreenRect.blocksStroke(from: TapPoint, to: TapPoint): Boolean {
    // Integer endpoints make this rejection valid for both raw and rounded positions.
    if (max(from.x, to.x) < left || min(from.x, to.x) >= right ||
        max(from.y, to.y) < top || min(from.y, to.y) >= bottom) return false
    val dx = (to.x - from.x).toDouble()
    val dy = (to.y - from.y).toDouble()
    if (dx == 0.0 || dy == 0.0) return true

    // Intersect the parameter intervals for X and Y. Count corner contact
    // conservatively. Math.round reaches each integer boundary half a pixel early.
    fun intersects(shift: Double): Boolean {
        val x1 = (left - shift - from.x) / dx
        val x2 = (right - shift - from.x) / dx
        val y1 = (top - shift - from.y) / dy
        val y2 = (bottom - shift - from.y) / dy
        return maxOf(0.0, min(x1, x2), min(y1, y2)) <= minOf(1.0, max(x1, x2), max(y1, y2))
    }
    return intersects(0.0) || intersects(0.5)
}

/** Check the continuous stroke against exclusions as well as the usual per-pixel checks. */
internal inline fun List<TapPoint>.clearSegments(
    excluded: List<ScreenRect> = emptyList(), clear: (TapPoint) -> Boolean,
): Boolean {
    var last = firstOrNull()?.gesturePixel() ?: return false
    if (last.onExcludedEdge(excluded) || !clear(last)) return false
    for (i in 1..lastIndex) {
        val end = this[i].gesturePixel()
        if (excluded.any { it.blocksStroke(last, end) }) return false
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
