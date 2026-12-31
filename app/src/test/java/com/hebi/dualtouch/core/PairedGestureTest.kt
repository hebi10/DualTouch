package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class PairedGestureTest {
    private val a = TapPoint(50f, 80f)
    private val b = TapPoint(500f, 100f)
    private val direct = listOf(a, a.copy(x = 120f), a.copy(x = 95f), a)
    private val other = listOf(b, b.copy(x = 560f), b.copy(x = 530f), b)
    private fun plan(second: List<TapPoint>?) = requireNotNull(ReplayPlan.create(
        direct, second, listOf(0L, 90L, 210L, 400L), List(4) { 0L }, 8))

    @Test fun bothPointersKeepTheSameSegmentBoundariesAndTheirOwnEndpoints() {
        val drag = plan(other)
        val tracks = requireNotNull(drag.pixelTracks(listOf(a, b)))
        assertEquals(listOf(direct, other), tracks)
        assertTrue(drag.parts.size > 1)
        for ((prev, next) in drag.parts.zipWithNext()) {
            for (track in tracks) assertEquals(track[prev.last], track[next.first])
        }
        assertEquals(listOf(a, b), tracks.map { it.last() })
    }

    @Test fun onlyPairedTapsUseTheShortestContactBeforeWindowFocusChanges() {
        assertEquals(1L, tapDuration(paired = true))
        assertEquals(75L, tapDuration(paired = false))
    }

    @Test fun onlyTheFirstIdleReadAfterRestoringAPairCanRecoverFromASlowRedraw() {
        val refresh = PostPairRefresh()
        for (step in TapProgress.entries) {
            refresh.restored(step, 1000L)
            // A passive read began 287ms after the completed list drag.
            assertEquals(step == TapProgress.PAIRED_SUBMITTED, refresh.take(1287L, 500L))
            assertFalse(refresh.take(1290L, 500L))
        }
        refresh.restored(TapProgress.PAIRED_SUBMITTED, 1000L)
        refresh.clear() // new contact or capture disabled
        assertFalse(refresh.take(1001L, 500L))
        refresh.restored(TapProgress.PAIRED_SUBMITTED, 1000L)
        assertFalse(refresh.take(1500L, 500L))
        refresh.restored(null, 1500L) // a fresh check never grants another one
        assertFalse(refresh.take(1501L, 500L))
    }

    @Test fun onlyACompletedPairCanRequestOneFreshCaptureCheckAfterTimeout() {
        val timeout = SafetyIssue.INPUT_INSPECTION_TIMEOUT
        val submitted = TapProgress.PAIRED_SUBMITTED
        assertTrue(submitted.canRecheckCapture(timeout, capturing = false, running = true))
        assertFalse(submitted.canRecheckCapture(timeout, capturing = true, running = true))
        assertFalse(submitted.canRecheckCapture(timeout, capturing = false, running = false))
        // A refresh without a new completed gesture cannot schedule another read.
        assertFalse(null.canRecheckCapture(timeout, capturing = false, running = true))
        for (step in TapProgress.entries - submitted) {
            assertFalse(step.canRecheckCapture(timeout, capturing = false, running = true))
        }
        for (issue in SafetyIssue.entries - timeout) {
            assertFalse(submitted.canRecheckCapture(issue, capturing = false, running = true))
        }
    }

    @Test fun missingIdleSnapshotMayOnlyRequestOneNewReadOfTheApprovedPair() {
        val a = WindowSnapshot("probe", ScreenRect(0, 0, 976, 2184), windowId = 4)
        val b = WindowSnapshot("probe", ScreenRect(992, 0, 1968, 2184), windowId = 5)
        val pair = WindowPair(a, b)
        val app = ObservedWindow(WindowLayer.APPLICATION, a.packageName, a.bounds, windowId = a.windowId)
        val own = ObservedWindow(WindowLayer.ACCESSIBILITY, "controller", a.bounds, windowId = 10)
        val missing = SafetyIssue.MISSING_PAIR
        fun eligible(vararg items: ObservedWindow) = missing.canRefreshIdlePair(pair, items.toList(), "controller")
        assertTrue(eligible())
        assertTrue(eligible(own))
        // An expired read discards snapshots. It cannot prove an empty window list.
        assertFalse(missing.canRefreshIdlePair(pair, null, "controller"))
        val bar = own.copy(layer = WindowLayer.SYSTEM, bounds = ScreenRect(0, 0, 1968, 42))
        assertTrue(eligible(app, bar))
        assertFalse(eligible(app, bar.copy(bounds = b.bounds)))
        assertFalse(eligible(app, bar.copy(bounds = a.bounds, zOrder = 5)))
        assertFalse(eligible(app, own.copy(layer = WindowLayer.OTHER)))
        assertFalse(eligible(app, own.copy(layer = WindowLayer.WINDOW_CONTROL)))
        assertFalse(eligible(own.copy(layer = WindowLayer.SPLIT_DIVIDER)))
        assertTrue(eligible(app, own.copy(layer = WindowLayer.SPLIT_DIVIDER, bounds = ScreenRect(976, 0, 992, 2184))))
        assertTrue(eligible(own, app.copy(inputInspection = InputInspection.UNAVAILABLE)))
        assertTrue(eligible(app.copy(packageName = null, inputInspection = InputInspection.UNAVAILABLE)))
        assertFalse(eligible(app.copy(packageName = null, inputInspection = InputInspection.CLEAR)))
        val gap = ScreenRect(978, 4, 990, 40)
        val outside = own.copy(bounds = gap, touchableRegion = listOf(gap))
        assertTrue(eligible(app, outside.copy(layer = WindowLayer.WINDOW_CONTROL)))
        assertTrue(eligible(app, outside.copy(layer = WindowLayer.OTHER)))
        assertFalse(eligible(app, outside.copy(layer = WindowLayer.OTHER, touchableRegion = null)))
        assertFalse(eligible(app, outside.copy(layer = WindowLayer.INPUT_METHOD)))
        assertFalse(missing.canRefreshIdlePair(null, emptyList(), "controller"))
        for (issue in SafetyIssue.entries - missing) {
            assertFalse(issue.canRefreshIdlePair(pair, emptyList(), "controller"))
        }
        assertFalse(eligible(app, app))
        for (changed in listOf(
            app.copy(packageName = "another"), app.copy(windowId = 5), app.copy(displayId = 1),
            app.copy(bounds = b.bounds), app.copy(windowId = -1), app.copy(pictureInPicture = true),
            app.copy(inputInspection = InputInspection.SENSITIVE),
            app.copy(inputInspection = InputInspection.TIME_BUDGET_EXCEEDED),
            own.copy(packageName = "another"), own.copy(layer = WindowLayer.INPUT_METHOD),
            own.copy(layer = WindowLayer.SYSTEM, focused = true),
        )) assertFalse(eligible(changed))
    }

    @Test fun overlappingSplitDividerRequiresOneVerifiedSurvivingPane() {
        for (axis in SplitOrientation.entries) {
            val horizontal = axis == SplitOrientation.HORIZONTAL
            val a = WindowSnapshot("app.a", ScreenRect(0, 0, 400, 400), windowId = 1)
            val b = WindowSnapshot("app.b", if (horizontal) ScreenRect(420, 0, 820, 400)
                else ScreenRect(0, 420, 400, 820), windowId = 2)
            val pair = WindowPair(a, b, axis)
            val left = ObservedWindow(WindowLayer.APPLICATION, a.packageName, a.bounds, windowId = a.windowId)
            val right = ObservedWindow(WindowLayer.APPLICATION, b.packageName, b.bounds, windowId = b.windowId)
            val overlap = if (horizontal) ScreenRect(394, 0, 426, 400) else ScreenRect(0, 394, 400, 426)
            val divider = ObservedWindow(WindowLayer.SPLIT_DIVIDER, null, overlap, windowId = 3)
            fun eligible(vararg items: ObservedWindow) =
                SafetyIssue.MISSING_PAIR.canRefreshIdlePair(pair, items.toList(), "controller")
            assertTrue(eligible(left, divider))
            assertTrue(eligible(divider, right))
            assertFalse(eligible(divider))
            assertFalse(eligible(divider, left.copy(packageName = null, inputInspection = InputInspection.UNAVAILABLE)))
            assertFalse(eligible(left, divider.copy(focused = true)))
            assertFalse(eligible(left, divider, divider.copy(windowId = 4)))
            assertFalse(eligible(left, divider.copy(layer = WindowLayer.WINDOW_CONTROL)))
            assertFalse(eligible(left, divider.copy(layer = WindowLayer.OTHER)))
            assertFalse(eligible(left.copy(bounds = ScreenRect(0, 0, 405, 400)), divider))
            assertFalse(SafetyIssue.EXTRA_APPLICATION_WINDOWS.canRefreshIdlePair(
                pair, listOf(left, left, right, divider), "controller"))
        }
    }

    @Test fun idleDuplicateRowsRequireBothApprovedIdsAndNoThirdWindow() {
        val a = WindowSnapshot("app.a", ScreenRect(0, 0, 400, 700), windowId = 1)
        val b = WindowSnapshot("app.b", ScreenRect(420, 0, 820, 700), windowId = 2)
        val pair = WindowPair(a, b)
        val left = ObservedWindow(WindowLayer.APPLICATION, a.packageName, a.bounds, windowId = a.windowId)
        val right = ObservedWindow(WindowLayer.APPLICATION, b.packageName, b.bounds, windowId = b.windowId)
        fun eligible(vararg items: ObservedWindow) =
            SafetyIssue.EXTRA_APPLICATION_WINDOWS.canRefreshIdlePair(pair, items.toList(), "controller")
        assertTrue(eligible(left, right, left.copy(packageName = null, inputInspection = InputInspection.UNAVAILABLE)))
        assertFalse(eligible(left, right, left.copy(windowId = 3)))
        assertFalse(eligible(left, right, left.copy(packageName = "other")))
        assertFalse(eligible(left, left, left))
        assertFalse(eligible(left, right))
        val keyboard = ObservedWindow(WindowLayer.INPUT_METHOD, "ime", a.bounds, windowId = 3)
        assertFalse(eligible(left, left, right, keyboard))
    }

    @Test fun unverifiedThirdWindowCanOnlyRequestAFullReadWithBothApprovedPanesAndOneDivider() {
        val left = ObservedWindow(WindowLayer.APPLICATION, "app.a", ScreenRect(0, 0, 400, 700), windowId = 1)
        val right = ObservedWindow(WindowLayer.APPLICATION, "app.b", ScreenRect(420, 0, 820, 700), windowId = 2)
        val pair = WindowPair(
            WindowSnapshot("app.a", left.bounds, windowId = 1),
            WindowSnapshot("app.b", right.bounds, windowId = 2),
        )
        val divider = ObservedWindow(WindowLayer.SPLIT_DIVIDER, null, ScreenRect(394, 0, 426, 700), windowId = 3)
        val unknown = ObservedWindow(WindowLayer.APPLICATION, null, right.bounds, windowId = 4,
            inputInspection = InputInspection.UNAVAILABLE)
        val issue = SafetyIssue.EXTRA_APPLICATION_WINDOWS
        val reason = ExtraAppWindowBlockReason.WINDOW_IDENTITY_UNVERIFIED
        fun recheck(vararg windows: ObservedWindow) =
            issue.canRefreshIdlePair(pair, windows.toList(), "controller", reason)
        assertTrue(recheck(divider, left.copy(focused = true), right, unknown))
        assertFalse(recheck(left, right, unknown))
        assertFalse(recheck(left, divider, unknown))
        assertFalse(recheck(left, right.copy(packageName = null, inputInspection = InputInspection.UNAVAILABLE),
            divider, unknown))
        assertFalse(recheck(left, right, divider, unknown.copy(packageName = "third.app")))
        assertFalse(recheck(left, right, divider, unknown.copy(focused = true)))
        assertFalse(recheck(left, right, divider, unknown.copy(pictureInPicture = true)))
        assertFalse(recheck(left, right, divider, unknown, unknown.copy(windowId = 5)))
        assertFalse(recheck(left, right, divider.copy(focused = true), unknown))
        assertFalse(recheck(left, right, divider, unknown, unknown.copy(layer = WindowLayer.INPUT_METHOD)))
        assertFalse(issue.canRefreshIdlePair(pair, listOf(left, right, unknown, divider), "controller",
            ExtraAppWindowBlockReason.UNRELATED_APP_WINDOW))
        assertFalse(issue.canRefreshIdlePair(pair, listOf(left, right, unknown, divider), "controller"))
    }

    @Test fun orderDoesNotSwapTheLogicalPaths() {
        val inputs = listOf(a, b)
        assertEquals(listOf(b, a), inputs.focusFirst(replicaFocused = true))
        assertEquals(listOf(a, b), inputs.focusFirst(replicaFocused = false))
        assertEquals(listOf(a), listOf(a).focusFirst(replicaFocused = true))
        assertEquals(listOf(a, b), inputs)
    }

    @Test fun anInvalidPairCannotBePlayedWithASinglePointerOrInSwappedOrder() {
        val drag = plan(other)
        assertNull(drag.pixelTracks(listOf(a)))
        assertNull(drag.pixelTracks(listOf(b, a)))
        assertNull(drag.pixelTracks(listOf(a, b.copy(x = 499f))))
        val single = plan(null)
        assertNull(single.pixelTracks(listOf(a,b)))
        assertEquals(listOf(direct), single.pixelTracks(listOf(a)))
    }
}
