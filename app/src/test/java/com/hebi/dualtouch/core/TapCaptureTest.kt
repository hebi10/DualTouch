package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class TapCaptureTest {
    private val left = WindowSnapshot("a", ScreenRect(0, 0, 600, 500), windowId = 1)
    private val right = WindowSnapshot("b", ScreenRect(610, 0, 1010, 500), windowId = 2)
    private val pair = WindowPair(left, right)
    private val a = CaptureWindow(1, 0, 1, left.bounds, listOf(left.bounds), true, true, false)
    private val b = a.copy(id = 2, bounds = right.bounds, region = listOf(right.bounds), focused = false)
    private val thumb = b.copy(id = 3, type = 4, app = false, bounds = ScreenRect(0, 0, 70, 70))
    private val edges = listOf(ScreenRect(0, 100, 10, 200))
    private val ok = SafetyAssessment(pair, SafetyIssue.NONE, excludedEdges = edges)
    private val windows = listOf(a, b, thumb)
    private val listen = TapCapture(ok, windows)

    @Test fun approvedAppsCanSwapFocusAndOrderWithoutLosingEdgeExclusions() {
        assertEquals(edges, listen.edgesForListening(pair, windows))
        assertEquals(edges, listen.edgesForListening(pair, listOf(b.copy(focused = true), a.copy(focused = false), thumb)))
        assertNull(listen.edgesForListening(null, windows))
        assertNull(listen.edgesForListening(pair.copy(right = right.copy(packageName = "c")), windows))
        assertNull(TapCapture(ok.copy(issue = SafetyIssue.SENSITIVE_INPUT), windows).edgesForListening(pair, windows))
    }

    @Test fun unchangedHandleBoundsCannotHideAChangeInWhichPaneItCovers() {
        assertNull(listen.edgesForListening(pair, listOf(thumb, a, b)))
        assertNull(listen.edgesForListening(pair, listOf(a, thumb, b)))
        val between = TapCapture(ok, listOf(a, thumb, b))
        assertNull(between.edgesForListening(pair, listOf(b, thumb, a)))
        assertNull(between.edgesForListening(pair, windows))
    }

    @Test fun inputMethodOverlayChangedGeometryOrUnstableFocusRequiresFullRead() {
        for (other in listOf(
            windows + thumb.copy(id = 4), listOf(a, b), listOf(a, a, thumb),
            listOf(a.copy(focused = false), b, thumb), listOf(a, b, thumb.copy(focused = true)),
            listOf(a, b, thumb.copy(blocked = true)), listOf(a, b, thumb.copy(id = -1)),
            listOf(a, b.copy(display = 1), thumb), listOf(a, b.copy(type = 7), thumb),
            listOf(a, b.copy(region = listOf(left.bounds)), thumb),
            listOf(a.copy(bounds = left.bounds.copy(right = 500)), b, thumb),
        )) assertNull(listen.edgesForListening(pair, other))
    }

    @Test fun invalidLayoutCannotApproveItselfEvenWhenBothReadsMatch() {
        for (changed in listOf(b.copy(id = 4), b.copy(blocked = true), b.copy(region = emptyList()),
            b.copy(display = 1), b.copy(bounds = left.bounds), b.copy(app = false))) {
            val same = listOf(a, changed, thumb)
            assertNull(TapCapture(ok, same).edgesForListening(pair, same))
        }
    }
}
