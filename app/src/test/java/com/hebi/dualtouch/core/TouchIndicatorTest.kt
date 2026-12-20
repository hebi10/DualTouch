package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class TouchIndicatorTest {
    @Test fun staleCallbacksCannotChangeANewerTouch() {
        val state = TouchIndicator()
        val first = state.begin()
        val point = TapPoint(101.7f, 220.4f)
        assertEquals(TapPoint(102f, 220f), state.update(first, point, false)?.point)
        assertTrue(state.update(first, point, true)!!.confirmed)
        val second = state.begin()
        assertNull(state.update(first, point, true))
        assertFalse(state.clear(first))
        assertNotNull(state.update(second, point, false))
        assertTrue(state.clear(second))
        assertNull(state.update(second, point, true))
    }
}
