package com.hebi.dualtouch.core

import android.view.accessibility.AccessibilityEvent
import com.hebi.dualtouch.mayAwaitFollowingTapInspection
import org.junit.Assert.*
import org.junit.Test

class NextTapTest {
    private val start = TapPoint(150f, 160f)
    private val slot = NextTap()
    private val pair = WindowPair(WindowSnapshot("a", ScreenRect(0, 0, 600, 500), windowId = 1),
        WindowSnapshot("b", ScreenRect(610, 0, 1010, 500), windowId = 2))

    @Test fun latePaneChangesInvalidateTheReadButLeaveOneFullCheckBeforeTheOriginalCutoff() {
        val windows = DispatchGeneration()
        val budget = DispatchBudget(215033, 500)
        val stale = checkNotNull(budget.snapshot(windows, 215160))
        val focus = AccessibilityEvent.WINDOWS_CHANGE_FOCUSED
        val layer = AccessibilityEvent.WINDOWS_CHANGE_LAYER
        fun canWait(id: Int, changes: Int, owner: String? = null, pending: Boolean = true,
                    password: Boolean = false, type: Int = AccessibilityEvent.TYPE_WINDOWS_CHANGED) =
            mayAwaitFollowingTapInspection(pending, pair, type, changes, id, owner, password)

        windows.windowsChanged(215422)
        assertTrue(canWait(1, focus or layer, "a"))
        windows.windowsChanged(215468)
        assertTrue(canWait(2, layer))
        assertFalse(windows.valid(stale, 215468))
        assertFalse(canWait(1, layer, pending = false))
        assertFalse(canWait(1, layer, password = true))
        assertFalse(canWait(1, focus, "another"))
        assertFalse(canWait(3, focus))
        assertFalse(canWait(1, focus or AccessibilityEvent.WINDOWS_CHANGE_BOUNDS))
        assertFalse(canWait(1, focus, type = AccessibilityEvent.TYPE_VIEW_FOCUSED))

        val retry = budget.settleAfterChange(215504)
        val fresh = checkNotNull(retry.snapshot(windows, 215519))
        assertTrue(windows.valid(fresh, 215519))
        windows.windowsChanged(215520)
        assertFalse(windows.valid(fresh, 215521))
        assertNull(retry.snapshot(windows, 215533))
    }

    @Test fun observeOnlyQuickTapsFromTheOriginalPressWithoutRestartingTheInterval() {
        assertEquals(265L, quickTapWait(100, 135, 135, 100, 300))
        assertEquals(145L, quickTapWait(100, 135, 255, 100, 300))
        assertEquals(65L, quickTapWait(100, 135, 255, 100, 220))
        assertEquals(0L, quickTapWait(100, 135, 400, 100, 300))
        assertEquals(0L, quickTapWait(100, 201, 201, 100, 300))
        assertEquals(0L, quickTapWait(100, 99, 110, 100, 300))
        assertEquals(265L, quickTapWait(100, 135, 135, 100, 1000))
    }

    @Test fun slowFirstCallbackDoesNotRestartThePhysicalGapOrExtendTheDeadline() {
        assertEquals(10L, followingTapWait(100, 250, 400, firstSubmittedAt = 260))
        assertEquals(0L, followingTapWait(100, 250, 420, firstSubmittedAt = 260))
        assertEquals(20L, followingTapWait(100, 250, 530, firstSubmittedAt = 520))
        assertEquals(0L, followingTapWait(100, 250, 551, firstSubmittedAt = 520))
    }

    @Test fun retainMeasuredSpacingOnlyWithinTheSecondPhysicalTapBudget() {
        for (gap in listOf(100L, 150L, 250L)) {
            assertEquals(gap, followingTapWait(100, 100 + gap, 140 + gap))
            assertEquals(40L, followingTapWait(100, 100 + gap, 360 + gap))
            assertEquals(0L, followingTapWait(100, 100 + gap, 400 + gap))
        }
        assertEquals(0L, followingTapWait(110, 99, 200))
        assertEquals(0L, followingTapWait(-1, 100, 200))
    }

    @Test fun aSlowFirstCompletionGoesStraightToOneNewReadOnTheSecondUpBudget() {
        // API 36: second UP at 224990, first paired gesture completed by 225268.
        val other = TapPoint(830f, 200f)
        assertTrue(slot.begin(other, 224960, 224960, 1, pair))
        assertTrue(slot.sample(other, 224960, 224990, true, 8))
        val step = slot.afterPair(1, pair, 225268, 500, 224843, 225009)
        assertEquals(NextTap.Inspect(NextTap.Release(other, other, 224990), 0), step)
        assertEquals(NextTap.Restore, slot.afterPair(1, pair, 225269, 500, 224843, 225009))
    }

