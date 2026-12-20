package com.hebi.dualtouch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoordinateInputTest {
    private val pane = ObservedWindow(WindowLayer.APPLICATION, "probe.app", ScreenRect(0, 0, 480, 800),
        windowId = 7, inputInspection = InputInspection.UNAVAILABLE)
    private val focus = InputFocus(7, "probe.app", focused = true, editable = false, password = false)

    @Test fun oneFocusQueryPerWindowRegardlessOfListSize() {
        for (size in listOf(0, 1_174, 10_000)) {
            var calls = 0
            val items = List(size) { focus }
            assertEquals(InputInspection.CLEAR, inspectCoordinateInput(pane, { true }) {
                calls++
                items.lastOrNull()
            })
            assertEquals(1, calls)
        }
    }

    @Test fun unsafeOrUnverifiableFocusCannotAuthorizeTouch() {
        fun inspect(value: InputFocus) = inspectCoordinateInput(pane, { true }) { value }
        assertEquals(InputInspection.SENSITIVE, inspect(focus.copy(password = true)))
        assertEquals(InputInspection.SENSITIVE, inspect(focus.copy(editable = true)))
        assertEquals(InputInspection.UNAVAILABLE, inspect(focus.copy(windowId = 8)))
        assertEquals(InputInspection.UNAVAILABLE, inspect(focus.copy(owner = "other.app")))
        assertEquals(InputInspection.UNAVAILABLE, inspect(focus.copy(focused = false)))
        assertEquals(InputInspection.UNAVAILABLE, inspectCoordinateInput(pane, { true }) { error("lost window") })
        assertEquals(InputInspection.UNAVAILABLE, inspectCoordinateInput(pane.copy(packageName = null), { true }) { null })
        assertEquals(InputInspection.SENSITIVE, inspectCoordinateInput(
            pane.copy(inputInspection = InputInspection.SENSITIVE), { true }) { null })
    }

    @Test fun expiredOrCancelledFocusReadIsNeverClear() {
        var active = true
        assertEquals(InputInspection.TIME_BUDGET_EXCEEDED, inspectCoordinateInput(pane, { active }) {
            active = false
            null
        })
        assertEquals(InputInspection.TIME_BUDGET_EXCEEDED, inspectCoordinateInput(pane, { false }) {
            error("no IPC after expiry")
        })
    }

    @Test fun lateSensitiveFocusBlocksCaptureInsteadOfSchedulingARecheck() {
        for (unsafe in listOf(focus.copy(password = true), focus.copy(editable = true))) {
            var active = true
            val result = inspectCoordinateInput(pane, { active }) {
                active = false
                unsafe
            }
            assertEquals(InputInspection.SENSITIVE, result)
        }
    }

    @Test fun changedReplicaDoesNotSpendItsDeadlineQueryingThePreviousFocus() {
        val generation = DispatchGeneration()
        val budget = DispatchBudget(1_000, 500)
        val first = checkNotNull(budget.snapshot(generation, 1_115))
        val handoff = ReplicaHandoff()
        assertTrue(handoff.beginRead(first))
        var queries = 0
        fun read(snapshot: DispatchSnapshot) = inspectCoordinateInput(pane, { handoff.reading(snapshot) },
            { generation.sameWindowRevision(snapshot) }) {
            queries++
            focus
        }
        assertEquals(InputInspection.CLEAR, read(first))
        generation.windowsChanged(1_280)
        assertEquals(InputInspection.UNAVAILABLE, read(first))
        assertEquals(1, queries)
        assertEquals(ReplicaResult.RECHECK, handoff.finishRead(first, generation, 1_285, false))
        val retry = checkNotNull(budget.retryIncompleteReplica(
            SafetyIssue.INPUT_INSPECTION_INCOMPLETE, layoutVerified = true, recheck = false, now = 1_285))
        val fresh = checkNotNull(retry.snapshot(generation, 1_320))
        assertEquals(first.deadline, fresh.deadline)
        assertTrue(handoff.beginRead(fresh))
        assertEquals(InputInspection.CLEAR, read(fresh))
        assertEquals(2, queries)
        generation.windowsChanged(1_340)
        assertEquals(InputInspection.UNAVAILABLE, read(fresh))
        assertEquals(ReplicaResult.CHANGED, handoff.finishRead(fresh, generation, 1_350, true))
        assertEquals(2, queries)
    }

    @Test fun preferLiveUnlessUserExplicitlySelectedCoordinates() {
        val contact = DragDispatcher()
        assertTrue(contact.shouldResolveLiveControls())
        assertFalse(contact.shouldResolveLiveControls(false))
        assertTrue(contact.shouldResolveLiveControls(true))
        assertTrue(contact.beginReplay())
        assertFalse(contact.shouldResolveLiveControls(true))
    }

    @Test fun partialLiveFailureCannotReplayOrForceTheNextContactIntoDelayedMode() {
        val first = GestureTracker(TapPoint(40f, 50f), 100L, 8).route
        assertTrue(first.beginLive())
        first.reject()
        assertFalse(first.beginReplay())
        assertFalse(first.shouldResolveLiveControls(true))
        val next = GestureTracker(TapPoint(40f, 50f), 200L, 8).route
        assertTrue(next.shouldResolveLiveControls(true))
        assertTrue(next.beginLive())
        assertFalse(next.beginReplay())
    }
}
