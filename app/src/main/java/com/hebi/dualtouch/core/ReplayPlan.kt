package com.hebi.dualtouch.core

import kotlin.math.abs
import kotlin.math.max

// A window losing focus can clear the pressed view before UP. Keep a confirmed paired tap
// within one input frame. A drag is never reduced to a tap by this shortcut.
internal fun tapDuration(paired: Boolean) = if (paired) 1L else 75L

// Only change the Android pointer order. Each logical path keeps its window and coordinates.
internal fun <T> List<T>.focusFirst(replicaFocused: Boolean): List<T> =
    if (replicaFocused && size == 2) listOf(this[1], this[0]) else this

/** A pause keeps the existing contact down without dispatching another touch. */
internal data class ReplayPart(val first: Int, val last: Int, val duration: Long, val pauseBefore: Long)

internal class ReplayPlan private constructor(
    val direct: List<TapPoint>, val replica: List<TapPoint>?, val parts: List<ReplayPart>,
) {
    val duration = parts.sumOf { it.duration + it.pauseBefore }

    // Android may cancel a continued gesture between two frames. Keep adjacent
    // motion on one Path. Keep holds and turns separate. The final sampling
    // interval (under 64 ms) belongs to the duration of that same stroke.
    // Paths retain all sampled pixels, in the original order on both panes.
    fun strokes(): List<ReplayPart> {
        val result = mutableListOf<ReplayPart>()
        for (part in parts) {
            val last = result.lastOrNull()
            val joint = part.first
            val turns = if (joint == 0 || joint == direct.lastIndex) false else {
                val a = direct[joint - 1]
                val b = direct[joint]
                val c = direct[joint + 1]
                (b.x - a.x) * (c.x - b.x) + (b.y - a.y) * (c.y - b.y) < 0f
            }
            if (last != null && joint == direct.lastIndex && last.last == joint &&
                part.last == joint && part.pauseBefore + part.duration < 64L) {
                // No new coordinates: lift the same pointer at the same endpoint,
                // without an extra binder round trip for a sub-sample gap.
                result[result.lastIndex] = last.copy(duration = last.duration + part.pauseBefore + part.duration)
            } else if (last != null && last.last == joint && part.pauseBefore == 0L &&
                part.last > joint && !turns && last.duration + part.duration <= 1_250L) {
                result[result.lastIndex] = last.copy(last = part.last, duration = last.duration + part.duration)
            } else result.add(part)
        }
        return result
    }

    // All pointers in a segment share one start, duration and continuation clock.
    fun fits(now: Long, deadline: Long?) = deadline == null || duration < deadline - now

    fun pixelTracks(origins: List<TapPoint>): List<List<TapPoint>>? {
        val paths = listOfNotNull(direct, replica)
        if (paths.size != origins.size || paths.indices.any { paths[it].first() != origins[it] }) return null
        return paths.map { path -> path.map { it.gesturePixel() } }
    }

    companion object {
        fun create(
            direct: List<TapPoint>, replica: List<TapPoint>?,
            times: List<Long>, pauses: List<Long>, slop: Int, terminalPause: Long = 0L,
        ): ReplayPlan? {
            if (direct.size < 2 || (replica != null && direct.size != replica.size)) return null
            val a = direct.map { it.gesturePixel() }
            val b = replica?.map { it.gesturePixel() }
            fun List<TapPoint>.escaped(i: Int): Boolean =
                max(abs(get(i).x - first().x), abs(get(i).y - first().y)) > slop
            if (times.size != a.size || pauses.size != a.size || terminalPause < 0) return null
            // Each pointer must really leave its tap radius. Force both endpoints, even
            // on an asymmetric split where different axes cross the threshold at different times.
            val directExit = (1..a.lastIndex).firstOrNull { a.escaped(it) } ?: return null
            val replicaExit = if (b == null) directExit else
                (1..b.lastIndex).firstOrNull { b.escaped(it) } ?: return null
            val escape = minOf(directExit, replicaExit)
            // Do not hold either pointer inside its tap radius while the other
            // waits mid-drag. Short uninterrupted asymmetric turns are still safe.
            val bothEscaped = maxOf(directExit, replicaExit)
            if (times[bothEscaped] - times[escape] > 160L ||
                (escape + 1..bothEscaped).any { pauses[it] > 0L }) return null
            val parts = mutableListOf<ReplayPart>()
            var first = 0
            var elapsed = 0L
            for (i in 1..a.lastIndex) {
                elapsed += (times[i] - times[i - 1] - pauses[i]).coerceIn(1L, 160L)
                val turn = if (i == a.lastIndex) false else {
                    val p = a[i]
                    val u = a[i - 1]
                    val v = a[i + 1]
                    (p.x - u.x) * (v.x - p.x) + (p.y - u.y) * (v.y - p.y) < 0f
                }
                if (i == directExit || i == replicaExit || (i > escape && (i == a.lastIndex || elapsed >= 160 || turn || pauses[i + 1] > 0))) {
                    // Do not replay the user's initial stationary hold as a long click.
                    val duration = if (first == 0) elapsed.coerceIn(40L, if (i == 1) 160L else 80L)
                        else elapsed.coerceAtLeast(32L)
                    parts.add(ReplayPart(first, i, duration, if (first == 0) 0 else pauses[first + 1]))
                    first = i
                    elapsed = 0L
                }
            }
            if (terminalPause > 0L) {
                // Keep the existing pointer IDs down until the real dwell elapses.
                // The last stationary continuation lifts them without a second DOWN.
                parts.add(ReplayPart(a.lastIndex, a.lastIndex, 1L, terminalPause - 1L))
            }
            return ReplayPlan(direct, replica, parts)
        }
    }
}
