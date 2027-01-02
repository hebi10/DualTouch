package com.hebi.dualtouch.core

import org.junit.Assert.*
import org.junit.Test

class ThumbUiStateTest {
    @Test fun directionFollowsTheCurrentApprovalAndSourceInBothLayouts() {
        assertEquals("위쪽 조작 → 아래쪽 전달", SplitOrientation.VERTICAL.directionLabel(TouchSide.LEFT))
        assertEquals("아래쪽 조작 → 위쪽 전달", SplitOrientation.VERTICAL.directionLabel(TouchSide.RIGHT))
        assertEquals("왼쪽 조작 → 오른쪽 전달", SplitOrientation.HORIZONTAL.directionLabel(TouchSide.LEFT))
        assertEquals("오른쪽 조작 → 왼쪽 전달", SplitOrientation.HORIZONTAL.directionLabel(TouchSide.RIGHT))
    }

    private fun state(connected: Boolean = true, running: Boolean = true,
                      processing: Boolean = false, paused: Boolean = false,
                      calibrating: Boolean = false, issue: SafetyIssue? = null,
                      now: Long = 1000L, deadline: Long = 21000L, runExpired: Boolean = false) =
        ThumbUiState.resolve(connected, running, processing, paused, calibrating, issue, deadline, now, runExpired)

    @Test fun temporaryInterruptionOffersManualResumeOnlyWithLiveApproval() {
        val issue = SafetyIssue.TEMPORARY_INTERRUPTION
        val held = state(running = false, issue = issue)
        assertEquals(ThumbStatus.RETRY, held.status)
        assertEquals(InputRecovery.RETRY_SAME_PAIR, held.recovery)
        assertTrue(held.description.contains("두 앱 연결 유지 중"))
        assertTrue(held.description.contains("연결 후 실행"))
        val disconnected = state(false, false, issue = issue)
        assertEquals(InputRecovery.RECONNECT_PAIR, disconnected.recovery)
        assertFalse(disconnected.description.contains("연결 유지"))
    }

    @Test fun iconsKeepReadyBlockedAndFinishingDistinctEvenWithTheSameShortLabel() {
        assertEquals(ThumbStatus.CONNECT, state(connected = false, running = false).status)
        assertEquals(ThumbStatus.READY, state(running = false).status)
        assertEquals(ThumbStatus.RETRY, state(running = false, issue = SafetyIssue.KEYBOARD).status)
        assertEquals(ThumbStatus.WAITING, state(running = false, processing = true).status)
        assertEquals(ThumbStatus.EXPIRED, state(now = 21000L).status)
        assertEquals(ThumbStatus.ERROR, state(running = false, issue = SafetyIssue.PAIR_CHANGED).status)
        assertEquals(ThumbStatus.CALIBRATING, state(running = false, calibrating = true).status)
        assertEquals(ThumbStatus.PROCESSING, state(processing = true).status)
        assertEquals(ThumbStatus.PAUSED, state(paused = true).status)
    }

    @Test fun timedRingTracksTheSessionWhileTheMenuAndSpokenLabelKeepTheirPrecision() {
        fun timed(now: Long, processing: Boolean = false, paused: Boolean = false) =
            ThumbUiState.resolve(true, true, processing, paused, false, null,
                601000L, now, durationSeconds = 600)

        assertEquals(1f, timed(1000L).remainingFraction)
        val half = timed(301000L)
        assertEquals(ThumbStatus.RUNNING, half.status)
        assertEquals(0.5f, half.remainingFraction)
        assertEquals("300초", half.label)
        assertTrue(half.description.contains("300초"))
        assertEquals(0.5f, timed(301000L, processing = true).remainingFraction)
        assertEquals(0.5f, timed(301000L, paused = true).remainingFraction)
        assertNull(timed(601000L).remainingFraction)
        val unlimited = ThumbUiState.resolve(true, true, false, false, false, null,
            -1L, 1_000L, durationSeconds = 20)
        assertNull(unlimited.remainingFraction)
        assertEquals(ThumbStatus.RUNNING, unlimited.status)
    }

