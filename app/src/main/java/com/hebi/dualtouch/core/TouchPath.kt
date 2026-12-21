package com.hebi.dualtouch.core

import kotlin.math.abs
import kotlin.math.max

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
