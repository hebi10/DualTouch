package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class WindowControlTest {
    private val controller = "com.hebi.dualtouch"
    private val work = SplitWorkArea(ScreenRect(0, 0, 1020, 1140), ScreenRect(0, 48, 1020, 1100), 24)
    private fun pane(id: Int, rect: ScreenRect) = ObservedWindow(
        WindowLayer.APPLICATION, "sample.app$id", rect, windowId = id, focused = id == 1,
        zOrder = 6 - id, touchableRegion = listOf(rect),
    )
    private val panes = listOf(pane(1, ScreenRect(0, 48, 500, 1100)), pane(2, ScreenRect(520, 48, 1020, 1100)))
    private fun control(rect: ScreenRect, id: Int = 41) = ObservedWindow(
        WindowLayer.WINDOW_CONTROL, null, rect, windowId = id, platformType = 7, zOrder = 8,
        touchableRegion = listOf(rect),
    )
    private val handle = control(ScreenRect(200, 48, 280, 88))
    private fun discover(windows: List<ObservedWindow>) = AppPairPolicy.discover(windows, controller, work)

    @Test fun mappedTapCannotUsePixelsUncoveredAfterCaptureWasReleased() {
        val initial = discover(panes + handle)
        val target = requireNotNull(initial.pair).left
        for (x in listOf(199.5f, 230f)) {
            val tap = WindowTap(target, TapPoint(x, 80f))
            assertTrue(WindowSafetyPolicy.isTapUnobstructed(tap, panes, 24f))
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(tap, panes, 24f, initial.excludedEdges))
        }
    }

    @Test fun aThinCaptionCannotAuthorizeItsPixelsOrGrowIntoAMenu() {
        val bar = control(ScreenRect(0, 48, 500, 72))
        val result = discover(panes + bar)
        assertTrue(result.allowed)
        assertTrue(TapPoint(150f, 60f).onExcludedEdge(result.excludedEdges))
        assertFalse(discover(panes + control(ScreenRect(0, 48, 500, 150))).allowed)
        assertFalse(discover(panes + control(ScreenRect(0, 380, 500, 404))).allowed)
    }

    @Test fun aContinuousTopCaptionRequiresTheWholeSpanAndNoInteriorPixels() {
        val full = control(ScreenRect(0, 48, 500, 96))
        val display = discover(panes + full)
        assertEquals(SafetyIssue.NONE, display.issue)
        assertTrue(TapPoint(300f, 95.4f).onExcludedEdge(display.excludedEdges))
        assertFalse(TapPoint(300f, 96f).onExcludedEdge(display.excludedEdges))
        for (invalid in listOf(control(full.bounds.copy(top = 49)), control(full.bounds.copy(bottom = 97)),
            control(full.bounds.copy(right = 499)), full.copy(touchableRegion = listOf(
                full.bounds.copy(right = 199), full.bounds.copy(left = 200))))) {
            assertFalse(discover(panes + invalid).allowed)
        }
    }

    @Test fun statusBarPixelsAreExcludedWithoutInflatingTheHandleInsideThePane() {
        val top = pane(1, ScreenRect(0, 0, 1020, 560))
        val bottom = pane(2, ScreenRect(0, 580, 1020, 1140))
        val bar = control(ScreenRect(460, 0, 560, 96))
        val start = discover(listOf(top, bottom, bar))
        assertEquals(SafetyIssue.NONE, start.issue)
        assertEquals(listOf(bar.bounds), start.excludedEdges)
        assertFalse(discover(listOf(top, bottom, control(bar.bounds.copy(bottom = 97)))).allowed)
    }

    @Test fun invisibleGapBetweenTwoNonTappableStripsIsNotAMenu() {
        val upper = ScreenRect(0, 48, 500, 72)
        val lower = ScreenRect(0, 1076, 500, 1100)
        val combined = control(panes.first().bounds).copy(touchableRegion = listOf(upper, lower))
        val result = discover(panes + combined)
        assertEquals(SafetyIssue.NONE, result.issue)
        assertEquals(listOf(upper, lower), result.excludedEdges)
        val centralPixel = ScreenRect(250, 610, 251, 611)
        assertFalse(discover(panes + combined.copy(touchableRegion = listOf(upper, centralPixel, lower))).allowed)
    }

    @Test fun aRealHandleIsCheckedAgainAtEveryDensityAndEveryEdge() {
        for (inset in listOf(24, 36, 48, 63, 72)) {
            val area = work.copy(tolerancePx = inset)
            for (depth in listOf(1, inset, inset + 1, 2 * inset, 2 * inset + 1)) {
                val handles = listOf(ScreenRect(210, 48, 280, 48 + depth),
                    ScreenRect(210, 1100 - depth, 280, 1100), ScreenRect(0, 590, depth, 680),
                    ScreenRect(500 - depth, 590, 500, 680))
                for (rect in handles) {
                    val windows = panes + control(rect)
                    val result = AppPairPolicy.discover(windows, controller, area)
                    assertEquals("inset=$inset rect=$rect", depth <= 2 * inset, result.allowed)
                    if (!result.allowed) continue
                    val tap = WindowTap(requireNotNull(result.pair).left, TapPoint(rect.left.toFloat(), rect.top.toFloat()))
                    assertFalse(WindowSafetyPolicy.isTapUnobstructed(tap, windows))
                    assertTrue(tap.point.onExcludedEdge(result.excludedEdges))
                }
            }
        }
    }

    @Test fun diagnosticsDifferentiateTheBlockingControlsAndDoNotGuessAnAppOwner() {
        val menu = control(ScreenRect(570, 300, 850, 600), 42)
        val bad = discover(panes + handle.copy(focused = true) + menu)
        val details = requireNotNull(bad.blockedWindows)
        assertEquals(2, details.totalCount)
        assertEquals(setOf(BlockedWindowArea.LEFT, BlockedWindowArea.RIGHT), details.windows.map { it.area }.toSet())
        val summary = com.hebi.dualtouch.blockedWindowSummary(bad) { error("A system control needs no app label") }
        assertFalse(summary.contains("소속 앱 확인 불가"))
        val messages = details.windows.map { com.hebi.dualtouch.blockedWindowDiagnostic(it, bad.issue) }
        assertTrue(messages.none { it.isNullOrBlank() })
        assertNotEquals(messages.first(), messages.last())
        val reason = requireNotNull(messages.last())
        assertTrue(reason.contains("앱 안쪽") && reason.contains("검사 범위 상단"))
        val onlyMenu = discover(panes + menu)
        assertTrue(com.hebi.dualtouch.blockedWindowSummary(onlyMenu) { error("No app lookup") }
            .contains(reason.lineSequence().last()))
    }

    @Test fun aTemporaryControlGetsOneFreshSearchButNoAutomaticApproval() {
        val windows = panes + control(ScreenRect(200, 350, 350, 500))
        val approval = AppPairApproval.fromPair(requireNotNull(discover(panes).pair))
        for (stage in ConnectionStage.entries) {
            val failure = assessConnection(stage, windows, controller, work,
                if (stage.requiresInputCheck) approval else null, 9, false)
            assertEquals(SafetyIssue.BLOCKING_WINDOW_CONTROL, failure.issue)
            assertEquals(stage.name, stage == ConnectionStage.SEARCH,
                com.hebi.dualtouch.shouldRefreshPairSearch(failure))
        }
    }

    @Test fun overlappingHandleOnEitherPaneLeavesOtherLocationsUsableThroughoutConnection() {
        for (offset in listOf(0, 520)) {
            val bar = control(ScreenRect(offset + 200, 48, offset + 280, 88))
            val windows = panes + bar
            val found = discover(windows)
            assertEquals("offset=$offset", SafetyIssue.NONE, found.issue)
            val pair = requireNotNull(found.pair)
            val approval = AppPairApproval.fromPair(pair)
            for (stage in ConnectionStage.entries) {
                val result = assessConnection(stage, windows, controller, work,
                    if (stage.requiresInputCheck) approval else null, 13, false)
                assertTrue(stage.name, result.allowed)
                assertEquals(listOf(bar.bounds), result.excludedEdges)
            }
            assertTrue(AppPairPolicy.verifyLayout(windows, controller, work, approval).allowed)
            assertNull(planWindowInspection(windows, controller, work, approval, true, false).denied)
            assertTrue(mayAwaitMenuRemoval(windows + ObservedWindow(WindowLayer.ACCESSIBILITY, null,
                ScreenRect(400, 400, 440, 440)), controller, approval, work))
            val target = if (offset == 0) pair.left else pair.right
            fun clear(x: Float, y: Float) = WindowSafetyPolicy.isTapUnobstructed(
                WindowTap(target, TapPoint(offset + x, y)), windows, 24f)
            assertTrue(clear(230f, 500f))
            assertTrue(clear(199.49f, 80f))
            assertFalse(clear(199.5f, 80f))
            assertFalse(clear(230f, 80f))
            assertTrue(clear(230f, 88f))
            val point = TapPoint(offset + 199.5f, 80f)
            assertEquals(CaptureTarget.OBSTRUCTED, point.captureTarget(found.excludedEdges, false))
            assertEquals(CaptureTarget.THUMB, point.captureTarget(found.excludedEdges, true))
            assertTrue(discover(panes).excludedEdges.isEmpty())
            assertTrue(point.onExcludedEdge(found.excludedEdges))
        }
    }

    @Test fun guardUsesTheActualControlFragmentsAndSurvivesWindowOrderChanges() {
        val parts = listOf(ScreenRect(200, 48, 224, 88), ScreenRect(250, 48, 280, 88))
        val split = handle.copy(touchableRegion = parts)
        val bar = control(ScreenRect(720, 48, 800, 88), 42)
        val home = ObservedWindow(WindowLayer.OTHER, SAMSUNG_LAUNCHER_PACKAGE, ScreenRect(0, 1060, 1020, 1140),
            windowId = 43, zOrder = 10, platformType = -1, samsungChromeOwner = true,
            touchableRegion = listOf(ScreenRect(0, 1060, 1020, 1140)))
        val windows = panes + listOf(split, bar, home)
        val result = discover(windows)
        assertTrue(result.allowed)
        assertEquals(result.excludedEdges, discover(windows.reversed()).excludedEdges)
        assertEquals(5, result.excludedEdges.size)
        for (p in listOf(TapPoint(205f, 80f), TapPoint(266f, 80f), TapPoint(750f, 80f),
            TapPoint(330f, 1060f), TapPoint(700f, 1060f))) assertTrue(p.onExcludedEdge(result.excludedEdges))
        assertFalse(TapPoint(235f, 80f).onExcludedEdge(result.excludedEdges))
    }

    @Test fun onlyOverlapsInsideEachPaneMatterEvenWithInsetsOrAnOutsideFragment() {
        val upper = pane(1, ScreenRect(0, 0, 1020, 560))
        val lower = pane(2, ScreenRect(0, 580, 1020, 1140))
        val controls = listOf(control(ScreenRect(460, 48, 560, 96)),
            control(ScreenRect(460, 580, 560, 620)), control(ScreenRect(980, 700, 1020, 800)))
        for (bar in controls) {
            assertTrue(discover(listOf(upper, lower, bar)).allowed)
        }
        val outside = ScreenRect(660, 0, 690, 20)
        val combined = handle.copy(bounds = ScreenRect(200, 0, 690, 88),
            touchableRegion = listOf(outside, handle.bounds))
        assertEquals(listOf(handle.bounds), discover(panes + combined).excludedEdges)
        val behind = control(ScreenRect(200, 32, 280, 88)).copy(zOrder = 2)
        assertTrue(discover(panes + behind).allowed)
        assertTrue(discover(panes + behind).excludedEdges.isEmpty())
    }

    @Test fun ambiguousWideCentralAndUnverifiedControlsRemainBlockedAfterApproval() {
        val approval = AppPairApproval.fromPair(requireNotNull(discover(panes).pair))
        val wide = control(ScreenRect(0, 48, 470, 165))
        val fragmentedMenu = control(ScreenRect(10, 48, 490, 90)).copy(touchableRegion =
            listOf(ScreenRect(10, 48, 90, 90), ScreenRect(410, 48, 490, 90)))
        val offenders = listOf(handle.copy(focused = true), handle.copy(pictureInPicture = true),
            handle.copy(windowId = 1), handle.copy(zOrder = 5), handle.copy(touchableRegion = null),
            handle.copy(touchableRegion = listOf(ScreenRect(200, 48, 270, 88))),
            handle.copy(layer = WindowLayer.OTHER), control(ScreenRect(200, 48, 280, 97)),
            control(ScreenRect(200, 400, 201, 401)), wide, fragmentedMenu)
        for (bar in offenders) {
            val windows = panes + bar
            assertFalse(bar.toString(), discover(windows).allowed)
            assertFalse(AppPairPolicy.verify(windows, controller, work, approval).allowed)
            assertNotNull(planWindowInspection(windows, controller, work, approval, true, false).denied)
        }
        val first = panes.first()
        for (region in listOf(null, listOf(first.bounds.copy(bottom = 88), first.bounds.copy(top = 1099)))) {
            assertFalse(discover(listOf(first.copy(touchableRegion = region), panes.last(), handle)).allowed)
        }
        val hole = first.copy(touchableRegion = listOf(first.bounds.copy(bottom = 70), first.bounds.copy(top = 71)))
        assertFalse(discover(listOf(hole, panes.last(), handle.copy(zOrder = 2))).allowed)
        assertFalse(discover(panes + handle + wide.copy(windowId = 43)).allowed)
        assertFalse(discover(panes + handle + handle.copy(layer = WindowLayer.INPUT_METHOD, windowId = 44)).allowed)
        assertFalse(discover(listOf(first.copy(inputInspection = InputInspection.SENSITIVE), panes.last(), handle)).allowed)
    }
}
