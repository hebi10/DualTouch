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

    @Test fun bottomMenuDistinguishesPhysicalAndCalibratedBlocksWithoutMovingTheTap() {
        for (side in TouchSide.entries) {
            val x = pair.source(side).bounds.left + 150f
            val p = TapPoint(x, 495.6f)
            fun blocked(offset: Float = 0f, masks: List<ScreenRect> = emptyList(), denied: WindowSnapshot? = null): TapBlock? {
                var block: TapBlock? = null
                val result = pair.checkedShortTap(p, p, side, 24f, CalibrationOffset(0f, offset), masks,
                    onBlocked = { block = it }) { it.window != denied }
                assertNull(result)
                return block
            }
            val direct = pair.source(side)
            val other = pair.target(side)
            fun bottomPixel(w: WindowSnapshot) = listOf(w.bounds.copy(top = 496))
            assertEquals(TapBlock.DIRECT, blocked(masks = bottomPixel(direct)))
            assertEquals(TapBlock.REPLICA, blocked(masks = bottomPixel(other)))
            assertEquals(TapBlock.REPLICA, blocked(offset = 0.008f)) // rounds out of the other pane
            assertEquals(TapBlock.REPLICA, blocked(offset = 0.02f)) // raw projection is out
            assertEquals(TapBlock.DIRECT, blocked(denied = direct))
            assertEquals(TapBlock.REPLICA, blocked(denied = other))
            assertEquals(2, pair.checkedShortTap(p, p, side, 24f, CalibrationOffset.ZERO, emptyList()) { true }?.taps?.size)
        }
    }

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

    @Test fun shortTapsRetainTheDividerMarginAndRejectRoundedPixelsOutsideThePane() {
        for (axis in SplitOrientation.entries) {
            val b = if (axis == SplitOrientation.HORIZONTAL) ScreenRect(610, 0, 1210, 500)
                else ScreenRect(0, 510, 600, 1010)
            val layout = WindowPair(left, right.copy(bounds = b), axis)
            fun check(x: Float, y: Float, side: TouchSide = TouchSide.LEFT) =
                layout.shortTapBoundary(TapPoint(x, y), side, 24f, CalibrationOffset.ZERO)
            assertTrue(check(8f, 8f) is ContactBoundary.Accept)
            assertTrue(check(7.9f, 90f) is ContactBoundary.Accept)
            assertTrue(check(90f, 7.9f) is ContactBoundary.Accept)
            assertTrue(check(591.6f, 491.6f, TouchSide.RIGHT) is ContactBoundary.Accept)
            assertTrue(check(599.6f, 491.6f) is ContactBoundary.Outside)
            assertTrue(check(591.6f, 499.6f) is ContactBoundary.Outside)
            if (axis == SplitOrientation.HORIZONTAL) {
                assertTrue(check(580f, 12f) is ContactBoundary.Accept)
                assertTrue(check(580f, 200f) is ContactBoundary.Margin)
                assertTrue(check(630f, 200f, TouchSide.RIGHT) is ContactBoundary.Margin)
                assertTrue(check(605f, 200f) is ContactBoundary.Outside)
            } else {
                assertTrue(check(12f, 480f) is ContactBoundary.Accept)
                assertTrue(check(200f, 480f) is ContactBoundary.Margin)
                assertTrue(check(200f, 530f, TouchSide.RIGHT) is ContactBoundary.Margin)
                assertTrue(check(200f, 505f) is ContactBoundary.Outside)
            }
        }
        // Interior taps must not gain a new route into an edge due to different pane widths.
        assertTrue(pair.shortTapBoundary(TapPoint(28f, 200f), TouchSide.LEFT, 24f,
            CalibrationOffset.ZERO) is ContactBoundary.Margin)
    }

    @Test fun asymmetricBottomRowKeepsTheSameMenuWhenOnlyTheWidthChanges() {
        for (side in TouchSide.entries) {
            val split = if (side == TouchSide.LEFT) 600 else 400
            val layout = WindowPair(left.copy(bounds = left.bounds.copy(right = split)),
                right.copy(bounds = right.bounds.copy(left = split + 10)))
            val display = ScreenRect(0, 0, 1010, 500)
            val panes = listOf(layout.left, layout.right).map {
                ObservedWindow(WindowLayer.APPLICATION, it.packageName, it.bounds, windowId = it.windowId,
                    touchableRegion = listOf(it.bounds))
            }
            val source = layout.source(side).bounds
            val peer = layout.target(side)
            // A button 32dp from the end of the 60% pane maps 21.3dp from the same end in the 40% pane.
            for (dx in listOf(32f, 300f, 568f)) {
                val x = source.left + dx
                fun route(y: Float, offset: CalibrationOffset = CalibrationOffset.ZERO,
                          mask: List<ScreenRect> = emptyList(), windows: List<ObservedWindow> = panes) =
                    layout.checkedShortTap(TapPoint(x, y), TapPoint(x, y), side, 24f, offset, mask) {
                        val inset = it.shortTapInset(24f, display, windows)
                        inset != null && WindowSafetyPolicy.isTapUnobstructed(it, windows, inset, mask)
                    }
                for (y in listOf(496f, 480f, 476f)) {
                    val hit = requireNotNull(route(y))
                    assertTrue(hit.edgeTap)
                    assertEquals(2, hit.taps.size)
                    val projected = requireNotNull(CoordinateMapper.map(source, peer.bounds, x, y, 0f))
                    assertEquals(projected, hit.taps.last().point)
                    val bar = peer.bounds.copy(top = y.toInt())
                    assertNull(route(y, mask = listOf(bar)))
                    assertNull(route(y, windows = panes.map {
                        if (it.windowId == peer.windowId) it.copy(touchableRegion = null) else it
                    }))
                }
                if (dx != 300f) {
                    assertNull(route(472f)) // interior taps cannot opt into a different edge
                    assertNull(route(496f, CalibrationOffset(if (dx < 300) -0.01f else 0.01f, 0f)))
                }
            }
        }
    }

    @Test fun verifiedPerimeterAndCornerMenusReachBothPanesInEveryDirection() {
        for (axis in SplitOrientation.entries) {
            val b = if (axis == SplitOrientation.HORIZONTAL) ScreenRect(610, 0, 1210, 500)
                else ScreenRect(0, 510, 600, 1010)
            val layout = WindowPair(left, right.copy(bounds = b), axis)
            val full = ScreenRect(0, 0, b.right, b.bottom)
            val apps = listOf(layout.left, layout.right).map {
                ObservedWindow(WindowLayer.APPLICATION, it.packageName, it.bounds, windowId = it.windowId,
                    touchableRegion = listOf(it.bounds))
            }
            for (side in TouchSide.entries) {
                val direct = layout.source(side)
                val other = layout.target(side)
                for (dx in listOf(0, 4, 300, 595, 599)) for (dy in listOf(0, 4, 250, 495, 499)) {
                    if (dx == 300 && dy == 250) continue
                    // Only the middle of the divider-facing edge has no outside screen edge.
                    if (axis == SplitOrientation.HORIZONTAL && dy == 250 &&
                        (if (side == TouchSide.LEFT) dx > 300 else dx < 300)) continue
                    if (axis == SplitOrientation.VERTICAL && dx == 300 &&
                        (if (side == TouchSide.LEFT) dy > 250 else dy < 250)) continue
                    fun at(w: WindowSnapshot) = TapPoint(w.bounds.left + dx.toFloat(), w.bounds.top + dy.toFloat())
                    val point = at(direct)
                    val routed = layout.checkedShortTap(point, point, side, 24f, CalibrationOffset.ZERO, emptyList()) {
                        val padding = it.shortTapInset(24f, full, apps)
                        padding != null && WindowSafetyPolicy.isTapUnobstructed(it, apps, padding)
                    }
                    assertTrue("$axis $side $point", routed?.edgeTap == true)
                    assertEquals(listOf(direct, other), routed!!.taps.map { it.window })
                    assertEquals(listOf(point, at(other)), routed.taps.map { it.point.gesturePixel() })
                    assertTrue(layout.contactBoundary(point, side, 24f, CalibrationOffset.ZERO) is ContactBoundary.Margin)
                }
            }
        }
    }

    @Test fun newOuterPixelsStillRequireCoverageOnBothSidesAtDownAndUp() {
        val b = ScreenRect(610, 0, 1210, 500)
        val layout = WindowPair(left, right.copy(bounds = b))
        val full = ScreenRect(0, 0, 1210, 500)
        val apps = listOf(layout.left, layout.right).map {
            ObservedWindow(WindowLayer.APPLICATION, it.packageName, it.bounds, windowId = it.windowId,
                touchableRegion = listOf(it.bounds))
        }
        val pressed = TapPoint(1207.7f, 3.2f)
        val released = TapPoint(1205f, 5f)
        fun route(from: TapPoint = pressed, to: TapPoint = released, area: ScreenRect? = full,
                  windows: List<ObservedWindow> = apps, blocked: List<ScreenRect> = emptyList()) =
            layout.checkedShortTap(from, to, TouchSide.RIGHT, 24f, CalibrationOffset.ZERO, blocked) {
                val padding = it.shortTapInset(24f, area, windows)
                padding != null && WindowSafetyPolicy.isTapUnobstructed(it, windows, padding, blocked)
            }
        assertEquals(2, route()?.taps?.size)
        assertNull(route(area = null))
        assertNull(route(area = full.copy(top = 4)))
        assertNull(route(area = full.copy(right = 1208)))
        for (app in apps) {
            val x = app.bounds.right - 2
            val rounded = ScreenRect(x, 3, x + 1, 4)
            val overlay = ObservedWindow(WindowLayer.WINDOW_CONTROL, null, rounded, windowId = 39, zOrder = 20)
            assertNull(route(windows = apps + overlay))
            assertNull(route(released, pressed, windows = apps + overlay))
            assertNull(route(blocked = listOf(rounded)))
            assertNull(route(windows = apps - app + app.copy(touchableRegion = null)))
            val gap = listOf(app.bounds.copy(right = x), app.bounds.copy(left = x + 1))
            assertNull(route(windows = apps - app + app.copy(touchableRegion = gap)))
        }
    }

    @Test fun edgeReplayRequiresFreshCoverageForBothEndsOfEachIntendedPane() {
        val a = left.copy(bounds = ScreenRect(0, 0, 500, 500))
        val b = right.copy(bounds = ScreenRect(510, 0, 1010, 500))
        val layout = WindowPair(a, b)
        val visible = ScreenRect(0, 0, 1010, 500)
        val apps = listOf(a, b).map {
            ObservedWindow(WindowLayer.APPLICATION, it.packageName, it.bounds, windowId = it.windowId,
                touchableRegion = listOf(it.bounds))
        }
        fun route(start: TapPoint, end: TapPoint, area: ScreenRect? = visible,
                  windows: List<ObservedWindow> = apps, excluded: List<ScreenRect> = emptyList()) =
            layout.checkedShortTap(start, end, TouchSide.RIGHT, 24f, CalibrationOffset.ZERO, excluded) {
                val inset = it.shortTapInset(24f, area, windows)
                inset != null && WindowSafetyPolicy.isTapUnobstructed(it, windows, inset, excluded)
            }
        val down = TapPoint(611f, 18f)
        val up = TapPoint(612f, 25f)
        assertEquals(2, requireNotNull(route(down, up)).taps.size)
        assertEquals(2, requireNotNull(route(up, down)).taps.size)
        assertNull(route(down, up, null))
        assertNull(route(down, up, visible.copy(top = 20)))
        assertNull(route(up, down, visible.copy(top = 20)))
        assertNull(route(TapPoint(100f, 18f), up))
        assertNull(route(down, up, windows = listOf(apps[0].copy(touchableRegion = null), apps[1])))
        assertNull(route(down, up, windows = listOf(apps[0], apps[1].copy(touchableRegion = null))))
        val gap = apps[0].copy(touchableRegion = listOf(a.bounds.copy(bottom = 17), a.bounds.copy(top = 20)))
        assertNull(route(down, up, windows = listOf(gap, apps[1])))
        for (x in listOf(101, 611)) {
            val block = ScreenRect(x, 17, x + 1, 20)
            val overlay = ObservedWindow(WindowLayer.SYSTEM, null, block, windowId = 77, zOrder = 10)
            assertNull(route(down, up, windows = apps + overlay))
            assertNull(route(up, down, windows = apps + overlay))
            assertNull(route(down, up, excluded = listOf(block)))
        }
        val rounded = TapPoint(611f, 479.7f)
        assertNull(route(rounded, rounded, visible.copy(bottom = 480)))
        assertTrue(layout.contactBoundary(down, TouchSide.RIGHT, 24f, CalibrationOffset.ZERO) is ContactBoundary.Margin)
        assertTrue(layout.shortTapBoundary(down, TouchSide.RIGHT, 24f, CalibrationOffset(-0.17f, 0f))
            is ContactBoundary.Margin)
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
