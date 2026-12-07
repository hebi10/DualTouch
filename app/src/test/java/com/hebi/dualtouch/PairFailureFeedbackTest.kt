package com.hebi.dualtouch

import com.hebi.dualtouch.core.BlockedWindowArea
import com.hebi.dualtouch.core.BlockedWindowDetail
import com.hebi.dualtouch.core.BlockedWindowsDetails
import com.hebi.dualtouch.core.SafetyAssessment
import com.hebi.dualtouch.core.SafetyIssue
import com.hebi.dualtouch.core.SamsungWindowBlockReason
import com.hebi.dualtouch.core.ScreenRect
import com.hebi.dualtouch.core.WindowPair
import com.hebi.dualtouch.core.WindowSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairFailureFeedbackTest {
    @Test fun extraAppWindowsReportOwnersEvenWhenTheOtherPaneIsOnTop() {
        val left = BlockedWindowDetail(1, "probe.left", BlockedWindowArea.UNDETERMINED)
        val right = BlockedWindowDetail(1, "probe.right", BlockedWindowArea.UNDETERMINED)
        for (windows in listOf(listOf(right, left, left), listOf(left, left, right))) {
            val assessment = SafetyAssessment(null, SafetyIssue.EXTRA_APPLICATION_WINDOWS,
                blockedWindows = BlockedWindowsDetails(3, windows))
            val summary = blockedWindowSummary(assessment) { if (it == "probe.left") "왼쪽 앱" else "오른쪽 앱" }
            assertTrue(summary.lineSequence().contains("왼쪽 앱 2개"))
            assertTrue(summary.lineSequence().contains("오른쪽 앱 1개"))
            assertTrue(summary.contains("위치 확인 불가"))
        }
    }

    @Test fun partialOwnerCountsIdentifyTheirSampleAndKeepUnknownWindowsSeparate() {
        val unknown = BlockedWindowDetail(1, null, BlockedWindowArea.UNDETERMINED)
        val known = BlockedWindowDetail(1, "probe.left", BlockedWindowArea.UNDETERMINED)
        val assessment = SafetyAssessment(null, SafetyIssue.EXTRA_APPLICATION_WINDOWS,
            blockedWindows = BlockedWindowsDetails(8, listOf(known, known, known, known, unknown, unknown)))
        val summary = blockedWindowSummary(assessment) { "왼쪽 앱" }

        assertTrue(summary.contains("전체 8개 중 6개 기준"))
        assertTrue(summary.lineSequence().contains("왼쪽 앱 4개"))
        assertTrue(summary.lineSequence().contains("소속 앱 확인 불가 2개"))
    }

    @Test fun firstPanelShowsTheObservedTypeOwnerAndSide() {
        val blocked = BlockedWindowsDetails(1, listOf(BlockedWindowDetail(3, "system.example", BlockedWindowArea.TOP)))
        val summary = blockedWindowSummary(SafetyAssessment(null, SafetyIssue.COVERED_BY_SYSTEM, blockedWindows = blocked)) {
            if (it == "system.example") "시스템 도구" else it
        }

        assertTrue(summary.contains("시스템 창"))
        assertTrue(summary.contains("시스템 도구"))
        assertTrue(summary.contains("위쪽 앱 영역과 겹침"))
    }

    @Test fun firstPanelShowsTheSafetyCheckFailureEvenWhenTheAppNameIsKnown() {
        val window = BlockedWindowDetail(-1, "com.sec.android.app.launcher", BlockedWindowArea.BOTH,
            samsungReason = SamsungWindowBlockReason.OWNER_WINDOW_MISMATCH)
        val assessment = SafetyAssessment(null, SafetyIssue.UNKNOWN_WINDOW,
            blockedWindows = BlockedWindowsDetails(1, listOf(window)))

        val summary = blockedWindowSummary(assessment) { "One UI 홈" }

        assertTrue(summary.contains("One UI 홈"))
        assertTrue(summary.contains("다른 창의 정보"))
    }

    @Test fun unknownOwnerAndAreaAreShownWithoutGuessing() {
        val blocked = BlockedWindowsDetails(2, listOf(BlockedWindowDetail(99, null, BlockedWindowArea.UNDETERMINED)))
        val summary = blockedWindowSummary(SafetyAssessment(null, SafetyIssue.UNKNOWN_WINDOW, blockedWindows = blocked)) {
            error("Owner is unknown")
        }

        assertTrue(summary.contains("99"))
        assertTrue(summary.contains("소속 앱 확인 불가"))
        assertTrue(summary.contains("위치 확인 불가"))
        assertTrue(summary.contains("외 1개"))
    }

    @Test fun rediscoveryKeepsTheRejectedApprovalSeparateFromTheNewResult() {
        val approval = PairFailureNotice("직전 연결 승인 실패", SafetyAssessment(null, SafetyIssue.PAIR_CHANGED))
        val missing = SafetyAssessment(null, SafetyIssue.MISSING_PAIR)

        val notices = pairFailureNotices(missing, approval)
        assertEquals(listOf(SafetyIssue.MISSING_PAIR, SafetyIssue.PAIR_CHANGED), notices.map { it.assessment.issue })
        assertEquals(approval, notices.last())
        assertEquals(listOf(approval), pairFailureNotices(approval.assessment, approval))
    }

    @Test fun findingTwoAppsAgainStillExplainsWhyTheLastApprovalFailed() {
        val previous = PairFailureNotice("직전 연결 승인 실패", SafetyAssessment(null, SafetyIssue.NO_FOCUSED_TARGET))
        val pair = WindowPair(
            WindowSnapshot("first", ScreenRect(0, 0, 100, 100), windowId = 1),
            WindowSnapshot("second", ScreenRect(100, 0, 200, 100), windowId = 2),
        )
        assertEquals(listOf(previous), pairFailureNotices(SafetyAssessment(pair, SafetyIssue.NONE), previous))
        assertTrue(pairFailureNotices(SafetyAssessment(pair, SafetyIssue.NONE), null).isEmpty())
    }
}
