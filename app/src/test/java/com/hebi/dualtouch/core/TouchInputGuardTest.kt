package com.hebi.dualtouch.core

import android.view.accessibility.AccessibilityEvent
import com.hebi.dualtouch.isPresentationOnlyContentChange
import org.junit.Assert.*
import org.junit.Test

class TouchInputGuardTest {
    @Test fun missingFocusCanOnlyRequestOneReadOfBothKnownUnfocusedPanes() {
        val left = WindowSnapshot("notes", ScreenRect(0, 0, 490, 1000), windowId = 11)
        val right = WindowSnapshot("reader", ScreenRect(510, 0, 1000, 1000), windowId = 12)
        val pair = WindowPair(left, right)
        val apps = listOf(left, right).map {
            ObservedWindow(WindowLayer.APPLICATION, it.packageName, it.bounds, windowId = it.windowId,
                touchableRegion = listOf(it.bounds), zOrder = 4)
        }
        val box = ScreenRect(0, 0, 1000, 100)
        val bar = ObservedWindow(WindowLayer.SYSTEM, null, box, windowId = 77, zOrder = 8,
            touchableRegion = listOf(box))
        fun canWait(windows: List<ObservedWindow>, confirmed: Boolean = true) =
            SafetyIssue.NO_FOCUSED_TARGET.canRecheckFocusGap(pair, windows, "controller", confirmed)
        assertTrue(canWait(apps + bar))
        assertTrue(canWait(apps))
        assertFalse(canWait(apps, confirmed = false))
        assertFalse(canWait(apps.take(1)))
        assertFalse(canWait(apps + apps.first().copy(windowId = 13)))
        for (blocker in listOf(bar.copy(focused = true), bar.copy(layer = WindowLayer.INPUT_METHOD),
                bar.copy(layer = WindowLayer.ACCESSIBILITY, packageName = "other"),
                bar.copy(bounds = box.copy(bottom = 500)), bar.copy(pictureInPicture = true))) {
            assertFalse(canWait(apps + blocker))
        }
        val a = apps.first()
        for (wrong in listOf(a.copy(inputInspection = InputInspection.SENSITIVE),
                a.copy(packageName = "changed"), a.copy(windowId = 15), a.copy(focused = true),
                a.copy(touchableRegion = null), a.copy(displayId = 2), a.copy(bounds = box))) {
            assertFalse(canWait(listOf(wrong, apps.last())))
        }
        assertFalse(SafetyIssue.COVERED_BY_SYSTEM.canRecheckFocusGap(pair, apps, "controller", true))
    }

    @Test fun recheckedFocusOnlyPreservesManualStartForAFreshExactPair() {
        val pair = WindowPair(WindowSnapshot("a", ScreenRect(0, 0, 490, 1000), windowId = 11),
            WindowSnapshot("b", ScreenRect(510, 0, 1000, 1000), windowId = 12))
        val clear = SafetyAssessment(pair, SafetyIssue.NONE)
        assertEquals(SafetyIssue.TEMPORARY_INTERRUPTION, clear.afterFocusGap(pair))
        assertFalse(clear.afterFocusGap(pair.copy(left = pair.left.copy(windowId = 15))).canRetrySamePair())
        for (issue in listOf(SafetyIssue.NO_FOCUSED_TARGET, SafetyIssue.KEYBOARD, SafetyIssue.SENSITIVE_INPUT,
                SafetyIssue.INPUT_INSPECTION_INCOMPLETE, SafetyIssue.INPUT_INSPECTION_TIMEOUT,
                SafetyIssue.TEMPORARY_INTERRUPTION, SafetyIssue.PAIR_CHANGED)) {
            assertFalse(SafetyAssessment(null, issue).afterFocusGap(pair).canRetrySamePair())
        }
    }

    @Test fun onlyAnIdleStaleDownCanBeDiscardedAfterTheEdgeMasksChange() {
        // The second touch started while the edge masks were being refreshed.
        fun checkDown(at: Long, sampledAt: Long = at, busy: Boolean = false, idleThumb: Boolean = true) =
            checkContactStart(at, sampledAt, captureStartedAt = 1500L, overlapping = busy, idleThumb = idleThumb)
        assertEquals(ContactStart.SKIP_STALE, checkDown(1498L))
        assertEquals(ContactStart.SKIP_STALE, checkDown(1498L, 1501L))
        assertEquals(ContactStart.ACCEPT, checkDown(1500L))
        assertEquals(ContactStart.ACCEPT, checkDown(1501L, idleThumb = false))
        assertEquals(ContactStart.STOP, checkDown(1498L, idleThumb = false))
        assertEquals(ContactStart.STOP, checkDown(1498L, busy = true))
        assertEquals(ContactStart.STOP, checkDown(1501L, busy = true))
        assertEquals(ContactStart.STOP, checkDown(1498L, 1497L))
        assertEquals(ContactStart.STOP, checkDown(-1L))
    }

