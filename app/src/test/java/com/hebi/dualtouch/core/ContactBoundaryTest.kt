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

    @Test fun shortMenuTapsReachBothPanesButReverseTapsStayOnTheTouchedSide() {
        val split = WindowPair(left.copy(bounds = ScreenRect(0, 0, 976, 2184)),
            right.copy(bounds = ScreenRect(992, 0, 1968, 2184)))
        fun hit(x: Float, y: Float, excluded: List<ScreenRect> = emptyList()) =
            split.shortTapBoundary(TapPoint(x, y), TouchSide.RIGHT, 63f, CalibrationOffset.ZERO, excluded)
        val back = hit(1066f, 40f)
        assertTrue(back is ContactBoundary.Accept)
        val taps = (back as ContactBoundary.Accept).taps
        assertEquals(listOf(split.right, split.left), taps.map { it.window })
        assertEquals(TapPoint(74f, 40f), taps.last().point.gesturePixel())
        assertEquals(listOf(split.left), (hit(74f, 40f) as ContactBoundary.Accept).taps.map { it.window })
        assertTrue(hit(40f, 800f) is ContactBoundary.Accept)
        assertTrue(hit(1928f, 800f) is ContactBoundary.Accept)
        assertTrue(hit(1400f, 2144f) is ContactBoundary.Accept)
        assertTrue(hit(1066f, 40f, listOf(ScreenRect(74, 40, 100, 70))) is ContactBoundary.Outside)
        assertTrue(hit(1930f, 600f, listOf(ScreenRect(1905, 540, 1968, 792))) is ContactBoundary.Outside)
        assertTrue(hit(1928f, 800f, listOf(ScreenRect(910, 710, 976, 850))) is ContactBoundary.Outside)
    }

    @Test fun shortTapsKeepTheDividerMarginOuterGuardAndRoundedPixelChecks() {
        for (axis in SplitOrientation.entries) {
            val b = if (axis == SplitOrientation.HORIZONTAL) ScreenRect(610, 0, 1210, 500)
                else ScreenRect(0, 510, 600, 1010)
            val layout = WindowPair(left, right.copy(bounds = b), axis)
            fun check(x: Float, y: Float, side: TouchSide = TouchSide.LEFT) =
                layout.shortTapBoundary(TapPoint(x, y), side, 24f, CalibrationOffset.ZERO)
            assertTrue(check(8f, 8f) is ContactBoundary.Accept)
            assertTrue(check(7.9f, 90f) is ContactBoundary.Margin)
            assertTrue(check(90f, 7.9f) is ContactBoundary.Margin)
            assertTrue(check(591.6f, 491.6f, TouchSide.RIGHT) is ContactBoundary.Margin)
            if (axis == SplitOrientation.HORIZONTAL) {
                assertTrue(check(580f, 12f) is ContactBoundary.Margin)
                assertTrue(check(630f, 200f, TouchSide.RIGHT) is ContactBoundary.Margin)
                assertTrue(check(605f, 200f) is ContactBoundary.Outside)
            } else {
                assertTrue(check(12f, 480f) is ContactBoundary.Margin)
                assertTrue(check(200f, 530f, TouchSide.RIGHT) is ContactBoundary.Margin)
                assertTrue(check(200f, 505f) is ContactBoundary.Outside)
            }
        }
        // Interior taps must not gain a new route into an edge due to different pane widths.
        assertTrue(pair.shortTapBoundary(TapPoint(28f, 200f), TouchSide.LEFT, 24f,
            CalibrationOffset.ZERO) is ContactBoundary.Margin)
    }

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
