package com.hebi.dualtouch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowSafetyPolicyTest {
    @Test fun preparedTraceMatchesPreviousPointChecksAcrossEdgesAndWindowChanges() {
        val bounds = ScreenRect(0, 0, 96, 80)
        val app = ObservedWindow(WindowLayer.APPLICATION, "probe", bounds, windowId = 4, zOrder = 5)
        val snapshot = WindowSnapshot("probe", bounds, windowId = 4)
        val strip = ScreenRect(32, 0, 42, 80)
        val mask = listOf(ScreenRect(61, 0, 65, 80))
        val other = ObservedWindow(WindowLayer.SYSTEM, "cover", strip, zOrder = 5)
        val gesture = other.copy(packageName = SAMSUNG_GESTURE_PACKAGE, zOrder = 2, samsungChromeOwner = true)
        val cut = listOf(ScreenRect(0, 0, 40, 80), ScreenRect(48, 0, 96, 80))
        val scenes = listOf(
            emptyList(), listOf(app), listOf(app, app), listOf(app.copy(windowId = 3)),
            listOf(app.copy(packageName = "different")), listOf(app.copy(displayId = 1)),
            listOf(app.copy(touchableRegion = cut)), listOf(app.copy(touchableRegion = listOf(strip))),
            listOf(app, other), listOf(app, other.copy(zOrder = 4)), listOf(app, other.copy(displayId = 1)),
            listOf(app, gesture), listOf(app, gesture.copy(touchableRegion = listOf(strip))),
            listOf(app, other.copy(layer = WindowLayer.WINDOW_CONTROL)),
            listOf(app, other.copy(layer = WindowLayer.OTHER, zOrder = 6)),
            listOf(app, other.copy(bounds = ScreenRect(0, 0, 0, 0))),
            listOf(app, other.copy(layer = WindowLayer.WINDOW_CONTROL, bounds = bounds, touchableRegion = cut)),
        )
        val xs = listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY) +
            (-1..97).flatMap { listOf(it.toFloat(), it + 0.49f, it + 0.5f) }
        for (scene in scenes) for (inset in listOf(0f, 24f)) {
            val hit = WindowSafetyPolicy.prepareHitTest(snapshot, scene, inset, mask)
            for (x in xs) for (y in listOf(0f, 23.9f, 24f, 40f, 55.5f, 79.6f, 80f)) {
                val point = TapPoint(x, y)
                val before = legacyHit(WindowTap(snapshot, point), scene, inset, mask)
                assertEquals(before, hit?.invoke(point) == true)
            }
        }
    }

    @Test fun prepareAgainWhenAControlAppearsOrDisappears() {
        val app = identifiedPanes.first()
        val snapshot = WindowSnapshot(TestPackages.LEFT, app.bounds, windowId = app.windowId)
        val button = ScreenRect(40, 80, 80, 120)
        val control = ObservedWindow(WindowLayer.WINDOW_CONTROL, null, button,
            zOrder = app.zOrder + 1, touchableRegion = listOf(button))
        val point = TapPoint(55f, 90f)
        fun allowed(windows: List<ObservedWindow>, pinned: List<ScreenRect> = emptyList()) =
            WindowSafetyPolicy.prepareHitTest(snapshot, windows, 24f, pinned)?.invoke(point) == true
        assertTrue(allowed(identifiedPanes))
        assertFalse(allowed(identifiedPanes + control))
        assertFalse(allowed(identifiedPanes, listOf(button)))
        assertTrue(allowed(identifiedPanes))
    }

    // Freeze the pre-optimization per-point policy as an independent regression oracle.
    private fun legacyHit(
        tap: WindowTap, windows: List<ObservedWindow>, inset: Float = 0f,
        excludedAtCapture: List<ScreenRect> = emptyList(),
    ): Boolean {
        val point = tap.point
        if (!point.x.isFinite() || !point.y.isFinite() || point.onExcludedEdge(excludedAtCapture)) return false
        val pixel = point.gesturePixel()
        return legacyClearAt(tap, windows, inset) && (pixel == point || legacyClearAt(tap.copy(point = pixel), windows, inset))
    }

    private fun legacyClearAt(tap: WindowTap, windows: List<ObservedWindow>, inset: Float): Boolean {
        val target = windows.singleOrNull {
            it.layer == WindowLayer.APPLICATION && it.windowId == tap.window.windowId &&
                it.displayId == tap.window.displayId && it.packageName == tap.window.packageName &&
                it.bounds == tap.window.bounds
        } ?: return false
        val (x, y) = tap.point
        if (target.touchableRegion != null && target.verifiedTouchableRegion?.any { it.contains(x, y) } != true) {
            return false
        }
        return target.bounds.contains(x, y, inset) && windows.none { window ->
            if (window === target || window.displayId != target.displayId) return@none false
            // Gesture strips remain excluded from every tap, even if One UI
            // reports a lower Z-order. Never send a tap into a system gesture.
            if (window.samsungChromeOwner && window.packageName == SAMSUNG_GESTURE_PACKAGE) {
                return@none window.verifiedTouchableRegion?.any { it.contains(x, y) } ?: true
            }
            if (window.zOrder < target.zOrder) return@none false
            window.verifiedTouchableRegion?.let { parts -> return@none parts.any { it.contains(x, y) } }
            if (window.layer == WindowLayer.WINDOW_CONTROL || window.layer == WindowLayer.OTHER) return@none true
            !window.bounds.isValid || window.bounds.contains(x, y)
        }
    }

    @Test fun tapInGapBetweenControlRegionsIsReachable() {
        val app = ObservedWindow(
            WindowLayer.APPLICATION, "com.example.target", ScreenRect(0, 0, 400, 500), windowId = 3,
        )
        val target = WindowSnapshot("com.example.target", app.bounds, windowId = app.windowId)
        val bounds = ScreenRect(0, 0, 240, 200)
        val control = ObservedWindow(
            WindowLayer.WINDOW_CONTROL, null, bounds, zOrder = 1,
            touchableRegion = listOf(ScreenRect(0, 0, 20, 200), ScreenRect(220, 0, 240, 200)),
        )
        val gapTap = WindowTap(target, TapPoint(120f, 100f))

        assertTrue(WindowSafetyPolicy.isTapUnobstructed(gapTap, listOf(app, control)))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(
            gapTap.copy(point = TapPoint(10f, 100f)), listOf(app, control),
        ))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(
            gapTap, listOf(app, control.copy(touchableRegion = null)),
        ))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(
            gapTap, listOf(app, control.copy(touchableRegion = listOf(ScreenRect(0, 0, 20, 200)))),
        ))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(
            gapTap, listOf(app, control.copy(bounds = ScreenRect(0, 0, 20, 200))),
        ))
    }

    private val leftBounds = ScreenRect(0, 44, 500, 1120)
    private val rightBounds = ScreenRect(520, 44, 1020, 1120)
    private val workArea = SplitWorkArea(
        ScreenRect(0, 0, 1020, 1170), ScreenRect(0, 44, 1020, 1120), 24,
    )

    private fun left(focused: Boolean = true, display: Int = 0) =
        ObservedWindow(WindowLayer.APPLICATION, TestPackages.LEFT, leftBounds, display, focused)
    private fun right(focused: Boolean = false, display: Int = 0) =
        ObservedWindow(WindowLayer.APPLICATION, TestPackages.RIGHT, rightBounds, display, focused)

    private fun assessment(vararg extra: ObservedWindow) =
        WindowSafetyPolicy.inspect(
            listOf(left(), right()) + extra.toList(),
            "com.hebi.dualtouch", workArea
        )

    private val identifiedPanes = listOf(left(), right()).mapIndexed { index, pane ->
        pane.copy(windowId = index + 1, zOrder = 4, touchableRegion = listOf(pane.bounds))
    }

    private fun caption(pane: ScreenRect, id: Int, depth: Int = 56): ObservedWindow {
        val strip = pane.copy(bottom = pane.top + depth)
        return ObservedWindow(WindowLayer.WINDOW_CONTROL, null, strip, windowId = id,
            platformType = 7, zOrder = 8, touchableRegion = listOf(strip))
    }

    @Test fun blockedCaptionDiagnosticsDistinguishHeightFromShapeWithoutChangingTheDecision() {
        val controller = "com.hebi.dualtouch"
        val right = caption(rightBounds, 22, 57)
        val left = caption(leftBounds, 21, 57)
        val narrow = left.bounds.copy(left = 150, right = 350)
        fun inspect(control: ObservedWindow): BlockedWindowDetail {
            val result = AppPairPolicy.discover(identifiedPanes + listOf(control, right), controller, workArea)
            assertEquals(SafetyIssue.BLOCKING_WINDOW_CONTROL, result.issue)
            assertFalse(result.allowed)
            return requireNotNull(result.blockedWindows).windows.single { it.area == BlockedWindowArea.LEFT }
        }
        val full = inspect(left)
        val partial = inspect(left.copy(bounds = narrow, touchableRegion = listOf(narrow)))
        assertEquals(WindowControlBlockReason.INTERIOR, full.controlReason)
        assertEquals(full.controlReason, partial.controlReason)
        assertEquals(CaptionDiagnostic(CaptionMismatch.TOO_TALL, BlockedWindowArea.LEFT, 500, 57, 48, 56), full.caption)
        assertEquals(CaptionDiagnostic(CaptionMismatch.PARTIAL_WIDTH, BlockedWindowArea.LEFT, 200, 57, 48, 56),
            partial.caption)
        assertTrue(full.overlaps.single().atTop)
        assertFalse(partial.overlaps.single().atLeft)
        val floating = narrow.copy(top = 301, bottom = 358)
        assertEquals(CaptionMismatch.NOT_AT_TOP, inspect(
            left.copy(bounds = floating, touchableRegion = listOf(floating))).caption?.mismatch)
    }

    @Test fun diagnosticsUseTheSameRejectedPaneAndHeightLimitAsTheConnectionCheck() {
        val controller = "com.hebi.dualtouch"
        val panes = identifiedPanes.map { pane ->
            val box = pane.bounds.copy(bottom = pane.bounds.top + 400)
            pane.copy(bounds = box, touchableRegion = listOf(box))
        }
        val work = workArea.copy(usable = workArea.usable.copy(bottom = 444), display = workArea.display.copy(bottom = 444))
        val windows = panes + caption(panes[0].bounds, 21, 51) + caption(panes[1].bounds, 22, 51)
        val approval = AppPairApproval.fromPair(requireNotNull(AppPairPolicy.discover(panes, controller, work).pair))
        for (stage in ConnectionStage.entries) {
            val denied = assessConnection(stage, windows, controller, work, approval, 6, false)
            assertFalse(denied.allowed)
            assertEquals(SafetyIssue.BLOCKING_WINDOW_CONTROL, denied.issue)
            val captions = requireNotNull(denied.blockedWindows).windows.map { requireNotNull(it.caption) }
            assertEquals(listOf(BlockedWindowArea.LEFT, BlockedWindowArea.RIGHT), captions.map { it.area })
            assertTrue(captions.all { it.pairedLimitPx == 50 && it.heightPx == 51 })
        }
        val recheck = AppPairPolicy.verify(windows, controller, work, approval)
        assertEquals(SafetyIssue.BLOCKING_WINDOW_CONTROL, recheck.issue)
        assertEquals(null, recheck.blockedWindows)
    }

    @Test fun peerAndFragmentFailuresStayDistinctFromActualFocusAndUnknownRegions() {
        val a = caption(leftBounds, 21)
        val b = caption(rightBounds, 22)
        fun inspect(other: ObservedWindow): List<BlockedWindowDetail> {
            val result = AppPairPolicy.discover(identifiedPanes + a + other, "com.hebi.dualtouch", workArea)
            assertFalse(result.allowed)
            return requireNotNull(result.blockedWindows).windows
        }
        val mismatched = inspect(caption(rightBounds, 22, 55))
        assertTrue(mismatched.all { it.caption?.mismatch == CaptionMismatch.PEER_BOTTOM })
        val gap = inspect(b.copy(touchableRegion = listOf(b.bounds.copy(right = 700), b.bounds.copy(left = 701))))
        assertEquals(CaptionMismatch.PEER_NOT_SOLID, gap.first().caption?.mismatch)
        assertEquals(CaptionMismatch.NOT_SOLID, gap.last().caption?.mismatch)
        assertFalse(gap.last().overlaps.single().solid)
        assertEquals(2, gap.last().overlaps.single().parts)
        val focused = inspect(b.copy(focused = true))
        assertEquals(CaptionMismatch.PEER_FOCUSED, focused.first().caption?.mismatch)
        assertEquals(WindowControlBlockReason.FOCUSED, focused.last().controlReason)
        assertEquals(null, focused.last().caption)
        val unknown = inspect(b.copy(touchableRegion = null)).last()
        assertEquals(WindowControlBlockReason.CONTROL_REGION, unknown.controlReason)
        assertEquals(null, unknown.caption)
        assertTrue(unknown.overlaps.isEmpty())
    }

    @Test fun matchingTopCaptionsLeaveOnlyTheAppInteriorAvailable() {
        val a = caption(leftBounds, 21)
        val b = caption(rightBounds, 22)
        val windows = identifiedPanes + listOf(a, b)
        val controller = "com.hebi.dualtouch"
        val layout = AppPairPolicy.discover(windows, controller, workArea)
        assertEquals(SafetyIssue.NONE, layout.issue)
        val pair = requireNotNull(layout.pair)
        val checked = AppPairPolicy.verify(windows, controller, workArea, AppPairApproval.fromPair(pair))
        assertTrue(checked.allowed)
        assertTrue(WindowSafetyPolicy.inspect(windows, controller, workArea).allowed)
        assertEquals(listOf(a.bounds, b.bounds), checked.excludedEdges)
        for (pane in listOf(pair.left, pair.right)) {
            val edge = WindowTap(pane, TapPoint((pane.bounds.left + 60).toFloat(), a.bounds.bottom - 1.4f))
            val inside = edge.copy(point = edge.point.copy(y = a.bounds.bottom + 12f))
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(edge, windows, 24f))
            assertEquals(CaptureTarget.OBSTRUCTED, edge.point.captureTarget(checked.excludedEdges, false))
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(edge, identifiedPanes, 24f, checked.excludedEdges))
            assertTrue(WindowSafetyPolicy.isTapUnobstructed(inside, windows, 24f, checked.excludedEdges))
        }
    }

    @Test fun matchedCaptionsCannotExhaustEitherPanesTouchableInterior() {
        val captions = listOf(caption(leftBounds, 21), caption(rightBounds, 22))
        for (blockedIndex in identifiedPanes.indices) {
            val panes = identifiedPanes.mapIndexed { index, pane ->
                if (index != blockedIndex) pane else pane.copy(touchableRegion = listOf(
                    captions[index].bounds, pane.bounds.copy(top = pane.bounds.bottom - 1),
                ))
            }
            assertEquals(SafetyIssue.BLOCKING_WINDOW_CONTROL,
                AppPairPolicy.discover(panes + captions, "com.hebi.dualtouch", workArea).issue)
        }
    }

    @Test fun matchedCaptionsStillBlockFloatingWindowsWithASystemDivider() {
        val bounds = listOf(ScreenRect(100, 280, 500, 860), ScreenRect(520, 280, 920, 860))
        val panes = identifiedPanes.zip(bounds) { pane, box ->
            pane.copy(bounds = box, touchableRegion = listOf(box))
        }
        val divider = ObservedWindow(WindowLayer.SPLIT_DIVIDER, null, ScreenRect(505, 44, 515, 1120))
        val layout = panes + divider
        assertTrue(AppPairPolicy.discover(layout, "com.hebi.dualtouch", workArea).allowed)
        val windows = layout + listOf(caption(bounds[0], 21), caption(bounds[1], 22))
        assertEquals(SafetyIssue.BLOCKING_WINDOW_CONTROL,
            AppPairPolicy.discover(windows, "com.hebi.dualtouch", workArea).issue)
    }

    @Test fun unmatchedAndInteractiveWindowControlsStillBlockConnection() {
        val a = caption(leftBounds, 21)
        val b = caption(rightBounds, 22)
        val hole = b.bounds.left + 50
        val menu = ScreenRect(650, 130, 900, 310)
        val controller = "com.hebi.dualtouch"
        val existing = AppPairPolicy.discover(identifiedPanes, controller, workArea)
        val approval = AppPairApproval.fromPair(requireNotNull(existing.pair))
        val unsafe = listOf(
            listOf(a),
            listOf(a, caption(rightBounds, 22, 55)),
            listOf(caption(leftBounds, 21, 57), caption(rightBounds, 22, 57)),
            listOf(a, b.copy(focused = true)),
            listOf(a, b.copy(pictureInPicture = true)),
            listOf(a, b.copy(windowId = a.windowId)),
            listOf(a, b.copy(zOrder = 4)),
            listOf(a, b.copy(bounds = b.bounds.copy(bottom = menu.bottom), touchableRegion = listOf(b.bounds, menu))),
            listOf(a, b.copy(touchableRegion = listOf(b.bounds.copy(right = hole), b.bounds.copy(left = hole + 1)))),
            listOf(a, b, ObservedWindow(WindowLayer.WINDOW_CONTROL, null, menu, windowId = 23, zOrder = 10,
                touchableRegion = listOf(menu))),
        )
        for (controls in unsafe) {
            val windows = identifiedPanes + controls
            assertEquals(SafetyIssue.BLOCKING_WINDOW_CONTROL, AppPairPolicy.discover(windows, controller, workArea).issue)
            assertFalse(AppPairPolicy.verify(windows, controller, workArea, approval).allowed)
        }
    }

    @Test fun openingAMenuFromAnAllowedCaptionInvalidatesCaptureAndBlocksItsCoordinates() {
        val a = caption(leftBounds, 21)
        val b = caption(rightBounds, 22)
        val controller = "com.hebi.dualtouch"
        val connected = listOf(a, b) + identifiedPanes
        val area = workArea.copy(edgeTapArea = workArea.usable)
        val initial = AppPairPolicy.discover(connected, controller, area)
        assertTrue(initial.allowed)
        val pair = requireNotNull(initial.pair)
        val approval = AppPairApproval.fromPair(pair)

        fun snapshot(windows: List<ObservedWindow>) = windows.map { window ->
            val app = window.layer == WindowLayer.APPLICATION
            CaptureWindow(window.windowId, window.displayId, if (app) 1 else 7,
                window.bounds, requireNotNull(window.verifiedTouchableRegion), app, window.focused, false)
        }
        val capture = TapCapture(initial, snapshot(connected), area)
        assertEquals(initial.excludedEdges, capture.edgesForListening(pair, snapshot(connected), area))

        // Opening the menu may expand a control without changing its window ID.
        val menu = ScreenRect(rightBounds.left + 50, b.bounds.bottom - 1, rightBounds.right - 50, 280)
        val expanded = b.copy(bounds = b.bounds.copy(bottom = menu.bottom), touchableRegion = listOf(b.bounds, menu))
        val opened = listOf(a, expanded) + identifiedPanes
        val destination = WindowTap(pair.right, TapPoint(menu.left + 10f, menu.top + 10f))
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(destination, connected, 24f, initial.excludedEdges))
        assertEquals(SafetyIssue.BLOCKING_WINDOW_CONTROL,
            AppPairPolicy.verifyLayout(opened, controller, workArea, approval).issue)
        assertEquals(SafetyIssue.BLOCKING_WINDOW_CONTROL,
            AppPairPolicy.verify(opened, controller, workArea, approval).issue)
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(destination, opened, 24f, initial.excludedEdges))
        assertEquals(null, capture.edgesForListening(pair, snapshot(opened), area))
    }

    @Test fun acceptsExactlyTwoFocusedTestApps() {
        assertTrue(assessment().allowed)
        assertEquals(SafetyIssue.NONE, assessment().issue)
    }

    @Test fun rejectsOtherAppsEvenWhenTwoProbesArePresent() {
        val other = ObservedWindow(
            WindowLayer.APPLICATION, "com.random.app",
            ScreenRect(200, 100, 600, 700), focused = true
        )
        assertEquals(SafetyIssue.OTHER_APPLICATION, assessment(other).issue)
    }

    @Test fun rejectsKeyboardAndOtherOverlays() {
        val keyboard = ObservedWindow(
            WindowLayer.INPUT_METHOD, "com.keyboard",
            ScreenRect(0, 700, 1020, 1120)
        )
        assertEquals(SafetyIssue.KEYBOARD, assessment(keyboard).issue)
        val foreignOverlay = ObservedWindow(
            WindowLayer.ACCESSIBILITY, "com.other.accessibility",
            ScreenRect(0, 500, 100, 600)
        )
        assertEquals(SafetyIssue.ACCESSIBILITY_OVERLAY, assessment(foreignOverlay).issue)
    }

    @Test fun allowsOwnControllerOverlay() {
        val overlay = ObservedWindow(
            WindowLayer.ACCESSIBILITY, "com.hebi.dualtouch",
            ScreenRect(20, 100, 100, 160)
        )
        assertTrue(assessment(overlay).allowed)
    }

    @Test fun blocksWideSystemDialogButNotThinSystemBars() {
        val dialog = ObservedWindow(
            WindowLayer.SYSTEM, "android",
            ScreenRect(60, 200, 900, 850)
        )
        assertEquals(SafetyIssue.COVERED_BY_SYSTEM, assessment(dialog).issue)
        val bar = ObservedWindow(
            WindowLayer.SYSTEM, "android",
            ScreenRect(0, 1050, 1020, 1120)
        )
        assertTrue(assessment(bar).allowed)
    }

    @Test fun bothPoliciesRequireProofOfCoverageForLargeBackgroundSystemWindows() {
        val panes = listOf(left(), right()).mapIndexed { index, app ->
            app.copy(windowId = index + 1, zOrder = 4, touchableRegion = listOf(
                app.bounds.copy(bottom = 600), app.bounds.copy(top = 600)))
        }
        val dialog = ObservedWindow(WindowLayer.SYSTEM, null, workArea.usable, windowId = 10,
            zOrder = 2, touchableRegion = listOf(workArea.usable))
        fun checkBoth(windows: List<ObservedWindow>, expected: SafetyIssue) {
            assertEquals(expected, WindowSafetyPolicy.inspect(windows, "com.hebi.dualtouch", workArea).issue)
            assertEquals(expected, AppPairPolicy.select(windows, "com.hebi.dualtouch", workArea).issue)
        }
        checkBoth(panes + dialog, SafetyIssue.NONE)
        checkBoth(panes + dialog.copy(zOrder = 4), SafetyIssue.COVERED_BY_SYSTEM)
        checkBoth(panes + dialog.copy(focused = true), SafetyIssue.COVERED_BY_SYSTEM)
        checkBoth(panes + dialog.copy(touchableRegion = null), SafetyIssue.COVERED_BY_SYSTEM)
        checkBoth(listOf(panes.first(), panes.last().copy(touchableRegion = null), dialog),
            SafetyIssue.COVERED_BY_SYSTEM)
        val clipped = panes.first().copy(touchableRegion = listOf(
            leftBounds.copy(bottom = 599), leftBounds.copy(top = 600)))
        checkBoth(listOf(clipped, panes.last(), dialog), SafetyIssue.COVERED_BY_SYSTEM)
        val strips = listOf(workArea.usable.copy(bottom = 60), workArea.usable.copy(top = 1100))
        checkBoth(panes + dialog.copy(zOrder = 6, touchableRegion = strips), SafetyIssue.NONE)
    }

    @Test fun rejectsUnfocusedAndDifferentDisplay() {
        val noFocus = WindowSafetyPolicy.inspect(
            listOf(left(false), right(false)), "com.hebi.dualtouch", workArea
        )
        assertEquals(SafetyIssue.NO_FOCUSED_TARGET, noFocus.issue)
        val different = WindowSafetyPolicy.inspect(
            listOf(left(display = 0), right(display = 2)), "com.hebi.dualtouch", workArea
        )
        assertEquals(SafetyIssue.DIFFERENT_DISPLAY, different.issue)
    }

    @Test fun rejectsMissingOrUnknownWindows() {
        assertFalse(
            WindowSafetyPolicy.inspect(
                listOf(left()), "com.hebi.dualtouch", workArea
            ).allowed
        )
        assertEquals(
            SafetyIssue.UNKNOWN_WINDOW,
            assessment(ObservedWindow(
                WindowLayer.OTHER, null, ScreenRect(0, 0, 100, 100)
            )).issue
        )
    }

    @Test fun generationInvalidatesPendingDispatches() {
        val generation = DispatchGeneration()
        val token = generation.current()
        assertTrue(generation.valid(token))
        generation.invalidate()
        assertFalse(generation.valid(token))
        assertTrue(generation.valid(generation.current()))
    }

    @Test fun blocksEvenSmallHigherWindowAtTapCoordinate() {
        val app = left().copy(windowId = 11, zOrder = 2)
        val smallBar = ObservedWindow(
            WindowLayer.SYSTEM, "android", ScreenRect(120, 200, 180, 220), zOrder = 3,
        )
        val window = WindowSnapshot(TestPackages.LEFT, leftBounds, windowId = 11)
        val tap = WindowTap(window, TapPoint(150f, 210f))
        assertTrue(assessment(smallBar).allowed)
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(tap, listOf(app, smallBar)))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(tap, listOf(app, smallBar.copy(zOrder = 2))))
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(tap, listOf(app, smallBar.copy(zOrder = 1))))
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(tap, listOf(app, smallBar.copy(displayId = 2))))
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(tap.copy(point = TapPoint(190f, 210f)),
            listOf(app, smallBar)))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(tap, listOf(app.copy(windowId = 12))))
    }

    @Test fun canceledWideScanDoesNotRequestAnotherChild() {
        var childrenRead = 0
        val result = inspectInputTree(
            root = 0, isSensitive = { false },
            shouldContinue = { childrenRead < 2000 },
            children = { node ->
                if (node == 0) (1..10_000).asSequence().onEach { childrenRead++ }.iterator()
                else emptyList<Int>().iterator()
            },
        )
        assertEquals(InputInspection.TIME_BUDGET_EXCEEDED, result)
        assertEquals(2000, childrenRead)
    }

    @Test fun aMissingChildCannotHideASensitiveSibling() {
        assertEquals(InputInspection.UNAVAILABLE,
            inspectInputTree(0, { false }, { true }) { listOf<Int?>(null).iterator() })
        assertEquals(InputInspection.SENSITIVE,
            inspectInputTree(0, { it == 1 }, { true }) { listOf<Int?>(null, 1).iterator() })
    }

    @Test fun deepTreesUseAnIterativeScanAndRejectCyclesWithoutSkippingSharedBranches() {
        var remaining = 40_000
        assertEquals(InputInspection.CLEAR, inspectInputTree(0, { false }, { --remaining > 0 }) { n ->
            if (n == 10_000) emptyList<Int>().iterator() else listOf(n + 1).iterator()
        })
        remaining = 50
        assertEquals(InputInspection.UNAVAILABLE, inspectInputTree(0, { false }, { --remaining > 0 }) { n ->
            listOf(1 - n).iterator()
        })
        var reads = 0
        assertEquals(InputInspection.SENSITIVE, inspectInputTree(0, { it == 1 && ++reads == 2 }, { true }) { n ->
            when (n) {
                0 -> listOf(1, 1)
                1 -> listOf(2)
                else -> emptyList()
            }.iterator()
        })
    }

    @Test fun onlyAppsAndAccessibilityOverlaysRequirePackageIdentity() {
        assertEquals(
            setOf(WindowLayer.APPLICATION, WindowLayer.ACCESSIBILITY),
            WindowLayer.values().filter { it.requiresPackageIdentity() }.toSet()
        )
    }

    @Test fun largeTreesRequireACompleteScanBeforeTheDeadline() {
        fun inspect(lastChild: Int, sensitive: Int? = null, deadlineAt: Int? = null): InputInspection {
            var lastRead = 0
            return inspectInputTree(
                root = 0,
                isSensitive = { it == sensitive },
                shouldContinue = { lastRead != deadlineAt },
            ) { node ->
                if (node == 0) (1..lastChild).asSequence().onEach { lastRead = it }.iterator()
                else emptyList<Int>().iterator()
            }
        }

        assertEquals(InputInspection.CLEAR, inspect(lastChild = 300))
        assertEquals(InputInspection.CLEAR, inspect(lastChild = 512))
        assertEquals(InputInspection.SENSITIVE, inspect(lastChild = 512, sensitive = 512))
        assertEquals(InputInspection.SENSITIVE, inspect(lastChild = 9999, sensitive = 9999))
        assertEquals(InputInspection.TIME_BUDGET_EXCEEDED, inspect(lastChild = 640, deadlineAt = 512))
        assertEquals(InputInspection.SENSITIVE, inspect(lastChild = 300, sensitive = 299))
        assertEquals(InputInspection.CLEAR, inspect(lastChild = 10_000))
        assertEquals(InputInspection.TIME_BUDGET_EXCEEDED, inspect(lastChild = 10_000, deadlineAt = 9999))
        assertEquals(InputInspection.TIME_BUDGET_EXCEEDED, inspect(lastChild = 300, deadlineAt = 275))
    }

    @Test fun absentNonIdentityMetadataNeverRemovesObstructionOrUnknownOverlayProtection() {
        val thinBar = ObservedWindow(WindowLayer.SYSTEM, null, ScreenRect(0, 0, 1000, 24))
        assertEquals(assessment().issue, assessment(thinBar).issue)
        val unknownOverlay = ObservedWindow(
            WindowLayer.ACCESSIBILITY, null, ScreenRect(20, 80, 60, 120)
        )
        assertEquals(SafetyIssue.ACCESSIBILITY_OVERLAY, assessment(unknownOverlay).issue)
        val unknown = ObservedWindow(WindowLayer.OTHER, null, ScreenRect(20, 80, 60, 120))
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, assessment(unknown).issue)
    }

    @Test fun expiredCompleteWindowReadCannotAuthorizeInput() {
        val safe = assessment()
        assertTrue(safe.allowed)
        val late = WindowSafetyPolicy.enforceReadDeadline(safe, true)
        assertFalse(late.allowed)
        assertEquals(null, late.pair)
        assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT, late.issue)
    }

    @Test fun readDeadlinePreservesKnownUnsafeOrIncompleteReasons() {
        val blocked = listOf(
            SafetyIssue.SENSITIVE_INPUT,
            SafetyIssue.INPUT_INSPECTION_INCOMPLETE, SafetyIssue.ACCESSIBILITY_OVERLAY,
            SafetyIssue.PROTECTED_APP, SafetyIssue.PAIR_CHANGED
        )
        for (issue in blocked) {
            val result = SafetyAssessment(null, issue)
            assertEquals(result, WindowSafetyPolicy.enforceReadDeadline(result, true))
            assertFalse(WindowSafetyPolicy.enforceReadDeadline(result, true).allowed)
        }
    }

    @Test fun timelyReadPreservesExistingPolicyResult() {
        val safe = assessment()
        assertEquals(safe, WindowSafetyPolicy.enforceReadDeadline(safe, false))
        val failure = SafetyAssessment(null, SafetyIssue.INPUT_INSPECTION_TIMEOUT)
        assertEquals(failure, WindowSafetyPolicy.enforceReadDeadline(failure, false))
    }
}
