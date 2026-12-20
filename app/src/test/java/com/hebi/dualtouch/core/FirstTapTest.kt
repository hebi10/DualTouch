package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class FirstTapTest {
    @Test fun aConcurrentReadCannotReplaceTheFirstOrStealItsQueuedSubmission() {
        val generation = DispatchGeneration()
        val handoff = ReplicaHandoff()
        val first = generation.snapshot(1500)
        val duplicate = first.copy()
        assertTrue(handoff.beginRead(first))
        assertFalse(handoff.beginRead(duplicate))
        assertEquals(ReplicaResult.CURRENT, handoff.finishRead(first, generation, 1300, false))
        handoff.queue(first) { fail("unexpected second inspection") }
        assertFalse(handoff.beginRead(duplicate))
        assertTrue(handoff.claim(first))
        assertFalse(handoff.claim(first))
    }

    @Test fun focusChangeDuringAReadCanFinishOnlyBeforeTheSameDeadline() {
        val generation = DispatchGeneration()
        val handoff = ReplicaHandoff()
        val budget = DispatchBudget(1000, 500)
        val first = requireNotNull(budget.snapshot(generation, 1102))
        handoff.beginRead(first)
        generation.windowsChanged(1250)
        assertEquals(ReplicaResult.RECHECK, handoff.finishRead(first, generation, 1375, false))
        val retry = budget.settleAfterChange(1375)
        assertEquals(1375L, retry.replicaReadAt(generation))
        val second = requireNotNull(retry.snapshot(generation, 1375))
        handoff.beginRead(second)
        assertEquals(ReplicaResult.CURRENT, handoff.finishRead(second, generation, 1414, true))
        assertTrue(generation.valid(second, 1499))
        assertFalse(generation.valid(second, 1500))
    }

    @Test fun aChangeDuringTheFirstReadHasOnlyOneChanceWithinTheOriginalBudget() {
        val generation = DispatchGeneration()
        val handoff = ReplicaHandoff()
        val budget = DispatchBudget(1000, 500)
        val first = requireNotNull(budget.snapshot(generation, 1102))
        handoff.beginRead(first)
        generation.windowsChanged(1210)
        generation.windowsChanged(1360)
        assertTrue(handoff.reading(first))
        assertEquals(ReplicaResult.RECHECK, handoff.finishRead(first, generation, 1375, false))
        assertFalse(handoff.reading(first))
        val retry = requireNotNull(budget.settleAfterChange(1375).snapshot(generation, 1375))
        assertEquals(1500L, retry.deadline)
        handoff.beginRead(retry)
        assertEquals(ReplicaResult.DISCARD, handoff.finishRead(first, generation, 1380, false))
        assertTrue(handoff.reading(retry))
        generation.windowsChanged(1400)
        assertEquals(ReplicaResult.CHANGED, handoff.finishRead(retry, generation, 1401, true))
        assertEquals(ReplicaResult.DISCARD, handoff.finishRead(retry, generation, 1402, true))
    }

    @Test fun aWorkerCanNeverSendAfterTheObservedHandoffDelayOrAStop() {
        val generation = DispatchGeneration()
        val handoff = ReplicaHandoff()
        val snapshot = generation.snapshot(1500)
        handoff.beginRead(snapshot)
        generation.windowsChanged(1499)
        assertEquals(ReplicaResult.TIMEOUT, handoff.finishRead(snapshot, generation, 1500, false))
        handoff.beginRead(snapshot)
        assertEquals(ReplicaResult.TIMEOUT, handoff.finishRead(snapshot, generation, 1702, false))
        handoff.beginRead(snapshot)
        generation.invalidate()
        assertEquals(ReplicaResult.DISCARD, handoff.finishRead(snapshot, generation, 1400, false))
        val fresh = generation.snapshot(2200)
        handoff.beginRead(fresh)
        handoff.cancel()
        assertEquals(ReplicaResult.DISCARD, handoff.finishRead(fresh, generation, 1800, false))
    }

    @Test fun aDelayedCallbackCannotClaimAnotherReadEvenWithTheSameRevisionAndTime() {
        val generation = DispatchGeneration()
        val handoff = ReplicaHandoff()
        val read = generation.snapshot(1500)
        val replacement = read.copy()
        handoff.beginRead(read)
        handoff.cancel()
        handoff.beginRead(replacement)
        assertFalse(handoff.reading(read))
        assertEquals(ReplicaResult.DISCARD, handoff.finishRead(read, generation, 1310, false))
        assertEquals(ReplicaResult.CURRENT, handoff.finishRead(replacement, generation, 1420, false))
        handoff.queue(replacement) { fail("stopped callback revived") }
        handoff.cancel()
        generation.windowsChanged(1440)
        assertFalse(handoff.recheckChanged(generation, 1450))
        assertFalse(handoff.claim(replacement))
    }

    @Test fun aLongPressPausesWithoutSendingOrFallingBackToATap() {
        val tap = TapStart(TapPoint(100f, 200f), 1000, 1000)
        fun reason(x: Float, now: Long) = tap.rejection(TapPoint(x, 200f), 1000, now, 8, 500)
        assertNull(reason(100f, 1101))
        assertNull(reason(100f, 1500))
        assertEquals(TapRejection.LONG_PRESS, reason(100f, 1641))
        assertEquals(TapRejection.SCROLL, reason(109f, 1641))
        val issue = SafetyIssue.TAP_HELD
        assertTrue(issue.canRetrySamePair())
        val state = ThumbUiState.resolve(true, false, false, false, false, issue, 0, 1660)
        assertEquals(InputRecovery.RETRY_SAME_PAIR, state.recovery)
        assertTrue(state.description.contains("짧게"))
        assertTrue(state.description.contains("실행"))
        assertFalse(SafetyIssue.SENSITIVE_INPUT.canRetrySamePair())
        assertFalse(SafetyIssue.PAIR_CHANGED.canRetrySamePair())
    }
}
