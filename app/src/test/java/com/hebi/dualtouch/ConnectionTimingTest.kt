package com.hebi.dualtouch

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.hebi.dualtouch.core.*
import org.junit.Assert.*
import org.junit.Test

class ConnectionTimingTest {
    private val pair = WindowPair(
        WindowSnapshot("example.top", ScreenRect(0, 0, 900, 500), windowId = 11),
        WindowSnapshot("example.bottom", ScreenRect(0, 520, 900, 1050), windowId = 19),
        SplitOrientation.VERTICAL,
    )
    private val approval = AppPairApproval.fromPair(pair)
    private val read = SafetyAssessment(pair, SafetyIssue.NONE, diagnostics =
        ConnectionDiagnostics(ConnectionStage.APPROVAL, 33, 2, 1, false, false, false))

    @Test fun approvalExpiresWhileQueuedOrAfterWindowOrSessionChange() {
        val generation = DispatchGeneration()
        val snapshot = generation.snapshot(1500)
        fun finish(now: Long = 1020L, result: SafetyAssessment = read) =
            result.forApproval(approval, generation, snapshot, 1000, now)
        assertTrue(finish(1499).allowed)
        assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT, finish(1500).issue)
        assertEquals(500L, finish(1500).diagnostics?.elapsedMs)
        assertEquals(true, finish(1500).diagnostics?.timedOut)
        assertEquals(SafetyIssue.PAIR_CHANGED,
            finish(result = read.copy(pair = pair.copy(left = pair.left.copy(windowId = 77)))).issue)
        generation.windowsChanged(1010, extendsReplicaQuiet = false)
        assertFalse(finish().allowed)
        val fresh = generation.snapshot(1500)
        generation.invalidate()
        assertFalse(read.forApproval(approval, generation, fresh, 1000, 1200).allowed)
        val blocked = finish(1510, read.copy(issue = SafetyIssue.SENSITIVE_INPUT, pair = null))
        assertEquals(SafetyIssue.SENSITIVE_INPUT, blocked.issue)
        assertEquals(510L, blocked.diagnostics?.elapsedMs)
        assertEquals(true, blocked.diagnostics?.timedOut)
    }

    @Test fun aScreenChangeIsDifferentFromAnUnreadableInputTree() {
        val generation = DispatchGeneration()
        val snapshot = generation.snapshot(1500)
        generation.windowsChanged(1020, extendsReplicaQuiet = false)
        val stale = read.forApproval(approval, generation, snapshot, 1000, 1030)
        assertFalse(stale.allowed)
        assertEquals(SafetyIssue.APPROVAL_SCREEN_CHANGED, stale.issue)
        assertTrue(WindowSafetyPolicy.message(stale.issue).contains("다시 검색"))
        val unreadable = failedConnectionRead(ConnectionStage.APPROVAL, 10, false)
        assertEquals(SafetyIssue.INPUT_INSPECTION_INCOMPLETE,
            unreadable.forApproval(approval, generation, snapshot, 1000, 1030).issue)
    }

    @Test fun onlyANewFullReadCanApproveAfterAnIdentifiedPresentationEvent() {
        val generation = DispatchGeneration()
        val attempt = ApprovalRead(approval, generation, 1000, 1500)
        val initial = generation.snapshot(1500)
        generation.windowsChanged(1010)
        attempt.notePresentation(11, "example.top")
        assertNull(attempt.finish(read, 1045))
        assertFalse(generation.valid(initial, 1046))
        val checked = requireNotNull(attempt.finish(read, 1090))
        assertTrue(checked.allowed)
        assertEquals(90L, checked.diagnostics?.elapsedMs)
        assertEquals(1, checked.diagnostics?.freshReads)
    }

    @Test fun refreshCannotOutliveTheSelectionOrHideAnyOtherEventOrDenial() {
        fun checkChange(expected: SafetyIssue, windowId: Int = 19, owner: String? = "example.bottom",
                        structural: Boolean = false, canceled: Boolean = false,
                        result: SafetyAssessment = read, now: Long = 1200) {
            val generation = DispatchGeneration()
            val attempt = ApprovalRead(approval, generation, 1000, 1500)
            if (structural) generation.windowsChanged(1010)
            generation.windowsChanged(1015)
            attempt.notePresentation(windowId, owner)
            if (canceled) generation.invalidate()
            assertEquals(expected, requireNotNull(attempt.finish(result, now)).issue)
        }
        val changed = SafetyIssue.APPROVAL_SCREEN_CHANGED
        checkChange(changed, windowId = 11)
        checkChange(changed, windowId = 25)
        checkChange(changed, owner = null)
        checkChange(changed, structural = true)
        checkChange(SafetyIssue.INPUT_INSPECTION_INCOMPLETE, canceled = true)
        checkChange(SafetyIssue.INPUT_INSPECTION_TIMEOUT, now = 1500)
        checkChange(SafetyIssue.PAIR_CHANGED, result = read.copy(pair = pair.copy(
            left = pair.left.copy(bounds = pair.left.bounds.copy(bottom = 470)))))
        for (denial in listOf(SafetyIssue.INPUT_INSPECTION_INCOMPLETE, SafetyIssue.SENSITIVE_INPUT,
                SafetyIssue.KEYBOARD, SafetyIssue.ACCESSIBILITY_OVERLAY)) {
            checkChange(denial, result = read.copy(pair = null, issue = denial))
        }
    }

    @Test fun freshReadsAreBoundedAndUseTheOriginalDeadlineEvenForTheLastResult() {
        for (expiry in listOf(false, true)) {
            val generation = DispatchGeneration()
            val attempt = ApprovalRead(approval, generation, 1000, 1500)
            for (iteration in 1L..2L) {
                generation.windowsChanged(1000 + 50 * iteration)
                attempt.notePresentation(19, "example.bottom")
                assertNull(attempt.finish(read, 1000 + 80 * iteration))
            }
            if (!expiry) {
                generation.windowsChanged(1170)
                attempt.notePresentation(11, "example.top")
            }
            val denied = requireNotNull(attempt.finish(read, if (expiry) 1500 else 1200))
            assertEquals(if (expiry) SafetyIssue.INPUT_INSPECTION_TIMEOUT else
                SafetyIssue.APPROVAL_SCREEN_CHANGED, denied.issue)
            assertEquals(2, denied.diagnostics?.freshReads)
        }
    }

    @Test fun approvalClockSeparatesQueueReadAndDeliveryAcrossFreshReadsAndTimeouts() {
        val generation = DispatchGeneration()
        val attempt = ApprovalRead(approval, generation, 1000, 1500)
        attempt.readStarted(1008)
        generation.windowsChanged(1015)
        attempt.notePresentation(11, "example.top")
        attempt.readFinished(1038)
        assertNull(attempt.finish(read, 1045))
        attempt.readStarted(1050)
        attempt.readFinished(1070)
        val result = requireNotNull(attempt.finish(read, 1080))
        assertEquals(ApprovalTiming(13, 50, 17), result.diagnostics?.approvalTiming)
        assertEquals(80L, result.diagnostics?.elapsedMs)

        val timeout = failedConnectionRead(ConnectionStage.APPROVAL, 500, true)
        fun timeoutAfter(steps: ApprovalRead.() -> Unit) =
            ApprovalRead(approval, generation, 1000, 1500).apply(steps)
                .finish(timeout, 1500)?.diagnostics?.approvalTiming
        assertEquals(ApprovalTiming(500, 0, 0), timeoutAfter { })
        assertEquals(ApprovalTiming(20, 480, 0), timeoutAfter { readStarted(1020) })
        assertEquals(ApprovalTiming(20, 470, 10), timeoutAfter { readStarted(1020); readFinished(1490) })
    }

    @Test fun aPasswordFoundOnTheNewReadAlwaysBlocks() {
        val generation = DispatchGeneration()
        val attempt = ApprovalRead(approval, generation, 1000, 1500)
        generation.windowsChanged(1010)
        attempt.notePresentation(11, "example.top")
        assertNull(attempt.finish(read, 1045))
        val sensitive = read.copy(pair = null, issue = SafetyIssue.SENSITIVE_INPUT)
        assertEquals(SafetyIssue.SENSITIVE_INPUT, attempt.finish(sensitive, 1080)?.issue)
    }

    @Test fun approvalCannotBeReplacedWithDiscoveryOrStart() {
        val generation = DispatchGeneration()
        for (stage in listOf(ConnectionStage.SEARCH, ConnectionStage.REFRESH, ConnectionStage.START, null)) {
            val result = read.copy(diagnostics = stage?.let { read.diagnostics!!.copy(stage = it) })
            assertFalse(result.forApproval(approval, generation, generation.snapshot(501), 1, 45).allowed)
        }
    }

    @Test fun onlyAConfirmedPaneFocusEventMayWaitForTheCompulsoryNextRead() {
        val focused = AccessibilityEvent.WINDOWS_CHANGE_FOCUSED
        val active = AccessibilityEvent.WINDOWS_CHANGE_ACTIVE
        fun eligible(changes: Int = focused, id: Int = 11, pkg: String? = "example.top",
                     password: Boolean = false, kind: Int = AccessibilityEvent.TYPE_WINDOWS_CHANGED) =
            isPaneFocusUpdate(pair, kind, changes, id, pkg, password)
        assertTrue(eligible(focused or active))
        assertTrue(eligible(active, 19, "example.bottom"))
        assertTrue(eligible(0, kind = AccessibilityEvent.TYPE_VIEW_FOCUSED))
        assertFalse(eligible(0))
        assertFalse(eligible(focused or AccessibilityEvent.WINDOWS_CHANGE_BOUNDS))
        assertFalse(eligible(AccessibilityEvent.WINDOWS_CHANGE_REMOVED))
        assertFalse(eligible(id = 99))
        assertFalse(eligible(pkg = null))
        assertFalse(eligible(pkg = "example.bottom"))
        assertFalse(eligible(password = true))
        assertFalse(eligible(kind = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED))
    }

    @Test fun focusAndLayerBurstOnKnownWindowIdsWaitsForTheSameMandatoryReplicaRead() {
        val active = AccessibilityEvent.WINDOWS_CHANGE_ACTIVE
        val focus = AccessibilityEvent.WINDOWS_CHANGE_FOCUSED
        val layer = AccessibilityEvent.WINDOWS_CHANGE_LAYER
        val generation = DispatchGeneration()
        val budget = DispatchBudget(1000, 500)
        val checked = requireNotNull(budget.snapshot(generation, 1100))
        for (change in listOf(active, focus, layer or focus)) {
            generation.windowsChanged(1200)
            assertTrue(mayAwaitReplicaInspection(pair, AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                change, 11, null, password = false, progress = TapProgress.DIRECT_COMPLETED))
        }
        // A focus event cannot release a tap, extend its clock or revive a canceled session.
        assertFalse(generation.valid(checked, 1205))
        val fresh = requireNotNull(budget.snapshot(generation, 1280))
        assertEquals(checked.deadline, fresh.deadline)
        assertFalse(generation.valid(fresh, 1500))
        generation.invalidate()
        assertFalse(generation.valid(fresh, 1300))
    }

    @Test fun onlyAnAlreadyQueuedSecondReadCanAbsorbPaneFocusWithoutDelayingIt() {
        val focus = AccessibilityEvent.WINDOWS_CHANGE_FOCUSED
        val layer = AccessibilityEvent.WINDOWS_CHANGE_LAYER
        fun waits(queued: Boolean = true, id: Int = 11, pkg: String? = "example.top", flags: Int = focus,
                  password: Boolean = false, kind: Int = AccessibilityEvent.TYPE_WINDOWS_CHANGED) =
            mayAwaitFollowingTapInspection(queued, pair, kind, flags, id, pkg, password)
        assertTrue(waits())
        assertTrue(waits(id = 19, pkg = "example.bottom", flags = layer or focus))
        assertFalse(waits(queued = false))
        assertFalse(waits(id = 50))
        assertFalse(waits(pkg = "example.bottom"))
        assertFalse(waits(password = true))
        assertFalse(waits(kind = AccessibilityEvent.TYPE_VIEW_FOCUSED))
        assertFalse(waits(kind = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED))
        for (structural in listOf(AccessibilityEvent.WINDOWS_CHANGE_ADDED, AccessibilityEvent.WINDOWS_CHANGE_REMOVED,
                AccessibilityEvent.WINDOWS_CHANGE_BOUNDS, AccessibilityEvent.WINDOWS_CHANGE_PIP)) {
            assertFalse(waits(flags = focus or structural))
        }
    }

    @Test fun replicaCoalescingCannotHideStructuralChangesOrForeignWindows() {
        val active = AccessibilityEvent.WINDOWS_CHANGE_ACTIVE
        fun pending(id: Int = 19, owner: String? = null, change: Int = active,
                    kind: Int = AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                    password: Boolean = false, progress: TapProgress? = TapProgress.DIRECT_COMPLETED) =
            mayAwaitReplicaInspection(pair, kind, change, id, owner, password, progress)
        assertTrue(pending(owner = "example.bottom", change = AccessibilityEvent.WINDOWS_CHANGE_LAYER))
        assertFalse(pending(id = -1))
        assertFalse(pending(id = 91))
        assertFalse(pending(owner = "example.top"))
        assertFalse(pending(owner = ""))
        assertFalse(pending(change = 0))
        assertFalse(pending(kind = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED))
        assertFalse(pending(password = true))
        assertFalse(pending(progress = null))
        assertFalse(pending(progress = TapProgress.DIRECT_SUBMITTED))
        assertFalse(pending(progress = TapProgress.REPLICA_SUBMITTED))
        for (flag in listOf(AccessibilityEvent.WINDOWS_CHANGE_ADDED, AccessibilityEvent.WINDOWS_CHANGE_REMOVED,
                AccessibilityEvent.WINDOWS_CHANGE_BOUNDS, AccessibilityEvent.WINDOWS_CHANGE_PIP,
                AccessibilityEvent.WINDOWS_CHANGE_TITLE, 1 shl 30)) {
            assertFalse(pending(change = active or flag))
        }
    }

    @Test fun inputBatchesIncludeEarlySiblingsButDoNotRefetchTheHeadOfWideLists() {
        fun requests(index: Int, count: Int, flag: Int) = childPrefetch(index, count) and flag != 0
        val siblings = AccessibilityNodeInfo.FLAG_PREFETCH_SIBLINGS
        assertTrue(requests(0, 48, siblings))
        assertTrue(requests(12, 60, siblings))
        assertFalse(requests(0, 1, siblings))
        assertFalse(requests(47, 48, siblings))
        assertFalse(requests(70, 200, siblings))
        assertTrue(requests(70, 200, AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID))
        assertTrue(requests(0, 48, AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE))
    }
}