    @Test fun aQueuedPairNeverRestartsTheGapAfterTheFirstCallback() {
        for (gap in listOf(100L, 150L, 250L)) {
            val up = 100L + gap
            fun next(elapsed: Long): NextTap.Inspect {
                assertTrue(slot.begin(start, up - 35, up - 35, 1, pair))
                assertTrue(slot.sample(start, up - 35, up, true, 8))
                return slot.afterPair(1, pair, up + 20 + elapsed, 500, 100, up + 20) as NextTap.Inspect
            }
            assertEquals(30L, next(10).waitMs)
            assertEquals(0L, next(120).waitMs)
            assertEquals(0L, next(479).waitMs)
        }
    }

    @Test fun aSkippedContactRestoresListeningButInvalidReleasesFailClosed() {
        fun offer(skip: Boolean = false, up: Boolean = true) {
            assertTrue(slot.begin(start, 210, 210, 1, pair))
            if (skip) slot.skipMargin()
            assertTrue(slot.sample(start, 210, 250, up, 8))
        }
        offer(skip = true)
        assertEquals(NextTap.Restore, slot.afterPair(1, pair, 280, 500, 100, 260))
        offer(up = false)
        assertEquals(NextTap.Reject, slot.afterPair(1, pair, 280, 500, 100, 260))
        offer()
        assertEquals(NextTap.Reject, slot.afterPair(2, pair, 280, 500, 100, 260))
        offer()
        assertEquals(NextTap.Reject, slot.afterPair(1, null, 280, 500, 100, 260))
        offer()
        assertEquals(NextTap.Reject, slot.afterPair(1, pair, 750, 500, 100, 260))
        offer()
        assertEquals(NextTap.Reject, slot.afterPair(1, pair, 280, 500, 100, 240))
        assertFalse(slot.occupied)
    }

    @Test fun onlyOnePhysicalReleaseCanBeConsumedOnce() {
        for (interval in listOf(100L, 150L, 250L)) {
            assertTrue(slot.begin(start, interval, interval, 1L, pair))
            assertTrue(slot.pressed)
            assertTrue(slot.sample(start, interval, interval + 10, false, 8))
            assertTrue(slot.sample(start, interval, interval + 40, true, 8))
            assertFalse(slot.pressed)
            assertFalse(slot.begin(start, interval + 50, interval + 50, 1L, pair))
            assertEquals(start, slot.take(1, pair, interval + 75, 500)?.up)
            assertNull(slot.take(1, pair, interval + 80, 500))
        }
    }

    @Test fun queuedCornerCannotReturnFromTheOtherPaneInsideTouchSlop() {
        for (axis in SplitOrientation.entries) {
            val horizontal = axis == SplitOrientation.HORIZONTAL
            val a = if (horizontal) ScreenRect(0, 0, 976, 2184) else ScreenRect(0, 0, 2184, 976)
            val b = if (horizontal) ScreenRect(992, 0, 1968, 2184) else ScreenRect(0, 992, 2184, 1968)
            val split = WindowPair(pair.left.copy(bounds = a), pair.right.copy(bounds = b), axis)
            fun corner(value: Float) = if (horizontal) TapPoint(value, 4f) else TapPoint(4f, value)
            for (side in TouchSide.entries) {
                val near = corner(if (side == TouchSide.LEFT) 975f else 993f)
                val across = corner(if (side == TouchSide.LEFT) 993f else 975f)
                for (p in listOf(near, across)) {
                    assertTrue(split.shortTapBoundary(p, side, 63f, CalibrationOffset.ZERO) is ContactBoundary.Accept)
                }
                assertTrue(slot.begin(near, 100, 100, 1, split))
                // This may be a historical MOVE in the same event as the final UP.
                var exited = false
                assertFalse(slot.sample(across, 100, 120, false, 21) { exited = true })
                assertTrue(exited)
                assertFalse(slot.sample(near, 100, 140, true, 21))
                assertNull(slot.take(1, split, 160, 500))
                assertTrue(slot.begin(near, 200, 200, 1, split))
                assertTrue(slot.sample(near, 200, 230, true, 21))
                assertEquals(near, slot.take(1, split, 240, 500)?.up)
            }
        }
    }

