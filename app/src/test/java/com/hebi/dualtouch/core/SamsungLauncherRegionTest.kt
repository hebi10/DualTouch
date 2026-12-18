package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class SamsungLauncherRegionTest {
    private val area = SplitWorkArea(ScreenRect(0, 0, 1020, 1140), ScreenRect(0, 48, 1020, 1100), 24)
    private val owner = "com.hebi.dualtouch"
    private fun pane(id: Int, bounds: ScreenRect) = ObservedWindow(
        WindowLayer.APPLICATION, "example.pane$id", bounds, focused = id == 1, windowId = id,
        zOrder = 6 - id, touchableRegion = listOf(bounds),
    )
    private val left = pane(1, ScreenRect(0, 48, 500, 1100))
    private val right = pane(2, ScreenRect(520, 48, 1020, 1100))
    private val horizontal = listOf(left, right)
    private val vertical = listOf(pane(1, ScreenRect(0, 48, 1020, 560)), pane(2, ScreenRect(0, 580, 1020, 1100)))
    private fun home(bounds: ScreenRect, parts: List<ScreenRect> = listOf(bounds)) = ObservedWindow(
        WindowLayer.OTHER, SAMSUNG_LAUNCHER_PACKAGE, bounds, windowId = 30, zOrder = 8,
        touchableRegion = parts, platformType = -1, samsungChromeOwner = true,
    )

    private fun allowed(panes: List<ObservedWindow>, launcher: ObservedWindow, work: SplitWorkArea = area) {
        val raw = launcher.copy(packageName = null, samsungChromeOwner = false)
        assertNull("must reach the ownership check", raw.samsungOwnerLookupGeometryIssue(panes, work))
        assertFalse(AppPairPolicy.discover(panes + raw, owner, work).allowed)
        val windows = panes + launcher
        val pair = requireNotNull(AppPairPolicy.discover(windows, owner, work).pair)
        val approval = AppPairApproval.fromPair(pair)
        assertTrue(AppPairPolicy.verifyLayout(windows, owner, work, approval).allowed)
        assertNull(planWindowInspection(windows, owner, work, approval, true, false).denied)
        assertTrue(AppPairPolicy.verify(windows, owner, work, approval).allowed)
        for (app in listOf(pair.left, pair.right)) {
            val middle = TapPoint(app.bounds.left + app.bounds.width / 2f, app.bounds.top + app.bounds.height / 2f)
            assertTrue(WindowSafetyPolicy.isTapUnobstructed(WindowTap(app, middle), windows))
        }
    }

    @Test fun taskbarAtOuterEdgeNeverTakesAnApprovedTap() {
        for (panes in listOf(horizontal, vertical)) {
            for (depth in listOf(1, 23, 24)) {
                val bar = home(ScreenRect(0, 1100 - depth, 1020, 1140))
                allowed(panes, bar)
                val windows = panes + bar
                val pair = requireNotNull(AppPairPolicy.discover(windows, owner, area).pair)
                assertFalse(WindowSafetyPolicy.isTapUnobstructed(WindowTap(pair.right, TapPoint(800f, 1099f)), windows))
            }
        }
    }

    @Test fun previouslySafeHomeCannotExpandOrLoseItsOwnerAfterSelection() {
        val edge = home(ScreenRect(0, 1099, 1020, 1140))
        fun inspect(stage: ConnectionStage, overlay: ObservedWindow, approval: AppPairApproval? = null) =
            assessConnection(stage, horizontal + overlay, owner, area, approval, 5L, expired = false)
        val shown = inspect(ConnectionStage.REFRESH, edge)
        val pair = requireNotNull(shown.pair)
        val approval = AppPairApproval.fromPair(pair)
        val diagnostics = requireNotNull(shown.diagnostics)
        assertEquals(2, diagnostics.appWindows)
        assertEquals(1, diagnostics.focusedApps)
        val expanded = home(area.display)
        for (stage in listOf(ConnectionStage.APPROVAL, ConnectionStage.START)) {
            assertTrue(inspect(stage, edge, approval).allowed)
            for (changed in listOf(expanded, edge.copy(samsungChromeOwner = false), edge.copy(focused = true),
                edge.copy(touchableRegion = null), edge.copy(packageName = "other.app"))) {
                assertFalse(inspect(stage, changed, approval).allowed)
            }
        }
        for (pane in listOf(pair.left, pair.right)) {
            val tap = WindowTap(pane, TapPoint(pane.bounds.left + 100f, 300f))
            assertTrue(WindowSafetyPolicy.isTapUnobstructed(tap, horizontal + edge))
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(tap, horizontal + expanded))
        }
    }

    @Test fun roundedGesturePixelCannotEscapeTheCheckedRegion() {
        val bar = home(ScreenRect(0, 1076, 1020, 1140))
        val windows = horizontal + bar
        val pair = requireNotNull(AppPairPolicy.discover(windows, owner, area).pair)
        for (app in listOf(pair.left, pair.right)) {
            val x = app.bounds.left + 100.4f
            fun clear(y: Float) = WindowSafetyPolicy.isTapUnobstructed(WindowTap(app, TapPoint(x, y)), windows)
            assertTrue(clear(1075.49f))
            assertFalse(clear(1075.5f))
            assertFalse(clear(1075.8f))
            assertFalse(clear(Float.NaN))
            val edge = WindowTap(app, TapPoint(x, 1075.8f))
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(edge, horizontal, inset = 24f))
            assertEquals(TapPoint(x.toInt().toFloat(), 1076f), edge.point.gesturePixel())
        }
    }

    @Test fun punchedOutTaskbarCanAvoidBothActualRegions() {
        val clipped = horizontal.mapIndexed { index, pane ->
            val b = pane.bounds
            val toe = if (index == 0) b.copy(top = 1060, right = 50) else b.copy(top = 1060, left = 970)
            pane.copy(touchableRegion = listOf(b.copy(bottom = 1060), toe))
        }
        allowed(clipped, home(ScreenRect(100, 1060, 900, 1140)))
        val bar = home(ScreenRect(100, 1060, 900, 1140))
        allowed(horizontal, bar)
        val pair = requireNotNull(AppPairPolicy.discover(horizontal + bar, owner, area).pair)
        for (app in listOf(pair.left, pair.right)) {
            val tap = WindowTap(app, TapPoint(app.bounds.left + 200f, 1070f))
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(tap, horizontal + bar, inset = 24f))
        }
    }

    @Test fun everyFragmentAndEveryOverlappedPaneMustBeSafe() {
        val header = ScreenRect(0, 0, 1020, 72)
        val footer = ScreenRect(0, 1076, 1020, 1140)
        allowed(horizontal, home(area.display, listOf(header, footer)))
        val dot = ScreenRect(200, 399, 201, 400)
        allowed(horizontal, home(header.copy(bottom = 73)))
        allowed(horizontal, home(footer.copy(top = 1075)))
        val unsafe = listOf(home(header.copy(bottom = 97)), home(footer.copy(top = 1051)),
            home(area.display), home(area.display, listOf(header, dot, footer)),
            home(dot), home(ScreenRect(496, 180, 529, 510)))
        val approval = AppPairApproval.fromPair(requireNotNull(AppPairPolicy.select(horizontal, owner, area).pair))
        for (window in unsafe) {
            assertFalse(AppPairPolicy.discover(horizontal + window, owner, area).allowed)
            assertFalse(AppPairPolicy.verify(horizontal + window, owner, area, approval).allowed)
        }
        val notched = left.copy(touchableRegion = listOf(left.bounds.copy(bottom = 390), left.bounds.copy(top = 410)))
        assertFalse(AppPairPolicy.discover(listOf(notched, right, home(dot)), owner, area).allowed)
    }

    @Test fun blockerDetailsSeparateDisplayNameFromVerifiedOwnerAndReportEachPane() {
        fun detail(panes: List<ObservedWindow>, launcher: ObservedWindow) =
            requireNotNull(AppPairPolicy.discover(panes + launcher, owner, area).blockedWindows).windows.single()
        val atEdge = home(ScreenRect(100, 1075, 900, 1140))
        val diagnosticOnly = atEdge.copy(samsungChromeOwner = false,
            samsungCheckFailure = SamsungWindowBlockReason.OWNER_LOOKUP_BLOCKED_BY_LAYER)
        val clipped = left.copy(touchableRegion = listOf(left.bounds.copy(bottom = 1075),
            left.bounds.copy(top = 1075, right = 50)))
        val info = detail(listOf(clipped, right), diagnosticOnly)
        assertFalse(info.samsungOwnerVerified)
        assertEquals(listOf(false, true), info.samsungPaneLayers.map { it.touchOverlap })
        assertTrue(info.samsungPaneLayers.all { it.reachesInterior == false })
        val center = detail(horizontal, home(area.display))
        assertTrue(center.samsungOwnerVerified)
        assertTrue(center.samsungPaneLayers.all { it.reachesInterior == true && it.touchOverlap == true })
    }

    @Test fun equalAndMixedLayersRespectAllEdgesAtDifferentDensities() {
        for (inset in listOf(24, 36, 48, 63, 72, 96)) {
            val work = area.copy(tolerancePx = inset)
            for (z in listOf(4, 5, 6)) {
                for (depth in listOf(inset - 1, inset, inset + 1, 2 * inset, 2 * inset + 1)) {
                    val strips = listOf(ScreenRect(0, 0, 1020, 48 + depth), ScreenRect(0, 1100 - depth, 1020, 1140),
                        ScreenRect(1020 - depth, 0, 1020, 1140), ScreenRect(0, 0, depth, 1140))
                    for ((i, rect) in strips.withIndex()) {
                        val bar = home(rect).copy(zOrder = z)
                        val front = i != 3 || z >= left.zOrder
                        val sharedEdge = i < 2 && z > maxOf(left.zOrder, right.zOrder)
                        val expected = !front || depth <= inset || (sharedEdge && depth <= 2 * inset)
                        assertEquals("inset=$inset z=$z strip=$rect", expected,
                            AppPairPolicy.discover(horizontal + bar, owner, work).allowed)
                    }
                }
            }
        }
    }

    @Test fun aNarrowShapeNeverSubstitutesForVerifiedIdentityOrSafety() {
        val bar = home(ScreenRect(0, 1099, 1020, 1140))
        val bad = listOf(bar.copy(packageName = "untrusted"), bar.copy(samsungChromeOwner = false),
            bar.copy(windowId = -1), bar.copy(windowId = left.windowId), bar.copy(focused = true),
            bar.copy(displayId = 1), bar.copy(platformType = 42), bar.copy(pictureInPicture = true),
            bar.copy(touchableRegion = null), bar.copy(samsungCheckFailure = SamsungWindowBlockReason.OWNER_WINDOW_MISMATCH))
        for (window in bad) assertFalse(window.toString(), AppPairPolicy.discover(horizontal + window, owner, area).allowed)
        for (changed in listOf(left.copy(touchableRegion = null), left.copy(inputInspection = InputInspection.SENSITIVE),
            left.copy(packageName = "com.android.vending"))) {
            assertFalse(AppPairPolicy.select(listOf(changed, right, bar), owner, area).allowed)
        }
        assertFalse(AppPairPolicy.discover(horizontal + bar + bar.copy(windowId = 37, packageName = "untrusted"), owner, area).allowed)
        assertFalse(AppPairPolicy.discover(horizontal + bar + bar.copy(layer = WindowLayer.INPUT_METHOD), owner, area).allowed)
    }
}
