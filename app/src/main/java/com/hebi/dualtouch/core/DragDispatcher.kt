package com.hebi.dualtouch.core

import kotlin.math.abs

/** One physical contact can take one route. Never replay a partially applied action. */
internal class DragDispatcher {
    private enum class Mode { NEW, LIVE, REPLAY, REJECTED }
    private var mode = Mode.NEW
    val canReplay: Boolean get() = mode == Mode.NEW
    val live: Boolean get() = mode == Mode.LIVE
    val rejected: Boolean get() = mode == Mode.REJECTED

    // A failed live move invalidates this contact, not subsequent user gestures.
    fun shouldResolveLiveControls(optedIn: Boolean = false) = optedIn && mode == Mode.NEW

    fun beginLive(): Boolean {
        if (mode != Mode.NEW && mode != Mode.LIVE) return false
        mode = Mode.LIVE
        return true
    }

    fun beginReplay(): Boolean {
        if (!canReplay) return false
        mode = Mode.REPLAY
        return true
    }

    fun reject() { mode = Mode.REJECTED }
}

internal fun scrollFraction(delta: Float, size: Int) =
    if (size <= 0) 0f else (abs(delta) / size).coerceIn(0f, 1f)

internal fun sliderValue(position: Float, min: Float, max: Float, rtl: Boolean): Float {
    val value = position.coerceIn(0f, 1f)
    return min + (if (rtl) 1f - value else value) * (max - min)
}