    @Test fun queuedOuterTapThatTurnsIntoADragWaitsForReleaseWithoutSendingThatContact() {
        val edge = TapPoint(20f, 160f)
        val hit = pair.shortTapBoundary(edge, TouchSide.RIGHT, 24f,
            CalibrationOffset.ZERO) as ContactBoundary.Accept
        assertTrue(slot.begin(edge, 150, 150, 1, pair))
        slot.noteEdge(hit)
        assertTrue(slot.sample(edge.copy(x = 38f), 150, 182, false, 8))
        assertTrue(slot.pressed)
        assertEquals(hit.taps, slot.skippedEdge?.taps)
        assertTrue(slot.sample(edge, 150, 205, true, 8))
        assertFalse(slot.pressed)
        assertNull(slot.take(1, pair, 220, 500))
        assertNull(slot.skippedEdge)

        assertTrue(slot.begin(edge, 250, 250, 1, pair))
        slot.noteEdge(hit)
        assertTrue(slot.sample(edge, 250, 280, true, 8))
        assertFalse(slot.skippedMargin)
        assertEquals(edge, slot.take(1, pair, 285, 500)?.up)
        assertTrue(slot.begin(start, 300, 300, 1, pair))
        assertFalse(slot.sample(start.copy(x = 200f), 300, 344, true, 8))
    }

    @Test fun skippedMarginWaitsForTheRealUpButCannotBecomeAnInsideTap() {
        val edge = TapPoint(23f, 160f)
        assertTrue(slot.begin(edge, 30, 30, 1, pair))
        slot.skipMargin()
        assertTrue(slot.pressed)
        assertTrue(slot.sample(edge.copy(x = 26f), 30, 54, true, 8))
        assertFalse(slot.pressed)
        assertTrue(slot.skippedMargin)
        assertNull(slot.take(1, pair, 60, 500))
        assertFalse(slot.skippedMargin)

        val other = TapPoint(830f, 200f)
        assertTrue(slot.begin(other, 100, 100, 1, pair))
        assertTrue(slot.sample(other, 100, 135, true, 8))
        assertEquals(NextTap.Release(other, other, 135), slot.take(1, pair, 150, 500))
    }

    @Test fun discardedContactCanMoveInsideItsPaneButMustStillEndSafely() {
        val edge = TapPoint(20f, 160f)
        fun startOnMargin() {
            assertTrue(slot.begin(edge, 30, 30, 1, pair))
            slot.skipMargin()
        }
        startOnMargin()
        assertTrue(slot.sample(edge.copy(x = 33f), 30, 60, false, 8))
        assertTrue(slot.pressed)
        assertTrue(slot.sample(edge.copy(x = 42f), 30, 90, true, 8))
        assertNull(slot.take(1, pair, 100, 500))
        startOnMargin()
        assertFalse(slot.sample(edge.copy(x = 700f), 30, 60, true, 8))
        startOnMargin()
        assertFalse(slot.sample(edge.copy(x = 42f), 30, 531, true, 8))
        startOnMargin()
        assertFalse(slot.sample(edge.copy(x = 42f), 31, 70, true, 8))
    }

    @Test fun marginAtReleaseOrACancelCannotLeakToTheFollowingContact() {
        assertTrue(slot.begin(start, 10, 10, 1, pair))
        assertTrue(slot.sample(start, 10, 45, true, 8))
        slot.skipMargin()
        assertNull(slot.take(1, pair, 46, 500))
        assertTrue(slot.begin(start, 90, 90, 1, pair))
        slot.skipMargin()
        slot.clear()
        assertFalse(slot.occupied)
        assertFalse(slot.skippedMargin)
        assertFalse(slot.sample(start, 90, 140, true, 8))
    }

    @Test fun rejectTimeoutCancellationChangeAndStaleSessions() {
        fun offer() {
            assertTrue(slot.begin(start, 10, 10, 1L, pair))
            assertTrue(slot.sample(start, 10, 75, true, 8))
        }
        offer()
        assertNull(slot.take(1, pair, 575, 500))
        offer()
        assertNull(slot.take(2, pair, 78, 500))
        offer()
        assertNull(slot.take(1, pair.copy(right = pair.right.copy(windowId = 3)), 78, 500))
        offer()
        slot.clear()
        assertNull(slot.take(1, pair, 78, 500))
    }

    @Test fun neverTurnsADragOrLongPressIntoATap() {
        for ((x, at) in listOf(159f to 40L, 150f to 550L, 150f to 15L)) {
            assertTrue(slot.begin(start, 20, 20, 1L, pair))
            assertFalse(slot.sample(start.copy(x = x), 20, at, true, 8))
            assertNull(slot.take(1, pair, 560, 500))
        }
        assertTrue(slot.begin(start, 300, 300, 1, pair))
        assertFalse(slot.sample(start, 299, 320, false, 8))
        assertNull(slot.take(1, pair, 321, 500))
    }
}
