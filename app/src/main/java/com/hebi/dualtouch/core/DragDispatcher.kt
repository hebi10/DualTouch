package com.hebi.dualtouch.core

import kotlin.math.abs

/** One physical contact can take one route. Never replay a partially applied action. */
internal class DragDispatcher {
    companion object { const val PREFER_LIVE = true }

    private enum class Mode { NEW, LIVE, REPLAY, REJECTED }
    private var mode = Mode.NEW
    val canReplay: Boolean get() = mode == Mode.NEW
    val live: Boolean get() = mode == Mode.LIVE
    val rejected: Boolean get() = mode == Mode.REJECTED

    // A failed live move invalidates this contact, not subsequent user gestures.
    fun shouldResolveLiveControls(optedIn: Boolean = PREFER_LIVE) = optedIn && mode == Mode.NEW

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

/**
 * Follow just the hit branch, retaining its deepest compatible control. Missing
 * children, protected controls and exhausted lookup budgets cannot prove a hit.
 * In these cases no live action has run, so the gesture may use coordinates.
 */
internal fun <Node : Any, Control : Any> resolveDragControl(
    root: Node,
    active: () -> Boolean,
    hit: (Node) -> Boolean,
    allowed: (Node) -> Boolean,
    control: (Node) -> Control?,
    count: (Node) -> Int,
    child: (Node, Int) -> Node?,
): Control? {
    if (!active() || !hit(root)) return null
    var current = root
    var candidate: Control? = null
    for (depth in 0..24) {
        if (!active() || !allowed(current)) return null
        control(current)?.let { candidate = it }
        var nested: Node? = null
        for (index in count(current) - 1 downTo 0) {
            if (depth == 24 || !active()) return null
            val next = child(current, index) ?: return null
            if (hit(next)) {
                nested = next
                break
            }
        }
        current = nested ?: return candidate.takeIf { active() }
    }
    return null
}

internal fun scrollFraction(delta: Float, size: Int) =
    if (size <= 0) 0f else (abs(delta) / size).coerceIn(0f, 1f)

internal fun sliderValue(position: Float, min: Float, max: Float, rtl: Boolean): Float {
    val value = position.coerceIn(0f, 1f)
    return min + (if (rtl) 1f - value else value) * (max - min)
}
