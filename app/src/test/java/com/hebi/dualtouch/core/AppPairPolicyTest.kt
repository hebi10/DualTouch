package com.hebi.dualtouch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPairPolicyTest {
    private val left = ScreenRect(0, 48, 500, 1100)
    private val right = ScreenRect(520, 48, 1020, 1100)
    private val owner = "com.hebi.dualtouch"
    private val workArea = SplitWorkArea(
        ScreenRect(0, 0, 1020, 1140), ScreenRect(0, 48, 1020, 1100), 24,
    )

    private fun select(windows: List<ObservedWindow>) =
        AppPairPolicy.select(windows, owner, workArea)

    private fun verify(windows: List<ObservedWindow>, approval: AppPairApproval?) =
        AppPairPolicy.verify(windows, owner, workArea, approval)

    private fun window(pkg: String, id: Int, bounds: ScreenRect, focused: Boolean) =
        ObservedWindow(WindowLayer.APPLICATION, pkg, bounds,
            windowId = id, focused = focused)

    private fun pair() = listOf(
        window("com.example.notes", 17, left, true),
        window("com.example.browser", 29, right, false),
    )

    @Test fun selectsActualThirdPartyAppPair() {
        val result = select(pair())
        assertTrue(result.allowed)
        assertEquals("com.example.notes", result.pair!!.left.packageName)
        assertEquals("com.example.browser", result.pair.right.packageName)
    }

    @Test fun verifiedTopBannerPausesOnlyTheApprovedPairAndNeverPermitsInput() {
        val area = SplitWorkArea(ScreenRect(0, 0, 1020, 1000), ScreenRect(0, 0, 1020, 1000), 24)
            .withTapArea(ScreenRect(0, 0, 1020, 1000), emptyList())
        val targets = pair().map {
            val box = it.bounds.copy(top = 0, bottom = 1000)
            it.copy(bounds = box, zOrder = 4, touchableRegion = listOf(box))
        }
        val original = requireNotNull(AppPairPolicy.select(targets, owner, area).pair)
        val approval = AppPairApproval.fromPair(original)
        fun system(box: ScreenRect) = ObservedWindow(WindowLayer.SYSTEM, null, box,
            windowId = 38, zOrder = 7, touchableRegion = listOf(box))
        val small = system(area.display.copy(bottom = 199))
        val banner = system(area.display.copy(bottom = 200))
        fun running(windows: List<ObservedWindow>) =
            AppPairPolicy.verifyRunning(windows, owner, area, approval, layoutOnly = false)
        val visible = running(targets + small)
        assertTrue(visible.allowed)
        assertTrue(TapPoint(250f, 198f).onExcludedEdge(visible.excludedEdges))
        assertFalse(TapPoint(250f, 996f).onExcludedEdge(visible.excludedEdges))
        val blocked = targets + banner
        assertFalse(AppPairPolicy.select(blocked, owner, area).allowed)
        for (read in listOf(running(blocked), AppPairPolicy.verifyLayout(blocked, owner, area, approval),
                AppPairPolicy.verify(blocked, owner, area, approval),
                AppPairPolicy.verifyRunning(blocked, owner, area, approval, layoutOnly = true))) {
            assertFalse(read.allowed)
            assertTrue("Same two apps should not require pairing again: ${read.issue}", read.issue.canRetrySamePair())
            val ui = ThumbUiState.resolve(true, false, false, false, false, read.issue, 0, 100)
            assertEquals(InputRecovery.RETRY_SAME_PAIR, ui.recovery)
            assertEquals(ThumbMenuAction.START, ThumbMenuState(original, TouchSide.RIGHT,
                original.orientation, false, ui.recovery, false).action)
        }
        assertTrue(AppPairPolicy.verify(targets, owner, area, approval).allowed)
        for (unsafe in listOf(
            targets + banner.copy(focused = true), targets + banner.copy(touchableRegion = null),
            targets + banner.copy(zOrder = 4), targets + system(area.display),
            targets + system(ScreenRect(0, 400, 1020, 650)),
            blocked + banner.copy(windowId = 39),
            blocked + banner.copy(layer = WindowLayer.ACCESSIBILITY, windowId = 39, packageName = "other"),
            listOf(targets.first().copy(windowId = 18), targets.last(), banner),
            listOf(targets.first().copy(packageName = "other.app"), targets.last(), banner),
            listOf(targets.first().copy(inputInspection = InputInspection.SENSITIVE), targets.last(), banner),
            targets.map { it.copy(focused = false) } + banner,
        )) {
            val read = running(unsafe)
            assertFalse(read.allowed)
            assertFalse(read.issue.canRetrySamePair())
        }
    }

    @Test fun firstBottomCenterAfterABannerRequiresTheOriginalPairAndAClearInputTree() {
        val area = workArea.copy(edgeTapArea = workArea.usable)
        val panes = pair().map { it.copy(touchableRegion = listOf(it.bounds), zOrder = 2) }
        val approved = requireNotNull(select(panes).pair)
        val approval = AppPairApproval.fromPair(approved)
        fun banner(bottom: Int): ObservedWindow {
            val box = area.display.copy(bottom = bottom)
            return ObservedWindow(WindowLayer.SYSTEM, null, box, windowId = 92, zOrder = 9, touchableRegion = listOf(box))
        }
        fun start(windows: List<ObservedWindow>) =
            assessConnection(ConnectionStage.START, windows, owner, area, approval, 10, false)
        val small = panes + banner(130)
        val large = panes + banner(310)
        val held = start(large)
        assertEquals(SafetyIssue.TEMPORARY_INTERRUPTION, held.issue)
        assertFalse(held.allowed)
        for ((stage, expected) in listOf(
            InputInspection.SENSITIVE to SafetyIssue.SENSITIVE_INPUT,
            InputInspection.UNAVAILABLE to SafetyIssue.INPUT_INSPECTION_INCOMPLETE,
        )) assertEquals(expected, start(listOf(panes.first(), panes.last().copy(inputInspection = stage))).issue)
        assertEquals(SafetyIssue.PAIR_CHANGED, start(listOf(panes.first(), panes.last().copy(windowId = 93))).issue)
        for (windows in listOf(small, panes)) {
            val fresh = start(windows)
            assertTrue(fresh.allowed)
            for (side in TouchSide.entries) {
                val x = approved.source(side).bounds.left + 250f
                fun route(y: Float) = requireNotNull(fresh.pair).checkedShortTap(
                    TapPoint(x, y), TapPoint(x, y), side, 24f, CalibrationOffset.ZERO, fresh.excludedEdges,
                ) {
                    val inset = it.shortTapInset(24f, area.edgeTapArea, windows)
                    inset != null && WindowSafetyPolicy.isTapUnobstructed(it, windows, inset, fresh.excludedEdges)
                }
                assertEquals(2, route(1096f)?.taps?.size)
                assertEquals(if (windows == small) null else 2, route(100f)?.taps?.size)
            }
        }
    }

    @Test fun discoveryWithoutTreesCanOnlyOfferDirectionsForKnownSafeLayout() {
        val candidates = pair().map { it.copy(inputInspection = InputInspection.UNAVAILABLE) }
        val found = AppPairPolicy.discover(candidates, owner, workArea)
        val approval = AppPairApproval.fromPair(requireNotNull(found.pair))
        assertFalse(select(candidates).allowed)
        assertEquals(SafetyIssue.INPUT_INSPECTION_INCOMPLETE, verify(candidates, approval).issue)
        assertTrue(verify(pair(), approval).allowed)
        assertEquals(SafetyIssue.PAIR_CHANGED, verify(pair().map { it.copy(windowId = it.windowId + 1) }, approval).issue)

        val (first, second) = candidates
        for (unsafe in listOf(
            listOf(first, second.copy(packageName = null)),
            listOf(first, second.copy(packageName = "com.android.vending")),
            listOf(first, second.copy(inputInspection = InputInspection.SENSITIVE)),
            listOf(first, second.copy(windowId = first.windowId)),
            listOf(first.copy(focused = false), second),
            candidates + ObservedWindow(WindowLayer.INPUT_METHOD, null, right),
            candidates + ObservedWindow(WindowLayer.ACCESSIBILITY, null, right),
            candidates + ObservedWindow(WindowLayer.OTHER, null, right),
        )) {
            assertFalse(AppPairPolicy.discover(unsafe, owner, workArea).allowed)
        }
    }

    @Test fun identitySkippedAtDeadlineIsNotMisdiagnosedAsAnExtraApplication() {
        val (first, second) = pair()
        val skipped = second.copy(windowId = 45, packageName = null,
            inputInspection = InputInspection.TIME_BUDGET_EXCEEDED)
        val approval = AppPairApproval.fromPair(requireNotNull(select(pair()).pair))
        for (windows in listOf(listOf(first, skipped), pair() + skipped)) {
            val discovery = AppPairPolicy.discover(windows, owner, workArea)
            assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT, discovery.issue)
            assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT, select(windows).issue)
            assertFalse(verify(windows, approval).allowed)
            assertEquals(null, discovery.pair)
        }
        val crowded = pair() + skipped
        assertEquals(3, select(crowded).extraAppWindows?.reportedWindowCount)
        assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT, verify(crowded, approval).issue)
        assertEquals(SafetyIssue.EXTRA_APPLICATION_WINDOWS,
            select(pair() + skipped.copy(inputInspection = InputInspection.UNAVAILABLE)).issue)
        assertEquals(SafetyIssue.EXTRA_APPLICATION_WINDOWS,
            select(pair() + skipped.copy(windowId = first.windowId)).issue)
        assertEquals(SafetyIssue.PROTECTED_APP, AppPairPolicy.discover(
            listOf(first.copy(packageName = "com.android.vending"), second, skipped), owner, workArea).issue)
        assertEquals(SafetyIssue.SENSITIVE_INPUT, select(
            listOf(first.copy(inputInspection = InputInspection.SENSITIVE), second, skipped)).issue)
    }

    @Test fun samsungEdgeGesturesCanBeReportedAsOneWindowWithTwoSeparateStrips() {
        val targets = pair().map { it.copy(zOrder = 5, touchableRegion = listOf(it.bounds)) }
        val strips = listOf(left.copy(right = 32), right.copy(left = 988))
        val raw = ObservedWindow(WindowLayer.OTHER, null, workArea.usable, windowId = 79,
            zOrder = 6, touchableRegion = strips, platformType = -1)
        assertEquals(null, raw.samsungOwnerLookupGeometryIssue(targets, workArea))
        assertFalse(select(targets + raw).allowed)
        val verified = raw.copy(packageName = SAMSUNG_GESTURE_PACKAGE, samsungChromeOwner = true)
        val split = requireNotNull(AppPairPolicy.discover(targets + verified, owner, workArea).pair)
        val approval = AppPairApproval.fromPair(split)
        for (order in listOf(4, 6)) {
            val windows = targets + verified.copy(zOrder = order)
            assertTrue(verify(windows, approval).allowed)
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(WindowTap(split.left, TapPoint(26f, 500f)), windows))
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(WindowTap(split.right, TapPoint(993f, 500f)), windows))
            assertTrue(WindowSafetyPolicy.isTapUnobstructed(WindowTap(split.right, TapPoint(800f, 500f)), windows))
        }
        for (unsafe in listOf(
            verified.copy(samsungChromeOwner = false),
            verified.copy(packageName = SAMSUNG_LAUNCHER_PACKAGE),
            verified.copy(focused = true),
            verified.copy(touchableRegion = strips + ScreenRect(500, 90, 530, 400)),
            verified.copy(touchableRegion = listOf(left.copy(right = 60), strips.last())),
        )) {
            assertFalse(verify(targets + unsafe, approval).allowed)
        }
    }

    @Test fun aDividerMidpointDoesNotTurnACoveredSameOwnerStripIntoASecondPane() {
        val (first, second) = pair().map { it.copy(zOrder = 6, touchableRegion = listOf(it.bounds)) }
        val divider = ObservedWindow(WindowLayer.SPLIT_DIVIDER, null, ScreenRect(500, 48, 520, 1100))
        val bounds = right.copy(top = 555, bottom = 595)
        val strip = second.copy(windowId = 41, zOrder = 4, bounds = bounds, touchableRegion = listOf(bounds))
        val windows = listOf(strip, first, second, divider)
        val approval = AppPairApproval.fromPair(requireNotNull(select(pair()).pair))
        assertEquals(approval, AppPairApproval.fromPair(requireNotNull(
            AppPairPolicy.discover(windows, owner, workArea).pair)))
        assertTrue(verify(windows, approval).allowed)
        for (unsafe in listOf(
            strip.copy(zOrder = 6), strip.copy(focused = true), strip.copy(packageName = "com.android.vending"),
            strip.copy(touchableRegion = null), strip.copy(inputInspection = InputInspection.SENSITIVE),
            strip.copy(bounds = right, touchableRegion = listOf(right)),
        )) {
            assertFalse(verify(listOf(unsafe, first, second, divider), approval).allowed)
        }
        val cutout = second.copy(touchableRegion = listOf(right.copy(bottom = 560), right.copy(top = 565)))
        assertFalse(verify(listOf(first, cutout, strip, divider), approval).allowed)
    }

    @Test fun coveredStripsAcrossTheDividerMidpointKeepTheSamePanesOnBothAxes() {
        val upper = ScreenRect(0, 48, 1020, 550)
        val lower = ScreenRect(0, 570, 1020, 1100)
        for ((firstBounds, secondBounds, dividerBounds) in listOf(
            Triple(left, right, ScreenRect(500, 48, 520, 1100)),
            Triple(upper, lower, ScreenRect(0, 550, 1020, 570)),
        )) {
            val (first, second) = pair().zip(listOf(firstBounds, secondBounds)).map { (app, bounds) ->
                app.copy(bounds = bounds, zOrder = 6, touchableRegion = listOf(bounds))
            }
            val divider = ObservedWindow(WindowLayer.SPLIT_DIVIDER, null, dividerBounds)
            val approval = AppPairApproval("com.example.notes", "com.example.browser",
                17, 29, 0, firstBounds, secondBounds)
            val maxSpan = if (firstBounds == left) 210 else 204
            for (span in listOf(48, 49, 96, maxSpan - 1, maxSpan, maxSpan + 1)) {
                for (pane in listOf(first, second)) {
                    val bounds = if (firstBounds == left) {
                        pane.bounds.copy(top = 550, bottom = 550 + span)
                    } else {
                        pane.bounds.copy(left = 486, right = 486 + span)
                    }
                    val strip = pane.copy(windowId = 41, focused = false, zOrder = 4,
                        bounds = bounds, touchableRegion = listOf(bounds))
                    val windows = listOf(strip, second, first, divider)
                    val found = AppPairPolicy.discover(windows, owner, workArea)
                    if (span <= maxSpan) {
                        assertEquals("strip $bounds", SafetyIssue.NONE, found.issue)
                        assertEquals(approval, AppPairApproval.fromPair(requireNotNull(found.pair)))
                        assertTrue(verify(windows, approval).allowed)
                    } else {
                        assertEquals(ExtraAppWindowBlockReason.MULTIPLE_SPLIT_CANDIDATES, found.extraAppWindows?.reason)
                        assertFalse(verify(windows, approval).allowed)
                    }
                }
            }
        }
    }

    @Test fun anotherBackgroundWindowCannotProveTheStripBelongsToTheCoveringPane() {
        val (first, second) = pair().map { it.copy(zOrder = 6, touchableRegion = listOf(it.bounds)) }
        val divider = ObservedWindow(WindowLayer.SPLIT_DIVIDER, null, ScreenRect(500, 48, 520, 1100))
        val bounds = ScreenRect(520, 550, 960, 599)
        val strip = first.copy(windowId = 41, focused = false, zOrder = 4,
            bounds = bounds, touchableRegion = listOf(bounds))
        // The matching owner is behind the right pane and is not itself a split candidate.
        val middleBounds = ScreenRect(509, 48, 980, 1100)
        val middle = strip.copy(windowId = 42, zOrder = 5, bounds = middleBounds, touchableRegion = listOf(middleBounds))
        val windows = listOf(strip, middle, first, second, divider)
        assertFalse(AppPairPolicy.discover(windows, owner, workArea).allowed)
        assertFalse(verify(windows, AppPairApproval.fromPair(requireNotNull(select(pair()).pair))).allowed)
    }

    @Test fun midpointStripMustBeCompletelyBehindItsOwnPaneAndStillPassInputChecks() {
        val (first, second) = pair().map { it.copy(zOrder = 6, touchableRegion = listOf(it.bounds)) }
        val divider = ObservedWindow(WindowLayer.SPLIT_DIVIDER, null, ScreenRect(500, 48, 520, 1100))
        val bounds = right.copy(top = 550, bottom = 599)
        val strip = second.copy(windowId = 41, zOrder = 4, bounds = bounds, touchableRegion = listOf(bounds))
        val exposed = bounds.copy(left = 519)
        val large = right.copy(top = 150, bottom = 1000)
        val approval = AppPairApproval.fromPair(requireNotNull(select(pair()).pair))
        for (unsafe in listOf(
            strip.copy(zOrder = 7), strip.copy(zOrder = 6), strip.copy(focused = true),
            strip.copy(packageName = first.packageName), strip.copy(packageName = "com.example.other"),
            strip.copy(touchableRegion = null), strip.copy(pictureInPicture = true),
            strip.copy(bounds = exposed, touchableRegion = listOf(exposed)),
            strip.copy(bounds = large, touchableRegion = listOf(large)),
            strip.copy(bounds = right, touchableRegion = listOf(right)),
        )) {
            val windows = listOf(first, second, unsafe, divider)
            assertFalse(AppPairPolicy.discover(windows, owner, workArea).allowed)
            assertFalse(verify(windows, approval).allowed)
        }
        val gap = second.copy(touchableRegion = listOf(right.copy(bottom = 574), right.copy(top = 575)))
        assertFalse(verify(listOf(first, gap, strip, divider), approval).allowed)
        for ((inspection, issue) in listOf(
            InputInspection.SENSITIVE to SafetyIssue.SENSITIVE_INPUT,
            InputInspection.TIME_BUDGET_EXCEEDED to SafetyIssue.INPUT_INSPECTION_TIMEOUT,
        )) {
            val windows = listOf(first, second, strip.copy(inputInspection = inspection), divider)
            assertEquals(issue, AppPairPolicy.discover(windows, owner, workArea).issue)
            assertEquals(issue, verify(windows, approval).issue)
        }
    }

    @Test fun aSparseSystemFrameLeavesTheGapClearButNeverAllowsTouchesOnTheFrame() {
        val targets = pair().map { it.copy(zOrder = 5, touchableRegion = listOf(it.bounds)) }
        val bars = listOf(workArea.usable.copy(bottom = 84), workArea.usable.copy(top = 1060))
        val frame = ObservedWindow(WindowLayer.SYSTEM, null, workArea.usable,
            zOrder = 8, touchableRegion = bars, windowId = 83)
        val windows = targets + frame
        val split = requireNotNull(AppPairPolicy.discover(windows, owner, workArea).pair)
        val approval = AppPairApproval.fromPair(split)
        assertTrue(verify(windows, approval).allowed)
        assertTrue(AppPairPolicy.verifyLayout(windows, owner, workArea, approval).allowed)
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(WindowTap(split.left, TapPoint(60f, 300f)), windows))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(WindowTap(split.left, TapPoint(60f, 76f)), windows))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(WindowTap(split.right, TapPoint(600f, 1068f)), windows))
        for (unsafe in listOf(
            frame.copy(touchableRegion = null), frame.copy(touchableRegion = bars.take(1)),
            frame.copy(focused = true), frame.copy(touchableRegion = bars + ScreenRect(0, 200, 500, 400)),
            frame.copy(touchableRegion = listOf(workArea.usable)),
        )) {
            assertEquals(SafetyIssue.COVERED_BY_SYSTEM, verify(targets + unsafe, approval).issue)
        }
    }

    @Test fun unclassifiedFrameWhoseTouchablePartsMissBothPanesDoesNotBlockEitherTap() {
        val parts = listOf(ScreenRect(0, 8, 1020, 28), ScreenRect(504, 48, 516, 1100))
        val frame = ObservedWindow(WindowLayer.OTHER, null, ScreenRect(0, 8, 1020, 1100),
            windowId = 43, zOrder = 9, touchableRegion = parts)
        val windows = pair() + frame
        val result = select(windows)
        assertEquals(SafetyIssue.NONE, result.issue)
        val approvedPair = requireNotNull(result.pair)
        assertTrue(verify(windows, AppPairApproval.fromPair(approvedPair)).allowed)
        for (target in listOf(approvedPair.left, approvedPair.right)) {
            assertTrue(WindowSafetyPolicy.isTapUnobstructed(
                WindowTap(target, TapPoint(target.bounds.left + 25f, 150f)), windows))
        }
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, select(pair() + frame.copy(focused = true)).issue)
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, select(pair() + frame.copy(touchableRegion = null)).issue)
        assertEquals(SafetyIssue.UNKNOWN_WINDOW,
            select(pair() + frame.copy(touchableRegion = parts + ScreenRect(80, 120, 180, 200))).issue)
    }

    @Test fun samsungGestureStripsAndBackgroundLauncherPermitOnlyApprovedAppPixels() {
        val apps = pair().map { it.copy(zOrder = 4, touchableRegion = listOf(it.bounds)) }
        val leftStrip = ScreenRect(0, 48, 32, 1100)
        val rightStrip = ScreenRect(988, 48, 1020, 1100)
        val gesture = ObservedWindow(WindowLayer.OTHER, SAMSUNG_GESTURE_PACKAGE, leftStrip,
            windowId = 80, zOrder = 8, touchableRegion = listOf(leftStrip),
            platformType = -1, samsungChromeOwner = true)
        val otherGesture = gesture.copy(bounds = rightStrip, windowId = 81,
            touchableRegion = listOf(rightStrip), zOrder = 2)
        val launcher = gesture.copy(packageName = SAMSUNG_LAUNCHER_PACKAGE,
            bounds = workArea.display, windowId = 82, zOrder = 1,
            touchableRegion = listOf(workArea.display))
        val windows = apps + listOf(gesture, otherGesture, launcher)
        val result = select(windows)
        assertTrue(result.allowed)
        val split = requireNotNull(result.pair)
        val approval = AppPairApproval.fromPair(split)
        assertTrue(verify(windows, approval).allowed)
        assertTrue(AppPairPolicy.verifyLayout(windows, owner, workArea, approval).allowed)
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(WindowTap(split.left, TapPoint(100f, 300f)), windows))
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(WindowTap(split.right, TapPoint(700f, 300f)), windows))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(WindowTap(split.left, TapPoint(15f, 300f)), windows))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(WindowTap(split.right, TapPoint(1005f, 300f)), windows))
        assertEquals(SafetyIssue.KEYBOARD, verify(windows + ObservedWindow(WindowLayer.INPUT_METHOD, null, left), approval).issue)
        assertEquals(SafetyIssue.PAIR_CHANGED, verify(windows.map {
            if (it.windowId == 17) it.copy(windowId = 18) else it
        }, approval).issue)
    }

    @Test fun samsungLauncherOwnerCanBeCheckedWhenOnlyAnAuxiliaryAppWindowIsBelowIt() {
        val apps = pair().map { it.copy(zOrder = 4, touchableRegion = listOf(it.bounds)) }
        val strip = ScreenRect(0, 0, 500, 36)
        val auxiliary = window(requireNotNull(apps[0].packageName), 81, strip, false)
            .copy(zOrder = 1, touchableRegion = listOf(strip))
        val launcher = ObservedWindow(WindowLayer.OTHER, null, workArea.display,
            windowId = 82, zOrder = 2, touchableRegion = listOf(workArea.display), platformType = -1)
        val reportedApps = listOf(auxiliary) + apps
        val windows = reportedApps + launcher

        val lookupTargets = requireNotNull(AppPairPolicy.splitAppWindows(reportedApps, windows, workArea))
        assertEquals(null, launcher.samsungOwnerLookupGeometryIssue(lookupTargets, workArea))
        assertEquals(listOf(17, 29), lookupTargets.map { it.windowId })
        assertFalse(select(windows).allowed)

        val verifiedLauncher = launcher.copy(packageName = SAMSUNG_LAUNCHER_PACKAGE, samsungChromeOwner = true)
        val verifiedWindows = reportedApps + verifiedLauncher
        val pair = requireNotNull(select(apps).pair)
        val approval = AppPairApproval.fromPair(pair)
        assertTrue(verify(verifiedWindows, approval).allowed)
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(WindowTap(pair.left, TapPoint(100f, 300f)), verifiedWindows))
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(WindowTap(pair.right, TapPoint(700f, 300f)), verifiedWindows))
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, verify(reportedApps + verifiedLauncher.copy(zOrder = 4), approval).issue)
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, verify(reportedApps + verifiedLauncher.copy(focused = true), approval).issue)
        assertEquals(SafetyIssue.EXTRA_APPLICATION_WINDOWS,
            select(apps + verifiedLauncher + auxiliary.copy(packageName = "com.example.other")).issue)
        assertEquals(SafetyIssue.EXTRA_APPLICATION_WINDOWS,
            select(apps + verifiedLauncher + auxiliary.copy(bounds = left, touchableRegion = listOf(left))).issue)
    }

    @Test fun oneUiHomeOnlyNeedsToBeBehindPanesItsRegionActuallyOverlaps() {
        val (rawFirst, rawSecond) = pair()
        val first = rawFirst.copy(zOrder = 8, touchableRegion = listOf(left))
        val second = rawSecond.copy(zOrder = 2, touchableRegion = listOf(right))
        val targets = listOf(first, second)
        val bounds = ScreenRect(0, 0, 500, 76)
        val launcher = ObservedWindow(WindowLayer.OTHER, null, bounds, windowId = 82,
            zOrder = 4, touchableRegion = listOf(bounds), platformType = -1)
        val verified = launcher.copy(packageName = SAMSUNG_LAUNCHER_PACKAGE, samsungChromeOwner = true)
        val approval = AppPairApproval.fromPair(requireNotNull(select(targets).pair))

        assertEquals(null, launcher.samsungOwnerLookupGeometryIssue(targets, workArea))
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, select(targets + launcher).issue)
        val windows = targets + verified
        val selection = select(windows)
        assertTrue(selection.allowed)
        val pair = requireNotNull(selection.pair)
        assertTrue(verify(windows, approval).allowed)
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(WindowTap(pair.left, TapPoint(80f, 65f)), windows))
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(WindowTap(pair.right, TapPoint(600f, 65f)), windows))

        val acrossBoth = bounds.copy(right = 700)
        for (unsafe in listOf(
            verified.copy(bounds = acrossBoth, touchableRegion = listOf(acrossBoth)),
            verified.copy(zOrder = first.zOrder),
            verified.copy(zOrder = first.zOrder + 1),
            verified.copy(focused = true),
            verified.copy(touchableRegion = null),
        )) {
            assertEquals(SafetyIssue.UNKNOWN_WINDOW, select(targets + unsafe).issue)
            assertEquals(SafetyIssue.UNKNOWN_WINDOW, verify(targets + unsafe, approval).issue)
        }
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, select(listOf(first, second.copy(touchableRegion = null), verified)).issue)
    }

    @Test fun keepsOrderBlockingWhenOneUiHomeIsAheadOfEitherOverlappedPane() {
        val (rawFirst, rawSecond) = pair()
        val first = rawFirst.copy(zOrder = 8, touchableRegion = listOf(left))
        val second = rawSecond.copy(zOrder = 2, touchableRegion = listOf(right))
        val apps = listOf(first, second)
        val region = listOf(workArea.display)
        val launcher = ObservedWindow(WindowLayer.OTHER, null, workArea.display, windowId = 82,
            zOrder = 4, touchableRegion = region, platformType = -1)
        val approval = AppPairApproval.fromPair(requireNotNull(select(apps).pair))

        for ((layer, rightOrder) in listOf(
            4 to BlockedWindowLayerRelation.AHEAD,
            second.zOrder to BlockedWindowLayerRelation.EQUAL,
        )) {
            val window = launcher.copy(zOrder = layer)
            val reason = window.samsungOwnerLookupGeometryIssue(apps, workArea)
            assertEquals(SamsungWindowBlockReason.OWNER_LOOKUP_BLOCKED_BY_LAYER, reason)
            val labelsOnly = window.copy(packageName = SAMSUNG_LAUNCHER_PACKAGE, samsungCheckFailure = reason)
            val result = select(apps + labelsOnly)
            assertEquals(SafetyIssue.UNKNOWN_WINDOW, result.issue)
            val blocker = requireNotNull(result.blockedWindows).windows.single()
            assertEquals(BlockedWindowArea.BOTH, blocker.area)
            assertEquals(reason, blocker.samsungReason)
            assertEquals(listOf(
                SamsungPaneLayer(BlockedWindowArea.LEFT, BlockedWindowLayerRelation.BEHIND,
                    touchOverlap = true, reachesInterior = true),
                SamsungPaneLayer(BlockedWindowArea.RIGHT, rightOrder, touchOverlap = true, reachesInterior = true),
            ), blocker.samsungPaneLayers)
            assertFalse(verify(apps + labelsOnly, approval).allowed)

            val verifiedOwner = labelsOnly.copy(samsungChromeOwner = true, samsungCheckFailure = null)
            assertFalse(verify(apps + verifiedOwner, approval).allowed)
            val rightSnapshot = requireNotNull(select(apps).pair).right
            assertFalse(WindowSafetyPolicy.isTapUnobstructed(WindowTap(rightSnapshot, TapPoint(700f, 300f)),
                apps + verifiedOwner))
        }
    }

    @Test fun aSystemDividerStillProvesASplitWithANarrowPaneAndAnAuxiliaryWindow() {
        val narrow = ScreenRect(0, 48, 150, 1100)
        val wide = ScreenRect(170, 48, 1020, 1100)
        val caption = ScreenRect(0, 0, 150, 36)
        val twoApps = listOf(
            window("com.example.notes", 17, narrow, true)
                .copy(zOrder = 4, touchableRegion = listOf(narrow)),
            window("com.example.browser", 29, wide, false)
                .copy(zOrder = 4, touchableRegion = listOf(wide)),
        )
        val auxiliary = window("com.example.notes", 81, caption, false)
            .copy(zOrder = 1, touchableRegion = listOf(caption))
        val divider = ObservedWindow(WindowLayer.SPLIT_DIVIDER, "android", ScreenRect(154, 48, 166, 1100))
        val withAuxiliary = twoApps + auxiliary
        val approval = AppPairApproval.fromPair(requireNotNull(select(twoApps + divider).pair))

        assertTrue(verify(withAuxiliary + divider, approval).allowed)
        assertEquals(ExtraAppWindowBlockReason.NO_SPLIT_CANDIDATE, select(withAuxiliary).extraAppWindows?.reason)
        assertEquals(SafetyIssue.EXTRA_APPLICATION_WINDOWS,
            select(withAuxiliary + divider.copy(bounds = ScreenRect(80, 48, 92, 1100))).issue)
        assertFalse(select(withAuxiliary + divider.copy(displayId = 1)).allowed)
        assertFalse(select(withAuxiliary + listOf(divider, divider)).allowed)
    }

    @Test fun samsungChromeExceptionRequiresIdentityAndSafeGeometry() {
        val apps = pair().map { it.copy(zOrder = 4, touchableRegion = listOf(it.bounds)) }
        val strip = ScreenRect(0, 48, 32, 1100)
        val gesture = ObservedWindow(WindowLayer.OTHER, SAMSUNG_GESTURE_PACKAGE, strip,
            windowId = 80, zOrder = 8, touchableRegion = listOf(strip),
            platformType = -1, samsungChromeOwner = true)
        val wide = ScreenRect(0, 48, 400, 1100)
        val center = ScreenRect(200, 48, 232, 1100)
        val launcher = gesture.copy(packageName = SAMSUNG_LAUNCHER_PACKAGE, zOrder = 1,
            bounds = workArea.display, touchableRegion = listOf(workArea.display))
        for (unsafe in listOf(
            gesture.copy(samsungChromeOwner = false),
            gesture.copy(packageName = "com.example.overlay"),
            gesture.copy(focused = true),
            gesture.copy(pictureInPicture = true),
            gesture.copy(platformType = null),
            gesture.copy(touchableRegion = null),
            gesture.copy(bounds = wide, touchableRegion = listOf(wide)),
            gesture.copy(bounds = center, touchableRegion = listOf(center)),
            launcher.copy(zOrder = 4),
            launcher.copy(focused = true),
            launcher.copy(samsungChromeOwner = false),
        )) {
            assertEquals(unsafe.toString(), SafetyIssue.UNKNOWN_WINDOW, select(apps + unsafe).issue)
        }
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, select(pair() + gesture).issue)
        assertTrue(AppPairPolicy.isProtectedPackage(SAMSUNG_GESTURE_PACKAGE, owner))
        assertTrue(AppPairPolicy.isProtectedPackage(SAMSUNG_LAUNCHER_PACKAGE, owner))
    }

    @Test fun reportsWhySamsungLauncherIsBlockedDuringSearchAndApproval() {
        val apps = pair().map { it.copy(zOrder = 4, touchableRegion = listOf(it.bounds)) }
        val approval = AppPairApproval.fromPair(requireNotNull(select(apps).pair))
        val display = workArea.display
        val launcher = ObservedWindow(WindowLayer.OTHER, SAMSUNG_LAUNCHER_PACKAGE, display,
            windowId = 82, zOrder = 1, touchableRegion = listOf(display), platformType = -1,
            samsungChromeOwner = true)

        assertTrue(select(apps + launcher).allowed)
        val cases = listOf(
            (apps + launcher.copy(zOrder = 4)) to SamsungWindowBlockReason.NOT_BEHIND_TARGETS,
            (apps + launcher.copy(focused = true)) to SamsungWindowBlockReason.FOCUSED,
            (apps + launcher.copy(touchableRegion = null)) to SamsungWindowBlockReason.WINDOW_TOUCH_REGION_UNVERIFIED,
            (listOf(apps[0], apps[1].copy(touchableRegion = null), launcher)) to
                SamsungWindowBlockReason.TARGET_TOUCH_REGION_UNVERIFIED,
            (apps + launcher.copy(samsungChromeOwner = false,
                samsungCheckFailure = SamsungWindowBlockReason.OWNER_WINDOW_MISMATCH)) to
                SamsungWindowBlockReason.OWNER_WINDOW_MISMATCH,
            (apps + launcher.copy(samsungChromeOwner = false,
                samsungCheckFailure = SamsungWindowBlockReason.OWNER_LOOKUP_TIMEOUT)) to
                SamsungWindowBlockReason.OWNER_LOOKUP_TIMEOUT,
        )
        for ((windows, reason) in cases) {
            val search = select(windows)
            assertEquals(SafetyIssue.UNKNOWN_WINDOW, search.issue)
            val detail = requireNotNull(search.blockedWindows).windows.single()
            assertEquals(reason, detail.samsungReason)
            assertEquals(SAMSUNG_LAUNCHER_PACKAGE, detail.packageName)
            assertEquals(
                if (reason == SamsungWindowBlockReason.WINDOW_TOUCH_REGION_UNVERIFIED)
                    BlockedWindowArea.UNDETERMINED else BlockedWindowArea.BOTH,
                detail.area,
            )
            val confirmation = AppPairPolicy.verify(windows, owner, workArea, approval, describeBlockers = true)
            assertEquals(search, confirmation)
        }
    }

    @Test fun extraSameOwnerWindowMustBeProvenSeparateAndNeverBecomesATarget() {
        val strip = ScreenRect(0, 0, 500, 36)
        val extra = window("com.example.notes", 88, strip, false)
            .copy(zOrder = 8, touchableRegion = listOf(strip))
        val (first, second) = pair()
        val approval = AppPairApproval.fromPair(select(pair()).pair!!)
        val windows = listOf(extra, second, first)
        assertEquals(SafetyIssue.NONE, select(windows).issue)
        assertEquals(approval, AppPairApproval.fromPair(requireNotNull(verify(windows, approval).pair)))
        assertTrue(AppPairPolicy.verifyLayout(windows, owner, workArea, approval).allowed)
        val keyboard = ObservedWindow(WindowLayer.INPUT_METHOD, null, left)
        assertEquals(SafetyIssue.KEYBOARD, verify(windows + keyboard, approval).issue)
        for (unsafe in listOf(extra.copy(packageName = null), extra.copy(packageName = "com.example.third"),
            extra.copy(windowId = 17), extra.copy(displayId = 2),
            extra.copy(focused = true), extra.copy(touchableRegion = null),
            extra.copy(inputInspection = InputInspection.SENSITIVE))) {
            assertFalse(select(listOf(first, second, unsafe)).allowed)
        }
    }

    @Test fun verifiesASameOwnerBackgroundWindowAcrossSeveralTouchableRectangles() {
        val (browser, rawShop) = pair()
        val upper = ScreenRect(520, 48, 1020, 530)
        val lower = ScreenRect(520, 530, 970, 1100)
        val shop = rawShop.copy(zOrder = 6, touchableRegion = listOf(upper, lower))
        val behind = ScreenRect(500, 440, 750, 620)
        val extra = window(requireNotNull(shop.packageName), 47, behind, false)
            .copy(zOrder = 4, touchableRegion = listOf(behind))
        val windows = listOf(browser, shop, extra)
        val approved = AppPairApproval.fromPair(requireNotNull(select(windows.take(2)).pair))

        val result = select(windows)
        assertEquals(SafetyIssue.NONE, result.issue)
        assertEquals(approved, AppPairApproval.fromPair(requireNotNull(result.pair)))
        assertTrue(verify(windows, approved).allowed)
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(
            WindowTap(result.pair.right, TapPoint(620f, 565f)), windows,
        ))

        val hole = shop.copy(touchableRegion = listOf(upper, lower.copy(top = 531)))
        val overlappingWithHole = shop.copy(touchableRegion = listOf(upper,
            upper.copy(top = 515), lower.copy(top = 540)))
        for (unsafe in listOf(
            listOf(browser, hole, extra),
            listOf(browser, overlappingWithHole, extra),
            listOf(browser, shop.copy(touchableRegion = null), extra),
            listOf(browser, shop, extra.copy(touchableRegion = null)),
            listOf(browser, shop, extra.copy(zOrder = 6)),
            listOf(browser, shop, extra.copy(zOrder = 7)),
            listOf(browser, shop, extra.copy(packageName = "com.example.third")),
            listOf(browser, shop, extra.copy(focused = true)),
            listOf(browser, shop, extra.copy(inputInspection = InputInspection.SENSITIVE)),
            listOf(browser, shop, extra.copy(bounds = behind.copy(left = 490),
                touchableRegion = listOf(behind.copy(left = 490)))),
        )) {
            assertFalse(select(unsafe).allowed)
            assertFalse(verify(unsafe, approved).allowed)
        }
    }

    @Test fun fullyCoveredAuxiliaryTreeDoesNotBlockAnOtherwiseSafePairWhenInconclusive() {
        val (first, rawSecond) = pair()
        val second = rawSecond.copy(zOrder = 6, touchableRegion = listOf(
            right.copy(bottom = 530), right.copy(top = 530),
        ))
        val bounds = ScreenRect(550, 450, 740, 610)
        val auxiliary = second.copy(windowId = 47, bounds = bounds, zOrder = 4, touchableRegion = listOf(bounds))
        val approval = AppPairApproval.fromPair(requireNotNull(select(listOf(first, second)).pair))

        val windows = listOf(first, second, auxiliary.copy(inputInspection = InputInspection.UNAVAILABLE))
        assertEquals(SafetyIssue.NONE, select(windows).issue)
        assertTrue(verify(windows, approval).allowed)
    }

    @Test fun aPartlyExposedAuxiliaryStillNeedsACompleteInputTree() {
        val (first, second) = pair().map { it.copy(zOrder = 6, touchableRegion = listOf(it.bounds)) }
        val bounds = ScreenRect(500, 450, 740, 610)
        val auxiliary = second.copy(windowId = 47, bounds = bounds, zOrder = 4, touchableRegion = listOf(bounds))
        val windows = listOf(first, second, auxiliary)
        val approval = AppPairApproval.fromPair(requireNotNull(select(windows).pair))

        val incomplete = listOf(first, second, auxiliary.copy(inputInspection = InputInspection.UNAVAILABLE))
        assertEquals(SafetyIssue.INPUT_INSPECTION_INCOMPLETE, select(incomplete).issue)
        assertEquals(SafetyIssue.INPUT_INSPECTION_INCOMPLETE, verify(incomplete, approval).issue)
    }

    @Test fun aFullyCoveredAuxiliaryStillBlocksOnSensitiveInputOrTimeout() {
        val (first, second) = pair().map { it.copy(zOrder = 6, touchableRegion = listOf(it.bounds)) }
        val bounds = ScreenRect(550, 450, 740, 610)
        val auxiliary = second.copy(windowId = 47, bounds = bounds, zOrder = 4, touchableRegion = listOf(bounds))
        val approval = AppPairApproval.fromPair(requireNotNull(select(listOf(first, second, auxiliary)).pair))

        for ((inspection, issue) in listOf(
            InputInspection.SENSITIVE to SafetyIssue.SENSITIVE_INPUT,
            InputInspection.TIME_BUDGET_EXCEEDED to SafetyIssue.INPUT_INSPECTION_TIMEOUT,
        )) {
            val windows = listOf(first, second, auxiliary.copy(inputInspection = inspection))
            assertEquals(issue, select(windows).issue)
            assertEquals(issue, verify(windows, approval).issue)
        }
    }

    @Test fun explainsWhichAuxiliaryWindowCheckFailed() {
        val (browser, rawShop) = pair()
        val shop = rawShop.copy(zOrder = 6, touchableRegion = listOf(right))
        val popup = ScreenRect(650, 300, 820, 450)
        val extra = window(requireNotNull(shop.packageName), 47, popup, false)
            .copy(zOrder = 6, touchableRegion = listOf(popup))
        val hole = listOf(right.copy(bottom = 320), right.copy(top = 380))
        val cases = listOf(
            listOf(browser.copy(focused = false), shop, extra) to ExtraAppWindowBlockReason.FOCUS_UNVERIFIED,
            listOf(browser.copy(focused = false), shop, extra.copy(focused = true)) to
                ExtraAppWindowBlockReason.FOCUSED_WINDOW_OUTSIDE_PAIR,
            listOf(browser, shop, extra) to ExtraAppWindowBlockReason.AUXILIARY_NOT_BEHIND_PANES,
            listOf(browser, shop.copy(touchableRegion = null), extra.copy(zOrder = 5)) to
                ExtraAppWindowBlockReason.AUXILIARY_TOUCH_REGION_UNVERIFIED,
            listOf(browser, shop.copy(touchableRegion = hole), extra.copy(zOrder = 5)) to
                ExtraAppWindowBlockReason.AUXILIARY_TOUCH_AREA_EXPOSED,
        )
        for ((windows, reason) in cases) {
            val result = select(windows)
            assertEquals(SafetyIssue.EXTRA_APPLICATION_WINDOWS, result.issue)
            assertEquals(reason, result.extraAppWindows?.reason)
            assertFalse(result.allowed)
        }
    }

    @Test fun overlappingFullPaneWindowsRemainAmbiguousOnEitherSideOfTheSplit() {
        val (first, second) = pair().map { it.copy(zOrder = 4, touchableRegion = listOf(it.bounds)) }
        val approval = AppPairApproval.fromPair(select(listOf(first, second)).pair!!)
        for (pane in listOf(first, second)) {
            val underneath = pane.copy(windowId = 88, focused = false, zOrder = 3)
            val windows = listOf(first, underneath, second)
            val search = select(windows)
            assertEquals(SafetyIssue.EXTRA_APPLICATION_WINDOWS, search.issue)
            assertEquals(ExtraAppWindowBlockReason.MULTIPLE_SPLIT_CANDIDATES, search.extraAppWindows?.reason)
            assertTrue(requireNotNull(search.blockedWindows).windows.all { it.area == BlockedWindowArea.UNDETERMINED })
            assertEquals(SafetyIssue.EXTRA_APPLICATION_WINDOWS, verify(windows, approval).issue)
        }
    }

    @Test fun onlyFullyCoveredBackgroundWindowsCanOverlapAPane() {
        val (rawFirst, second) = pair()
        val first = rawFirst.copy(zOrder = 4, touchableRegion = listOf(left))
        val inside = ScreenRect(40, 90, 180, 290)
        val background = window("com.example.notes", 71, inside, false)
            .copy(zOrder = 3, touchableRegion = listOf(inside))
        // The upper touch region leaves a hole where an otherwise lower window is visible.
        val cutout = listOf(ScreenRect(0, 48, 500, 90), ScreenRect(0, 90, 40, 290),
            ScreenRect(180, 90, 500, 290), ScreenRect(0, 290, 500, 1100))
        for (layer in listOf(WindowLayer.OTHER, WindowLayer.WINDOW_CONTROL, WindowLayer.APPLICATION)) {
            val lower = background.copy(layer = layer)
            assertEquals(layer.name, SafetyIssue.NONE, select(listOf(first, second, lower)).issue)
            assertFalse(select(listOf(first, second, lower.copy(zOrder = 4))).allowed)
            assertFalse(select(listOf(first.copy(touchableRegion = cutout), second, lower)).allowed)
            assertFalse(select(listOf(first.copy(touchableRegion = cutout), second, lower.copy(zOrder = 5))).allowed)
        }
    }

    @Test fun compactSystemHandleInThePanesTopCutoutLeavesOnlyAppPixelsReachable() {
        val (rawFirst, second) = pair()
        val handle = ScreenRect(200, 48, 280, 72)
        val parts = listOf(ScreenRect(0, 48, 200, 72), ScreenRect(280, 48, 500, 72),
            ScreenRect(0, 72, 500, 1100))
        val first = rawFirst.copy(touchableRegion = parts)
        val control = ObservedWindow(WindowLayer.WINDOW_CONTROL, null, handle, zOrder = 6,
            windowId = 43, touchableRegion = listOf(handle))
        val windows = listOf(first, second, control)
        val result = select(windows)
        assertEquals(SafetyIssue.NONE, result.issue)
        val target = requireNotNull(result.pair).left
        assertTrue(WindowSafetyPolicy.isTapUnobstructed(WindowTap(target, TapPoint(230f, 100f)), windows))
        assertFalse(WindowSafetyPolicy.isTapUnobstructed(WindowTap(target, TapPoint(230f, 60f)), windows))
        assertFalse(select(listOf(first, second, control.copy(focused = true))).allowed)
        assertFalse(select(listOf(first, second, control.copy(layer = WindowLayer.OTHER))).allowed)
        assertFalse(select(listOf(rawFirst, second, control)).allowed)

        val menu = ScreenRect(0, 48, 470, 165)
        val clipped = rawFirst.copy(touchableRegion = listOf(ScreenRect(470, 48, 500, 165),
            ScreenRect(0, 165, 500, 1100)))
        assertFalse(select(listOf(clipped, second, control.copy(bounds = menu,
            touchableRegion = listOf(menu)))).allowed)
    }

    @Test fun permitsTwoInstancesOfSamePackageOnlyWithDistinctWindowIds() {
        val windows = listOf(
            window("com.example.notes", 17, left, true),
            window("com.example.notes", 29, right, false)
        )
        assertTrue(select(windows).allowed)
        assertFalse(select(windows.map {
            it.copy(windowId = 17)
        }).allowed)
    }

    @Test fun requiresExplicitSessionApproval() {
        val candidates = pair()
        assertEquals(SafetyIssue.UNAPPROVED_PAIR,
            verify(candidates, null).issue)
        val approved = AppPairApproval.fromPair(
            select(candidates).pair!!)
        assertTrue(verify(candidates, approved).allowed)
        assertEquals(SafetyIssue.PAIR_CHANGED,
            verify(candidates.map {
                if (it.windowId == 29) it.copy(windowId = 31) else it
            }, approved).issue)
    }

    @Test fun rejectsProtectedSystemAndFinanceApps() {
        assertEquals(SafetyIssue.PROTECTED_APP,
            select(
                listOf(pair()[0], window("com.android.settings", 29, right, false))
            ).issue)
        assertEquals(SafetyIssue.PROTECTED_APP,
            select(
                listOf(pair()[0], window("com.example.bank", 29, right, false))
            ).issue)
        assertTrue(AppPairPolicy.isProtectedPackage(owner, owner))
    }

    @Test fun rejectsDualTouchAsTargetWithItsOwnReason() {
        val youtube = window("com.google.android.youtube", 17, left, true)
        val ownActivity = window(owner, 29, right, false)
        val result = select(listOf(youtube, ownActivity))

        assertFalse(result.allowed)
        assertEquals(SafetyIssue.CONTROLLER_AS_TARGET, result.issue)
        assertTrue(select(listOf(youtube, pair()[1])).allowed)
    }

    @Test fun revokesApprovalWhenBoundsChangeWithoutChangingWindowId() {
        val candidates = pair()
        val approval = AppPairApproval.fromPair(select(candidates).pair!!)
        val moved = candidates.map {
            it.copy(bounds = it.bounds.copy(top = 60, bottom = 1080))
        }
        assertEquals(SafetyIssue.PAIR_CHANGED,
            verify(moved, approval).issue)
    }

    @Test fun rejectsTwoWindowsOnTheSameSecondaryDisplay() {
        assertEquals(SafetyIssue.UNSUPPORTED_DISPLAY,
            select(pair().map { it.copy(displayId = 2) }).issue)
    }

    @Test fun rejectsPasswordOrEditableUi() {
        val sensitive = pair().map {
            if (it.windowId == 29) it.copy(inputInspection = InputInspection.SENSITIVE) else it
        }
        assertEquals(SafetyIssue.SENSITIVE_INPUT,
            select(sensitive).issue)
    }

    @Test fun blocksKeyboardAndUnrecognizedOverlays() {
        assertEquals(SafetyIssue.KEYBOARD,
            select(pair() + ObservedWindow(
                WindowLayer.INPUT_METHOD, "com.keyboard",
                ScreenRect(0, 700, 1020, 1100))).issue)
        assertEquals(SafetyIssue.ACCESSIBILITY_OVERLAY,
            select(pair() + ObservedWindow(
                WindowLayer.ACCESSIBILITY, "com.other.access",
                ScreenRect(100, 100, 200, 200))).issue)
    }

    @Test fun reportsOpenKeyboardWhenBrowserInspectionIsIncomplete() {
        val (first, second) = pair()
        val keyboard = ObservedWindow(WindowLayer.INPUT_METHOD, null, ScreenRect(0, 700, 1020, 1100))
        val result = select(listOf(first, second.copy(inputInspection = InputInspection.UNAVAILABLE), keyboard))
        assertEquals(SafetyIssue.KEYBOARD, result.issue)
        assertFalse(result.allowed)
    }

    @Test fun keyboardAllowsRetryOnlyForTheSameApprovedPair() {
        val (first, second) = pair()
        val approval = AppPairApproval.fromPair(select(pair()).pair!!)
        val keyboard = ObservedWindow(WindowLayer.INPUT_METHOD, null, ScreenRect(0, 700, 1020, 1100))
        val suspended = verify(listOf(first, second, keyboard), approval)
        assertEquals(SafetyIssue.KEYBOARD, suspended.issue)
        assertTrue(suspended.issue.canRetrySamePair())
        assertFalse(suspended.allowed)
        assertTrue(verify(listOf(second, first), approval).allowed)

        val changedWindows = listOf(
            second.copy(packageName = "com.example.replacement"),
            second.copy(windowId = 42),
            second.copy(displayId = 2),
            second.copy(bounds = right.copy(bottom = 1000)),
        )
        for (changed in changedWindows) {
            val result = verify(listOf(first, changed, keyboard), approval)
            assertEquals(SafetyIssue.PAIR_CHANGED, result.issue)
            assertFalse(result.issue.canRetrySamePair())
            assertFalse(result.allowed)
        }
    }

    @Test fun anUnreadablePackagePermitsRetryOnlyUntilTheKnownLayoutChanges() {
        val (first, second) = pair()
        val approval = AppPairApproval.fromPair(select(pair()).pair!!)
        for ((inspection, issue) in listOf(
            InputInspection.UNAVAILABLE to SafetyIssue.INPUT_INSPECTION_INCOMPLETE,
            InputInspection.TIME_BUDGET_EXCEEDED to SafetyIssue.INPUT_INSPECTION_TIMEOUT,
        )) {
            val unreadable = second.copy(packageName = null, inputInspection = inspection)
            val suspended = verify(listOf(first, unreadable), approval)
            assertEquals(issue, suspended.issue)
            assertTrue(suspended.issue.canRetrySamePair())
            assertFalse(suspended.allowed)

            val changed = verify(listOf(first, unreadable.copy(windowId = 42)), approval)
            assertEquals(SafetyIssue.PAIR_CHANGED, changed.issue)
            assertFalse(changed.issue.canRetrySamePair())
            assertFalse(verify(listOf(first), approval).allowed)
        }
    }

    @Test fun calibrationLayoutStillRequiresKnownApprovedWindowsAndBlocksKeyboard() {
        val (first, second) = pair()
        val approval = AppPairApproval.fromPair(select(pair()).pair!!)
        val unreadableTree = second.copy(inputInspection = InputInspection.UNAVAILABLE)
        val windows = listOf(first, unreadableTree)
        val keyboard = ObservedWindow(WindowLayer.INPUT_METHOD, null, ScreenRect(0, 700, 1020, 1100))

        assertTrue(AppPairPolicy.verifyLayout(windows, owner, workArea, approval).allowed)
        val unavailable = verify(windows, approval)
        assertEquals(SafetyIssue.INPUT_INSPECTION_INCOMPLETE, unavailable.issue)
        assertTrue(unavailable.issue.canRetrySamePair())
        assertFalse(unavailable.allowed)
        assertEquals(SafetyIssue.KEYBOARD,
            AppPairPolicy.verifyLayout(windows + keyboard, owner, workArea, approval).issue)
        assertFalse(AppPairPolicy.verifyLayout(
            listOf(first, unreadableTree.copy(packageName = null)), owner, workArea, approval).allowed)
        assertEquals(SafetyIssue.PAIR_CHANGED, AppPairPolicy.verifyLayout(
            listOf(first, unreadableTree.copy(windowId = 42)), owner, workArea, approval).issue)
    }

    @Test fun rejectsUnexpectedThirdWindowOrDifferentDisplays() {
        assertEquals(SafetyIssue.EXTRA_APPLICATION_WINDOWS,
            select(pair() + window("com.example.chat", 30,
                ScreenRect(0, 0, 100, 100), false)).issue)
        assertEquals(SafetyIssue.DIFFERENT_DISPLAY,
            select(pair().map {
                if (it.windowId == 29) it.copy(displayId = 1) else it
            }).issue)
    }

    @Test fun reportsExtraWindowCountsWithoutExposingAppIdentities() {
        val sameApp = pair()[0].packageName!!
        val windows = listOf(
            pair()[0],
            pair()[1].copy(packageName = sameApp),
            window(sameApp, 30, ScreenRect(25, 80, 350, 420), false),
        )
        val approved = AppPairApproval.fromPair(select(windows.take(2)).pair!!)
        val rejected = verify(windows, approved)
        assertFalse(rejected.allowed)
        assertEquals(SafetyIssue.EXTRA_APPLICATION_WINDOWS, rejected.issue)
        assertEquals(ExtraAppWindowDetails(3, 1, 0, ExtraAppWindowBlockReason.AUXILIARY_TOUCH_REGION_UNVERIFIED),
            rejected.extraAppWindows)

        val unidentified = select(windows.take(2) + windows.last().copy(packageName = null) +
            window("com.example.other", 31, ScreenRect(550, 90, 740, 410), false))
        assertFalse(unidentified.allowed)
        assertEquals(ExtraAppWindowDetails(4, 2, 1, ExtraAppWindowBlockReason.WINDOW_IDENTITY_UNVERIFIED),
            unidentified.extraAppWindows)
        assertEquals(null, select(windows.take(2)).extraAppWindows)
        assertEquals(null, select(windows.map {
            if (it.windowId == 30) it.copy(pictureInPicture = true) else it
        }).extraAppWindows)
    }

    @Test fun twoGameWindowsCanConnectOnlyWithAnExactVerifiedInputFocus() {
        val packageName = "com.global.antgame"
        val games = pair().map {
            it.copy(packageName = packageName, focused = false, touchableRegion = listOf(it.bounds))
        }
        val (first, second) = games
        assertEquals(SafetyIssue.NO_FOCUSED_TARGET, select(games).issue)

        val focused = AppPairPolicy.windowWithVerifiedInputFocus(games, second.windowId, packageName, workArea)
        assertEquals(second, focused)
        val verified = listOf(first, requireNotNull(focused).copy(focused = true))
        val split = requireNotNull(select(verified).pair)
        assertEquals(listOf(first.windowId, second.windowId), listOf(split.left.windowId, split.right.windowId))
        val approval = AppPairApproval.fromPair(split)
        assertTrue(verify(verified, approval).allowed)
        assertFalse(verify(games, approval).allowed)

        assertEquals(null, AppPairPolicy.windowWithVerifiedInputFocus(games, 99, packageName, workArea))
        assertEquals(null, AppPairPolicy.windowWithVerifiedInputFocus(games, second.windowId, "com.example.other", workArea))
        val possibleConflicts = listOf(
            listOf(first, second.copy(windowId = first.windowId)),
            listOf(first, second.copy(packageName = null)),
            listOf(first, second.copy(touchableRegion = null)),
            listOf(first, second.copy(displayId = 2)),
            listOf(first, second.copy(pictureInPicture = true)),
            games + second.copy(windowId = 55, packageName = "com.android.vending"),
            games + ObservedWindow(WindowLayer.SYSTEM, null, left, focused = true, windowId = 52),
            games + ObservedWindow(WindowLayer.INPUT_METHOD, null, left, windowId = 56),
            games + ObservedWindow(WindowLayer.SYSTEM, null, left, windowId = second.windowId),
        )
        for (windows in possibleConflicts) {
            assertEquals(null, AppPairPolicy.windowWithVerifiedInputFocus(windows, second.windowId, packageName, workArea))
        }
        assertEquals(SafetyIssue.SENSITIVE_INPUT, select(listOf(first,
            second.copy(focused = true, inputInspection = InputInspection.SENSITIVE))).issue)
    }

    @Test fun platformInputFocusCanIdentifyAPaneAlongsideACoveredAuxiliary() {
        val (first, second) = pair().map {
            it.copy(focused = false, zOrder = 6, touchableRegion = listOf(it.bounds))
        }
        val bounds = ScreenRect(550, 450, 740, 610)
        val auxiliary = second.copy(windowId = 47, bounds = bounds, zOrder = 4, touchableRegion = listOf(bounds))
        val windows = listOf(auxiliary, first, second)
        assertEquals(ExtraAppWindowBlockReason.FOCUS_UNVERIFIED, select(windows).extraAppWindows?.reason)

        val focused = AppPairPolicy.windowWithVerifiedInputFocus(windows, 29, requireNotNull(second.packageName), workArea)
        assertEquals(second, focused)
        val verified = listOf(auxiliary, first, requireNotNull(focused).copy(focused = true))
        val split = requireNotNull(select(verified).pair)
        assertEquals(listOf(17, 29), listOf(split.left.windowId, split.right.windowId))
        assertTrue(verify(verified, AppPairApproval.fromPair(split)).allowed)
    }

    @Test fun platformInputFocusCannotUseAnAuxiliaryOrResolveAnUnsafeSplit() {
        val (first, second) = pair().map {
            it.copy(focused = false, zOrder = 6, touchableRegion = listOf(it.bounds))
        }
        val bounds = ScreenRect(550, 450, 740, 610)
        val auxiliary = second.copy(windowId = 47, bounds = bounds, zOrder = 4, touchableRegion = listOf(bounds))
        val focusedPackage = requireNotNull(second.packageName)
        assertEquals(null, AppPairPolicy.windowWithVerifiedInputFocus(listOf(first, second, auxiliary), 47, focusedPackage, workArea))

        for (unsafe in listOf(
            auxiliary.copy(zOrder = second.zOrder),
            auxiliary.copy(bounds = right, touchableRegion = listOf(right)),
            auxiliary.copy(packageName = "com.example.other"),
            auxiliary.copy(touchableRegion = null),
        )) {
            assertEquals(null, AppPairPolicy.windowWithVerifiedInputFocus(listOf(first, second, unsafe), 29, focusedPackage, workArea))
        }
    }

    @Test fun identifiesReportedPlayStoreWindowsAheadOfBothGamePanes() {
        val game = "com.global.antgame"
        val play = "com.android.vending"
        val games = pair().map { it.copy(packageName = game, touchableRegion = listOf(it.bounds)) }
        val storeWindows = games.mapIndexed { index, pane ->
            val bounds = ScreenRect(pane.bounds.left + 55, pane.bounds.top + 55,
                pane.bounds.left + 160, pane.bounds.top + 160)
            window(play, 71 + index, bounds, false).copy(zOrder = 6, touchableRegion = listOf(bounds))
        }
        val result = select(games + storeWindows)
        assertFalse(result.allowed)
        assertEquals(ExtraAppWindowBlockReason.UNRELATED_APP_WINDOW, result.extraAppWindows?.reason)
        val details = requireNotNull(result.blockedWindows).windows
        assertEquals(listOf(BlockedWindowArea.LEFT, BlockedWindowArea.RIGHT),
            details.filter { it.unrelatedAppWindow && it.atOrAboveSplitPane }.map { it.area })
        assertTrue(details.filter { it.packageName == game }.none { it.unrelatedAppWindow })
        val sameLayer = select(games + storeWindows.map { it.copy(zOrder = games.first().zOrder) })
        assertEquals(ExtraAppWindowBlockReason.UNRELATED_APP_WINDOW, sameLayer.extraAppWindows?.reason)
        val sameLayerStores = requireNotNull(sameLayer.blockedWindows).windows.filter { it.unrelatedAppWindow }
        assertEquals(listOf(BlockedWindowLayerRelation.EQUAL, BlockedWindowLayerRelation.EQUAL),
            sameLayerStores.map { it.overlaps.single().relation })
        val reported = details.filter { it.unrelatedAppWindow }.map { it.overlaps.single() }
        assertEquals(listOf(BlockedWindowArea.LEFT, BlockedWindowArea.RIGHT), reported.map { it.area })
        assertTrue(reported.all { it.relation == BlockedWindowLayerRelation.AHEAD && it.touchOverlap == true })
        assertTrue(reported.all { it.widthPx == 105 && it.heightPx == 105 && it.solid && it.parts == 1 })
        assertTrue(details.filterNot { it.unrelatedAppWindow }.all { it.overlaps.isEmpty() })
        assertTrue(AppPairPolicy.isProtectedPackage(play, owner))
        assertEquals(SafetyIssue.PROTECTED_APP, select(listOf(games[0], games[1].copy(packageName = play))).issue)

        val lowerStore = storeWindows.map { it.copy(zOrder = -1) }
        val lowerResult = select(games + lowerStore)
        assertFalse(lowerResult.allowed)
        assertTrue(requireNotNull(lowerResult.blockedWindows).windows.filter { it.unrelatedAppWindow }
            .all { !it.atOrAboveSplitPane && it.overlaps.single().relation == BlockedWindowLayerRelation.BEHIND })
        val afterClosing = select(games)
        assertTrue(afterClosing.allowed)
        assertFalse(verify(games + storeWindows, AppPairApproval.fromPair(requireNotNull(afterClosing.pair))).allowed)
    }

    @Test fun focusedStoreWindowKeepsItsOwnRejectionAndBothOverlapReports() {
        val games = pair().map { it.copy(packageName = "sample.game", focused = false, touchableRegion = listOf(it.bounds)) }
        val extras = games.mapIndexed { index, pane ->
            val rect = pane.bounds.copy(right = pane.bounds.left + 14, bottom = pane.bounds.top + 40)
            window("com.android.vending", 75 + index, rect, index == 1).copy(zOrder = 5, touchableRegion = listOf(rect))
        }
        val result = select(games + extras)
        assertFalse(result.allowed)
        assertEquals(ExtraAppWindowBlockReason.FOCUSED_WINDOW_OUTSIDE_PAIR, result.extraAppWindows?.reason)
        val rows = requireNotNull(result.blockedWindows).windows.filter { it.packageName == "com.android.vending" }
        assertEquals(2, rows.size)
        assertTrue(rows.none { it.unrelatedAppWindow })
        assertEquals(BlockedWindowArea.RIGHT, rows.single { it.focusedOutsidePair }.area)
        assertEquals(listOf(BlockedWindowArea.LEFT, BlockedWindowArea.RIGHT),
            rows.flatMap { it.overlaps }.map { it.area })
    }

    @Test fun noInputFocusIdentifiesAnActuallyFocusedWindowOutsideTheSplit() {
        val games = pair().map {
            it.copy(packageName = "com.global.antgame", focused = false, touchableRegion = listOf(it.bounds))
        }
        val overlay = ObservedWindow(WindowLayer.SYSTEM, null, ScreenRect(520, 100, 800, 200),
            focused = true, platformType = 3)
        val result = select(games + overlay)

        assertEquals(SafetyIssue.NO_FOCUSED_TARGET, result.issue)
        assertFalse(result.allowed)
        assertEquals(BlockedWindowsDetails(1, listOf(BlockedWindowDetail(3, null, BlockedWindowArea.UNDETERMINED))),
            result.blockedWindows)
        assertEquals(null, select(games + overlay.copy(focused = false)).blockedWindows)
    }

    @Test fun rejectsInvalidOverlapAndNoFocus() {
        val noFocus = pair().map { it.copy(focused = false) }
        assertEquals(SafetyIssue.NO_FOCUSED_TARGET,
            select(noFocus).issue)
        val overlap = pair().map {
            if (it.windowId == 29) it.copy(bounds = ScreenRect(300, 48, 800, 1100))
            else it
        }
        assertEquals(SafetyIssue.SPLIT_DIVIDER_MISMATCH,
            select(overlap + ObservedWindow(WindowLayer.SPLIT_DIVIDER, "android",
                ScreenRect(495, 400, 510, 600))).issue)
    }

    @Test fun describesUnclassifiedWindowsWithoutAuthorizingThePair() {
        val approved = AppPairApproval.fromPair(select(pair()).pair!!)
        val withinRight = ObservedWindow(
            WindowLayer.OTHER, "com.example.floating", ScreenRect(600, 100, 800, 300),
            zOrder = 9, platformType = -1,
        )
        val outside = ObservedWindow(
            WindowLayer.OTHER, null, ScreenRect(0, 0, 500, 40), zOrder = 8, platformType = 42,
        )
        val windows = pair() + listOf(outside, withinRight)
        val result = select(windows)
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, result.issue)
        assertFalse(result.allowed)
        assertEquals(BlockedWindowsDetails(2, listOf(
            BlockedWindowDetail(-1, "com.example.floating", BlockedWindowArea.RIGHT),
            BlockedWindowDetail(42, null, BlockedWindowArea.OUTSIDE),
        )), result.blockedWindows)
        val verification = verify(windows, approved)
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, verification.issue)
        assertEquals(null, verification.blockedWindows)
        assertEquals(result.blockedWindows, AppPairPolicy.verify(windows, owner, workArea, approved,
            describeBlockers = true).blockedWindows)
    }

    @Test fun extraAppWindowDetailsShowCandidateAreasWithoutApprovingThem() {
        val bounds = ScreenRect(400, 500, 700, 600)
        val extra = window("com.example.floating", 57, bounds, false)
            .copy(zOrder = 3, touchableRegion = listOf(bounds))
        val apps = pair().map { it.copy(touchableRegion = listOf(it.bounds)) }
        val result = select((apps + extra).map { it.copy(platformType = 1) })
        assertEquals(SafetyIssue.EXTRA_APPLICATION_WINDOWS, result.issue)
        val details = requireNotNull(result.blockedWindows)
        assertEquals(3, details.totalCount)
        assertEquals(ExtraAppWindowBlockReason.UNRELATED_APP_WINDOW, result.extraAppWindows?.reason)
        assertEquals(BlockedWindowDetail(1, "com.example.floating", BlockedWindowArea.BOTH,
            unrelatedAppWindow = true, atOrAboveSplitPane = true, overlaps = listOf(
                PaneOverlap(BlockedWindowArea.LEFT, BlockedWindowLayerRelation.AHEAD, true,
                    100, 100, atTop = false, atBottom = false, atLeft = false, atRight = true, parts = 1, solid = true),
                PaneOverlap(BlockedWindowArea.RIGHT, BlockedWindowLayerRelation.AHEAD, true,
                    180, 100, atTop = false, atBottom = false, atLeft = true, atRight = false, parts = 1, solid = true),
            )), details.windows.first())
        assertEquals(listOf(BlockedWindowArea.BOTH, BlockedWindowArea.LEFT, BlockedWindowArea.RIGHT),
            details.windows.map { it.area })
        assertEquals(BlockedWindowArea.UNDETERMINED,
            select(apps + extra.copy(touchableRegion = null)).blockedWindows?.windows?.first()?.area)
        assertFalse(result.allowed)
        assertEquals(null, select(pair()).blockedWindows)
    }

    @Test fun rejectsInvalidOrAmbiguousReportedDivider() {
        val smaller = window("com.example.notes", 17, ScreenRect(0, 48, 320, 1100), true)
        val larger = window("com.example.browser", 29, ScreenRect(340, 48, 1020, 1100), false)
        val divider = ObservedWindow(WindowLayer.SPLIT_DIVIDER, "android",
            ScreenRect(320, 400, 340, 600))
        val windows = listOf(smaller, larger)
        assertTrue(select(windows).allowed)
        assertTrue(select(windows + divider.copy(displayId = 1)).allowed)
        assertEquals(SafetyIssue.SPLIT_DIVIDER_MISMATCH, select(windows + divider + divider).issue)
        assertEquals(SafetyIssue.SPLIT_DIVIDER_MISMATCH, select(
            windows + divider.copy(bounds = ScreenRect(700, 400, 720, 600))).issue)
        assertTrue(select(windows + divider).allowed)

        val upper = smaller.copy(bounds = ScreenRect(0, 48, 1020, 380))
        val lower = larger.copy(bounds = ScreenRect(0, 400, 1020, 1100))
        assertEquals(SplitOrientation.VERTICAL, select(
            listOf(lower, upper, divider.copy(bounds = ScreenRect(400, 380, 620, 400)))
        ).pair?.orientation)
    }

    @Test fun rejectsAnUnverifiedControlOrOneCoveringAppPixels() {
        val outsideApp = ScreenRect(100, 0, 200, 48)
        val control = ObservedWindow(
            WindowLayer.WINDOW_CONTROL, null, outsideApp, touchableRegion = listOf(outsideApp),
        )
        assertTrue(select(pair() + control).allowed)
        val inconsistent = control.copy(touchableRegion = listOf(ScreenRect(100, 0, 200, 80)))
        for (unverified in listOf(control.copy(touchableRegion = null), inconsistent)) {
            assertEquals(SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE, select(pair() + unverified).issue)
        }
        val overApp = ScreenRect(100, 0, 200, 80)
        assertEquals(SafetyIssue.BLOCKING_WINDOW_CONTROL, select(
            pair() + control.copy(bounds = overApp, touchableRegion = listOf(overApp))).issue)
        for (region in listOf(null, emptyList(), listOf(ScreenRect(100, 0, 200, 48)))) {
            assertEquals(SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE, select(
                pair() + control.copy(bounds = overApp, touchableRegion = region)).issue)
        }
        assertEquals(SafetyIssue.WINDOW_CONTROL_AREA_UNAVAILABLE, select(
            pair() + control.copy(bounds = ScreenRect(0, 0, 0, 0))).issue)
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, select(pair() + control.copy(
            layer = WindowLayer.OTHER, bounds = overApp, touchableRegion = listOf(overApp))).issue)
    }

    @Test fun acceptsVerticalSplitWhenOnlyTheControlBoundingBoxOverlaps() {
        val upper = window("com.example.browser", 17, ScreenRect(0, 48, 1020, 550), true)
        val lower = window("com.google.android.youtube", 29, ScreenRect(0, 570, 1020, 1100), false)
        val divider = ObservedWindow(WindowLayer.SPLIT_DIVIDER, null, ScreenRect(450, 550, 570, 570))
        val control = ObservedWindow(
            WindowLayer.WINDOW_CONTROL, null, ScreenRect(460, 12, 560, 565),
            touchableRegion = listOf(ScreenRect(460, 12, 560, 42), ScreenRect(480, 554, 540, 565)),
        )

        val result = select(listOf(upper, lower, divider, control))

        assertTrue(result.allowed)
        assertEquals(SplitOrientation.VERTICAL, result.pair?.orientation)
    }

    @Test fun pausesForAControlOverAnApprovedPairAndRequiresNewApprovalIfItChanges() {
        val (first, second) = pair()
        val approval = AppPairApproval.fromPair(select(pair()).pair!!)
        val controlBounds = ScreenRect(120, 40, 200, 80)
        val control = ObservedWindow(
            WindowLayer.WINDOW_CONTROL, null, controlBounds,
            touchableRegion = listOf(controlBounds),
        )

        val suspended = verify(listOf(first, second, control), approval)
        assertEquals(SafetyIssue.BLOCKING_WINDOW_CONTROL, suspended.issue)
        assertFalse(suspended.allowed)
        assertTrue(suspended.issue.canRetrySamePair())
        assertTrue(verify(listOf(first, second), approval).allowed)
        val unknown = ObservedWindow(WindowLayer.OTHER, null, controlBounds)
        val covering = ObservedWindow(WindowLayer.SYSTEM, null, left)
        assertEquals(SafetyIssue.UNKNOWN_WINDOW, verify(listOf(first, second, control, unknown), approval).issue)
        assertEquals(SafetyIssue.COVERED_BY_SYSTEM, verify(listOf(first, second, control, covering), approval).issue)
        assertEquals(
            SafetyIssue.PAIR_CHANGED,
            verify(listOf(first, second.copy(windowId = 30), control), approval).issue,
        )
    }

    @Test fun treatsOwnOverlayAsAllowedButUnknownSystemDialogAsUnsafe() {
        assertTrue(select(pair() + ObservedWindow(
            WindowLayer.ACCESSIBILITY, owner, ScreenRect(20, 80, 80, 140)
        )).allowed)
        assertEquals(SafetyIssue.COVERED_BY_SYSTEM,
            select(pair() + ObservedWindow(
                WindowLayer.SYSTEM, "android", ScreenRect(50, 200, 990, 780)
            )).issue)
    }

    @Test fun rejectsSmallAlignedPopupsAndLargeGapsWithoutDivider() {
        val small = listOf(
            window("com.example.notes", 17, ScreenRect(20, 100, 260, 450), true),
            window("com.example.browser", 29, ScreenRect(270, 100, 510, 450), false),
        )
        assertEquals(SafetyIssue.NOT_SPLIT_LAYOUT, select(small).issue)
        val farApart = pair().toMutableList()
        farApart[0] = farApart[0].copy(bounds = left.copy(right = 350))
        assertEquals(SafetyIssue.NOT_SPLIT_LAYOUT, select(farApart).issue)
    }

    @Test fun blocksPictureInPictureAndDistinguishesUnavailableAndExpiredTrees() {
        val (first, second) = pair()
        assertEquals(SafetyIssue.PICTURE_IN_PICTURE,
            select(listOf(first, second.copy(pictureInPicture = true))).issue)
        assertEquals(SafetyIssue.INPUT_INSPECTION_INCOMPLETE,
            select(listOf(first, second.copy(packageName = null))).issue)
        assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT,
            select(listOf(first, second.copy(inputInspection = InputInspection.TIME_BUDGET_EXCEEDED))).issue)
    }

    @Test fun detectsUnevenSplitFillingTheWorkAreaWithSystemInsets() {
        val workArea = SplitWorkArea(
            ScreenRect(0, 0, 1600, 1020), ScreenRect(0, 0, 1600, 950), 32,
        )
        val windows = listOf(
            window("com.example.notes", 17, ScreenRect(0, 0, 1050, 1020), true),
            window("com.example.browser", 29, ScreenRect(1070, 0, 1600, 950), false),
        )
        assertTrue(AppPairPolicy.select(windows, owner, workArea).allowed)
    }
    @Test fun displayedApprovalStillRequiresFreshSafetyAfterMenuRemoval() {
        val apps = pair()
        val ownMenu = ObservedWindow(WindowLayer.ACCESSIBILITY, owner, ScreenRect(20, 80, 300, 400))
        val approval = AppPairApproval.fromPair(select(apps + ownMenu).pair!!)
        assertTrue(verify(apps, approval).allowed)
        assertEquals(SafetyIssue.ACCESSIBILITY_OVERLAY,
            verify(apps + ownMenu.copy(packageName = null), approval).issue)
        assertEquals(SafetyIssue.ACCESSIBILITY_OVERLAY,
            verify(apps + ownMenu.copy(packageName = "com.example.other"), approval).issue)
    }

    @Test fun displayedApprovalCannotBeAppliedAfterControllerReplacesOneWindow() {
        val apps = pair()
        val approval = AppPairApproval.fromPair(select(apps).pair!!)
        assertEquals(SafetyIssue.CONTROLLER_AS_TARGET,
            verify(listOf(apps.first(), apps.last().copy(packageName = owner)), approval).issue)
        assertEquals(SafetyIssue.PAIR_CHANGED,
            verify(listOf(apps.first(), apps.last().copy(windowId = 42)), approval).issue)
    }

    @Test fun deadlineSkippedIdentityIsTimeoutAndNeverApproves() {
        val (first, second) = pair()
        val windows = listOf(first, second.copy(packageName = null,
            inputInspection = InputInspection.TIME_BUDGET_EXCEEDED))
        val result = select(windows)
        assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT, result.issue)
        assertFalse(result.allowed)
        assertEquals(null, result.pair)
        val approval = AppPairApproval.fromPair(select(pair()).pair!!)
        assertFalse(verify(windows, approval).allowed)
    }

    @Test fun actuallyMissingIdentityRemainsIncompleteEvenWithAnotherTimeout() {
        val (first, second) = pair()
        val result = select(listOf(
            first.copy(packageName = null, inputInspection = InputInspection.UNAVAILABLE),
            second.copy(packageName = null, inputInspection = InputInspection.TIME_BUDGET_EXCEEDED)
        ))
        assertEquals(SafetyIssue.INPUT_INSPECTION_INCOMPLETE, result.issue)
        assertFalse(result.allowed)
    }

    @Test fun timeoutNeverOverridesKnownProtectedOrSensitiveApplication() {
        val (first, second) = pair()
        val timedOut = second.copy(packageName = null,
            inputInspection = InputInspection.TIME_BUDGET_EXCEEDED)
        val protected = select(listOf(first.copy(packageName = "com.android.settings"), timedOut))
        assertEquals(SafetyIssue.PROTECTED_APP, protected.issue)
        assertFalse(protected.allowed)
        val sensitive = select(listOf(first.copy(inputInspection = InputInspection.SENSITIVE), timedOut))
        assertEquals(SafetyIssue.SENSITIVE_INPUT, sensitive.issue)
        assertFalse(sensitive.allowed)
    }
}
