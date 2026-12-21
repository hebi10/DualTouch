package com.hebi.dualtouch.core

/** A cancelled contact cannot replay. A submitted contact cannot replay twice. */
internal class DragDispatcher {
    private enum class Mode { NEW, REPLAY, REJECTED }

    private var mode = Mode.NEW
    val rejected: Boolean get() = mode == Mode.REJECTED

    fun beginReplay(): Boolean {
        if (mode != Mode.NEW) return false
        mode = Mode.REPLAY
        return true
    }

    fun reject() { mode = Mode.REJECTED }
}