    @Test fun visibleCountdownOnlySignalsAnAvailableInputChannel() {
        val ready = state()
        for (busy in listOf(state(processing = true), state(paused = true))) {
            assertNotEquals(ready.label, busy.label)
            assertFalse(busy.label.endsWith("초"))
            assertFalse(busy.canRetry)
        }
    }

    @Test fun countdownUsesDeadlineAndNeverDisplaysNegativeTime() {
        assertEquals(20, ThumbUiState.remainingSeconds(21000L, 1000L))
        assertEquals(1, ThumbUiState.remainingSeconds(21000L, 20999L))
        assertEquals(0, ThumbUiState.remainingSeconds(21000L, 21000L))
        assertEquals(0, ThumbUiState.remainingSeconds(21000L, 22000L))
    }

    @Test fun unlimitedRunHasNoCountdownAndRequiresAnActiveSession() {
        for (now in listOf(1_000L, 22_000L, 1_801_000L)) {
            val active = state(now = now, deadline = -1L)
            assertEquals("실행 중", active.label)
            assertTrue(active.description.contains("시간 제한 없음"))
            assertTrue(active.description.contains("볼륨 아래"))
            assertFalse(active.canRetry)
        }
        assertEquals("대기", state(running = false, deadline = -1L).label)
        assertEquals("대기", state(deadline = 0L).label)
        assertEquals("대기", state(deadline = -2L).label)
    }

    @Test fun unlimitedRunStillShowsProcessingAndPauseWithoutAnElapsedTimer() {
        val processing = state(processing = true, deadline = -1L)
        val paused = state(paused = true, deadline = -1L)
        assertEquals("처리 중", processing.label)
        assertEquals("일시 정지", paused.label)
        for (busy in listOf(processing, paused)) {
            assertFalse(busy.description.contains("0초"))
            assertFalse(busy.description.contains("숫자"))
            assertFalse(busy.canRetry)
        }
    }

    @Test fun spokenCountdownMatchesTheExactSecondsInTheMenuAcrossMinuteBoundaries() {
        assertEquals(600, ThumbUiState.remainingSeconds(601_000L, 1_000L))
        assertEquals("600초", state(deadline = 601_000L).label)
        assertEquals("300초", state(deadline = 301_000L).label)
        assertEquals("60초", state(deadline = 61_000L).label)
        val partialMinute = state(deadline = 61_001L)
        assertEquals("61초", partialMinute.label)
        assertTrue(partialMinute.description.contains("61초"))
        assertEquals("59초", state(deadline = 60_000L).label)
        assertEquals("1초", state(deadline = 601_000L, now = 600_999L).label)
        val expired = state(deadline = 601_000L, now = 601_000L)
        assertEquals("대기", expired.label)
        assertFalse(expired.description.contains("20초"))
        assertTrue(expired.canRetry)
    }

    @Test fun distinguishesConnectionAndRunningWithoutMisleadingAtExpiry() {
        assertEquals("연결", state(connected = false, running = false).label)
        assertEquals("대기", state(running = false).label)
        assertEquals("20초", state().label)
        assertEquals("대기", state(now = 21000L).label)
    }

    @Test fun countdownExpiryOffersManualRestartInsteadOfGenericReadyState() {
        val expired = state(now = 21000L)
        assertTrue(expired.description.contains("실행 시간이 끝났습니다"))
        assertTrue(expired.description.contains("연결 후 실행"))
        assertTrue(expired.canRetry)
        assertTrue(homeNextStep(true, true, true, InteractionPhase.READY, expired).contains("연결 후 실행"))
        val processingAtDeadline = state(processing = true, now = 21000L)
        assertTrue(processingAtDeadline.description.contains("종료 대기"))
        assertFalse(processingAtDeadline.canRetry)
    }

