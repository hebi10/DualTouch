package com.hebi.dualtouch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DispatchBudgetTest {
    @Test fun directDeadlineCountsTimeSpentWaitingForTheEventCallback() {
        val session = DispatchGeneration()
        val tap = DispatchBudget(startedAt = 1_000L, durationMs = 500L)
        assertNull(tap.snapshot(session, now = 999L))
        val almostLate = requireNotNull(tap.snapshot(session, now = 1_499L))
        assertEquals(1_500L, almostLate.deadline)
        assertTrue(session.valid(almostLate, now = 1_499L))
        assertFalse(session.valid(almostLate, now = 1_500L))
        assertNull(tap.snapshot(session, now = 1_500L))
        assertNull(tap.snapshot(session, now = 2_408L))
    }

    @Test fun windowRevisionCanBeRefreshedWithoutExtendingTheOriginalDeadline() {
        val session = DispatchGeneration()
        val tap = DispatchBudget(startedAt = 1_000L, durationMs = 500L)
        val first = requireNotNull(tap.snapshot(session, now = 1_005L))
        session.windowsChanged(1_300L)
        assertFalse(session.valid(first, now = 1_310L))
        val replacement = requireNotNull(tap.snapshot(session, now = 1_310L))
        assertEquals(first.deadline, replacement.deadline)
        assertTrue(session.valid(replacement, now = 1_499L))
        assertFalse(session.valid(replacement, now = 1_500L))
        session.invalidate()
        assertFalse(session.valid(replacement, now = 1_499L))
    }

    @Test fun replicaWaitAndReinspectionShareOneClockFromDirectCompletion() {
        val session = DispatchGeneration()
        val replica = DispatchBudget(startedAt = 2_000L, durationMs = 500L)
        fun nextCheck() = replica.nextWindowCheckAt(session, quietMs = 64L, maxWaitMs = 160L)
        assertEquals(2_064L, nextCheck())
        val initial = requireNotNull(replica.snapshot(session, nextCheck()))
        session.windowsChanged(2_120L)
        assertEquals(2_160L, nextCheck())
        session.windowsChanged(2_400L)
        assertEquals(2_160L, nextCheck())
        val rechecked = requireNotNull(replica.snapshot(session, now = 2_420L))
        assertEquals(initial.deadline, rechecked.deadline)
        assertFalse(session.valid(rechecked, now = 2_500L))
        assertNull(replica.snapshot(session, now = 2_501L))
    }

    @Test fun expiredDeliveryRequiresManualRestartAndWarnsAboutAPartialTap() {
        val issue = SafetyIssue.TAP_DELIVERY_TIMEOUT
        val state = ThumbUiState.resolve(connected = true, running = false, processing = false,
            paused = true, calibrating = false, issue = issue, deadline = 0, now = 1_500L)
        assertTrue(state.canRetry)
        assertTrue(state.description.contains("전송 시간"))
        assertTrue(WindowSafetyPolicy.message(issue).contains("시간"))
        assertTrue(TapProgress.CHECKING_DIRECT.interruptionNotice.contains("직접 탭을 보내지"))
        assertTrue(TapProgress.DIRECT_COMPLETED.interruptionNotice.contains("자동 탭은 보내지"))
    }
}