    @Test fun onlyAPhysicalOrUnsentContactCanBeDroppedWithoutEndingTheRun() {
        assertTrue(null.canSkipBlockedContact(dispatching = false, gesturePending = false))
        assertTrue(TapProgress.CHECKING_DIRECT.canSkipBlockedContact(dispatching = true, gesturePending = false))
        for (step in listOf<TapProgress?>(null) + TapProgress.entries) {
            for (dispatching in listOf(false, true)) {
                assertFalse(step.canSkipBlockedContact(dispatching, gesturePending = true))
                if (step != null && step != TapProgress.CHECKING_DIRECT) {
                    assertFalse(step.canSkipBlockedContact(dispatching, gesturePending = false))
                }
            }
        }
        assertFalse(null.canSkipBlockedContact(dispatching = true, gesturePending = false))
        assertFalse(TapProgress.CHECKING_DIRECT.canSkipBlockedContact(dispatching = false, gesturePending = false))
    }

    @Test fun acceptsOnlyTheOriginalCompleteTap() {
        val start = TapStart(TapPoint(100f, 200f), 1000L, 1000L)
        assertNull(start.rejection(TapPoint(106f, 205f), 1000L, 1100L, 8, 500L))
        assertNotNull(start.rejection(TapPoint(100f, 200f), 1001L, 1100L, 8, 500L))
        assertNotNull(start.rejection(TapPoint(100f, 200f), 1000L, 999L, 8, 500L))
        assertNotNull(start.rejection(TapPoint(100f, 200f), 1000L, 1501L, 8, 500L))
        assertNotNull(start.rejection(TapPoint(109f, 200f), 1000L, 1100L, 8, 500L))
    }

    @Test fun distinguishesAScrollFromALongPressAndAnInterruptedContact() {
        val start = TapStart(TapPoint(100f, 200f), 1000L, 1000L)
        fun reason(x: Float, down: Long, now: Long) =
            start.rejection(TapPoint(x, 200f), down, now, 8, 500L)?.notice
        assertNull(reason(108f, 1000, 1500))
        assertEquals("스크롤이 감지되어 중지했습니다.", reason(109f, 1000, 1050))
        assertEquals("길게 누르기가 감지되어 중지했습니다.", reason(100f, 1000, 1501))
        assertEquals("터치가 이어지지 않아 중지했습니다.", reason(100f, 1001, 1050))
    }

    @Test fun duplicateOrLateCallbacksCannotReleaseANewerGesture() {
        val flight = GestureFlight()
        val first = flight.begin()!!
        assertNull(flight.begin())
        assertTrue(flight.complete(first))
        val second = flight.begin()!!
        assertFalse(flight.complete(first))
        assertTrue(flight.pending)
        assertTrue(flight.complete(second))
        assertFalse(flight.pending)
    }

    @Test fun expiryDoesNotUnlockAnotherInputBeforeAndroidCompletes() {
        val flight = GestureFlight()
        assertNull(flight.blockingIssue)
        val first = flight.begin()!!
        assertEquals(SafetyIssue.INPUT_FINISHING, flight.blockingIssue)
        assertTrue(flight.expire(first))
        assertTrue(flight.expired)
        assertEquals(SafetyIssue.INPUT_RECOVERY_REQUIRED, flight.blockingIssue)
        assertTrue(flight.pending)
        assertNull(flight.begin())
        assertFalse(flight.expire(first))
        assertTrue(flight.complete(first))
        assertFalse(flight.expired)
        assertNull(flight.blockingIssue)
        assertNotNull(flight.begin())
    }

    @Test fun serviceReconnectInvalidatesOldCallbacks() {
        val flight = GestureFlight()
        val first = flight.begin()!!
        flight.reset()
        val second = flight.begin()!!
        assertFalse(flight.complete(first))
        assertFalse(flight.expire(first))
        assertTrue(flight.pending)
        assertTrue(flight.complete(second))
    }

    @Test fun stoppedGenerationCannotContinueEvenAfterAndroidCompletes() {
        val generation = DispatchGeneration()
        val flight = GestureFlight()
        val token = generation.current()
        val id = flight.begin()!!
        generation.invalidate()
        assertNull(flight.begin())
        assertTrue(flight.complete(id))
        assertFalse(generation.valid(token))
    }

    @Test fun onlyAnEligibleSessionReachingItsDeadlineCanExpire() {
        val deadline = 21_000L
        assertEquals(DispatchPermission.ALLOWED, DispatchPermission.resolve(true, deadline, deadline - 1))
        assertEquals(DispatchPermission.EXPIRED, DispatchPermission.resolve(true, deadline, deadline))
        assertEquals(DispatchPermission.EXPIRED, DispatchPermission.resolve(true, deadline, deadline + 1))
        assertEquals(DispatchPermission.BLOCKED, DispatchPermission.resolve(false, deadline, deadline))
        assertEquals(DispatchPermission.BLOCKED, DispatchPermission.resolve(true, 0L, deadline))
    }

