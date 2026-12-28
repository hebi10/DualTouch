package com.hebi.dualtouch

import com.hebi.dualtouch.core.AppPairPolicy
import com.hebi.dualtouch.core.BlockedWindowArea
import com.hebi.dualtouch.core.BlockedWindowDetail
import com.hebi.dualtouch.core.ObservedWindow
import com.hebi.dualtouch.core.ScreenRect
import com.hebi.dualtouch.core.SplitWorkArea
import com.hebi.dualtouch.core.WindowLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowDiagnosticTextTest {
    private val display = ScreenRect(0, 0, 1968, 2184)
    private val work = SplitWorkArea(display, display.copy(top = 63), 63)
    private val panes = listOf(display.copy(right = 976), display.copy(left = 992)).mapIndexed { i, box ->
        ObservedWindow(WindowLayer.APPLICATION, "sample.app", box, focused = i == 0,
            windowId = 4001 + i, zOrder = 3, touchableRegion = listOf(box))
    }

    @Test fun reportedOverlapAndTestedHeightRemainDistinctWhenBarsAreVisible() {
        // Simulated display density and insets. Only the lower 148 pixels enter the caption check.
        val controls = panes.mapIndexed { i, pane ->
            val box = pane.bounds.copy(bottom = 211)
            ObservedWindow(WindowLayer.WINDOW_CONTROL, null, box, windowId = 9001 + i,
                platformType = 7, zOrder = 5, touchableRegion = listOf(box))
        }
        val result = AppPairPolicy.discover(panes + controls, "controller", work)
        assertFalse(result.allowed)
        val rows = requireNotNull(result.blockedWindows).windows
        assertEquals(2, rows.size)
        for ((index, row) in rows.withIndex()) {
            val message = requireNotNull(row.caption).reasonText()
            assertTrue(message.contains("148px") && message.contains("147px"))
            val report = requireNotNull(row.overlapLabel())
            assertTrue(report.contains(if (index == 0) "왼쪽 앱보다 앞" else "오른쪽 앱보다 앞"))
            assertTrue(report.contains("상단 전체 폭") && report.contains("976×211px"))
            assertTrue(report.contains("검사 범위 976×148px"))
            assertTrue(report.contains("일반 126px") && report.contains("한 쌍 147px"))
            assertFalse(listOf("sample.app", "4001", "4002", "9001", "9002", "ScreenRect").any { it in report })
        }
    }

    @Test fun extraAppLayerIsIndependentOfWhetherAppTouchRegionsIntersect() {
        val box = ScreenRect(118, 621, 134, 669)
        val store = ObservedWindow(WindowLayer.APPLICATION, "com.android.vending", box, windowId = 8187,
            zOrder = 3, touchableRegion = listOf(box))
        val left = panes.first().bounds
        val hole = listOf(left.copy(bottom = 621), left.copy(top = 669))
        fun report(app: ObservedWindow, layer: Int): String {
            val result = AppPairPolicy.discover(listOf(app, panes.last(), store.copy(zOrder = layer)), "controller", work)
            assertFalse(result.allowed)
            return requireNotNull(requireNotNull(result.blockedWindows).windows.single { it.unrelatedAppWindow }.overlapLabel())
        }
        assertTrue(report(panes.first(), 3).contains("왼쪽 앱과 같은 순서 · 터치 영역 겹침"))
        val separated = report(panes.first().copy(touchableRegion = hole), 5)
        assertTrue(separated.contains("왼쪽 앱보다 앞 · 터치 영역 분리"))
        assertTrue(separated.contains("앱 안쪽 · 16×48px"))
        assertFalse(listOf("118", "621", "8187", "com.android.vending").any { it in separated })
        assertTrue(report(panes.first().copy(touchableRegion = null), 2).contains("왼쪽 앱보다 뒤 · 터치 영역 미확인"))
        assertEquals(null, BlockedWindowDetail(1, null, BlockedWindowArea.UNDETERMINED).overlapLabel())
    }
}
