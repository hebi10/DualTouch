package com.hebi.dualtouch

import com.hebi.dualtouch.core.ApprovalTiming
import com.hebi.dualtouch.core.ConnectionDiagnostics
import com.hebi.dualtouch.core.ConnectionStage
import com.hebi.dualtouch.core.InspectionBreakdown
import com.hebi.dualtouch.core.ExtraAppWindowBlockReason
import com.hebi.dualtouch.core.ExtraAppWindowDetails
import com.hebi.dualtouch.core.SafetyAssessment
import com.hebi.dualtouch.core.SafetyIssue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionFeedbackTest {
    private val diagnostics = ConnectionDiagnostics(
        stage = ConnectionStage.SEARCH, elapsedMs = 47L, appWindows = 3, focusedApps = 1,
        timedOut = false, unknownOverlayOwner = false, confirmedForeignOverlay = false,
    )

    @Test fun inspectionSummaryDoesNotDependOnBlockedWindowDetails() {
        val problem = SafetyAssessment(null, SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
        assertNull(connectionInspectionSummary(problem))
        for ((stage, label) in listOf(
            ConnectionStage.SEARCH to "첫 검색",
            ConnectionStage.REFRESH to "재검색",
            ConnectionStage.APPROVAL to "연결 승인",
            ConnectionStage.START to "실행",
        )) {
            val details = problem.copy(diagnostics = diagnostics.copy(stage = stage))
            assertEquals("$label 47ms · 앱 창 3개 · 포커스 1개", connectionInspectionSummary(details))
        }
    }

    @Test fun failedReadAndZeroWindowsHaveDifferentFeedback() {
        val problem = SafetyAssessment(null, SafetyIssue.INPUT_INSPECTION_INCOMPLETE)
        val failed = problem.copy(diagnostics = diagnostics.copy(appWindows = -1, focusedApps = -1))
        val empty = problem.copy(diagnostics = diagnostics.copy(appWindows = 0, focusedApps = 0))
        assertEquals("첫 검색 47ms · 창 목록 확인 불가", connectionInspectionSummary(failed))
        assertEquals("첫 검색 47ms · 앱 창 0개 · 포커스 0개", connectionInspectionSummary(empty))
    }

    @Test fun inspectionTimeoutExplainsMissingIdentityWithoutReplacingKnownBlockers() {
        val problem = SafetyAssessment(null, SafetyIssue.EXTRA_APPLICATION_WINDOWS,
            extraAppWindows = ExtraAppWindowDetails(3, 2, 1, ExtraAppWindowBlockReason.WINDOW_IDENTITY_UNVERIFIED),
            diagnostics = diagnostics.copy(elapsedMs = 560, timedOut = true))
        assertTrue(requireNotNull(extraAppWindowGuidance(problem)).contains("검사 시간이 초과"))
        assertTrue(requireNotNull(connectionInspectionSummary(problem)).contains("560ms · 시간 초과"))
        val unresolved = problem.copy(diagnostics = diagnostics)
        assertFalse(requireNotNull(extraAppWindowGuidance(unresolved)).contains("시간"))
        val external = problem.copy(extraAppWindows =
            ExtraAppWindowDetails(3, 3, 0, ExtraAppWindowBlockReason.UNRELATED_APP_WINDOW))
        assertTrue(requireNotNull(extraAppWindowGuidance(external)).contains("표시된 차단 창을 닫고"))
    }

    @Test fun overlayOwnerMustBeConfirmedBeforeAskingToCloseAnotherApp() {
        val unknown = SafetyAssessment(null, SafetyIssue.ACCESSIBILITY_OVERLAY,
            diagnostics = diagnostics.copy(unknownOverlayOwner = true))
        assertTrue(overlayGuidance(unknown).contains("플로팅 창이 어느 앱에 속하는지"))
        assertFalse(overlayGuidance(unknown).contains("다른 앱"))
        for (alsoUnknown in listOf(false, true)) {
            val foreign = unknown.copy(diagnostics = diagnostics.copy(
                unknownOverlayOwner = alsoUnknown, confirmedForeignOverlay = true))
            assertTrue(overlayGuidance(foreign).contains("다른 접근성 오버레이가 있어"))
        }
    }

    @Test fun repeatedFailureShowsLatestTimeAndPreservesDistinctStages() {
        val problem = SafetyAssessment(null, SafetyIssue.NO_FOCUSED_TARGET, diagnostics = diagnostics)
        val prior = PairFailureNotice("현재 검색", problem)
        val later = problem.copy(diagnostics = diagnostics.copy(elapsedMs = 100))
        assertEquals(later, pairFailureNotices(later, prior).single().assessment)
        val approval = PairFailureNotice("직전 연결 승인 실패",
            problem.copy(diagnostics = diagnostics.copy(stage = ConnectionStage.APPROVAL)))
        assertEquals(listOf(later, approval.assessment), pairFailureNotices(later, approval).map { it.assessment })
    }

    @Test fun approvalDistinguishesChangingScreensFromIncompleteAndSlowChecks() {
        val result = SafetyAssessment(null, SafetyIssue.APPROVAL_SCREEN_CHANGED,
            diagnostics = diagnostics.copy(stage = ConnectionStage.APPROVAL, freshReads = 2))
        assertTrue(requireNotNull(connectionInspectionSummary(result)).contains("재검사 2회"))
        assertFalse(shouldRefreshPairSearch(result))
        val late = result.copy(diagnostics = diagnostics.copy(stage = ConnectionStage.APPROVAL,
            elapsedMs = 515, timedOut = true, approvalTiming = ApprovalTiming(16, 484, 15)))
        assertTrue(requireNotNull(connectionInspectionSummary(late))
            .contains("검사 대기 16ms · 검사 484ms · 결과 전달 15ms"))
    }

    @Test fun diagnosticsSeparateSlowIdentificationFromPartialTreeScans() {
        val work = InspectionBreakdown(10, 1397, 0, 0, 0, 0)
        val slow = SafetyAssessment(null, SafetyIssue.INPUT_INSPECTION_TIMEOUT,
            diagnostics = diagnostics.copy(breakdown = work, elapsedMs = 1408, timedOut = true))
        val first = requireNotNull(connectionInspectionSummary(slow))
        assertTrue(first.contains("앱 확인 1397ms"))
        assertFalse(first.contains("화면 검사"))
        val partial = slow.copy(diagnostics = diagnostics.copy(stage = ConnectionStage.APPROVAL,
            breakdown = InspectionBreakdown(3, 4, 1, 30, 637, 2)))
        val detail = requireNotNull(connectionInspectionSummary(partial))
        assertTrue(detail.contains("화면 검사 30ms · 637개 확인 · 2개 읽기 실패"))
        assertEquals(1, pairFailureNotices(slow,
            PairFailureNotice("직전 검색", slow.copy(diagnostics = diagnostics.copy(
                breakdown = work.copy(appRootMs = 780), timedOut = true)))).size)
    }
}
