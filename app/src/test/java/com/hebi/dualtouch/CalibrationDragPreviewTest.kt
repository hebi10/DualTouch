package com.hebi.dualtouch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationDragPreviewTest {
    @Test fun dragMovesReuseTheLayoutReadUntilTrackingStops() {
        var layoutReads = 0
        val preview = CalibrationDragPreview(isCurrent = { true }, verifyLayout = {
            layoutReads++
            true
        })

        preview.startTracking()
        repeat(10) { assertTrue(preview.allowUpdate()) }
        assertEquals(1, layoutReads)

        preview.stopTracking()
        assertTrue(preview.allowUpdate())
        assertTrue(preview.allowUpdate())
        assertEquals(3, layoutReads)
    }

    @Test fun cancelledCalibrationCannotReuseItsPreviouslyVerifiedDrag() {
        var isCurrent = true
        val preview = CalibrationDragPreview(isCurrent = { isCurrent }, verifyLayout = { true })

        preview.startTracking()
        assertTrue(preview.allowUpdate())
        isCurrent = false
        assertFalse(preview.allowUpdate())
    }

    @Test fun rejectedLayoutCannotStartPreviewAndNextDragIsCheckedAgain() {
        var layoutAllowed = false
        val preview = CalibrationDragPreview(isCurrent = { true }, verifyLayout = { layoutAllowed })

        preview.startTracking()
        assertFalse(preview.allowUpdate())
        layoutAllowed = true
        assertFalse(preview.allowUpdate())

        preview.stopTracking()
        preview.startTracking()
        assertTrue(preview.allowUpdate())
    }
}
