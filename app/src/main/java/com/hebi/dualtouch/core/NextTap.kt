package com.hebi.dualtouch.core

/**
 * A quick tap can be the first half of a double tap. Count the platform interval
 * from DOWN, so handling latency never starts a new wait. The second real UP can
 * finish this window early. The original 500 ms dispatch deadline is unchanged.
 */
internal fun quickTapWait(
    down: Long, up: Long, now: Long, tapTimeout: Int, doubleTapTimeout: Int,
): Long {
    if (down < 0L || up < down || now < up || up - down > tapTimeout.toLong()) return 0L
    return (doubleTapTimeout.coerceIn(0, 300).toLong() - (now - down)).coerceAtLeast(0L)
}

// Keep the user's gap where possible. Reserve time to inspect the second input independently.
internal fun followingTapWait(firstUp: Long, secondUp: Long, now: Long, firstSubmittedAt: Long = now): Long {
    if (firstUp < 0L || secondUp <= firstUp || now < secondUp) return 0L
    val elapsed = if (firstSubmittedAt in firstUp..now) now - firstSubmittedAt else 0L
    return minOf(secondUp - firstUp - elapsed, 300L - (now - secondUp)).coerceAtLeast(0L)
}

/** At most one physical tap begun while verifying the preceding tap. Never a retry or a timer. */
internal class NextTap {
    data class Release(val down: TapPoint, val up: TapPoint, val at: Long)
    private data class Press(
        val start: TapStart, val token: Long, val pair: WindowPair, val pane: ScreenRect, var lastAt: Long,
    )
    private var press: Press? = null
    private var release: Release? = null
    private var dragMargin: ContactBoundary.Margin? = null
    val skippedEdge get() = dragMargin.takeIf { skippedMargin }

    fun noteEdge(sample: ContactBoundary.Accept) {
        if (sample.edgeTap && dragMargin == null) dragMargin = ContactBoundary.Margin(sample.taps)
    }

    val pressed get() = press != null && release == null
    val occupied get() = press != null
    var skippedMargin = false
        private set

    // The original tap still has to wait for this finger to lift. Moving back
    // inside after touching a verified margin cannot turn this contact into a tap.
    fun skipMargin() {
        if (occupied) skippedMargin = true
    }

    fun begin(point: TapPoint, down: Long, at: Long, token: Long, pair: WindowPair): Boolean {
        if (occupied || at < down || !point.x.isFinite() || !point.y.isFinite()) return false
        val pane = listOf(pair.left, pair.right).singleOrNull { it.bounds.contains(point.x, point.y) }
            ?: return false
        press = Press(TapStart(point, down, at), token, pair, pane.bounds, at)
        return true
    }

    fun sample(
        point: TapPoint, down: Long, at: Long, up: Boolean, slop: Int, onPaneExit: () -> Unit = {},
    ): Boolean {
        val current = press ?: return false
        // Even a historical MOVE within slop can cross a narrow split at a corner.
        if (!current.pane.contains(point.x, point.y)) {
            clear()
            onPaneExit()
            return false
        }
        val reason = current.start.rejection(point, down, at, slop, 500)
        // A discarded contact can move, but only in the original pane and
        // within the same time budget. No coordinate from it will be sent.
        val discardedMove = (skippedMargin || dragMargin != null) &&
            reason == TapRejection.SCROLL && at - down <= 500L
        if (!pressed || at < current.lastAt || !point.x.isFinite() || !point.y.isFinite() ||
            (reason != null && !discardedMove)) {
            clear()
            return false
        }
        // An edge tap is provisional until UP. Moving beyond slop forfeits only
        // this second contact. The first still requires a fresh safety check.
        if (discardedMove) skipMargin()
        current.lastAt = at
        if (up) release = Release(current.start.point, point, at)
        return true
    }

    fun take(token: Long, pair: WindowPair?, now: Long, limit: Long): Release? {
        val current = press
        val result = release?.takeUnless { skippedMargin }
        clear()
        return result?.takeIf { current != null && token == current.token && pair == current.pair &&
            now >= it.at && now - it.at < limit }
    }

    sealed interface AfterPair
    object Restore : AfterPair
    object Reject : AfterPair
    data class Inspect(val tap: Release, val waitMs: Long) : AfterPair

    // Consume a second physical UP only after the first gesture has completed.
    // This selects the next inspection, never grants permission to dispatch.
    fun afterPair(
        token: Long, pair: WindowPair?, now: Long, limit: Long, firstUp: Long, submittedAt: Long,
    ): AfterPair {
        val expected = occupied && !skippedMargin
        val tap = take(token, pair, now, limit)
        if (!expected) return Restore
        if (tap == null || firstUp < 0 || tap.at <= firstUp || submittedAt !in tap.at..now) return Reject
        // While capture stays off, allow at most 40 ms from the first submission
        // for separation. Time spent in Android's callback already counts.
        val remaining = (40L - (now - submittedAt)).coerceAtLeast(0L)
        return Inspect(tap, minOf(remaining, followingTapWait(firstUp, tap.at, now, submittedAt)))
    }

    fun clear() {
        press = null
        release = null
        dragMargin = null
        skippedMargin = false
    }
}
