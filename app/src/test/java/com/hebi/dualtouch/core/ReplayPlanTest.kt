package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class ReplayPlanTest {
    private fun p(x: Int) = TapPoint(x.toFloat(), 100f)

    @Test fun bothTracesMustEscapeTapSlopAfterPixelRounding() {
        val g = GestureTracker(p(100), 0L, 20)
        g.record(p(121), 100L, true)
        assertNull(g.replayPlan(listOf(p(500), p(514))))
        assertNotNull(g.replayPlan(listOf(p(500), p(521))))
        val just = GestureTracker(p(100), 0L, 20)
        assertEquals(Contact.DRAG, just.record(TapPoint(120.2f, 100f), 70L, true))
        assertNull(just.replayPlan(null))
    }

    @Test fun pausesAreAfterMotionAndReversalsHaveTheirOwnEndPoint() {
        val g = GestureTracker(p(100), 0, 8)
        g.record(p(130), 1500, false)
        g.record(p(130), 3500, false)
        g.record(p(160), 3540, false)
        g.record(p(100), 3600, true)
        val plan = requireNotNull(g.replayPlan(null))
        assertTrue(plan.parts.first().duration <= 80L)
        assertTrue(plan.parts.any { it.pauseBefore >= 1900 })
        assertTrue(plan.parts.any { plan.direct[it.last] == p(160) })
        assertTrue(plan.parts.zipWithNext().all { (a,b) -> a.last == b.first })
        assertEquals(p(100), plan.direct.last())
    }

    @Test fun pairedPlaybackUsesOneTimelineForBothPanes() {
        val g = GestureTracker(p(100), 0, 8)
        for (i in 1..700) g.record(p(if (i % 2 == 0) 140 else 170), i * 100L, i == 700)
        val plan = requireNotNull(g.replayPlan(g.path()))
        assertTrue(plan.duration >= 69900L)
        assertTrue(plan.parts.all { it.duration in 1..320L })
        assertTrue(plan.fits(0L, 120_000L))
        assertTrue(plan.fits(0L, null))
        assertFalse(plan.fits(0L, plan.duration))
        assertTrue(plan.fits(0L, plan.duration + 1))
    }
}
