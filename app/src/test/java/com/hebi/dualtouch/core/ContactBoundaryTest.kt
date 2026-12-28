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
