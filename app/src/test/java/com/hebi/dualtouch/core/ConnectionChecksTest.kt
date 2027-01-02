package com.hebi.dualtouch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionChecksTest {
    private val owner = "com.hebi.dualtouch"
    private val area = SplitWorkArea(ScreenRect(0, 0, 1020, 1200), ScreenRect(0, 48, 1020, 1152), 24)
    private val first = ObservedWindow(WindowLayer.APPLICATION, "example.left",
        ScreenRect(0, 48, 500, 1152), windowId = 17, focused = true)
    private val second = ObservedWindow(WindowLayer.APPLICATION, "example.right",
        ScreenRect(520, 48, 1020, 1152), windowId = 20)
    private val panes = listOf(first, second)
    private val approval = AppPairApproval.fromPair(requireNotNull(AppPairPolicy.select(panes, owner, area).pair))
    private val overlay = ObservedWindow(WindowLayer.ACCESSIBILITY, null,
        ScreenRect(0, 100, 200, 260), windowId = 33, zOrder = 5)

    private fun check(stage: ConnectionStage, windows: List<ObservedWindow>, elapsed: Long = 9L,
                      expected: AppPairApproval? = if (stage.requiresInputCheck) approval else null) =
        assessConnection(stage, windows, owner, area, expected, elapsed, expired = elapsed >= 500)

    @Test fun bannerCannotPromiseToKeepAPairBeforeTheFirstApproval() {
        val box = area.display.copy(bottom = 310)
        val windows = panes.map { it.copy(touchableRegion = listOf(it.bounds)) } +
            ObservedWindow(WindowLayer.SYSTEM, null, box, windowId = 51, zOrder = 10, touchableRegion = listOf(box))
        val earlyDenial = requireNotNull(planWindowInspection(windows, owner, area, approval, true, false).denied)
        for (stage in listOf(ConnectionStage.APPROVAL, ConnectionStage.START)) {
            val expected = if (stage == ConnectionStage.APPROVAL) SafetyIssue.COVERED_BY_SYSTEM
                else SafetyIssue.TEMPORARY_INTERRUPTION
            for (assessment in listOf(check(stage, windows), earlyDenial.withDiagnostics(stage, windows, owner, 9, false))) {
                assertFalse(assessment.allowed)
                assertEquals(expected, assessment.issue)
            }
        }
        val rejected = mutableListOf<SafetyIssue>()
        assertFalse(earlyDenial.advancePendingStart { rejected += it.issue })
        assertEquals(listOf(SafetyIssue.TEMPORARY_INTERRUPTION), rejected)
    }

    @Test fun onlyMenuRemovalCanKeepTheDelayedStartAlive() {
        val declined = mutableListOf<SafetyIssue>()
        fun advance(layout: SafetyAssessment?) = layout.advancePendingStart { declined += it.issue }
        assertFalse(advance(null))
        assertTrue(advance(AppPairPolicy.verifyLayout(panes, owner, area, approval)))
        assertTrue(declined.isEmpty())
        val issues = listOf(SafetyIssue.PAIR_CHANGED, SafetyIssue.KEYBOARD, SafetyIssue.UNKNOWN_WINDOW,
            SafetyIssue.SENSITIVE_INPUT, SafetyIssue.INPUT_INSPECTION_INCOMPLETE, SafetyIssue.INPUT_INSPECTION_TIMEOUT)
        for (issue in issues) assertFalse(advance(SafetyAssessment(null, issue)))
        assertEquals(issues, declined)
    }

    @Test fun searchNeverAuthorizesInputOrSubstitutesForApproval() {
        val unread = panes.map { it.copy(inputInspection = InputInspection.UNAVAILABLE) }
        for (stage in listOf(ConnectionStage.SEARCH, ConnectionStage.REFRESH)) {
            assertFalse(stage.requiresInputCheck)
            val found = check(stage, unread)
            assertTrue(approval.matches(requireNotNull(found.pair)))
            assertFalse(check(stage, unread, elapsed = 500).allowed)
            assertFalse(check(stage, unread + overlay).allowed)
            assertFalse(check(stage, listOf(first.copy(packageName = "com.android.vending"), second)).allowed)
        }
        for (stage in listOf(ConnectionStage.APPROVAL, ConnectionStage.START)) {
            assertTrue(stage.requiresInputCheck)
            assertEquals(SafetyIssue.UNAPPROVED_PAIR, check(stage, panes, expected = null).issue)
            assertEquals(SafetyIssue.INPUT_INSPECTION_INCOMPLETE, check(stage, unread).issue)
            assertEquals(SafetyIssue.PAIR_CHANGED, check(stage, listOf(first, second.copy(windowId = 21))).issue)
            assertEquals(SafetyIssue.SENSITIVE_INPUT,
                check(stage, listOf(first.copy(inputInspection = InputInspection.SENSITIVE), second)).issue)
            assertTrue(check(stage, panes).allowed)
        }
    }

    @Test fun timeoutAndKnownUnsafeReasonCanBeReportedTogether() {
        val result = check(ConnectionStage.APPROVAL, panes + overlay, elapsed = 540)
        assertEquals(SafetyIssue.ACCESSIBILITY_OVERLAY, result.issue)
        assertEquals(ConnectionDiagnostics(ConnectionStage.APPROVAL, 540, 2, 1, true, true, false),
            result.diagnostics)
        assertFalse(result.allowed)
        assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT, check(ConnectionStage.START, panes, 500).issue)
    }

    @Test fun unknownAndConfirmedOverlaysAreDifferentEvenIfBothAppear() {
        val other = overlay.copy(windowId = 34, packageName = "example.external")
        val unknown = check(ConnectionStage.SEARCH, panes + overlay)
        assertTrue(unknown.mayRefreshUnresolvedSearch())
        assertFalse(check(ConnectionStage.SEARCH, panes + other).mayRefreshUnresolvedSearch())
        val mixed = check(ConnectionStage.SEARCH, panes + overlay + other)
        assertTrue(requireNotNull(mixed.diagnostics).confirmedForeignOverlay)
        assertFalse(mixed.mayRefreshUnresolvedSearch())
        assertFalse(check(ConnectionStage.APPROVAL, panes + overlay).mayRefreshUnresolvedSearch())
        assertFalse(check(ConnectionStage.START, panes + overlay).mayRefreshUnresolvedSearch())
        assertFalse(check(ConnectionStage.SEARCH, panes + overlay.copy(packageName = owner)).mayRefreshUnresolvedSearch())
    }

    @Test fun missingReadIsNotReportedAsZeroWindowsAndNeverApproves() {
        val result = failedConnectionRead(ConnectionStage.APPROVAL, 501, true)
        assertFalse(result.allowed)
        assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT, result.issue)
        assertEquals(-1, requireNotNull(result.diagnostics).appWindows)
        assertEquals(0, requireNotNull(check(ConnectionStage.SEARCH, emptyList()).diagnostics).appWindows)
        assertEquals(SafetyIssue.INPUT_INSPECTION_INCOMPLETE, failedConnectionRead(ConnectionStage.SEARCH, 12, false).issue)
    }

    @Test fun rejectionDuringPausedStartRetainsTheOverlayAndTheReadTime() {
        val blocked = panes + overlay.copy(packageName = "other")
        val rejection = AppPairPolicy.verifyLayout(blocked, owner, area, approval, describeBlockers = true)
            .withDiagnostics(ConnectionStage.START, blocked, owner, 37, false)
        assertEquals(SafetyIssue.ACCESSIBILITY_OVERLAY, rejection.issue)
        assertEquals("other", requireNotNull(rejection.blockedWindows).windows.single().packageName)
        assertEquals(ConnectionDiagnostics(ConnectionStage.START, 37, 2, 1, false, false, true),
            rejection.diagnostics)
        assertFalse(rejection.mayRefreshUnresolvedSearch())
    }

    @Test fun existingSameOwnerAuxiliaryCanStayDuringMenuRemovalButNoExposedOrUnrelatedWindow() {
        val apps = panes.map { it.copy(zOrder = 4, touchableRegion = listOf(it.bounds)) }
        val small = ScreenRect(550, 100, 590, 120)
        val extra = second.copy(windowId = 39, bounds = small, zOrder = 1, touchableRegion = listOf(small))
        fun waitFor(third: ObservedWindow) = mayAwaitMenuRemoval(apps + third + overlay, owner, approval, area)

        assertTrue(waitFor(extra))
        assertFalse(waitFor(extra.copy(packageName = "com.android.vending")))
        assertFalse(waitFor(extra.copy(zOrder = 6)))
        assertFalse(waitFor(extra.copy(touchableRegion = null)))
        assertFalse(waitFor(extra.copy(inputInspection = InputInspection.SENSITIVE)))
    }

    @Test fun menuSettleOnlyWaitsForAnUnchangedUnobscuredPair() {
        fun canWait(windows: List<ObservedWindow>) =
            mayAwaitMenuRemoval(windows, owner, approval, area)
        assertTrue(canWait(panes + overlay))
        val gap = listOf(first.copy(focused = false), second)
        assertFalse(canWait(gap))
        assertFalse(canWait(gap + overlay))
        assertTrue(mayAwaitMenuRemoval(gap, owner, approval, area, confirmedFocusGap = true))
        assertFalse(mayAwaitMenuRemoval(gap + overlay.copy(focused = true), owner, approval, area,
            confirmedFocusGap = true))
        assertFalse(canWait(panes))
        assertFalse(canWait(panes + overlay.copy(packageName = "other")))
        assertFalse(canWait(panes + overlay + overlay.copy(windowId = 34, packageName = "other")))
        assertFalse(canWait(panes + overlay + overlay.copy(layer = WindowLayer.INPUT_METHOD)))
        assertFalse(canWait(panes + overlay + overlay.copy(layer = WindowLayer.SYSTEM, bounds = area.display)))
        assertFalse(canWait(listOf(first, second.copy(windowId = 99), overlay)))
        assertFalse(canWait(listOf(first.copy(packageName = "other"), second, overlay)))
        assertFalse(canWait(listOf(first, second.copy(bounds = second.bounds.copy(top = 49)), overlay)))
        assertFalse(canWait(listOf(first, overlay)))
        assertFalse(canWait(panes + overlay.copy(focused = true)))
        assertFalse(canWait(panes + overlay.copy(layer = WindowLayer.APPLICATION)))
    }

    private fun plan(windows: List<ObservedWindow>, expired: Boolean = false) =
        planWindowInspection(windows, owner, area, approval, describeBlockers = true, expired = expired)

    @Test fun onlyKnownUnobstructedPanesCanReachTheTreeReader() {
        val unread = panes.map { it.copy(inputInspection = InputInspection.UNAVAILABLE) }
        val ok = plan(unread)
        assertEquals(null, ok.denied)
        assertEquals(listOf(0, 1), ok.applicationIndices)
        assertFalse(check(ConnectionStage.START, unread).allowed)
        val blocked = listOf(
            plan(unread + overlay) to SafetyIssue.ACCESSIBILITY_OVERLAY,
            plan(unread + overlay.copy(layer = WindowLayer.INPUT_METHOD)) to SafetyIssue.KEYBOARD,
            plan(unread + overlay.copy(layer = WindowLayer.SYSTEM, bounds = area.display)) to SafetyIssue.COVERED_BY_SYSTEM,
            plan(unread, expired = true) to SafetyIssue.INPUT_INSPECTION_TIMEOUT,
            plan(listOf(first.copy(windowId = 28), second)) to SafetyIssue.PAIR_CHANGED,
            plan(listOf(first.copy(packageName = "com.android.vending"), second)) to SafetyIssue.PROTECTED_APP,
            plan(listOf(first.copy(inputInspection = InputInspection.SENSITIVE), second)) to SafetyIssue.SENSITIVE_INPUT,
        )
        for ((inspection, reason) in blocked) {
            assertEquals(reason, inspection.denied?.issue)
            assertTrue(inspection.applicationIndices.isEmpty())
        }
    }

    @Test fun approvedPanesAreScannedBeforeCoveredAuxiliariesWithoutDroppingTheLatter() {
        val apps = panes.map { it.copy(zOrder = 4, touchableRegion = listOf(it.bounds)) }
        val small = ScreenRect(550, 100, 590, 120)
        val extra = second.copy(windowId = 39, bounds = small, zOrder = 1, touchableRegion = listOf(small))
        val inspection = plan(listOf(extra, overlay.copy(packageName = owner)) + apps)
        assertEquals(listOf(2, 3, 0), inspection.applicationIndices)
        val sensitive = listOf(extra.copy(inputInspection = InputInspection.SENSITIVE)) + apps
        assertEquals(SafetyIssue.SENSITIVE_INPUT, check(ConnectionStage.APPROVAL, sensitive).issue)
    }

    @Test fun localOverlayRequiresAUniqueLiveIdAndStandardTypeOnTheDefaultDisplay() {
        val live = listOf(AttachedOverlay(33, 0), AttachedOverlay(47, 0))
        assertTrue(isOwnOverlay(true, 33, 0, true, live))
        assertFalse(isOwnOverlay(false, 33, 0, true, live))
        assertFalse(isOwnOverlay(true, 34, 0, true, live))
        assertFalse(isOwnOverlay(true, 33, 1, true, live))
        assertFalse(isOwnOverlay(true, 33, 0, false, live))
        assertFalse(isOwnOverlay(true, 33, 0, true, live + live))
        assertFalse(isOwnOverlay(true, 33, 0, true, emptyList()))
        assertFalse(isOwnOverlay(true, -1, 0, true, listOf(AttachedOverlay(-1, 0))))
    }

    @Test fun directionSelectionIsPendingFromMenuDismissalThroughTheNewInspection() {
        val search = PairSearch()
        val request = search.begin(approving = true)
        assertTrue(search.approving)
        assertTrue(search.pending)
        search.cancel()
        assertFalse(search.approving)
        val replacement = search.begin()
        assertFalse(search.approving)
        assertFalse(search.accept(request))
        assertTrue(search.accept(replacement))
        assertFalse(search.pending)
    }

    @Test fun latePickerResultsCannotReopenMenusOrReplaceANewerSearch() {
        val search = PairSearch()
        val dismissed = search.begin()
        search.cancel()
        assertFalse(search.accept(dismissed))
        val old = search.begin()
        val newest = search.begin()
        assertFalse(search.accept(old))
        assertTrue(search.pending)
        assertTrue(search.accept(newest))
        assertFalse(search.pending)
        assertFalse(search.accept(newest))
    }
}
