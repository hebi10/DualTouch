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

    @Test fun gameSplitCanChangeFocusWithOnlyOneDetachedGripOrTwoAtDifferentHeights() {
        val (left, right) = controls
        val shifted = right.at(right.bounds.copy(top = 104, bottom = 170))
        for (grips in listOf(listOf(left), listOf(right), listOf(left, shifted))) {
            for (focus in 0..1) {
                val apps = panes.mapIndexed { i, pane -> pane.copy(focused = i == focus) }
                val windows = (apps + strips + grips).reversed()
                val exclusions = (grips + strips).map { it.bounds }.toSet()
                for (stage in ConnectionStage.entries) {
                    val result = assessConnection(stage, windows, controller, area,
                        if (stage.requiresInputCheck) approval else null, 8, false)
                    assertEquals(stage.name, SafetyIssue.NONE, result.issue)
                    assertEquals(pair, result.pair)
                    assertEquals(exclusions, result.excludedEdges.toSet())
                }
                for (layoutOnly in listOf(true, false)) {
                    val result = running(windows, layoutOnly)
                    assertEquals(SafetyIssue.NONE, result.issue)
                    assertEquals(pair, result.pair)
                    assertEquals(exclusions, result.excludedEdges.toSet())
                }
                val captured = running(windows).excludedEdges
                fun routed(x: Float) = pair.contactBoundary(TapPoint(x, 400f), TouchSide.RIGHT,
                    63f, CalibrationOffset.ZERO, captured) as ContactBoundary.Accept
                assertEquals(listOf(pair.right, pair.left), routed(1400f).taps.map { it.window })
                assertEquals(listOf(pair.left), routed(408f).taps.map { it.window })
                val hit = WindowTap(if (grips.first() == left) pair.left else pair.right,
                    TapPoint(grips.first().bounds.left - 0.4f, 120f))
                assertFalse(WindowSafetyPolicy.isTapUnobstructed(hit, windows, 63f))
                assertFalse(WindowSafetyPolicy.isTapUnobstructed(hit, apps, 63f, captured))
            }
        }
    }

    @Test fun oneGripCanReachTheTopWhileTheOtherIsStillDetached() {
        val (left, right) = controls
        val flush = right.at(right.bounds.copy(top = 0, bottom = 66))
        val windows = panes + strips + left + flush
        val result = running(windows)
        assertEquals(SafetyIssue.NONE, result.issue)
        assertEquals((strips + left + flush).map { it.bounds }.toSet(), result.excludedEdges.toSet())
        blocked(panes + left + flush)
        blocked(panes + strips + left + flush.at(flush.bounds.copy(bottom = 560)))
    }

    @Test fun pairedPlayStripsBesideASideCutoutStillProveTheGameLayout() {
        val windows = panes + strips + controls.first()
        val camera = ScreenRect(1888, 1000, 1968, 1080)
        val side = area.copy(usable = display.copy(right = camera.left))
        val work = side.withTapArea(display, listOf(camera))
        val expected = (strips + controls.first()).map { it.bounds }.toSet() + camera
        val start = assessConnection(ConnectionStage.START, windows, controller, work, approval, 8, false)
        val active = AppPairPolicy.verifyRunning(windows, controller, work, approval, layoutOnly = true)
        for (read in listOf(start, active)) {
            assertEquals(SafetyIssue.NONE, read.issue)
            assertEquals(pair, read.pair)
            assertEquals(expected, read.excludedEdges.toSet())
        }
        for (invalid in listOf(side.withTapArea(display, emptyList()),
                side.withTapArea(display.copy(right = 1940), listOf(camera)),
                side.withTapArea(display, listOf(camera.copy(top = 600, bottom = 680))))) {
            assertFalse(AppPairPolicy.select(windows, controller, invalid).allowed)
        }
    }

    @Test fun menuRemovalMayWaitWithOneVerifiedGripButStillRequiresAFreshStartCheck() {
        val grip = controls.first()
        val split = panes + strips + grip
        val menu = ObservedWindow(WindowLayer.ACCESSIBILITY, null, ScreenRect(1300, 500, 1650, 1200),
            windowId = 33, zOrder = 10)
        fun canWait(windows: List<ObservedWindow>) = mayAwaitMenuRemoval(windows, controller, approval, area)
        assertTrue(canWait(split + menu))
        assertFalse(canWait(split + menu.copy(packageName = "foreign")))
        assertFalse(canWait(panes + grip + menu))
        assertFalse(canWait(panes + strips + grip.at(grip.bounds.copy(bottom = 560)) + menu))
        assertFalse(canWait(split))
        assertEquals(SafetyIssue.ACCESSIBILITY_OVERLAY,
            assessConnection(ConnectionStage.START, split + menu, controller, area, approval, 8, false).issue)
        assertTrue(assessConnection(ConnectionStage.START, split, controller, area, approval, 8, false).allowed)
    }

    @Test fun onlyTheActualCameraHoleBlocksTheTopRowInImmersiveMode() {
        val camera = ScreenRect(1450, 0, 1520, 80)
        val cutout = area.copy(usable = display.copy(top = 80))
        val immersive = cutout.withTapArea(display, listOf(camera))
        val top = TapPoint(1066f, 40f)
        val hole = TapPoint(1480f, 40f)
        fun canTap(work: SplitWorkArea, p: TapPoint): Boolean {
            val start = assessConnection(ConnectionStage.START, panes, controller, work, approval, 8, false)
            val active = AppPairPolicy.verifyRunning(panes, controller, work, approval, layoutOnly = true)
            assertTrue(start.allowed && active.allowed)
            assertEquals(start.excludedEdges, active.excludedEdges)
            return pair.checkedShortTap(p, p, TouchSide.RIGHT, 63f, CalibrationOffset.ZERO, active.excludedEdges) {
                it.shortTapInset(63f, work.edgeTapArea, panes) != null
            } != null
        }
        assertTrue(canTap(immersive, top))
        assertFalse(canTap(immersive, hole))
        val peerCamera = ScreenRect(458, 0, 528, 80)
        assertFalse(canTap(cutout.withTapArea(display, listOf(peerCamera)), hole))
        assertFalse(canTap(cutout.withTapArea(display.copy(top = 60), listOf(camera)), top))
        assertFalse(canTap(cutout.withTapArea(display, emptyList()), top))
        assertFalse(canTap(cutout.withTapArea(display, listOf(camera.copy(top = 10))), top))
    }

    @Test fun bottomMenusMustClearMandatoryGesturesEvenOutsideTheVisibleBar() {
        val bars = display.copy(bottom = display.bottom - 60)
        val safe = display.copy(bottom = bars.bottom - 24)
        val work = area.copy(usable = bars).withTapArea(safe, emptyList())
        val reads = listOf(
            assessConnection(ConnectionStage.START, panes, controller, work, approval, 8, false),
            AppPairPolicy.verifyRunning(panes, controller, work, approval, layoutOnly = false),
        )
        for (read in reads) {
            assertTrue(read.allowed)
            for (side in TouchSide.entries) {
                val x = if (side == TouchSide.LEFT) 10f else display.right - 10f
                fun route(y: Float): ContactBoundary.Accept? {
                    val point = TapPoint(x, y)
                    return pair.checkedShortTap(point, point, side, 63f, CalibrationOffset.ZERO,
                        read.excludedEdges) { it.shortTapInset(63f, work.edgeTapArea, panes) != null }
                }
                assertNull(route(bars.bottom - 10f))
                assertNull(route(safe.bottom - 0.2f)) // rounds into the reserved strip
                assertEquals(2, route(safe.bottom - 10f)?.taps?.size)
            }
        }
    }

    @Test fun onlyANewDownMayUseTheReopenedBottomMenuInEitherDirection() {
        val bars = area.copy(edgeTapArea = display.copy(bottom = 2124))
        val open = area.copy(edgeTapArea = display)
        fun edges(work: SplitWorkArea) = AppPairPolicy.verifyRunning(panes, controller, work, approval, false)
            .also { assertTrue(it.allowed) }.excludedEdges
        val initial = edges(bars)
        val fresh = edges(open)
        val held = requireNotNull(initial.includingExclusions(fresh))
        for (side in TouchSide.entries) {
            val pane = pair.source(side).bounds
            for (x in listOf(pane.left + 85f, pane.left + 488f, pane.right - 85f)) {
                val p = TapPoint(x, display.bottom - 10f)
                fun tap(masks: List<ScreenRect>) = pair.checkedShortTap(p, p, side, 63f, CalibrationOffset.ZERO, masks) {
                    it.shortTapInset(63f, open.edgeTapArea, panes) != null
                }
                assertNull(tap(initial))
                assertNull(tap(held))
                repeat(2) { assertEquals(2, tap(fresh)?.taps?.size) }
            }
        }
    }

    @Test fun startAndRunningChecksPinSystemWindowsAndInsetsAcrossAnImmersiveTransition() {
        val bars = area.copy(edgeTapArea = display.copy(top = 60, bottom = 2124))
        val box = ScreenRect(0, 360, 60, 600)
        val control = ObservedWindow(WindowLayer.SYSTEM, null, box, windowId = 45,
            zOrder = 10, touchableRegion = listOf(box))
        val windows = panes + control
        val start = assessConnection(ConnectionStage.START, windows, controller, bars, approval, 8, false)
        val changed = AppPairPolicy.verifyRunning(windows, controller, bars, approval, layoutOnly = true)
        val fresh = AppPairPolicy.verifyRunning(panes, controller, area.copy(edgeTapArea = display),
            approval, layoutOnly = false)
        assertTrue(fresh.allowed)
        for (read in listOf(start, changed, AppPairPolicy.verifyRunning(windows, controller, bars, approval, false))) {
            assertTrue(read.allowed)
            val pinned = requireNotNull(read.excludedEdges.includingExclusions(fresh.excludedEdges))
            for (p in listOf(TapPoint(74f, 40f), TapPoint(1066f, 40f), TapPoint(40f, 450f), TapPoint(1400f, 2150f))) {
                assertTrue(pair.shortTapBoundary(p, TouchSide.RIGHT, 63f, CalibrationOffset.ZERO) is ContactBoundary.Accept)
                assertNull(pair.checkedShortTap(p, p, TouchSide.RIGHT, 63f, CalibrationOffset.ZERO, pinned) { true })
            }
            val clear = TapPoint(40f, 750f)
            assertNotNull(pair.checkedShortTap(clear, clear, TouchSide.RIGHT, 63f, CalibrationOffset.ZERO, pinned) { true })
        }
    }

    @Test fun gameStripsCannotAuthorizeAnExpandedMenuOrUnverifiedControl() {
        val base = panes + strips
        val a = controls.first()
        for (unsafe in listOf(a.copy(focused = true), a.copy(platformType = -1),
            a.copy(windowId = strips.first().windowId), a.copy(touchableRegion = null),
            a.copy(zOrder = panes.first().zOrder), a.copy(pictureInPicture = true),
            a.at(a.bounds.copy(top = 500, bottom = 566)), a.at(a.bounds.copy(bottom = 550)),
            a.at(a.bounds.copy(left = 25, right = 950)))) {
            blocked(base + unsafe)
            assertFalse(running(base + unsafe).allowed)
        }
        blocked(base + a + a.copy(windowId = 42))
        blocked(panes + strips.first() + a)
        blocked(panes + strips.map { it.copy(packageName = "other.app") } + a)
        assertEquals(SafetyIssue.SENSITIVE_INPUT, running(base.map {
            if (it == panes.first()) it.copy(inputInspection = InputInspection.SENSITIVE) else it
        } + a).issue)
        assertEquals(SafetyIssue.PAIR_CHANGED, running(base + a, approved = approval.copy(leftWindowId = 87)).issue)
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

    // Synthetic touch regions. The observed type -1 blocker did not report its dimensions.
    private val boosterPackage = "com.samsung.android.game.gametools"
    private val handle = ScreenRect(1880, 420, 1968, 600)
    private val raw = ObservedWindow(WindowLayer.OTHER, null, handle, windowId = 35, zOrder = 9,
        touchableRegion = listOf(handle), platformType = -1)

    private fun resolve(window: ObservedWindow = raw, rootId: Int = window.windowId,
                        pkg: String? = boosterPackage, unique: Boolean = true, expired: Boolean = false,
                        describe: Boolean = true) =
        window.resolveSamsungChrome(panes, area, unique, expired, describe) { rootId to pkg }

    private fun running(windows: List<ObservedWindow>, layoutOnly: Boolean = false,
                        approved: AppPairApproval? = approval) =
        AppPairPolicy.verifyRunning(windows, controller, area, approved, layoutOnly)

    @Test fun staggeredPlayHandlesBlockEitherEndpointButLeaveTheNextCornerTapClear() {
        val work = area.copy(edgeTapArea = display)
        val windows = panes + strips + controls
        val checked = AppPairPolicy.verifyRunning(windows, controller, work, approval, layoutOnly = false)
        assertEquals(pair, checked.pair)
        fun route(x: Float, y: Float, upY: Float = y) = pair.checkedShortTap(
            TapPoint(x, y), TapPoint(x, upY), TouchSide.RIGHT, 63f, CalibrationOffset.ZERO,
            checked.excludedEdges,
        ) { tap ->
            val inset = tap.shortTapInset(63f, work.edgeTapArea, windows)
            inset != null && WindowSafetyPolicy.isTapUnobstructed(tap, windows, inset)
        }
        assertNull(route(1928f, 600f)) // touched pane
        assertNull(route(1928f, 840f)) // projected pane only
        assertNull(route(1928f, 957f, 950f)) // slight motion into the other pane's strip
        assertNull(route(1928f, 950f, 957f))
        assertEquals(2, route(1928f, 960f)?.taps?.size)
        assertEquals(2, route(1928f, 2144f)?.taps?.size)
        assertEquals(2, route(1928f, 40f)?.taps?.size)
        assertEquals(1, route(40f, 40f)?.taps?.size)
        // Fold dimensions at the outermost pixels, including a handle on only the mapped pane.
        assertEquals(listOf(TapPoint(1967f, 2183f), TapPoint(975f, 2183f)),
            route(1967f, 2183f)?.taps?.map { it.point.gesturePixel() })
        // Sample the resource and menu rows across the right pane, including the + and More corners.
        for (x in listOf(1000f, 1100f, 1330f, 1500f, 1730f, 1936f)) {
            for (y in listOf(10f, 32f, 2150f, 2180f)) {
                assertEquals(listOf(TapPoint(x, y), TapPoint(x - 992f, y)),
                    route(x, y)?.taps?.map { it.point.gesturePixel() })
            }
        }
        assertNull(route(1470f, 104f)) // actual split control
        assertEquals(2, route(1964f, 4f)?.taps?.size)
        assertEquals(2, route(996f, 4f)?.taps?.size)
        assertNull(route(1964f, 600f))
        assertNull(route(1964f, 840f))
        assertNull(route(1964f, 947f, 955f))
        assertEquals(2, route(1964f, 955f)?.taps?.size)
        assertEquals(1, route(4f, 4f)?.taps?.size)
    }

    @Test fun aFullRecheckAfterACoveredPointMustRejectRealWindowOrInputChanges() {
        val work = area.copy(edgeTapArea = display)
        fun check(windows: List<ObservedWindow>) =
            AppPairPolicy.verifyRunning(windows, controller, work, approval, layoutOnly = false)
        assertTrue(check(panes + strips).allowed)
        assertEquals(SafetyIssue.PAIR_CHANGED, check(listOf(panes[0], panes[1].copy(windowId = 50))).issue)
        assertEquals(SafetyIssue.SENSITIVE_INPUT, check(listOf(panes[0],
            panes[1].copy(inputInspection = InputInspection.SENSITIVE))).issue)
        assertEquals(SafetyIssue.KEYBOARD, check(panes + ObservedWindow(
            WindowLayer.INPUT_METHOD, "keyboard", display.copy(top = 1400), windowId = 80)).issue)
        assertEquals(SafetyIssue.TAP_OBSTRUCTED, check(panes + raw.at(display).copy(zOrder = 20)).issue)
    }

    @Test fun runningPairDoesNotNeedAnOwnerForADisjointHandleDuringHandoff() {
        val windows = panes + strips + raw
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, AppPairPolicy.discover(windows, controller, area).issue)
        val plan = planWindowInspection(windows, controller, area, approval, false, false, running = true)
        assertNull(plan.denied)
        assertEquals(listOf(0, 1, 2, 3), plan.applicationIndices)
        assertNotNull(planWindowInspection(windows, controller, area, approval, false, false).denied)
        assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT,
            planWindowInspection(windows, controller, area, approval, false, true, running = true).denied?.issue)
        for (layoutOnly in listOf(true, false)) {
            val result = running(windows, layoutOnly)
            assertEquals(SafetyIssue.NONE, result.issue)
            assertEquals(pair, result.pair)
            assertEquals(setOf(handle, strips[0].bounds, strips[1].bounds), result.excludedEdges.toSet())
            val clear = WindowTap(pair.right, TapPoint(1400f, 500f))
            assertTrue(WindowSafetyPolicy.isTapUnobstructed(clear, windows, 63f, result.excludedEdges))
            val hit = clear.copy(point = TapPoint(1879.6f, 500f))
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(hit, panes, 63f, result.excludedEdges))
            assertTrue(pair.contactBoundary(TapPoint(888f, 500f), TouchSide.LEFT, 63f,
                CalibrationOffset.ZERO, result.excludedEdges) is ContactBoundary.Outside)
        }
    }

    @Test fun runningPairPinsFragmentsOnBothPanesEvenAfterTheyDisappear() {
        val a = ScreenRect(200, 400, 300, 480)
        val b = ScreenRect(1300, 420, 1380, 510)
        val frame = raw.copy(bounds = ScreenRect(200, 400, 1380, 510), touchableRegion = listOf(a, b))
        val checked = running(panes + frame)
        assertEquals(SafetyIssue.NONE, checked.issue)
        assertEquals(listOf(a, b), checked.excludedEdges)
        for (x in listOf(250f, 1350f)) {
            val crossing = listOf(TapPoint(x, 300f), TapPoint(x, 600f))
            assertFalse(crossing.clearSegments(checked.excludedEdges) { true })
        }
        val clear = listOf(TapPoint(400f, 450f), TapPoint(720f, 450f))
        assertTrue(clear.clearSegments(checked.excludedEdges) { true })
    }

    @Test fun runningPairKeepsTheBackgroundOutAndProtectsASideStripAcrossLayerChanges() {
        val background = raw.at(display).copy(zOrder = 1)
        val below = raw.copy(zOrder = 2, windowId = 70)
        for (z in listOf(2, 4, 6)) {
            val edge = below.copy(zOrder = z)
            val result = running(panes + background + edge)
            assertEquals(pair, result.pair)
            assertEquals(listOf(handle), result.excludedEdges)
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(
                WindowTap(pair.right, TapPoint(1885f, 500f)), panes + edge, 63f, result.excludedEdges))
        }
    }

    @Test fun firstTouchKeepsTheSamsungGestureStripEvenIfItVanishesBeforeRelease() {
        val strip = ScreenRect(1905, 300, 1968, 900)
        for (z in listOf(1, 9)) {
            val gesture = resolve(raw.at(strip).copy(zOrder = z), pkg = SAMSUNG_GESTURE_PACKAGE)
            assertTrue(gesture.samsungChromeOwner)
            checkDisappearingEdge(panes + gesture)
        }
    }

    @Test fun anExposedSystemStripCannotTurnIntoAMenuTapWhenTheAppRegionExpands() {
        val gap = ScreenRect(1905, 300, 1968, 900)
        val pane = panes.last()
        val box = pane.bounds
        val clipped = pane.copy(touchableRegion = listOf(
            box.copy(bottom = gap.top), box.copy(top = gap.bottom),
            ScreenRect(box.left, gap.top, gap.left, gap.bottom),
        ))
        val system = ObservedWindow(WindowLayer.SYSTEM, null, gap, windowId = 72,
            zOrder = 1, touchableRegion = listOf(gap))
        checkDisappearingEdge(listOf(panes.first(), clipped, system))
    }

    @Test fun missingInitialTouchableRegionDoesNotGrantTheNarrowerMarginOnRelease() {
        val unknown = panes.last().copy(touchableRegion = null)
        checkDisappearingEdge(listOf(panes.first(), unknown), adjacentX = 1800f)
    }

    private fun checkDisappearingEdge(windows: List<ObservedWindow>, adjacentX: Float = 1928f) {
        val work = area.copy(edgeTapArea = display)
        val start = assessConnection(ConnectionStage.START, windows, controller, work, approval, 8, false)
        val layout = AppPairPolicy.verifyRunning(windows, controller, work, approval, layoutOnly = true)
        val fresh = AppPairPolicy.verifyRunning(panes, controller, work, approval, layoutOnly = false)
        assertTrue(fresh.allowed)
        fun reachable(p: TapPoint, masks: List<ScreenRect>) =
            pair.checkedShortTap(p, p, TouchSide.RIGHT, 63f, CalibrationOffset.ZERO, masks) {
                it.shortTapInset(63f, work.edgeTapArea, panes) != null
            }
        val covered = TapPoint(1928f, 500f)
        assertNotNull(reachable(covered, fresh.excludedEdges))
        for (initial in listOf(start, layout)) {
            assertEquals(SafetyIssue.NONE, initial.issue)
            val pinned = requireNotNull(initial.excludedEdges.includingExclusions(fresh.excludedEdges))
            assertNull(reachable(covered, pinned))
            assertNotNull(reachable(TapPoint(adjacentX, 1100f), pinned))
        }
    }

    @Test fun theExposedPartOfALowerWindowCannotBecomeAnAppTapWhenTheGapCloses() {
        val pane = panes.first()
        val box = pane.bounds
        val gap = ScreenRect(280, 700, 420, 800)
        val clipped = pane.copy(touchableRegion = listOf(
            box.copy(bottom = gap.top), box.copy(top = gap.bottom),
            ScreenRect(box.left, gap.top, gap.left, gap.bottom),
            ScreenRect(gap.right, gap.top, box.right, gap.bottom),
        ))
        for (lower in listOf(gap, display)) {
            val windows = listOf(clipped, panes.last(), raw.at(lower).copy(zOrder = 1))
            val result = running(windows)
            assertEquals(pair, result.pair)
            assertEquals(listOf(gap), result.excludedEdges)
            val hit = WindowTap(pair.left, TapPoint(310f, 720f))
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(hit, panes, 63f, result.excludedEdges))
            assertTrue(WindowSafetyPolicy.isTapUnobstructed(hit.copy(point = TapPoint(600f, 720f)),
                panes, 63f, result.excludedEdges))
        }
    }

    @Test fun multiplePiecesCannotDisguiseOneLargeObstruction() {
        val a = raw.at(ScreenRect(1100, 200, 1700, 600))
        val b = raw.at(ScreenRect(1100, 600, 1700, 1000)).copy(windowId = 56)
        assertTrue(running(panes + a).allowed)
        assertFalse(running(panes + a + b).allowed)
        assertFalse(running(panes + raw.copy(windowId = pair.left.windowId)).allowed)
        assertFalse(running(listOf(panes.first().copy(touchableRegion = null), panes.last(), raw)).allowed)
    }

    @Test fun unsafeMasksCannotBeDeferredAsASlowFocusReadDuringDispatch() {
        for (bad in listOf(raw.copy(displayId = 1), raw.copy(windowId = pair.left.windowId),
            raw.copy(touchableRegion = null), raw.copy(touchableRegion = emptyList()))) {
            val result = running(panes + bad, layoutOnly = true)
            assertFalse(result.allowed)
            assertFalse(result.issue.isInconclusiveInspection())
        }
    }

    @Test fun movingObstructionsProtectTheWholeContactWithoutStoppingAClearDrag() {
        val moved = ScreenRect(1200, 900, 1260, 950)
        val initial = running(panes + raw).excludedEdges
        val latest = running(panes + raw.at(moved)).excludedEdges
        val both = requireNotNull(initial.includingExclusions(latest))
        val pinned = requireNotNull(both.includingExclusions(emptyList()))
        assertEquals(listOf(handle, moved), pinned)
        assertEquals(pinned, pinned.includingExclusions(latest))
        fun clear(x: Float) = listOf(TapPoint(x, 300f), TapPoint(x, 1050f)).clearSegments(pinned) { true }
        assertTrue(clear(1500f))
        assertFalse(clear(1882f))
        assertFalse(clear(1220f))
        val churn = List(512) { ScreenRect(it, 0, it + 1, 8) }
        assertNull(pinned.includingExclusions(churn))
    }

    @Test fun coordinatesNeverApproveANewPaneOrAnUnverifiedTarget() {
        val windows = panes + raw
        assertFalse(running(windows, approved = null).allowed)
        assertFalse(running(windows, approved = approval.copy(rightWindowId = 36)).allowed)
        assertFalse(running(windows, approved = approval.copy(leftPackage = "other.app")).allowed)
        assertFalse(running(windows, approved = approval.copy(leftBounds = display)).allowed)
        assertFalse(running(panes.drop(1) + raw).allowed)
        for (bad in listOf(raw.copy(focused = true), raw.copy(pictureInPicture = true),
            raw.copy(displayId = 1), raw.copy(touchableRegion = null), raw.at(display),
            raw.copy(touchableRegion = listOf(handle.copy(top = 421))),
            raw.copy(layer = WindowLayer.ACCESSIBILITY), raw.copy(layer = WindowLayer.INPUT_METHOD))) {
            assertFalse(running(panes + bad, layoutOnly = true).allowed)
            assertFalse(running(panes + bad).allowed)
        }
        assertFalse(running(panes + raw + strips.first()).allowed)
        assertFalse(running(panes.map { it.copy(focused = false) } + raw).allowed)
        val sensitive = panes.first().copy(inputInspection = InputInspection.SENSITIVE)
        assertEquals(SafetyIssue.SENSITIVE_INPUT, running(listOf(sensitive, panes.last(), raw)).issue)
    }

    @Test fun gameBoosterBesidePlayStripsLeavesOnlyTheTwoApprovedPanes() {
        for (stage in ConnectionStage.entries) {
            val reported = panes + strips
            val targets = requireNotNull(AppPairPolicy.splitAppWindows(reported, reported + raw, area))
            assertEquals(panes, targets)
            val booster = raw.resolveSamsungChrome(targets, area, true, false, true) { 35 to boosterPackage }
            val windows = listOf(booster) + reported.reversed()
            val check = assessConnection(stage, windows, controller, area,
                if (stage.requiresInputCheck) approval else null, 12, false)
            assertEquals(stage.name, SafetyIssue.NONE, check.issue)
            assertEquals(pair, check.pair)
            assertEquals(4, check.diagnostics?.appWindows)
            assertEquals(1, check.diagnostics?.focusedApps)
            assertEquals(setOf(handle, strips[0].bounds, strips[1].bounds), check.excludedEdges.toSet())
            assertEquals(listOf(3, 4, 1, 2), planWindowInspection(windows, controller, area, approval,
                describeBlockers = false, expired = false).applicationIndices)
        }
        val windows = panes + strips + resolve(describe = false)
        assertTrue(AppPairPolicy.verify(windows, controller, area, approval).allowed)
        assertFalse(AppPairPolicy.verify(windows, controller, area, null).allowed)
        assertEquals(SafetyIssue.PAIR_CHANGED, AppPairPolicy.verify(windows, controller, area,
            approval.copy(rightWindowId = 35)).issue)
        val sensitive = panes + strips[0] + strips[1].copy(inputInspection = InputInspection.SENSITIVE)
        assertEquals(SafetyIssue.SENSITIVE_INPUT, AppPairPolicy.verify(sensitive + resolve(), controller,
            area, approval).issue)
    }

    @Test fun boosterCannotBecomeAnApprovedAppOrImpersonateTheHandleByName() {
        assertTrue(AppPairPolicy.isProtectedPackage(boosterPackage, controller))
        assertEquals(SafetyIssue.PROTECTED_APP, AppPairPolicy.discover(
            listOf(panes[0], panes[1].copy(packageName = boosterPackage)), controller, area).issue)
        for (bad in listOf(raw.copy(packageName = boosterPackage), resolve(rootId = 93),
            resolve(unique = false), resolve(expired = true), resolve(pkg = null),
            resolve(pkg = "com.samsung.android.game.gametools.fake"), resolve(raw.copy(windowId = -1)),
            resolve(raw.copy(focused = true)), resolve(raw.copy(displayId = 1)),
            resolve(raw.copy(pictureInPicture = true)), resolve(raw.copy(platformType = 42)),
            resolve(raw.copy(touchableRegion = null)), resolve(raw.copy(zOrder = panes[1].zOrder)))) {
            blocked(panes + bad)
        }
    }

    @Test fun boosterPixelsStayExcludedForTheWholeContactEvenAfterTheBarDisappears() {
        // Include a bar inside the outer band, inset from the display edge.
        for (box in listOf(handle, ScreenRect(1850, 425, 1920, 575), ScreenRect(1926, 446, 1942, 572))) {
            val windows = panes + resolve(raw.at(box), describe = false)
            val checked = AppPairPolicy.verify(windows, controller, area, approval)
            assertEquals(SafetyIssue.NONE, checked.issue)
            assertEquals(listOf(box), checked.excludedEdges)
            val hit = WindowTap(pair.right, TapPoint(box.left - 0.5f, 500f))
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(hit, windows))
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(hit, panes, excludedAtCapture = checked.excludedEdges))
            assertTrue(WindowSafetyPolicy.isTapUnobstructed(WindowTap(pair.right, TapPoint(1500f, 500f)), windows, 63f))
        }
        val edges = AppPairPolicy.verify(panes + resolve(), controller, area, approval).excludedEdges
        val drag = listOf(TapPoint(1890f, 350f), TapPoint(1890f, 700f))
        assertFalse(drag.clearSegments(edges) { !it.onExcludedEdge(edges) })
    }

    @Test fun aChangedOrExpandedBoosterNeverInheritsAnEdgeApproval() {
        val booster = resolve()
        val wide = handle.copy(left = 1841)
        for (box in listOf(wide, handle.copy(bottom = 799), ScreenRect(1200, 420, 1288, 600),
            ScreenRect(892, 420, 976, 600), ScreenRect(1420, 60, 1968, 1100), display)) {
            blocked(panes + booster.at(box))
            blocked(panes + strips + resolve(raw.at(box)))
        }
        blocked(panes + booster.copy(touchableRegion = listOf(handle.copy(bottom = 450), handle.copy(top = 570))))
        blocked(panes + booster.copy(focused = true))
        blocked(panes + booster.copy(layer = WindowLayer.INPUT_METHOD))
        blocked(panes + booster + raw.copy(windowId = 88))
        blocked(listOf(panes[0].copy(touchableRegion = null), panes[1], booster))
        blocked(listOf(panes[0].copy(packageName = "unrelated.app"), panes[1], booster))
    }

    @Test fun aRejectedUnclassifiedWindowReportsItsOverlapWithoutTrustingTheLabel() {
        val other = resolve(pkg = "another.owner").copy(packageName = boosterPackage)
        val result = AppPairPolicy.discover(panes + strips + other, controller, area)
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, result.issue)
        val row = requireNotNull(result.blockedWindows).windows.single()
        assertFalse(row.samsungOwnerVerified)
        assertEquals(SamsungWindowBlockReason.OWNER_NOT_RECOGNIZED, row.samsungReason)
        val overlap = row.overlaps.singleOrNull()
        assertEquals(88, overlap?.widthPx)
        assertEquals(180, overlap?.heightPx)
        assertEquals(BlockedWindowLayerRelation.AHEAD, overlap?.relation)
    }

    @Test fun aFocusedUnclassifiedWindowKeepsThePairBlockedUntilAppFocusReturns() {
        val unfocused = panes.map { it.copy(focused = false) }
        val external = raw.copy(focused = true)
        val windows = unfocused + external
        val result = assessConnection(ConnectionStage.REFRESH, windows, controller, area, null, 2, false)
        assertEquals(SafetyIssue.NO_FOCUSED_TARGET, result.issue)
        assertEquals(0, result.diagnostics?.focusedApps)
        assertNull(AppPairPolicy.windowWithVerifiedInputFocus(windows, 1, "sample.split", area))
        blocked(windows)
        blocked(unfocused + external.copy(packageName = boosterPackage))
        assertEquals(BlockedWindowArea.RIGHT, result.blockedWindows?.windows?.single()?.overlaps?.singleOrNull()?.area)
        assertTrue(AppPairPolicy.verify(panes + resolve(), controller, area, approval).allowed)
    }

    @Test fun adjacentVerifiedBoosterWindowsCannotDivideAnExpandedPanelIntoShortBars() {
        val first = resolve(raw.at(handle.copy(bottom = 640)))
        val second = resolve(raw.at(handle.copy(top = 640, bottom = 860)).copy(windowId = 88))
        val windows = panes + strips
        assertTrue(first.samsungChromeOwner && second.samsungChromeOwner)
        assertTrue(AppPairPolicy.discover(windows + first, controller, area).allowed)
        assertTrue(AppPairPolicy.discover(windows + second, controller, area).allowed)
        blocked(windows + first + second)
        blocked(panes + second + first)
    }

    @Test fun aOnePixelMoveOffTheMirroredHandleCannotTurnAnObstructedDownIntoATap() {
        val snapshot = AppPairPolicy.verify(panes + resolve(), controller, area, approval)
        assertEquals(listOf(handle), snapshot.excludedEdges)
        fun boundary(x: Float, side: TouchSide = TouchSide.LEFT, offset: CalibrationOffset = CalibrationOffset.ZERO) =
            pair.contactBoundary(TapPoint(x, 500f), side, 63f, offset, snapshot.excludedEdges)
        assertTrue(boundary(887f) is ContactBoundary.Accept)
        assertTrue(boundary(888f, TouchSide.RIGHT) is ContactBoundary.Accept)
        assertTrue(boundary(888f) is ContactBoundary.Outside)
        assertTrue(boundary(887.6f) is ContactBoundary.Outside)
        assertTrue(boundary(870f, offset = CalibrationOffset(0.02f, 0f)) is ContactBoundary.Outside)
        assertTrue(boundary(1880f, TouchSide.RIGHT) is ContactBoundary.Outside)
    }
}