    @Test fun recoveryFromMissingAndroidCallbackOverridesWaitingAndHiddenControl() {
        val recovery = state(connected = false, running = false, processing = true,
            issue = SafetyIssue.INPUT_RECOVERY_REQUIRED)
        assertEquals(InputRecovery.ACCESSIBILITY_SETTINGS, recovery.recovery)
        assertTrue(homeNextStep(true, false, false, InteractionPhase.OFF, recovery).contains("껐다 켜고"))
        assertFalse(recovery.canRetry)

        val waiting = state(connected = false, running = false, processing = true)
        assertEquals(InputRecovery.WAIT_FOR_ANDROID, waiting.recovery)
        assertTrue(homeNextStep(true, false, false, InteractionPhase.OFF, waiting).contains("기다려"))

        val changed = state(connected = false, running = false, issue = SafetyIssue.PAIR_CHANGED)
        assertEquals(InputRecovery.RECONNECT_PAIR, changed.recovery)
        assertTrue(homeNextStep(true, false, false, InteractionPhase.OFF, changed).contains("다시 연결"))
        assertEquals(InputRecovery.RETRY_SAME_PAIR,
            state(running = false, issue = SafetyIssue.KEYBOARD).recovery)
    }

    @Test fun reconnectionNamesTheSplitScreenAndTheExactFloatingMenu() {
        val changed = state(connected = false, running = false, issue = SafetyIssue.PAIR_CHANGED)
        val visible = homeNextStep(true, true, false, InteractionPhase.WAITING, changed)
        val hidden = homeNextStep(true, false, false, InteractionPhase.OFF, changed)

        for (guidance in listOf(visible, hidden)) {
            assertTrue(guidance.contains("두 앱을 Android 분할 화면으로"))
            assertTrue(guidance.contains("좌우 선택과 앱 연결"))
            assertTrue(guidance.contains("상하 선택과 앱 연결"))
        }
        assertTrue(hidden.startsWith("플로팅 표시를 눌러"))
    }

    @Test fun expiredSessionStaysStoppedAfterTheDeadlineIsCleared() {
        val expired = state(running = false, deadline = 0L, runExpired = true)
        assertEquals("대기", expired.label)
        assertTrue(expired.description.contains("실행 시간이 끝났습니다"))
        assertFalse(expired.description.contains("20초"))
        val processing = state(running = false, processing = true, deadline = 0L, runExpired = true)
        assertTrue(processing.description.contains("종료 대기"))
        assertFalse(processing.canRetry)
        val disconnected = state(connected = false, running = false, deadline = 0L, runExpired = true)
        assertEquals("연결", disconnected.label)
        assertFalse(disconnected.canRetry)
    }

    @Test fun changedPairGuidesReconnectionAndDisplayMessageIncludesBothSplitOrientations() {
        val changed = state(connected = false, running = false, issue = SafetyIssue.PAIR_CHANGED)
        assertTrue(changed.description.contains("다시 연결"))
        assertFalse(changed.canRetry)
        val display = WindowSafetyPolicy.message(SafetyIssue.UNSUPPORTED_DISPLAY)
        assertTrue(display.contains("좌우"))
        assertTrue(display.contains("상하"))
    }

    @Test fun indicatesPausedProcessingCalibrationAndSafetyError() {
        assertTrue(state(paused = true).description.contains("일시 중지"))
        assertTrue(state(processing = true).description.contains("터치 처리"))
        assertTrue(state(running = false, processing = true).description.contains("종료 대기"))
        assertEquals("보정", state(calibrating = true, running = false).label)
        assertEquals("오류", state(running = false, issue = SafetyIssue.PAIR_CHANGED).label)
    }

