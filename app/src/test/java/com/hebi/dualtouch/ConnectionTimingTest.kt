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
