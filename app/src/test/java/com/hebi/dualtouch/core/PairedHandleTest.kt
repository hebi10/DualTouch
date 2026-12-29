package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class PairedHandleTest {
    private val controller = "com.hebi.dualtouch"
    private val display = ScreenRect(0, 0, 1968, 2184)
    private val area = SplitWorkArea(display, display, 63)
    private val panes = listOf(display.copy(right = 976), display.copy(left = 992)).mapIndexed { i, box ->
        ObservedWindow(WindowLayer.APPLICATION, "sample.split", box, focused = i == 0, windowId = i + 1,
            zOrder = 5 - i, touchableRegion = listOf(box), platformType = 1)
    }
    private val pair = requireNotNull(AppPairPolicy.select(panes, controller, area).pair)
    private val approval = AppPairApproval.fromPair(pair)
    private fun ObservedWindow.at(rect: ScreenRect) = copy(bounds = rect, touchableRegion = listOf(rect))

    // Reproduce the reported dimensions. Offsets are synthetic, including different heights on the right edges.
    private val controls = panes.mapIndexed { i, pane ->
        val x = pane.bounds.left + 364
        val rect = ScreenRect(x, 84, x + 249, 150)
        ObservedWindow(WindowLayer.WINDOW_CONTROL, null, rect, windowId = 11 + i, zOrder = 8,
            touchableRegion = listOf(rect), platformType = 7)
    }
    private val strips = panes.mapIndexed { i, pane ->
        val x = pane.bounds.right
        val y = 700 - i * 160
        val rect = ScreenRect(x - 63, y, x, y + 252)
        ObservedWindow(WindowLayer.APPLICATION, "com.android.vending", rect, windowId = 21 + i,
            zOrder = pane.zOrder + 1, touchableRegion = listOf(rect), platformType = 1)
    }

    private fun checkConnection(extras: List<ObservedWindow>) {
        val windows = listOf(extras[1], panes[1], extras[0], panes[0])
        for (stage in ConnectionStage.entries) {
            val read = if (stage.requiresInputCheck) windows else windows.map {
                it.copy(inputInspection = InputInspection.UNAVAILABLE)
            }
            val result = assessConnection(stage, read, controller, area,
                if (stage.requiresInputCheck) approval else null, 8, false)
            assertEquals(stage.name, SafetyIssue.NONE, result.issue)
            assertEquals(pair, result.pair)
            assertEquals(extras.map { it.bounds }.toSet(), result.excludedEdges.toSet())
            for ((i, target) in listOf(pair.left, pair.right).withIndex()) {
                val rect = extras[i].bounds
                val hit = WindowTap(target, TapPoint(rect.left - 0.5f, rect.top + 5f))
                assertEquals(CaptureTarget.OBSTRUCTED, hit.point.captureTarget(result.excludedEdges, false))
                assertFalse(WindowSafetyPolicy.isTapUnobstructed(hit, windows))
                assertFalse(WindowSafetyPolicy.isTapUnobstructed(hit, panes, excludedAtCapture = result.excludedEdges))
                val clear = WindowTap(target, TapPoint(target.bounds.left + 350f, 800f))
                assertTrue(WindowSafetyPolicy.isTapUnobstructed(clear, windows, 63f, result.excludedEdges))
            }
        }
        assertTrue(AppPairPolicy.verifyLayout(windows, controller, area, approval).allowed)
        assertFalse(AppPairPolicy.verify(windows, controller, area, null).allowed)
    }

    @Test fun matchingDetachedControlsExcludeTheirPixelsButLeaveBothPanesUsable() {
        checkConnection(controls)
        val across = listOf(TapPoint(250f, 120f), TapPoint(700f, 120f))
        val read = AppPairPolicy.verify(panes + controls, controller, area, approval)
        assertFalse(across.clearSegments(read.excludedEdges) { !it.onExcludedEdge(read.excludedEdges) })
    }

    @Test fun aDiagonalCannotSlipBetweenPixelsAtTheCornerOfEitherControl() {
        val captured = AppPairPolicy.verify(panes + controls, controller, area, approval).excludedEdges
        assertEquals(2, captured.size)
        for (dx in listOf(0f, 992f)) {
            fun clear(a: TapPoint, b: TapPoint): Boolean {
                val path = listOf(a.copy(x = a.x + dx), b.copy(x = b.x + dx))
                return path.clearSegments(captured) { !it.onExcludedEdge(captured) }
            }

            // Between (612,150) and (613,149) the stroke reaches (612.4,149.4).
            val a = TapPoint(580f, 171f)
            val b = TapPoint(634f, 135f)
            assertFalse(clear(a, b))
            assertFalse(clear(b, a))
            // Raw positions alone enter the lower left, rounded ones alone enter the upper left.
            assertFalse(clear(TapPoint(360f, 149f), TapPoint(370f, 151f)))
            assertFalse(clear(TapPoint(361f, 85f), TapPoint(369f, 81f)))
            assertTrue(clear(TapPoint(580f, 150f), TapPoint(634f, 150f)))
            assertTrue(clear(a.copy(y = 175f), b.copy(y = 139f)))
            assertTrue(clear(a, a))
        }
    }

    @Test fun pairedPlayStripsStayOutsideTheTapAreaAndNeverBecomeTargets() {
        checkConnection(strips)
        val windows = panes + strips
        val plan = planWindowInspection(windows, controller, area, approval, true, false)
        assertNull(plan.denied)
        assertEquals(listOf(0, 1, 2, 3), plan.applicationIndices)
        assertTrue(AppPairPolicy.isProtectedPackage("com.android.vending", controller))
        val wrong = approval.copy(rightPackage = "com.android.vending", rightWindowId = 22)
        assertEquals(SafetyIssue.PAIR_CHANGED, AppPairPolicy.verify(windows, controller, area, wrong).issue)
    }

    @Test fun aStripBesideTheDividerIsStillExcludedWhenItCrossesTheMidpoint() {
        val divider = ObservedWindow(WindowLayer.SPLIT_DIVIDER, null, ScreenRect(976, 0, 992, 2184), windowId = 30)
        val edge = strips.first().at(ScreenRect(913, 966, 976, 1218))
        val windows = panes + divider + edge + strips.last()
        val result = AppPairPolicy.verify(windows, controller, area, approval)
        assertEquals(SafetyIssue.NONE, result.issue)
        assertEquals(pair, result.pair)
        assertTrue(edge.bounds in result.excludedEdges)
        assertFalse(AppPairPolicy.verify(windows + edge.copy(windowId = 31), controller, area, approval).allowed)
    }

    @Test fun validPanesStillRequireSafeInteriorAndIndependentInputChecks() {
        val windows = panes + controls + strips
        val result = AppPairPolicy.verify(windows, controller, area, approval)
        assertEquals(SafetyIssue.NONE, result.issue)
        assertEquals(4, result.excludedEdges.size)
        assertEquals(result, AppPairPolicy.verify(windows.reversed(), controller, area, approval))
        for (extras in listOf(controls, strips)) {
            val left = panes.first()
            val small = left.copy(touchableRegion = listOf(left.bounds.copy(bottom = 8), left.bounds.copy(top = 2180)))
            blocked(listOf(small, panes.last()) + extras)
            val sensitive = listOf(left.copy(inputInspection = InputInspection.SENSITIVE), panes.last()) + extras
            assertEquals(SafetyIssue.SENSITIVE_INPUT, AppPairPolicy.verify(sensitive, controller, area, approval).issue)
            val replaced = listOf(left.copy(windowId = 81), panes.last()) + extras
            assertEquals(SafetyIssue.PAIR_CHANGED, AppPairPolicy.verify(replaced, controller, area, approval).issue)
        }
    }

    private fun blocked(windows: List<ObservedWindow>) {
        assertFalse(AppPairPolicy.discover(windows, controller, area).allowed)
        assertFalse(AppPairPolicy.verifyLayout(windows, controller, area, approval).allowed)
        assertFalse(AppPairPolicy.verify(windows, controller, area, approval).allowed)
    }

    @Test fun singleAmbiguousOrUnverifiedHandlesStillBlockAtEveryStage() {
        for (extras in listOf(controls, strips)) {
            val (a, b) = extras
            val box = b.bounds
            blocked(panes + a)
            blocked(panes + extras + b.copy(windowId = 40))
            blocked(panes + extras + b.copy(layer = WindowLayer.INPUT_METHOD, windowId = 41))
            blocked(listOf(panes.first(), panes.last().copy(touchableRegion = null)) + extras)
            for (invalid in listOf(
                b.copy(focused = true), b.copy(pictureInPicture = true), b.copy(windowId = a.windowId),
                b.copy(windowId = -1), b.copy(zOrder = panes.last().zOrder), b.copy(zOrder = 0),
                b.copy(displayId = 1), b.copy(touchableRegion = null),
                b.copy(touchableRegion = listOf(box.copy(right = box.right - 1))),
                b.copy(touchableRegion = listOf(box.copy(bottom = box.top + 5), box.copy(top = box.top + 6))),
                b.at(box.copy(left = box.left - 1)), b.at(box.copy(bottom = box.bottom + 240)),
            )) blocked(panes + a + invalid)
        }
    }

    @Test fun handlesScaleWithDisplayDensityWithoutAssumingEqualPaneWidths() {
        val bounds = ScreenRect(0, 0, 1020, 1140)
        val work = SplitWorkArea(bounds, bounds.copy(top = 44, bottom = 1100), 24)
        val apps = listOf(panes[0].at(bounds.copy(right = 600)), panes[1].at(bounds.copy(left = 620)))
        val grips = listOf(controls[0].at(ScreenRect(252, 76, 347, 101)),
            controls[1].at(ScreenRect(772, 76, 867, 101)))
        val edges = listOf(strips[0].at(ScreenRect(576, 500, 600, 596)),
            strips[1].at(ScreenRect(996, 280, 1020, 376)))
        val result = AppPairPolicy.select(apps + grips + edges, controller, work)
        assertEquals(SafetyIssue.NONE, result.issue)
        assertEquals(4, result.excludedEdges.size)
        assertFalse(AppPairPolicy.select(apps + grips + edges, controller, work.copy(tolerancePx = 23)).allowed)
    }

    @Test fun openingAnAdjustmentMenuEvenWithUnchangedIdsStopsDelivery() {
        val (a, b) = controls
        val menu = b.bounds.copy(left = 1120, right = 1820, bottom = 556)
        val opened = panes + a + b.at(menu)
        blocked(opened)
        val point = WindowTap(pair.right, TapPoint(1400f, 400f))
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(point, panes + controls, 63f))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(point, opened, 63f))
        blocked(panes + controls.map { it.at(it.bounds.copy(bottom = 450)) })
        blocked(panes + controls.map { it.at(it.bounds.copy(top = 650, bottom = 716)) })
        blocked(panes + controls.map { it.copy(platformType = null) })
        blocked(panes + a + b.at(b.bounds.copy(top = 300, bottom = 366)))
    }

    @Test fun protectedOrUnknownAppWindowsCannotUseTheRightMarginAsABlanketException() {
        val (a, b) = strips
        blocked(panes + strips.map { it.copy(packageName = "sample.other") })
        blocked(panes + strips.map { it.copy(platformType = null) })
        blocked(panes + strips + a.copy(layer = WindowLayer.ACCESSIBILITY, windowId = 51))
        blocked(panes + strips + a.copy(layer = WindowLayer.SPLIT_DIVIDER, windowId = 52))
        blocked(panes + strips.map { it.copy(packageName = "com.google.android.gms") })
        blocked(panes + strips.map { it.at(it.bounds.copy(left = it.bounds.left - 1)) })
        blocked(panes + a + b.copy(packageName = null))
        blocked(panes + a + b.at(a.bounds))
        blocked(panes + a + b.at(b.bounds.copy(right = b.bounds.right - 1)))
        blocked(panes.map { it.copy(focused = false) } + a + b.copy(focused = true))
        for (index in (panes + strips).indices) {
            for (state in listOf(InputInspection.UNAVAILABLE, InputInspection.SENSITIVE,
                InputInspection.TIME_BUDGET_EXCEEDED)) {
                val windows = (panes + strips).mapIndexed { i, w ->
                    if (i == index) w.copy(inputInspection = state) else w
                }
                assertFalse(AppPairPolicy.verify(windows, controller, area, approval).allowed)
            }
        }
    }
}
