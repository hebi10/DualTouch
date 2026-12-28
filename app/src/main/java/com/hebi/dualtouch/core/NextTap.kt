package com.hebi.dualtouch.core

/** At most one physical tap begun while verifying the preceding tap. Never a retry or a timer. */
internal class NextTap {
    data class Release(val down: TapPoint, val up: TapPoint, val at: Long)
    private data class Press(val start: TapStart, val token: Long, val pair: WindowPair, var lastAt: Long)
    private var press: Press? = null
    private var release: Release? = null
    val pressed get() = press != null && release == null
    val occupied get() = press != null

    fun begin(point: TapPoint, down: Long, at: Long, token: Long, pair: WindowPair): Boolean {
        if (occupied || at < down || !point.x.isFinite() || !point.y.isFinite()) return false
        press = Press(TapStart(point, down, at), token, pair, at)
        return true
    }

    fun sample(point: TapPoint, down: Long, at: Long, up: Boolean, slop: Int): Boolean {
        val current = press ?: return false
        if (!pressed || at < current.lastAt || !point.x.isFinite() || !point.y.isFinite() ||
            current.start.rejection(point, down, at, slop, 500) != null) {
            clear()
            return false
        }
        current.lastAt = at
        if (up) release = Release(current.start.point, point, at)
        return true
    }

    fun take(token: Long, pair: WindowPair?, now: Long, limit: Long): Release? {
        val current = press
        val result = release
        clear()
        return result?.takeIf { current != null && token == current.token && pair == current.pair &&
            now >= it.at && now - it.at < limit }
    }

    fun clear() {
        press = null
        release = null
    }
}
