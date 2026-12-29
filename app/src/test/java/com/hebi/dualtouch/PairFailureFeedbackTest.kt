package com.hebi.dualtouch

import com.hebi.dualtouch.core.BlockedWindowArea
import com.hebi.dualtouch.core.BlockedWindowDetail
import com.hebi.dualtouch.core.BlockedWindowLayerRelation
import com.hebi.dualtouch.core.BlockedWindowsDetails
import com.hebi.dualtouch.core.ConnectionDiagnostics
import com.hebi.dualtouch.core.ConnectionStage
import com.hebi.dualtouch.core.ExtraAppWindowBlockReason
import com.hebi.dualtouch.core.ExtraAppWindowDetails
import com.hebi.dualtouch.core.SafetyAssessment
import com.hebi.dualtouch.core.SafetyIssue
import com.hebi.dualtouch.core.SamsungPaneLayer
import com.hebi.dualtouch.core.SamsungWindowBlockReason
import com.hebi.dualtouch.core.ScreenRect
import com.hebi.dualtouch.core.WindowPair
import com.hebi.dualtouch.core.WindowSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairFailureFeedbackTest {
    @Test fun delayedPairSearchRefreshesOnlyUnsettledFocusOrUnrelatedWindows() {
        assertTrue(shouldRefreshPairSearch(SafetyAssessment(null, SafetyIssue.NO_FOCUSED_TARGET)))
        assertFalse(shouldRefreshPairSearch(SafetyAssessment(null, SafetyIssue.KEYBOARD)))
        assertFalse(shouldRefreshPairSearch(SafetyAssessment(null, SafetyIssue.EXTRA_APPLICATION_WINDOWS)))
        for (reason in ExtraAppWindowBlockReason.entries) {
            val assessment = SafetyAssessment(null, SafetyIssue.EXTRA_APPLICATION_WINDOWS,
                extraAppWindows = ExtraAppWindowDetails(3, 2, 0, reason))
            assertEquals(reason.name, reason == ExtraAppWindowBlockReason.FOCUS_UNVERIFIED ||
                reason == ExtraAppWindowBlockReason.UNRELATED_APP_WINDOW, shouldRefreshPairSearch(assessment))
        }
    }

    @Test fun samsungLayerDiagnosticsTriggerARefreshEvenWithoutAnOwnerLabel() {
        val blockers = setOf(SamsungWindowBlockReason.OWNER_LOOKUP_BLOCKED_BY_LAYER,
            SamsungWindowBlockReason.NOT_BEHIND_TARGETS)
        val explained = blockers + setOf(SamsungWindowBlockReason.WINDOW_TOUCH_REGION_UNVERIFIED,
            SamsungWindowBlockReason.TARGET_TOUCH_REGION_UNVERIFIED, SamsungWindowBlockReason.OWNER_UNAVAILABLE,
            SamsungWindowBlockReason.OWNER_WINDOW_MISMATCH, SamsungWindowBlockReason.OWNER_LOOKUP_TIMEOUT,
            SamsungWindowBlockReason.WINDOW_ID_UNAVAILABLE)
        for (reason in SamsungWindowBlockReason.entries) {
            val window = BlockedWindowDetail(-1, null, BlockedWindowArea.BOTH, samsungReason = reason)
            val assessment = SafetyAssessment(null, SafetyIssue.UNKNOWN_WINDOW,
                blockedWindows = BlockedWindowsDetails(1, listOf(window)))
            assertEquals(reason.name, reason in blockers, shouldRefreshPairSearch(assessment))
            assertEquals(reason.name, reason in explained, samsungSplitLayerRecovery(assessment) != null)
            assertEquals(null, samsungSplitLayerRecovery(assessment.copy(issue = SafetyIssue.COVERED_BY_SYSTEM)))
            assertFalse(shouldRefreshPairSearch(assessment.copy(issue = SafetyIssue.COVERED_BY_SYSTEM)))
        }
        assertFalse(shouldRefreshPairSearch(SafetyAssessment(null, SafetyIssue.UNKNOWN_WINDOW)))
    }

    private val edgeWindow = BlockedWindowDetail(-1, "com.sec.android.app.launcher", BlockedWindowArea.BOTH,
        samsungReason = SamsungWindowBlockReason.OWNER_LOOKUP_BLOCKED_BY_LAYER,
        samsungPaneLayers = listOf(
            SamsungPaneLayer(BlockedWindowArea.LEFT, BlockedWindowLayerRelation.AHEAD, true, false),
            SamsungPaneLayer(BlockedWindowArea.RIGHT, BlockedWindowLayerRelation.AHEAD, true, false),
        ))

    private fun blocked(vararg windows: BlockedWindowDetail) = SafetyAssessment(null, SafetyIssue.UNKNOWN_WINDOW,
        blockedWindows = BlockedWindowsDetails(windows.size, windows.toList()))

    @Test fun edgeOverlapNeverInfersTaskbarOrSafetyFromTheDisplayName() {
        val assessment = blocked(edgeWindow)
        val recovery = requireNotNull(samsungSplitLayerRecovery(assessment))
        assertTrue(recovery.contains("가장자리"))
        assertTrue(recovery.contains("확인하지 못"))
        assertFalse(recovery.contains("태스크바"))
        assertFalse(recovery.contains("다시 연"))
        assertFalse(recovery.contains("팝업"))
        assertEquals(recovery, samsungSplitLayerRecovery(blocked(edgeWindow.copy(packageName = null))))
        val summary = blockedWindowSummary(assessment) { "One UI 홈" }
        assertTrue(summary.contains("표시용 이름만 확인"))
        assertFalse(summary.contains("소속 검증됨"))
        val verified = edgeWindow.copy(samsungOwnerVerified = true, samsungReason = SamsungWindowBlockReason.NOT_BEHIND_TARGETS)
        assertFalse(blockedWindowSummary(blocked(verified)) { "One UI 홈" }.contains("표시용 이름만 확인"))
        assertTrue(requireNotNull(samsungSplitLayerRecovery(blocked(verified))).contains("가장자리"))
    }

    @Test fun transientSamsungLookupCanRefreshOnlyTheInitialSearchAndCannotTrustLabels() {
        val info = ConnectionDiagnostics(ConnectionStage.SEARCH, 9, 2, 1, false, false, false)
        val missing = edgeWindow.copy(samsungReason = SamsungWindowBlockReason.OWNER_UNAVAILABLE,
            samsungPaneLayers = emptyList())
        val mismatch = missing.copy(samsungReason = SamsungWindowBlockReason.OWNER_WINDOW_MISMATCH)
        val search = blocked(missing).copy(diagnostics = info)
        assertTrue(shouldRefreshPairSearch(search))
        assertTrue(shouldRefreshPairSearch(blocked(missing.copy(packageName = null)).copy(diagnostics = info)))
        assertFalse(search.allowed)
        assertFalse(shouldRefreshPairSearch(blocked(missing, mismatch).copy(diagnostics = info)))
        assertFalse(shouldRefreshPairSearch(search.copy(diagnostics = info.copy(confirmedForeignOverlay = true))))
        for (stage in ConnectionStage.entries.filterNot { it == ConnectionStage.SEARCH }) {
            assertFalse(shouldRefreshPairSearch(search.copy(diagnostics = info.copy(stage = stage))))
        }
    }

    @Test fun aFrontWindowReachingInsideTakesPriorityButABackgroundWindowDoesNot() {
        val pane = SamsungPaneLayer(BlockedWindowArea.TOP, BlockedWindowLayerRelation.AHEAD, true, true)
        val inside = edgeWindow.copy(area = BlockedWindowArea.TOP, samsungPaneLayers = listOf(pane))
        val message = requireNotNull(samsungSplitLayerRecovery(blocked(edgeWindow, inside)))
        assertTrue(message.contains("안쪽"))
        assertTrue(message.contains("겹"))
        assertFalse(message.contains("가장자리만"))
        assertEquals(message, samsungSplitLayerRecovery(blocked(inside, edgeWindow)))
        val behind = edgeWindow.samsungPaneLayers.first().copy(relation = BlockedWindowLayerRelation.BEHIND, reachesInterior = true)
        val mixed = edgeWindow.copy(samsungPaneLayers = listOf(behind, edgeWindow.samsungPaneLayers.last()))
        assertFalse(requireNotNull(samsungSplitLayerRecovery(blocked(mixed))).contains("안쪽"))
    }

    @Test fun incompleteOrSeparateTouchRegionsNeverClaimAnEdgeOnlyOverlap() {
        val pane = edgeWindow.samsungPaneLayers.first()
        for (layers in listOf(emptyList(), listOf(pane.copy(touchOverlap = null)),
            listOf(pane.copy(reachesInterior = null)), listOf(pane.copy(touchOverlap = false)),
            listOf(pane, edgeWindow.samsungPaneLayers.last().copy(touchOverlap = null)))) {
            val message = requireNotNull(samsungSplitLayerRecovery(blocked(edgeWindow.copy(samsungPaneLayers = layers))))
            assertFalse(message.contains("가장자리만"))
            assertFalse(message.contains("태스크바"))
            assertFalse(message.contains("다시 연"))
        }
    }

    @Test fun ownerAndRegionFailuresHaveDifferentGuidanceEvenIfANameIsAvailable() {
        fun guidance(reason: SamsungWindowBlockReason) = requireNotNull(samsungSplitLayerRecovery(
            blocked(edgeWindow.copy(samsungReason = reason, samsungPaneLayers = emptyList()))))
        assertTrue(guidance(SamsungWindowBlockReason.OWNER_UNAVAILABLE).contains("소속"))
        assertTrue(guidance(SamsungWindowBlockReason.OWNER_WINDOW_MISMATCH).contains("소속"))
        assertTrue(guidance(SamsungWindowBlockReason.TARGET_TOUCH_REGION_UNVERIFIED).contains("터치 영역"))
        assertTrue(guidance(SamsungWindowBlockReason.WINDOW_TOUCH_REGION_UNVERIFIED).contains("터치 영역"))
    }

    @Test fun samsungDiagnosticDoesNotTreatANameAsSafetyVerification() {
        val item = BlockedWindowDetail(-1, "com.sec.android.app.launcher", BlockedWindowArea.BOTH,
            samsungPaneLayers = listOf(
                SamsungPaneLayer(BlockedWindowArea.LEFT, BlockedWindowLayerRelation.AHEAD, false, false),
                SamsungPaneLayer(BlockedWindowArea.RIGHT, BlockedWindowLayerRelation.AHEAD, true, true),
            ))
        val label = requireNotNull(samsungTouchLabel(item))
        assertTrue(label.contains("표시용 이름만 확인"))
        assertTrue(label.contains("왼쪽 앱 · 터치 영역 분리 · 가장자리만"))
        assertTrue(label.contains("오른쪽 앱 · 터치 영역 겹침 · 안쪽까지"))
        assertTrue(requireNotNull(samsungTouchLabel(item.copy(samsungOwnerVerified = true))).contains("소속 검증됨"))
        assertTrue(samsungTouchLabel(item.copy(samsungPaneLayers = emptyList())) == null)
    }

    @Test fun samsungWindowDetailLabelsEachReportedOverlappingPane() {
        val window = BlockedWindowDetail(-1, "com.sec.android.app.launcher", BlockedWindowArea.BOTH,
            samsungReason = SamsungWindowBlockReason.NOT_BEHIND_TARGETS,
            samsungPaneLayers = listOf(
                SamsungPaneLayer(BlockedWindowArea.LEFT, BlockedWindowLayerRelation.BEHIND),
                SamsungPaneLayer(BlockedWindowArea.RIGHT, BlockedWindowLayerRelation.EQUAL),
            ))
        assertEquals("겹친 앱 기준 · 왼쪽 앱보다 뒤 · 오른쪽 앱과 같은 순서",
            samsungPaneOrderLabel(window.samsungPaneLayers))
        assertEquals("겹친 앱 기준 · 아래쪽 앱보다 앞", samsungPaneOrderLabel(listOf(
            SamsungPaneLayer(BlockedWindowArea.BOTTOM, BlockedWindowLayerRelation.AHEAD),
        )))
        assertEquals(null, samsungPaneOrderLabel(emptyList()))

        val assessment = SafetyAssessment(null, SafetyIssue.UNKNOWN_WINDOW,
            blockedWindows = BlockedWindowsDetails(1, listOf(window)))
        assertFalse(blockedWindowSummary(assessment) { "One UI 홈" }.contains("오른쪽 앱과 같은 순서"))
    }

    @Test fun focusGuidanceDistinguishesUnconfirmedFocusFromAnotherFocusedWindow() {
        val unconfirmed = SafetyAssessment(null, SafetyIssue.NO_FOCUSED_TARGET)
        val outsideWindow = BlockedWindowDetail(3, null, BlockedWindowArea.UNDETERMINED)
        val outside = unconfirmed.copy(blockedWindows = BlockedWindowsDetails(1, listOf(outsideWindow)))
        val unconfirmedGuidance = requireNotNull(pairFocusGuidance(unconfirmed))
        val outsideGuidance = requireNotNull(pairFocusGuidance(outside))
        val commonLead = "Android가 두 분할 앱 중 입력을 받을 창을 확인하지 못했습니다."

        assertTrue(unconfirmedGuidance.startsWith(commonLead))
        assertFalse(unconfirmedGuidance.contains("다른 창에 입력 포커스"))
        assertTrue(outsideGuidance.startsWith(commonLead))
        assertTrue(outsideGuidance.contains("다른 창에 입력 포커스가 있습니다."))
        assertTrue(blockedWindowSummary(outside) { error("Owner is unknown") }.contains("입력 포커스"))
    }

    @Test fun unrelatedWindowsAreMarkedWithoutInventingTheirOwnersOrLayer() {
        val appWindow = BlockedWindowDetail(1, "probe.left", BlockedWindowArea.LEFT)
        val blocker = BlockedWindowDetail(1, "store.example", BlockedWindowArea.LEFT,
            unrelatedAppWindow = true, atOrAboveSplitPane = true)
        val assessment = SafetyAssessment(null, SafetyIssue.EXTRA_APPLICATION_WINDOWS,
            extraAppWindows = ExtraAppWindowDetails(3, 2, 0, ExtraAppWindowBlockReason.UNRELATED_APP_WINDOW),
            blockedWindows = BlockedWindowsDetails(3, listOf(appWindow, blocker, blocker.copy(area = BlockedWindowArea.RIGHT))))
        val labels = mapOf("probe.left" to "왼쪽 앱", "store.example" to "스토어")
        val summary = blockedWindowSummary(assessment, labels::getValue)

        assertTrue(summary.lineSequence().contains("왼쪽 앱 1개"))
        assertTrue(summary.lineSequence().contains("스토어 2개 · 차단 2개"))
        assertTrue(requireNotNull(blockedWindowDiagnostic(blocker, assessment.issue)).contains("창 순서가 같거나 앞"))
        assertFalse(requireNotNull(blockedWindowDiagnostic(blocker.copy(atOrAboveSplitPane = false), assessment.issue))
            .contains("앞"))
        assertEquals(null, blockedWindowDiagnostic(appWindow, assessment.issue))
        assertTrue(requireNotNull(extraAppWindowGuidance(assessment)).contains("분할 화면을 다시 구성"))
    }

    @Test fun extraAppWindowGuidanceExplainsTheRecordedReason() {
        val expected = mapOf(
            ExtraAppWindowBlockReason.WINDOW_IDENTITY_UNVERIFIED to "앱 창을 구분",
            ExtraAppWindowBlockReason.FOCUS_UNVERIFIED to "입력을 받는 창을 하나로",
            ExtraAppWindowBlockReason.NO_SPLIT_CANDIDATE to "창 배치에서 분할 화면",
            ExtraAppWindowBlockReason.MULTIPLE_SPLIT_CANDIDATES to "창 조합이 여러 개",
            ExtraAppWindowBlockReason.FOCUSED_WINDOW_OUTSIDE_PAIR to "분할 후보에 포함되지 않습니다",
            ExtraAppWindowBlockReason.UNRELATED_APP_WINDOW to "분할 후보에 없는 앱",
            ExtraAppWindowBlockReason.AUXILIARY_TOUCH_REGION_UNVERIFIED to "터치 영역 정보가 부족",
            ExtraAppWindowBlockReason.AUXILIARY_NOT_BEHIND_PANES to "창 순서가 같거나 더 앞",
            ExtraAppWindowBlockReason.AUXILIARY_TOUCH_AREA_EXPOSED to "뒤쪽 추가 창의 터치 영역이 일부 남아",
        )

        assertEquals(ExtraAppWindowBlockReason.entries.toSet(), expected.keys)
        expected.forEach { (reason, phrase) ->
            val assessment = SafetyAssessment(null, SafetyIssue.EXTRA_APPLICATION_WINDOWS,
                extraAppWindows = ExtraAppWindowDetails(3, 2, 0, reason = reason))
            val guidance = requireNotNull(extraAppWindowGuidance(assessment))
            assertTrue(reason.name, guidance.contains(phrase))
            val offersPopupRecovery = guidance.contains("팝업이 보이면 닫고 다시 검색해 주세요.")
            assertEquals(reason == ExtraAppWindowBlockReason.AUXILIARY_NOT_BEHIND_PANES, offersPopupRecovery)
        }
    }

    @Test fun extraAppWindowGuidanceFallsBackWhenNoCauseWasRecorded() {
        val assessment = SafetyAssessment(null, SafetyIssue.EXTRA_APPLICATION_WINDOWS,
            extraAppWindows = ExtraAppWindowDetails(3, 2, 0))

        assertEquals("사용할 분할 창 두 개를 확인하지 못했습니다. 분할 화면을 다시 연 뒤 검색해 주세요.",
            extraAppWindowGuidance(assessment))
        assertEquals(extraAppWindowGuidance(assessment), extraAppWindowGuidance(assessment.copy(extraAppWindows = null)))
        assertEquals(null, extraAppWindowGuidance(assessment.copy(issue = SafetyIssue.UNKNOWN_WINDOW)))
    }

    @Test fun partialGeometryIsShownAsACandidateAreaWithoutAnUnverifiedLocationSummary() {
        val window = BlockedWindowDetail(1, "probe.left", BlockedWindowArea.LEFT)
        val assessment = SafetyAssessment(null, SafetyIssue.EXTRA_APPLICATION_WINDOWS,
            blockedWindows = BlockedWindowsDetails(3, listOf(window,
                window.copy(area = BlockedWindowArea.UNDETERMINED),
                window.copy(packageName = "probe.right", area = BlockedWindowArea.RIGHT))))

        assertEquals("왼쪽 분할 후보 영역과 겹침", windowPositionLabel(window.area, candidate = true))
        assertEquals("왼쪽 앱 영역과 겹침", windowPositionLabel(window.area))
        assertFalse(blockedWindowSummary(assessment) { "왼쪽 앱" }.contains("위치 확인 불가"))
    }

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

    @Test fun onlyVerifiedBoosterGeometryFailureOffersTheGamePanelSetting() {
        val item = BlockedWindowDetail(-1, "com.samsung.android.game.gametools", BlockedWindowArea.RIGHT,
            samsungReason = SamsungWindowBlockReason.NOT_GAME_BOOSTER_HANDLE, samsungOwnerVerified = true)
        assertTrue(requireNotNull(samsungSplitLayerRecovery(blocked(item))).contains("게임 부스터"))
        val labelOnly = item.copy(samsungOwnerVerified = false)
        assertEquals(null, samsungSplitLayerRecovery(blocked(labelOnly)))
        val focus = blocked(labelOnly.copy(samsungReason = null)).copy(issue = SafetyIssue.NO_FOCUSED_TARGET)
        assertEquals(null, samsungSplitLayerRecovery(focus))
        val summary = blockedWindowSummary(focus) { "게임 부스터" }
        assertTrue(summary.contains("표시용 이름"))
        assertTrue(summary.contains("입력 포커스"))
    }
}