    @Test fun transientIssuesOnTheApprovedPairAskForExplicitExecution() {
        val keyboard = state(running = false, issue = SafetyIssue.KEYBOARD)
        val incomplete = state(running = false, issue = SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
        val timeout = state(running = false, issue = SafetyIssue.INPUT_INSPECTION_TIMEOUT)
        for (retry in listOf(keyboard, incomplete, timeout)) {
            assertEquals("대기", retry.label)
            assertTrue(retry.canRetry)
            assertTrue(retry.description.contains("연결 후 실행"))
            assertFalse(retry.description.contains("다시 연결"))
            assertTrue(homeNextStep(true, true, true, InteractionPhase.PAUSED, retry)
                .contains("연결 후 실행"))
        }
        assertTrue(keyboard.description.contains("키보드를 닫고"))
        assertTrue(incomplete.description.contains("입력 포커스"))
        assertTrue(timeout.description.contains("시간이 초과"))
    }

    @Test fun unapprovedPairAndHardFailuresRemainErrors() {
        val hardFailures = listOf(
            state(connected = false, running = false, issue = SafetyIssue.KEYBOARD),
            state(running = false, issue = SafetyIssue.PAIR_CHANGED),
            state(running = false, issue = SafetyIssue.SENSITIVE_INPUT),
        )
        for (error in hardFailures) {
            assertEquals("오류", error.label)
            assertFalse(error.canRetry)
        }
    }

    @Test fun explicitZeroCalibrationIsStillSavedOnlyForCurrentPairAndDirection() {
        val pair = WindowPair(
            WindowSnapshot("a", ScreenRect(0, 0, 100, 100), windowId = 1),
            WindowSnapshot("b", ScreenRect(110, 0, 210, 100), windowId = 2),
        )
        val calibration = PairCalibration()
        calibration.setPair(pair)
        assertFalse(calibration.hasSaved(pair, TouchSide.LEFT))
        assertTrue(calibration.save(pair, TouchSide.LEFT, CalibrationOffset.ZERO))
        assertTrue(calibration.hasSaved(pair, TouchSide.LEFT))
        assertFalse(calibration.hasSaved(pair, TouchSide.RIGHT))
        calibration.reset(pair, TouchSide.LEFT)
        assertFalse(calibration.hasSaved(pair, TouchSide.LEFT))
        calibration.save(pair, TouchSide.LEFT, CalibrationOffset.ZERO)
        calibration.setPair(null)
        assertFalse(calibration.hasSaved(pair, TouchSide.LEFT))
    }
    @Test fun homeGuidanceDoesNotSuggestStartingWhenRunningOrBlocked() {
        fun guidance(phase: InteractionPhase?, state: ThumbUiState?) =
            homeNextStep(true, true, true, phase, state)
        assertTrue(guidance(InteractionPhase.ACTIVE, state()).contains("중지"))
        assertTrue(guidance(InteractionPhase.PAUSED, state(paused = true)).contains("일시 중지"))
        assertTrue(guidance(InteractionPhase.READY, state(running = false, issue = SafetyIssue.PAIR_CHANGED)).contains("중지 사유"))
        assertTrue(guidance(InteractionPhase.PAUSED, state(calibrating = true, running = false)).contains("저장하거나 취소"))
        assertTrue(guidance(InteractionPhase.READY, state(running = false, processing = true)).contains("끝날 때까지"))
    }

    @Test fun homeGuidancePrioritizesPermissionAndRealConnection() {
        assertEquals("접근성 권한을 설정해 주세요.",
            homeNextStep(false, true, true, InteractionPhase.ACTIVE, state()))
        assertEquals("플로팅 표시를 눌러 플로팅 버튼을 열어 주세요.",
            homeNextStep(true, false, false, InteractionPhase.OFF, null))
        assertEquals("두 앱을 분할한 뒤 플로팅 버튼에서 연결하세요.",
            homeNextStep(true, true, false, InteractionPhase.WAITING, state(connected = false, running = false)))
        val ready = homeNextStep(true, true, true, InteractionPhase.READY, state(running = false))
        assertTrue(ready.contains("연결 후 실행"))
        assertTrue(ready.contains("영점 조절"))
    }
}