    @Test fun aQueuedTapCannotUseAStaleInspectionOrAStoppedSession() {
        val generation = DispatchGeneration()
        val checked = generation.snapshot(deadline = 500L)
        assertTrue(generation.valid(checked, now = 499L))
        assertFalse(generation.valid(checked, now = 500L))
        generation.windowsChanged(now = 120L)
        assertFalse(generation.valid(checked, now = 499L))

        val latest = generation.snapshot(deadline = 700L)
        assertTrue(generation.valid(latest, now = 600L))
        generation.invalidate()
        assertFalse(generation.valid(latest, now = 601L))
    }

    @Test fun textAndDescriptionUpdatesDoNotExtendTheQuietWait() {
        val text = AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT
        val description = AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION
        val stateDescription = AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION

        assertTrue(isPresentationOnlyContentChange(text))
        assertTrue(isPresentationOnlyContentChange(description or stateDescription))
    }

    @Test fun presentationUpdatesStillInvalidateAQueuedTap() {
        val generation = DispatchGeneration()
        val checked = generation.snapshot(deadline = 500L)
        generation.windowsChanged(now = 140L, extendsReplicaQuiet = false)
        assertFalse(generation.valid(checked, now = 145L))
        assertEquals(164L, generation.nextWindowCheckAt(100L, 64L, 160L))
    }

    @Test fun ambiguousAndStructuralUpdatesStillRequireAnInspection() {
        val text = AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT
        val subtree = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
        val pane = AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED

        assertFalse(isPresentationOnlyContentChange(AccessibilityEvent.CONTENT_CHANGE_TYPE_UNDEFINED))
        assertFalse(isPresentationOnlyContentChange(text or subtree))
        assertFalse(isPresentationOnlyContentChange(pane))
        assertFalse(isPresentationOnlyContentChange(text or (1 shl 30)))
    }

    @Test fun aQuietWindowCheckWaitsForNewEventsButKeepsItsOriginalBound() {
        val generation = DispatchGeneration()
        assertEquals(164L, generation.nextWindowCheckAt(100L, 64L, 160L))
        generation.windowsChanged(now = 140L)
        assertEquals(204L, generation.nextWindowCheckAt(100L, 64L, 160L))
        generation.windowsChanged(now = 196L)
        assertEquals(260L, generation.nextWindowCheckAt(100L, 64L, 160L))
        generation.windowsChanged(now = 197L)
        assertEquals(260L, generation.nextWindowCheckAt(100L, 64L, 160L))
    }

    @Test fun onlyUncertainEventInspectionsCanWaitForTheNextFullCheck() {
        assertEquals(
            setOf(SafetyIssue.INPUT_INSPECTION_INCOMPLETE, SafetyIssue.INPUT_INSPECTION_TIMEOUT),
            SafetyIssue.entries.filter { it.isInconclusiveInspection() }.toSet(),
        )
    }

    @Test fun anInterruptedTapDoesNotReportAnUnconfirmedSubmissionAsComplete() {
        assertEquals("직접 탭을 보내지 않았습니다.", TapProgress.CHECKING_DIRECT.interruptionNotice)
        assertEquals("직접 탭 결과를 확인해 주세요. 자동 탭은 보내지 않았습니다.",
            TapProgress.DIRECT_SUBMITTED.interruptionNotice)
        assertEquals("직접 탭 전송은 끝났습니다. 자동 탭은 보내지 않았습니다.",
            TapProgress.DIRECT_COMPLETED.interruptionNotice)
        assertEquals("직접 탭 전송은 끝났습니다. 자동 탭 결과는 상대 앱에서 확인해 주세요.",
            TapProgress.REPLICA_SUBMITTED.interruptionNotice)
    }

    @Test fun timeBudgetAndFrameworkExceptionsFailClosed() {
        var clock = 0
        val result = inspectInputTree(
            root = 0, isSensitive = { false },
            shouldContinue = { clock < 2 },
            children = { node ->
                if (node == 0) (1..10).asSequence().map { clock++; it }.iterator()
                else emptyList<Int>().iterator()
            },
        )
        assertEquals(InputInspection.TIME_BUDGET_EXCEEDED, result)
        assertEquals(2, clock)
        val unavailable = inspectInputTree(0, { false }, { true }) {
            throw IllegalStateException("window disappeared")
        }
        assertEquals(InputInspection.UNAVAILABLE, unavailable)
        val app = ObservedWindow(WindowLayer.APPLICATION, "example", ScreenRect(0, 0, 10, 10),
            inputInspection = InputInspection.TIME_BUDGET_EXCEEDED)
        assertEquals(SafetyIssue.INPUT_INSPECTION_TIMEOUT, WindowSafetyPolicy.inputIssue(listOf(app)))
    }
}
