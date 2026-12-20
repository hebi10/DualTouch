package com.hebi.dualtouch.core

/** A new contact and a stop both invalidate every earlier frame or hide callback. */
internal class TouchIndicator {
    data class Frame(val point: TapPoint, val confirmed: Boolean)
    private var serial = 0L
    private var active: Long? = null

    fun begin(): Long = (++serial).also { active = it }
    fun update(id: Long, point: TapPoint, confirmed: Boolean): Frame? =
        if (id == active) Frame(point.gesturePixel(), confirmed) else null

    fun clear(id: Long): Boolean {
        if (id != active) return false
        active = null
        return true
    }
}
