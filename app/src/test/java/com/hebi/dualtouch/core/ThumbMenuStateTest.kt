package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class ThumbMenuStateTest {
    private val pair = WindowPair(
        WindowSnapshot("a", ScreenRect(0, 0, 100, 200), windowId = 1),
        WindowSnapshot("b", ScreenRect(110, 0, 210, 200), windowId = 2),
    )
    private val ready = ThumbMenuState(pair, TouchSide.LEFT, pair.orientation, running = false,
        recovery = null, searching = false)

    @Test fun firstActionConnectsInTheKnownOrientationOnly() {
        val first = ready.copy(pair = null, orientation = null)
        for (layout in listOf(first, first.copy(orientation = SplitOrientation.HORIZONTAL))) {
            assertEquals(ThumbMenuAction.CONNECT, layout.action)
            assertEquals("좌우 선택과 앱 연결", layout.label)
            assertTrue(layout.enabled)
            assertNull(layout.direction)
        }
        val vertical = first.copy(orientation = SplitOrientation.VERTICAL)
        assertEquals(ThumbMenuAction.CONNECT, vertical.action)
        assertEquals("상하 선택과 앱 연결", vertical.label)
    }

    @Test fun searchCancelAndApprovalRequireFreshClicks() {
        val menu = ThumbMenuActions()
        val first = ready.copy(pair = null)
        assertTrue(menu.show(first))
        assertTrue(menu.consume(first, first))
        assertFalse(menu.consume(first, first))
        val searching = first.copy(searching = true)
        assertTrue(menu.show(searching))
        assertFalse(menu.consume(searching, searching))
        val retry = first.copy()
        assertTrue(menu.show(retry))
        assertFalse(menu.consume(first, retry))
        assertTrue(menu.consume(retry, retry))
        assertTrue(menu.show(ready))
        assertEquals(ThumbMenuAction.START, ready.action)
        assertEquals("연결 후 실행", ready.label)
        assertEquals("왼쪽 직접 → 오른쪽 자동", ready.direction)
        assertFalse(menu.consume(retry, ready))
        assertTrue(menu.consume(ready, ready))
        assertFalse(menu.consume(ready, ready))
    }

    @Test fun stopAndExpiryCannotTurnAnOldClickIntoRestart() {
        val menu = ThumbMenuActions()
        val running = ready.copy(running = true)
        assertTrue(menu.show(running))
        assertEquals(ThumbMenuAction.STOP, running.action)
        assertEquals("중지", running.label)
        assertEquals("왼쪽 직접 → 오른쪽 자동", running.direction)
        assertFalse(menu.consume(running, ready))
        assertTrue(menu.show(ready))
        assertFalse(menu.consume(running, ready))
        assertEquals(ThumbMenuAction.START, ready.action)
        assertTrue(menu.consume(ready, ready))
        val expired = ready.copy(recovery = InputRecovery.RETRY_SAME_PAIR)
        assertEquals(ThumbMenuAction.START, expired.action)
        assertTrue(expired.enabled)
    }

    @Test fun oldWindowDirectionAndClosedMenusCannotStartEvenAfterReapproval() {
        val menu = ThumbMenuActions()
        assertTrue(menu.show(ready))
        assertFalse(menu.show(ready.copy()))
        val changed = pair.copy(right = pair.right.copy(windowId = 3))
        assertFalse(menu.consume(ready, ready.copy(pair = changed)))
        assertFalse(menu.consume(ready, ready.copy(side = TouchSide.RIGHT)))
        assertFalse(menu.consume(ready, ready.copy(pair = null)))
        menu.clear()
        assertFalse(menu.consume(ready, ready))
        val reapproved = ready.copy()
        assertTrue(menu.show(reapproved))
        assertFalse(menu.consume(ready, reapproved))
        assertTrue(menu.consume(reapproved, reapproved.copy()))
    }

    @Test fun recoveryOverridesAnyStaleApproval() {
        val reconnect = ready.copy(recovery = InputRecovery.RECONNECT_PAIR)
        assertEquals(ThumbMenuAction.CONNECT, reconnect.action)
        assertNull(reconnect.direction)
        val wait = ready.copy(recovery = InputRecovery.WAIT_FOR_ANDROID)
        assertFalse(wait.enabled)
        assertNull(wait.direction)
        val settings = ready.copy(recovery = InputRecovery.ACCESSIBILITY_SETTINGS)
        assertEquals(ThumbMenuAction.SETTINGS, settings.action)
        assertTrue(settings.enabled)
        assertNull(settings.direction)
    }

    @Test fun changingTheNextDurationRequiresTheNewMenuAction() {
        val menu = ThumbMenuActions()
        assertTrue(menu.show(ready))
        val timed = ready.copy(durationSeconds = 20)
        assertFalse(menu.consume(ready, timed))
        assertTrue(menu.show(timed))
        assertTrue(menu.consume(timed, timed))
    }

    @Test fun delayedModePreservesTimeAndRunStatusWithoutChangingIdleOrRealtime() {
        for (label in listOf("실행 중", "19초", "5분")) {
            val active = ThumbUiState(label, "실행 중 · 남은 시간 19초")
            val delayed = active.withDragMode(running = true, delayed = true)
            assertEquals("$label\n지연", delayed.label)
            assertTrue(delayed.description.startsWith(active.description))
            assertTrue(delayed.description.contains("지연 방식"))
            assertEquals(active, active.withDragMode(running = true, delayed = false))
        }
        val idle = ThumbUiState("대기", "연결됨 · 실행 대기")
        assertEquals(idle, idle.withDragMode(running = false, delayed = true))
    }
}
