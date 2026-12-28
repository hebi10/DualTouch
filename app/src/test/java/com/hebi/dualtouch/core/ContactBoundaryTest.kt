package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class ContactBoundaryTest {
    private val left = WindowSnapshot("a", ScreenRect(0, 0, 600, 500), windowId = 1)
    private val right = WindowSnapshot("b", ScreenRect(610, 0, 1010, 500), windowId = 2)
    private val pair = WindowPair(left, right)
    private fun classify(x: Float, y: Float, side: TouchSide = TouchSide.LEFT,
                         offset: CalibrationOffset = CalibrationOffset.ZERO) =
        pair.contactBoundary(TapPoint(x, y), side, 24f, offset)

    @Test fun checksRealPixelAndRawPointOnEachEdge() {
        for (point in listOf(TapPoint(20f, 250f), TapPoint(580f, 250f),
            TapPoint(100f, 20f), TapPoint(100f, 480f), TapPoint(100f, 475.8f))) {
            assertTrue(classify(point.x, point.y, TouchSide.RIGHT) is ContactBoundary.Margin)
        }
        assertTrue(classify(24f, 24f, TouchSide.RIGHT) is ContactBoundary.Accept)
        assertTrue(classify(28f, 28f, TouchSide.RIGHT) is ContactBoundary.Accept)
        assertTrue(classify(150f, 300f) is ContactBoundary.Accept)
    }

    @Test fun allFourDirectionsAndAllEdgesRespectThe24dpInsetAtTwoPixelDensity() {
        val a = left.copy(bounds = ScreenRect(0, 0, 1000, 1000))
        for (axis in SplitOrientation.values()) {
            val b = right.copy(bounds = if (axis == SplitOrientation.HORIZONTAL) ScreenRect(1010, 0, 2010, 1000)
                else ScreenRect(0, 1010, 1000, 2010))
            val layout = WindowPair(a, b, axis)
            for (side in TouchSide.values()) {
                val box = layout.source(side).bounds
                for (distance in listOf(20, 24, 28)) {
                    val d = distance * 2f
                    val positions = listOf(TapPoint(d, 500f), TapPoint(999f - d, 500f),
                        TapPoint(500f, d), TapPoint(500f, 999f - d))
                    for (position in positions) {
                        val p = TapPoint(box.left + position.x, box.top + position.y)
                        val result = layout.contactBoundary(p, side, 48f, CalibrationOffset.ZERO)
                        if (distance == 20) assertTrue(result is ContactBoundary.Margin)
                        else assertEquals(WindowTap(layout.source(side), p), (result as ContactBoundary.Accept).origin)
                    }
                }
            }
        }
    }

    @Test fun everySampleIncludesOnlyTheIntendedPanesAndChecksRoundedReplicaPixels() {
        val wide = left.copy(bounds = ScreenRect(0, 0, 1000, 500))
        val narrow = right.copy(bounds = ScreenRect(1010, 0, 1610, 500))
        val layout = WindowPair(wide, narrow)
        fun hit(x: Float) = layout.contactBoundary(TapPoint(x, 200f), TouchSide.LEFT, 24f,
            CalibrationOffset.ZERO)
        assertTrue(hit(959.7f) is ContactBoundary.Margin)
        assertEquals(listOf(wide, narrow), (hit(958f) as ContactBoundary.Accept).taps.map { it.window })
        assertEquals(listOf(narrow), (hit(1300f) as ContactBoundary.Accept).taps.map { it.window })
    }

    @Test fun noSilentClampingAcrossWindowsOrIntoDivider() {
        assertTrue(classify(28f, 250f) is ContactBoundary.Margin) // projects to 18.67 px
        assertTrue(classify(28f, 250f, TouchSide.RIGHT) is ContactBoundary.Accept)
        assertTrue(classify(605f, 250f) is ContactBoundary.Outside)
        assertTrue(classify(-1f, 250f) is ContactBoundary.Outside)
        assertTrue(classify(100f, 100f, offset = CalibrationOffset(-0.2f, 0f)) is ContactBoundary.Outside)
        assertTrue(classify(599.8f, 200f) is ContactBoundary.Outside)
        assertTrue(classify(Float.NaN, 100f) is ContactBoundary.Outside)
    }
}
