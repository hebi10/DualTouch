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

    @Test fun terminalDwellIsNotShortenedOrConvertedToANewTap() {
        val g = GestureTracker(p(100), 0, 8)
        g.record(p(145), 100, false)
        g.record(p(145), 300, false)
        g.record(p(145), 600, true)
        val plan = requireNotNull(g.replayPlan(listOf(p(700), p(730))))
        assertEquals(600L, plan.duration)
        assertEquals(2, plan.parts.size)
        val last = plan.parts.last()
        assertEquals(last.first, last.last)
        assertEquals(plan.parts.first().last, last.first)
        assertEquals(500L, last.pauseBefore + last.duration)
        assertFalse(plan.fits(1000, 1600))
        assertTrue(plan.fits(1000, 1601))
        assertNull(GestureTracker(p(100), 0, 8).apply { record(p(100), 650, true) }.replayPlan(null))
    }

    @Test fun asymmetricPanesCanLeaveTheTapRadiusAtDifferentTurns() {
        val left = listOf(TapPoint(30f, 30f), TapPoint(42f, 30f), TapPoint(30f, 37f))
        val right = listOf(TapPoint(430f, 30f), TapPoint(438f, 30f), TapPoint(430f, 41f))
        val plan = requireNotNull(ReplayPlan.create(left, right, listOf(0L, 70L, 140L), List(3) { 0L }, 8))
        assertEquals(listOf(1, 2), plan.parts.map { it.last })
        assertEquals(right, plan.replica)
        assertNull(ReplayPlan.create(left, right.map { it.copy(y = 30f) }, listOf(0L, 70L, 140L), List(3) { 0L }, 8))
    }

    @Test fun asymmetricDragMustNotHoldOnePaneWithinItsTapRadius() {
        val wide = listOf(p(120), p(132), p(150))
        val narrow = listOf(p(680), p(688), p(700))
        val times = listOf(0L, 80L, 760L)
        val pauses = listOf(0L, 0L, 600L)
        assertNull(ReplayPlan.create(wide, narrow, times, pauses, 8))
        assertNull(ReplayPlan.create(narrow, wide, times, pauses, 8))
        assertNull(ReplayPlan.create(wide, narrow, listOf(0L, 80L, 241L), List(3) { 0L }, 8))
        assertNotNull(ReplayPlan.create(wide, narrow, listOf(0L, 80L, 240L), List(3) { 0L }, 8))
        val safe = requireNotNull(ReplayPlan.create(wide, wide, times, pauses, 8))
        assertEquals(600L, safe.strokes().last().pauseBefore)
    }

    @Test fun slowTailCannotStretchAnEarlyDragIntoALongPressOnTheNarrowPane() {
        val wide = (listOf(120, 132) + (134..143)).map(::p)
        val other = listOf(680, 688, 689, 690, 691, 691, 692, 693, 693, 694, 695, 695).map(::p)
        val times = wide.indices.map { it * 100L }
        for ((a, b) in listOf(wide to other, other to wide)) {
            val plan = requireNotNull(ReplayPlan.create(a, b, times, List(a.size) { 0L }, 8))
            val replay = plan.strokes()
            // Each stroke runs at a constant speed. The 15 px pane needs 9 px
            // of movement before it is safely outside the tap radius.
            val first = replay.first()
            assertTrue(first.duration * 9 <= 320 * (other[first.last].x - 680f))
            assertEquals(1100L, replay.sumOf { it.duration + it.pauseBefore })
            assertEquals(wide.lastIndex, replay.last().last)
            assertTrue(replay.zipWithNext().all { (prev, next) -> prev.last == next.first })
        }
    }

    @Test fun noExtraEndSegmentWhenTheFingerIsMovingOnUp() {
        val g = GestureTracker(p(100), 0, 8)
        g.record(p(160), 120, false)
        g.record(p(240), 200, true)
        val plan = requireNotNull(g.replayPlan(null))
        assertTrue(plan.parts.all { it.first < it.last })
        assertEquals(200L, plan.duration)
    }

    @Test fun liftWithinTheFinalSamplingIntervalKeepsTimeEndpointsAndTurn() {
        for (gap in listOf(1L, 57L, 63L, 64L, 500L)) {
            val g = GestureTracker(p(100), 0, 8)
            g.record(p(165), 100, false)
            g.record(p(115), 200, false)
            g.record(p(115), 200 + gap, true)
            val plan = requireNotNull(g.replayPlan(g.path()))
            val output = plan.strokes()
            assertEquals(200L + gap, output.sumOf { it.duration + it.pauseBefore })
            assertEquals(if (gap < 64L) 2 else 3, output.size)
            assertEquals(1, output.first().last)
            assertEquals(2, output.last().last)
            if (gap >= 64L) assertEquals(gap, output.last().duration + output.last().pauseBefore)
        }
    }

    @Test fun continuousPathAvoidsHandoffsButNeverMergesAPauseOrReversal() {
        val drag = GestureTracker(p(100), 0, 8)
        for (i in 1..12) drag.record(p(100 + i * 12), i * 100L, false)
        drag.record(p(244), 1700, true)
        val plan = requireNotNull(drag.replayPlan(drag.path()))
        val parts = plan.strokes()
        assertEquals(listOf(ReplayPart(0, 12, 1200, 0), ReplayPart(12, 12, 1, 499)), parts)
        assertEquals(plan.duration, parts.sumOf { it.duration + it.pauseBefore })
        val turning = GestureTracker(p(100), 0, 8)
        turning.record(p(150), 100, false)
        turning.record(p(100), 200, true)
        assertEquals(2, requireNotNull(turning.replayPlan(null)).strokes().size)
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
