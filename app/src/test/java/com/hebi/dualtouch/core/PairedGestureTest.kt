package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class PairedGestureTest {
    private val a = TapPoint(50f, 80f)
    private val b = TapPoint(500f, 100f)
    private val direct = listOf(a, a.copy(x = 120f), a.copy(x = 95f), a)
    private val other = listOf(b, b.copy(x = 560f), b.copy(x = 530f), b)
    private fun plan(second: List<TapPoint>?) = requireNotNull(ReplayPlan.create(
        direct, second, listOf(0L, 90L, 210L, 400L), List(4) { 0L }, 8))

    @Test fun bothPointersKeepTheSameSegmentBoundariesAndTheirOwnEndpoints() {
        val drag = plan(other)
        val tracks = requireNotNull(drag.pixelTracks(listOf(a, b)))
        assertEquals(listOf(direct, other), tracks)
        assertTrue(drag.parts.size > 1)
        for ((prev, next) in drag.parts.zipWithNext()) {
            for (track in tracks) assertEquals(track[prev.last], track[next.first])
        }
        assertEquals(listOf(a, b), tracks.map { it.last() })
    }

    @Test fun onlyPairedTapsUseTheShortestContactBeforeWindowFocusChanges() {
        assertEquals(1L, tapDuration(paired = true))
        assertEquals(75L, tapDuration(paired = false))
    }

    @Test fun orderDoesNotSwapTheLogicalPaths() {
        val inputs = listOf(a, b)
        assertEquals(listOf(b, a), inputs.focusFirst(replicaFocused = true))
        assertEquals(listOf(a, b), inputs.focusFirst(replicaFocused = false))
        assertEquals(listOf(a), listOf(a).focusFirst(replicaFocused = true))
        assertEquals(listOf(a, b), inputs)
    }

    @Test fun anInvalidPairCannotBePlayedWithASinglePointerOrInSwappedOrder() {
        val drag = plan(other)
        assertNull(drag.pixelTracks(listOf(a)))
        assertNull(drag.pixelTracks(listOf(b, a)))
        assertNull(drag.pixelTracks(listOf(a, b.copy(x = 499f))))
        val single = plan(null)
        assertNull(single.pixelTracks(listOf(a,b)))
        assertEquals(listOf(direct), single.pixelTracks(listOf(a)))
    }
}
