package com.hebi.dualtouch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DispatchBudgetTest {
    @Test fun queuedTapDrainsFocusBeforeInspectingWithinItsPhysicalReleaseClock() {
        val windows = DispatchGeneration()
        val token = windows.current()
        val second = DispatchBudget(1000, 500)
        fun step(now: Long, drain: Boolean) = second.replicaStep(
            windows, token, null, now, second.replicaReadAt(windows, awaitingFocus = true), drain)
        windows.windowsChanged(1057)
        assertEquals(ReplicaStep.WAIT, step(1066, true))
        windows.windowsChanged(1091)
        assertEquals(ReplicaStep.WAIT, step(1096, true))
        assertEquals(ReplicaStep.DRAIN, step(1123, true))
        assertEquals(ReplicaStep.INSPECT, step(1123, false))
        // A slow first gesture does not restart a focus wait at its callback.
        assertEquals(ReplicaStep.DRAIN, step(1400, true))
        assertEquals(ReplicaStep.TIMEOUT, step(1500, false))
        windows.invalidate()
        assertEquals(ReplicaStep.CANCELED, step(1230, false))
    }

    @Test fun followUpRecheckCoalescesLateFocusWithoutAuthorizingAStaleSecondGesture() {
        val windows = DispatchGeneration()
        val token = windows.current()
        val second = DispatchBudget(1000, 500)
        val stale = checkNotNull(second.snapshot(windows, 1040))
        windows.windowsChanged(1205)
        assertFalse(windows.valid(stale, 1205))
        val retry = second.settleAfterChange(1205)
        assertEquals(1237L, retry.replicaReadAt(windows))
        windows.windowsChanged(1211)
        fun step(now: Long, drain: Boolean) = retry.replicaStep(
            windows, token, null, now, retry.replicaReadAt(windows), drain)
        assertEquals(ReplicaStep.WAIT, step(1237, true))
        assertEquals(ReplicaStep.DRAIN, step(1243, true))
        assertEquals(ReplicaStep.INSPECT, step(1243, false))
        val fresh = checkNotNull(retry.snapshot(windows, 1243))
        assertEquals(1500L, fresh.deadline)
        windows.windowsChanged(1244)
        assertFalse(windows.valid(fresh, 1244))
        assertEquals(ReplicaStep.TIMEOUT, step(1500, false))
        windows.invalidate()
        assertEquals(ReplicaStep.CANCELED, step(1245, false))
    }

    @Test fun unreadReplicaTreeCanUseOnlyTheOriginalWindowForOneNewInspection() {
        val generation = DispatchGeneration()
        val first = DispatchBudget(1000, 500)
        val incomplete = SafetyIssue.INPUT_INSPECTION_INCOMPLETE
        val retry = checkNotNull(first.retryIncompleteReplica(incomplete, layoutVerified = true,
            recheck = false, now = 1390))
        assertEquals(1500L, retry.deadline)
        assertNull(retry.retryIncompleteReplica(incomplete, true, true, 1420))
        assertNull(first.retryIncompleteReplica(incomplete, true, false, 1500))
        assertNull(retry.snapshot(generation, 1500))
        val token = generation.current()
        generation.invalidate()
        assertEquals(ReplicaStep.CANCELED, retry.replicaStep(generation, token, null, 1421, 1420, false))
    }

    @Test fun aMissingLayoutOrAnyDefiniteBlockCannotScheduleAnIncompleteTreeRead() {
        val budget = DispatchBudget(1000, 500)
        assertNull(budget.retryIncompleteReplica(SafetyIssue.INPUT_INSPECTION_INCOMPLETE, false, false, 1100))
        for (issue in SafetyIssue.entries - SafetyIssue.INPUT_INSPECTION_INCOMPLETE) {
            assertNull(issue.name, budget.retryIncompleteReplica(issue, true, false, 1100))
        }
    }

    @Test fun aChangedDragAllowsScrollUpdatesToSettleWithoutExtendingOrConsumingTheWholeDeadline() {
        val generation = DispatchGeneration()
        val budget = DispatchBudget(1000, 500)
        generation.windowsChanged(1109)
        val retry = budget.settleAfterChange(1110)
        assertEquals(1142L, retry.replicaReadAt(generation))
        assertEquals(1222L, retry.replicaReadAt(generation, settlingScroll = true))
        generation.windowsChanged(1200)
        assertEquals(1254L, retry.replicaReadAt(generation, settlingScroll = true))
        assertEquals(1500L, retry.deadline)
        for (now in listOf(1200L, 1260L, 1300L, 1453L)) {
            val late = budget.settleAfterChange(now)
            assertEquals(maxOf(now, 1300L), late.replicaReadAt(generation, settlingScroll = true))
            assertNull(late.snapshot(generation, 1500))
        }
    }

    @Test fun aPendingFocusTransferCanSettleOnlyBeforeTheFirstRead() {
        val generation = DispatchGeneration()
        val first = DispatchBudget(1000, 500)
        assertEquals(1032L, first.replicaReadAt(generation))
        assertEquals(1096L, first.replicaReadAt(generation, awaitingFocus = true))
        generation.windowsChanged(1092)
        assertEquals(1124L, first.replicaReadAt(generation, awaitingFocus = true))
        generation.windowsChanged(1122)
        assertEquals(1128L, first.replicaReadAt(generation, awaitingFocus = true))
        val retry = first.settleAfterChange(1400)
        assertEquals(1400L, retry.replicaReadAt(generation))
        assertNull(retry.snapshot(generation, 1500))
    }

    @Test fun slowFirstReadReservesTheRemainingTimeForInspectionAndHandoff() {
        val generation = DispatchGeneration()
        val budget = DispatchBudget(1000, 500)
        for (remaining in listOf(59L, 64L, 65L, 91L, 120L, 128L, 132L, 180L, 224L)) {
            val now = budget.deadline - remaining
            generation.windowsChanged(now)
            val retry = budget.settleAfterChange(now)
            val readyAt = retry.replicaReadAt(generation)
            assertTrue("remaining=$remaining", readyAt in now..maxOf(now, budget.deadline - 128))
            assertEquals(budget.deadline, retry.deadline)
            assertEquals(ReplicaStep.DRAIN, retry.replicaStep(generation, generation.current(),
                2000, readyAt, readyAt, draining = true))
            assertNull(retry.snapshot(generation, budget.deadline))
        }
    }

    @Test fun structuralChangeConsumesThePendingReadBeforeDrainingLaterFocusEvents() {
        val generation = DispatchGeneration()
        val token = generation.current()
        val budget = DispatchBudget(1000, 500)
        val snapshot = requireNotNull(budget.snapshot(generation, 1060))
        val pending = ReplicaHandoff()
        val callbacks = ArrayDeque<() -> Unit>()
        var checked: DispatchSnapshot? = null
        pending.queue(snapshot) { checked = budget.snapshot(generation, 1300) }
        generation.windowsChanged(1200)
        callbacks.add { generation.windowsChanged(1220) }
        assertTrue(pending.recheckChanged(generation, 1200) { callbacks.add(it) })
        assertNull(checked)
        assertFalse(pending.claim(snapshot))
        assertFalse(pending.recheckChanged(generation, 1201))
        while (callbacks.isNotEmpty()) callbacks.removeFirst().invoke()
        val fresh = requireNotNull(checked)
        assertTrue(generation.valid(fresh, 1387))
        assertEquals(snapshot.deadline, fresh.deadline)
        generation.windowsChanged(1390)
        assertFalse(generation.valid(fresh, 1391))
        generation.invalidate()
        assertFalse(generation.valid(token))
    }

    @Test fun aQueuedFullReadCannotOutliveStopOrExpiry() {
        for (stop in listOf(true, false)) {
            val generation = DispatchGeneration()
            val snapshot = generation.snapshot(1500)
            val pending = ReplicaHandoff()
            var run: (() -> Unit)? = null
            var now = 1430L
            val budget = DispatchBudget(1000, 500)
            var eligible = false
            pending.queue(snapshot) {
                eligible = generation.valid(snapshot.token) && budget.snapshot(generation, now) != null
            }
            generation.windowsChanged(now)
            assertTrue(pending.recheckChanged(generation, now) { run = it })
            if (stop) generation.invalidate() else now = 1500
            requireNotNull(run).invoke()
            assertFalse(eligible)
        }
    }

    @Test fun lateFocusBurstCanSettleBeforeTheOnlyRecheckWithoutRenewingTheDeadline() {
        val generation = DispatchGeneration()
        val budget = DispatchBudget(1000, 500)
        val first = requireNotNull(budget.snapshot(generation, 1037))
        generation.windowsChanged(1179)
        assertFalse(generation.valid(first, 1198))
        val recheck = budget.settleAfterChange(1198)
        generation.windowsChanged(1220)
        assertEquals(1252L, recheck.replicaReadAt(generation))
        generation.windowsChanged(1248)
        assertEquals(1262L, recheck.replicaReadAt(generation))
        val fresh = requireNotNull(recheck.snapshot(generation, 1262))
        assertEquals(first.deadline, fresh.deadline)
        assertFalse(generation.valid(fresh, 1500))
        assertNull(recheck.snapshot(generation, 1500))
        val almostExpired = budget.settleAfterChange(1470)
        assertEquals(ReplicaStep.DRAIN, almostExpired.replicaStep(generation, generation.current(),
            1600, 1470, almostExpired.replicaReadAt(generation), draining = true))
        assertNull(budget.settleAfterChange(1501).snapshot(generation, 1501))
        generation.invalidate()
        assertFalse(generation.valid(fresh, 1300))
    }

    @Test fun aLateWindowEventConsumesTheQueuedReplicaAndUsesItsOnlyFreshRead() {
        val generation = DispatchGeneration()
        val budget = DispatchBudget(1000, 500)
        // A focus burst used to consume up to 160 ms before the first read.
        generation.windowsChanged(1050)
        val firstRead = budget.replicaReadAt(generation)
        assertEquals(1064L, firstRead)
        val snapshot = requireNotNull(budget.snapshot(generation, firstRead))
        val pending = ReplicaHandoff()
        var checked: DispatchSnapshot? = null
        pending.queue(snapshot) { checked = budget.snapshot(generation, firstRead + 276) }
        assertFalse(pending.recheckChanged(generation, firstRead + 100))
        generation.windowsChanged(firstRead + 276)
        assertTrue(pending.recheckChanged(generation, firstRead + 276))
        assertFalse(pending.claim(snapshot))
        val fresh = requireNotNull(checked)
        assertEquals(snapshot.deadline, fresh.deadline)
        assertTrue(generation.valid(fresh, firstRead + 276 + 55))
        generation.windowsChanged(1400)
        assertFalse(pending.recheckChanged(generation, 1400))
        assertFalse(generation.valid(fresh, 1401))
    }

    @Test fun pendingReplicaCannotInspectAfterStopOrExpiryOrSubmitTwice() {
        for (cancel in listOf(false, true)) {
            val generation = DispatchGeneration()
            val snapshot = generation.snapshot(1500)
            val pending = ReplicaHandoff()
            pending.queue(snapshot) { error("Canceled or expired tap revived") }
            generation.windowsChanged(1400)
            if (cancel) generation.invalidate()
            val now = if (cancel) 1401L else 1500L
            assertFalse(pending.recheckChanged(generation, now))
            assertFalse(generation.valid(snapshot, now))
            assertFalse(pending.claim(snapshot.copy()))
            assertTrue(pending.claim(snapshot))
            assertFalse(pending.claim(snapshot))
        }
    }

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

    @Test fun settlingAndDrainingDoNotQueryAndroidBeforeTheMandatoryReplicaCheck() {
        val generation = DispatchGeneration()
        val token = generation.current()
        val budget = DispatchBudget(1000, 500)
        fun next(now: Long, draining: Boolean = true, sessionEnd: Long = 2000) =
            budget.replicaStep(generation, token, sessionEnd, now, 1160, draining)
        assertEquals(ReplicaStep.WAIT, next(1064))
        assertEquals(ReplicaStep.DRAIN, next(1160))
        assertEquals(ReplicaStep.INSPECT, next(1161, draining = false))
        assertEquals(ReplicaStep.EXPIRE_SESSION, next(1161, draining = false, sessionEnd = 1161))
        assertEquals(ReplicaStep.TIMEOUT, next(1500, draining = false))
        generation.invalidate()
        assertEquals(ReplicaStep.CANCELED, next(1161, draining = false))
        assertEquals(ReplicaStep.CANCELED, next(2001))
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
