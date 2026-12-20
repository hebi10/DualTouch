package com.hebi.dualtouch.core

import kotlin.math.abs
import kotlin.math.max

/** A pause keeps the existing contact down without dispatching another touch. */
internal data class ReplayPart(val first: Int, val last: Int, val duration: Long, val pauseBefore: Long)

internal class ReplayPlan private constructor(
    val direct: List<TapPoint>, val replica: List<TapPoint>?, val parts: List<ReplayPart>,
) {
    val duration = parts.sumOf { it.duration + it.pauseBefore }

    fun fits(now: Long, deadline: Long?, second: Boolean, recheckBudget: Long): Boolean {
        if (deadline == null) return true
        val needed = if (second || replica == null) duration else duration * 2L + recheckBudget
        return needed < deadline - now
    }

    companion object {
        fun create(
            direct: List<TapPoint>, replica: List<TapPoint>?,
            times: List<Long>, pauses: List<Long>, slop: Int,
        ): ReplayPlan? {
            if (direct.size < 2 || (replica != null && direct.size != replica.size)) return null
            val a = direct.map { it.gesturePixel() }
            val b = replica?.map { it.gesturePixel() }
            fun List<TapPoint>.escaped(i: Int): Boolean =
                max(abs(get(i).x - first().x), abs(get(i).y - first().y)) > slop
            // Force a sampled endpoint outside both tap radii, even on a quick return.
            val escape = (1..a.lastIndex).firstOrNull { a.escaped(it) && b?.escaped(it) != false }
                ?: return null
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
                if (i == escape || (i > escape && (i == a.lastIndex || elapsed >= 160 || turn || pauses[i + 1] > 0))) {
                    val duration = if (first == 0) elapsed.coerceIn(40L, 80L) else elapsed.coerceAtLeast(32L)
                    parts.add(ReplayPart(first, i, duration, if (first == 0) 0 else pauses[first + 1]))
                    first = i
                    elapsed = 0L
                }
            }
            return ReplayPlan(direct, replica, parts)
        }
    }
}
