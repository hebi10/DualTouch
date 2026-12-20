package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class DragDispatcherTest {
    @Test fun liveSelectionOnlyBeforeTheFirstSubmission() {
        val d = DragDispatcher()
        assertTrue(d.canReplay)
        assertTrue(d.beginLive())
        assertFalse(d.canReplay)
        d.reject()
        assertFalse(d.canReplay)
        assertFalse(d.beginLive())
    }

    @Test fun acceptsOnlyOneReleaseAndNeverRetriesAPartialDispatch() {
        val d = DragDispatcher()
        assertTrue(d.beginReplay())
        assertFalse(d.beginReplay())
        assertFalse(d.beginLive())
        assertFalse(d.canReplay)
    }

    @Test fun relativeAmountAndSeekProgressMatchEachWindow() {
        assertEquals(0.25f, scrollFraction(-50f, 200), .001f)
        assertEquals(0f, scrollFraction(30f, 0), .001f)
        assertEquals(75f, sliderValue(0.75f, 0f, 100f, false), 0f)
        assertEquals(25f, sliderValue(0.75f, 0f, 100f, true), 0f)
    }
}
