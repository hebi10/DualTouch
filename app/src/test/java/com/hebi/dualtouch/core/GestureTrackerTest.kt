package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class GestureTrackerTest {
    private fun point(x: Int, y: Int = 100) = TapPoint(x.toFloat(), y.toFloat())
    private fun start() = GestureTracker(point(100), 100, 8)
    @Test fun thresholdAndTimeAreIndependent() {
        assertEquals(Contact.TAP, start().record(point(108), 600, true))
        assertEquals(Contact.HELD, start().record(point(108), 601, true))
        assertEquals(Contact.DRAG, start().record(point(109), 105, true))
        val g = start()
        assertEquals(Contact.POSSIBLE, g.record(point(100), 950, false))
        assertEquals(Contact.DRAG, g.record(point(165), 1030, false))
        assertEquals(Contact.DRAG, g.record(point(100), 1600, true))
        assertEquals(3, g.path().size)
        assertEquals(650L, g.durationMs)
    }

    @Test fun scrollingBackToTheStartNeverFallsBackToClick() {
        val g = start()
        for (x in 101..500) g.record(point(x), 100L+x, false)
        assertEquals(Contact.DRAG, g.record(point(100), 1100, true))
        assertTrue(g.path().any { it.x == 500f })
        assertEquals(point(100), g.path().last())
        assertTrue(g.path().size < 400)
    }

    @Test fun rejectBadTimesAndPreventSkippingAnObstruction() {
        assertEquals(Contact.INVALID, start().record(point(100), 99, false))
        assertEquals(Contact.INVALID, start().record(TapPoint(Float.NaN, 1f), 201, true))
        val path = listOf(point(101), point(150), point(120))
        assertFalse(path.clearSegments { p -> p.x != 133f })
        assertTrue(path.clearSegments { p -> p.x in 100f..150f })
    }

    @Test fun anUnverifiedSecondWindowNeverGetsAPartialRoute() {
        val left = ScreenRect(0,0,400,400)
        val right = ScreenRect(410,0,610,400)
        val g = start()
        g.record(point(200), 300, false)
        g.record(point(300), 700, true)
        val dst = g.path().mappedPath(left, right, 5f, CalibrationOffset(0.1f,0f))
        assertEquals(point(480), dst?.first())
        assertEquals(point(580), dst?.last())
        assertNull(g.path().mappedPath(left, right, 20f, CalibrationOffset(0.2f,0f)))
    }
}
