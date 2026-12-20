package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class SamsungSharedEdgeTest {
    private val controller = "com.hebi.dualtouch"
    private val work = SplitWorkArea(ScreenRect(0, 0, 1020, 1140), ScreenRect(0, 48, 1020, 1100), 24)
    private fun pane(id: Int, bounds: ScreenRect) = ObservedWindow(
        WindowLayer.APPLICATION, "sample.pane$id", bounds, focused = id == 1, windowId = id,
        zOrder = 6 - id, touchableRegion = listOf(bounds),
    )
    private val panes = listOf(pane(1, ScreenRect(0, 48, 500, 1100)), pane(2, ScreenRect(520, 48, 1020, 1100)))
    private fun candidate(vararg strips: ScreenRect) = ObservedWindow(
        WindowLayer.OTHER, null, ScreenRect(strips.minOf { it.left }, strips.minOf { it.top },
            strips.maxOf { it.right }, strips.maxOf { it.bottom }), windowId = 33, zOrder = 10,
        touchableRegion = strips.toList(), platformType = -1,
    )
    private val shared = candidate(ScreenRect(100, 1060, 920, 1140))
    private fun resolve(home: ObservedWindow, id: Int = home.windowId, owner: String? = SAMSUNG_LAUNCHER_PACKAGE,
                        unique: Boolean = true, expired: Boolean = false, describe: Boolean = true) =
        home.resolveSamsungChrome(panes, work, unique, expired, describe) { id to owner }
    private fun verified(home: ObservedWindow) = home.copy(
        packageName = SAMSUNG_LAUNCHER_PACKAGE, samsungChromeOwner = true,
    )

    @Test fun oneContinuousBandCanEndWithinTheSecondPanesSideMargin() {
        for (width in listOf(1, 12, 24, 25)) {
            val bar = candidate(ScreenRect(100, 1060, 520 + width, 1140))
            val windows = panes + resolve(bar)
            val result = AppPairPolicy.discover(windows, controller, work)
            assertTrue("overlap width=$width", result.allowed)
            val approval = AppPairApproval.fromPair(requireNotNull(result.pair))
            assertTrue(AppPairPolicy.verify(windows, controller, work, approval).allowed)
            assertTrue(TapPoint(250f, 1070f).onExcludedEdge(result.excludedEdges))
            assertFalse(AppPairPolicy.discover(panes + bar, controller, work).allowed)
        }
        val clipped = panes.last().copy(touchableRegion = listOf(
            ScreenRect(520, 48, 1020, 1060), ScreenRect(520, 1060, 536, 1100)))
        assertTrue(AppPairPolicy.discover(listOf(panes.first(), clipped, verified(shared)), controller, work).allowed)
        val single = ScreenRect(100, 1060, 480, 1140)
        for (bar in listOf(candidate(single), candidate(single, ScreenRect(499, 1099, 521, 1100)),
            candidate(single, ScreenRect(520, 1099, 521, 1100)), candidate(ScreenRect(100, 1051, 540, 1140)))) {
            assertFalse(AppPairPolicy.discover(panes + verified(bar), controller, work).allowed)
        }
    }

    @Test fun sharedEdgeReachesOwnerLookupThenSearchApprovalStartAndBothTapDirections() {
        // In v25 these raw windows were rejected before ownership lookup. The name
        // on the error panel was obtained in a separate pass after rejection.
        val reason = shared.samsungOwnerLookupGeometryIssue(panes, work)
        val labelOnly = shared.copy(packageName = SAMSUNG_LAUNCHER_PACKAGE,
            samsungCheckFailure = SamsungWindowBlockReason.OWNER_LOOKUP_BLOCKED_BY_LAYER)
        val failure = assessConnection(ConnectionStage.REFRESH, panes + labelOnly, controller, work, null, 5, false)
        val detail = requireNotNull(failure.blockedWindows).windows.single()
        assertFalse(detail.samsungOwnerVerified)
        assertEquals(2, detail.samsungPaneLayers.size)
        assertTrue(detail.samsungPaneLayers.all { it.relation == BlockedWindowLayerRelation.AHEAD &&
            it.touchOverlap == true && it.reachesInterior == false })
        assertNull("verified shared edge must reach owner lookup", reason)
        assertFalse(AppPairPolicy.discover(panes + shared, controller, work).allowed)
        val resolved = resolve(shared)
        assertTrue(resolved.samsungChromeOwner)
        val windows = panes + resolved
        fun check(stage: ConnectionStage, approval: AppPairApproval? = null) =
            assessConnection(stage, windows, controller, work, approval, 5, false)
        val pair = requireNotNull(check(ConnectionStage.REFRESH).pair)
        val approval = AppPairApproval.fromPair(pair)
        assertTrue(check(ConnectionStage.APPROVAL, approval).allowed)
        assertTrue(check(ConnectionStage.START, approval).allowed)
        assertTrue(AppPairPolicy.verifyLayout(windows, controller, work, approval).allowed)
        assertNull(planWindowInspection(windows, controller, work, approval, true, false).denied)
        assertTrue(AppPairPolicy.verify(windows, controller, work, approval).allowed)
        for (app in listOf(pair.left, pair.right)) {
            fun clear(y: Float) = WindowSafetyPolicy.isTapUnobstructed(
                WindowTap(app, TapPoint(app.bounds.left + 200f, y)), windows, 24f)
            assertTrue(clear(500f))
            assertTrue(clear(1059.49f))
            assertFalse(clear(1059.5f))
            assertFalse(clear(1060f))
            assertFalse(clear(1075f))
        }
    }

    @Test fun requiresCompleteSharedEdgeAndReachableInnerPixelsInEachApp() {
        val vertical = listOf(pane(1, ScreenRect(0, 48, 1020, 560)), pane(2, ScreenRect(0, 580, 1020, 1100)))
        val side = candidate(ScreenRect(972, 0, 1020, 1140))
        val end = candidate(ScreenRect(0, 0, 1020, 96), ScreenRect(0, 1052, 1020, 1140))
        for ((targets, bar) in listOf(panes to end, vertical to side)) {
            assertNull(bar.samsungOwnerLookupGeometryIssue(targets, work))
            assertTrue(AppPairPolicy.discover(targets + verified(bar), controller, work).allowed)
        }
        val edgeOnly = panes.first().let { left ->
            left.copy(touchableRegion = listOf(left.bounds.copy(bottom = 66), left.bounds.copy(top = 1060)))
        }
        val missing = panes.first().copy(touchableRegion = null)
        for (invalid in listOf(edgeOnly, missing)) {
            val targets = listOf(invalid, panes.last())
            assertNotNull(shared.samsungOwnerLookupGeometryIssue(targets, work))
            assertFalse(AppPairPolicy.discover(targets + verified(shared), controller, work).allowed)
        }
    }

    @Test fun aThumbDownOnHomeOpensControlsButNeverGoesToAnApp() {
        val edges = listOf(shared.bounds)
        val center = TapPoint(250f, 300f)
        for (point in listOf(TapPoint(250f, 1061f), TapPoint(250f, 1059.7f))) {
            assertEquals(CaptureTarget.THUMB, point.captureTarget(edges, thumbDown = true))
            assertEquals(CaptureTarget.OBSTRUCTED, point.captureTarget(edges, thumbDown = false))
        }
        assertEquals(CaptureTarget.THUMB, center.captureTarget(edges, thumbDown = true))
        assertEquals(CaptureTarget.APP, center.captureTarget(edges, thumbDown = false))
    }

    @Test fun captureRejectsCoveredDownEvenIfHomeDisappearsBeforeUp() {
        val resolved = resolve(shared)
        val pair = requireNotNull(AppPairPolicy.discover(panes + resolved, controller, work).pair)
        val approval = AppPairApproval.fromPair(pair)
        val start = assessConnection(ConnectionStage.START, panes + resolved, controller, work, approval, 5, false)
        val later = AppPairPolicy.verify(panes, controller, work, approval)
        assertTrue(start.allowed && later.allowed)
        assertTrue(later.excludedEdges.isEmpty())
        for (x in listOf(200f, 750f)) {
            for (down in listOf(TapPoint(x, 1061f), TapPoint(x, 1059.6f))) {
                assertTrue(down.onExcludedEdge(start.excludedEdges))
                assertFalse(down.onExcludedEdge(later.excludedEdges))
            }
            assertFalse(TapPoint(x, 1059.4f).onExcludedEdge(start.excludedEdges))
        }
        val behind = resolved.copy(zOrder = 1)
        assertTrue(AppPairPolicy.verify(panes + behind, controller, work, approval).excludedEdges.isEmpty())
    }

    @Test fun aSharedSideMayBeFragmentedButAnUnrelatedEdgeDoesNotCount() {
        val leftBottom = ScreenRect(30, 1060, 480, 1140)
        val rightBottom = ScreenRect(540, 1052, 1010, 1140)
        val separated = candidate(leftBottom, rightBottom)
        assertTrue(AppPairPolicy.discover(panes + resolve(separated), controller, work).allowed)
        val unrelated = ScreenRect(800, 60, 801, 61)
        val side = ScreenRect(0, 250, 40, 700)
        for (raw in listOf(candidate(leftBottom, unrelated), candidate(leftBottom, rightBottom, side),
            candidate(side, ScreenRect(980, 250, 1020, 700)))) {
            assertFalse(AppPairPolicy.discover(panes + verified(raw), controller, work).allowed)
        }
    }

    @Test fun anIsolatedCornerPixelCannotTurnOnePanesBarIntoASharedEdge() {
        val bar = ScreenRect(30, 1060, 480, 1140)
        val corner = ScreenRect(1019, 1099, 1020, 1100)
        val home = candidate(bar, corner)
        assertFalse(AppPairPolicy.discover(panes + verified(home), controller, work).allowed)
    }

    @Test fun onlyAnActualMatchingRootCanResolveASharedEdge() {
        for (describe in listOf(false, true)) {
            val allowed = resolve(shared, describe = describe)
            assertTrue(AppPairPolicy.discover(panes + allowed, controller, work).allowed)
            for (denied in listOf(resolve(shared, id = 55, describe = describe),
                resolve(shared, owner = null, describe = describe), resolve(shared, owner = "other", describe = describe),
                resolve(shared, unique = false, describe = describe), resolve(shared, expired = true, describe = describe),
                shared.resolveSamsungChrome(panes, work, true, false, describe) { null })) {
                assertFalse(denied.samsungChromeOwner)
                assertFalse(AppPairPolicy.discover(panes + denied, controller, work).allowed)
            }
        }
        val missing = listOf(panes.first().copy(touchableRegion = null), panes.last())
        val result = shared.resolveSamsungChrome(missing, work, true, false, true) { error("no root needed") }
        assertEquals(SamsungWindowBlockReason.TARGET_TOUCH_REGION_UNVERIFIED, result.samsungCheckFailure)
        val center = candidate(ScreenRect(0, 1051, 1020, 1140))
        val blocked = center.resolveSamsungChrome(panes, work, true, false, true) { error("no root needed") }
        assertEquals(SamsungWindowBlockReason.OWNER_LOOKUP_BLOCKED_BY_LAYER, blocked.samsungCheckFailure)
    }

    @Test fun losingProofOrMovingEvenOnePixelInsideAfterApprovalBlocksBothPaths() {
        val pair = requireNotNull(AppPairPolicy.discover(panes, controller, work).pair)
        val approval = AppPairApproval.fromPair(pair)
        val home = verified(shared)
        val centerDot = ScreenRect(280, 560, 281, 561)
        val covered = verified(candidate(centerDot, shared.bounds))
        for (invalid in listOf(home.copy(samsungChromeOwner = false), home.copy(packageName = "other.app"),
            home.copy(samsungCheckFailure = SamsungWindowBlockReason.OWNER_WINDOW_MISMATCH),
            home.copy(touchableRegion = null), home.copy(focused = true), home.copy(windowId = 2),
            home.copy(zOrder = 5), home.copy(zOrder = 4), home.copy(pictureInPicture = true),
            home.copy(displayId = 1), covered, verified(candidate(ScreenRect(0, 1051, 1020, 1140))),
            verified(candidate(ScreenRect(0, 1060, 250, 1140))), verified(candidate(work.display)))) {
            val windows = panes + invalid
            assertFalse(invalid.toString(), AppPairPolicy.discover(windows, controller, work).allowed)
            assertFalse(invalid.toString(), AppPairPolicy.verify(windows, controller, work, approval).allowed)
        }
        val changed = panes.first().copy(inputInspection = InputInspection.SENSITIVE)
        assertFalse(AppPairPolicy.verify(listOf(changed, panes.last(), home), controller, work, approval).allowed)
        assertFalse(AppPairPolicy.verify(panes + home + shared.copy(layer = WindowLayer.INPUT_METHOD, windowId = 34),
            controller, work, approval).allowed)
    }
}
