package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class NextTapTest {
    private val start = TapPoint(150f, 160f)
    private val slot = NextTap()
    private val pair = WindowPair(WindowSnapshot("a", ScreenRect(0, 0, 600, 500), windowId = 1),
        WindowSnapshot("b", ScreenRect(610, 0, 1010, 500), windowId = 2))

    @Test fun observeOnlyQuickTapsFromTheOriginalPressWithoutRestartingTheInterval() {
        assertEquals(265L, quickTapWait(100, 135, 135, 100, 300))
        assertEquals(145L, quickTapWait(100, 135, 255, 100, 300))
        assertEquals(65L, quickTapWait(100, 135, 255, 100, 220))
        assertEquals(0L, quickTapWait(100, 135, 400, 100, 300))
        assertEquals(0L, quickTapWait(100, 201, 201, 100, 300))
        assertEquals(0L, quickTapWait(100, 99, 110, 100, 300))
        assertEquals(265L, quickTapWait(100, 135, 135, 100, 1000))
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
